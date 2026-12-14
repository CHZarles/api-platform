package platform.identity.user;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.web.ErrorResponses;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.ObjectMapper;

@RestController
class AccountStatusController {

    private static final Logger LOGGER = LoggerFactory.getLogger(AccountStatusController.class);
    private final AccountStatusService accounts;
    private final ObjectMapper mapper;

    // 由状态服务负责事务，控制器只处理 HTTP 和输入输出。
    AccountStatusController(AccountStatusService accounts, ObjectMapper mapper) {
        this.accounts = accounts;
        this.mapper = mapper;
    }

    // 列表同时作为写入结果未知时的核对入口。
    @GetMapping("/api/admin/users")
    ResponseEntity<?> list(HttpServletRequest request) {
        try {
            return ResponseEntity.ok(Map.of("users", accounts.list()));
        } catch (DataAccessException failure) {
            return error(503, "ACCOUNT_STATUS_READ_FAILED", "暂时无法读取账号状态，请重试。", request);
        }
    }

    // 只接受一个布尔字段，避免 JSON 类型转换或重复字段悄悄改变管理意图。
    @PutMapping("/api/admin/users/{id}/enabled")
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
        Boolean enabled = readEnabled(request);
        if (enabled == null) {
            return error(400, "INVALID_REQUEST", "请求格式有误，请检查提交内容。", request);
        }
        AccountStatusService.Result result;
        try {
            result = accounts.change(actor, (Instant) request.getAttribute("expiresAt"), targetId, enabled);
        } catch (ManagementAuthority.Rejected failure) {
            logOutcome(failure.code, actor, targetId, started, request);
            throw failure;
        }
        String outcome = result.account() != null ? "ACCOUNT_STATUS_UPDATED" : result.failure().name();
        logOutcome(outcome, actor, targetId, started, request);
        if (result.account() != null) {
            return ResponseEntity.ok(result.account());
        }
        return switch (result.failure()) {
            case NOT_FOUND -> error(404, "USER_NOT_FOUND", "用户不存在。", request);
            case SELF_DISABLE -> error(409, "SELF_DISABLE_FORBIDDEN", "不能禁用自己的账号。", request);
            case ROLLED_BACK -> error(503, "ACCOUNT_STATUS_UPDATE_FAILED", "本次操作未完成，请稍后重试。", request);
            case OUTCOME_UNKNOWN -> error(503, "ACCOUNT_STATUS_OUTCOME_UNKNOWN", "暂时无法确认操作结果，请先核对账号状态。", request);
        };
    }

    // 每个已进入状态事务的请求都记录结果，包括等待期间失权或过期。
    private void logOutcome(String outcome, SessionPrincipal actor, long targetId, long started,
                            HttpServletRequest request) {
        LOGGER.info("{} request_id={} actor_id={} target_id={} duration_ms={}", outcome,
                ErrorResponses.requestId(request), actor.getUserId(), targetId,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    // 顺序读取整个正文：拒绝多字段、重复字段和尾随 JSON 值。
    private Boolean readEnabled(HttpServletRequest request) throws IOException {
        try (var parser = mapper.createParser(request.getInputStream())) {
            if (parser.nextToken() != JsonToken.START_OBJECT || parser.nextToken() != JsonToken.PROPERTY_NAME
                    || !"enabled".equals(parser.currentName())) {
                return null;
            }
            JsonToken value = parser.nextToken();
            if (value != JsonToken.VALUE_TRUE && value != JsonToken.VALUE_FALSE) {
                return null;
            }
            boolean enabled = value == JsonToken.VALUE_TRUE;
            return parser.nextToken() == JsonToken.END_OBJECT && parser.nextToken() == null ? enabled : null;
        } catch (JacksonException failure) {
            return null;
        }
    }

    // 所有管理错误使用同一公开错误结构。
    private ResponseEntity<?> error(int status, String code, String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new ErrorResponses.ErrorResponse(
                code, message, ErrorResponses.requestId(request)));
    }
}

// 开户和状态写入共用锁内权限失败响应。
@RestControllerAdvice(assignableTypes = {AccountStatusController.class, AccountCreationController.class,
        PasswordController.class, AccountRoleController.class, platform.api.draft.ApiDraftController.class,
        platform.api.key.ApiKeyController.class, platform.api.draft.WorkingDraftController.class})
class ManagementFailureHandler {
    // 锁内发现期限或权限失效时，开户和状态接口统一拒绝写入。
    @ExceptionHandler(ManagementAuthority.Rejected.class)
    ResponseEntity<?> reject(ManagementAuthority.Rejected failure, HttpServletRequest request) {
        return ResponseEntity.status(401).header("WWW-Authenticate", ErrorResponses.SESSION_CHALLENGE)
                .body(new ErrorResponses.ErrorResponse(
                        failure.code, failure.getMessage(), ErrorResponses.requestId(request)));
    }
}
