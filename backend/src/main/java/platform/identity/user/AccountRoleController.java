package platform.identity.user;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.web.ErrorResponses;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.ObjectMapper;

@RestController
class AccountRoleController {

    private static final Logger LOGGER = LoggerFactory.getLogger(AccountRoleController.class);
    private final AccountRoleService accounts;
    private final ObjectMapper mapper;

    // 控制器负责契约校验，事务和权限复核交给角色服务。
    AccountRoleController(AccountRoleService accounts, ObjectMapper mapper) {
        this.accounts = accounts;
        this.mapper = mapper;
    }

    // 只接受明确的目标角色，提交确认后才返回更新后的账号。
    @PutMapping("/api/admin/users/{id}/role")
    ResponseEntity<?> change(@PathVariable String id, @AuthenticationPrincipal SessionPrincipal actor,
                            HttpServletRequest request) throws IOException {
        long started = System.nanoTime();
        long targetId;
        try {
            if (!id.matches("[1-9][0-9]*")) {
                throw new NumberFormatException();
            }
            targetId = Long.parseLong(id);
        } catch (NumberFormatException failure) {
            return error(400, "INVALID_USER_ID", "用户编号有误。", request);
        }
        try {
            if (request.getContentType() == null || !MediaType.APPLICATION_JSON.equalsTypeAndSubtype(
                    MediaType.parseMediaType(request.getContentType()))) {
                return error(415, "UNSUPPORTED_MEDIA_TYPE", "请求内容类型有误，请检查 Content-Type。", request);
            }
        } catch (InvalidMediaTypeException failure) {
            return error(415, "UNSUPPORTED_MEDIA_TYPE", "请求内容类型有误，请检查 Content-Type。", request);
        }
        if (request.getQueryString() != null) {
            return error(400, "INVALID_REQUEST", "请求格式有误，请检查提交内容。", request);
        }
        Role role = readRole(request);
        if (role == null) {
            return error(400, "INVALID_REQUEST", "请求格式有误，请检查提交内容。", request);
        }
        AccountRoleService.Result result;
        try {
            result = accounts.change(actor, (Instant) request.getAttribute("expiresAt"), targetId, role);
        } catch (ManagementAuthority.Rejected failure) {
            logOutcome(failure.code, actor, targetId, started, request);
            throw failure;
        }
        logOutcome(result.account() != null ? "ACCOUNT_ROLE_UPDATED" : result.failure().name(), actor, targetId, started, request);
        if (result.account() != null) {
            return ResponseEntity.ok(result.account());
        }
        return switch (result.failure()) {
            case NOT_FOUND -> error(404, "USER_NOT_FOUND", "用户不存在。", request);
            case SELF_CHANGE -> error(409, "SELF_ROLE_CHANGE_FORBIDDEN", "不能修改自己的角色。", request);
            case ROLLED_BACK -> error(503, "ROLE_UPDATE_FAILED", "本次角色修改未完成，请稍后重试。", request);
            case OUTCOME_UNKNOWN -> error(503, "ROLE_UPDATE_OUTCOME_UNKNOWN", "暂时无法确认角色修改结果，请先核对账号角色。", request);
        };
    }

    // 完整读取对象并限定字符串枚举，拒绝重复字段、类型转换和尾随值。
    private Role readRole(HttpServletRequest request) throws IOException {
        try (var parser = mapper.createParser(request.getInputStream())) {
            if (parser.nextToken() != JsonToken.START_OBJECT || parser.nextToken() != JsonToken.PROPERTY_NAME
                    || !"role".equals(parser.currentName()) || parser.nextToken() != JsonToken.VALUE_STRING) {
                return null;
            }
            String value = parser.getString();
            if ((!"ADMIN".equals(value) && !"USER".equals(value))
                    || parser.nextToken() != JsonToken.END_OBJECT || parser.nextToken() != null) {
                return null;
            }
            return Role.valueOf(value);
        } catch (JacksonException failure) {
            return null;
        }
    }

    // 请求结果日志用于排错，数据库变更记录负责保存已提交的角色变化。
    private void logOutcome(String outcome, SessionPrincipal actor, long targetId, long started, HttpServletRequest request) {
        LOGGER.info("{} request_id={} actor_id={} target_id={} duration_ms={}", outcome,
                ErrorResponses.requestId(request), actor.getUserId(), targetId,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    // 复用统一错误正文，避免向客户端暴露内部异常。
    private ResponseEntity<?> error(int status, String code, String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new ErrorResponses.ErrorResponse(code, message, ErrorResponses.requestId(request)));
    }
}
