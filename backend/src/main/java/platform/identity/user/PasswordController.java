package platform.identity.user;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.web.AuthController;
import platform.identity.auth.web.ErrorResponses;
import platform.identity.validation.IdentityValidation;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.ObjectMapper;

@RestController
class PasswordController {
    private static final Logger LOGGER = LoggerFactory.getLogger(PasswordController.class);
    private final PasswordChangeService passwords;
    private final ObjectMapper mapper;

    // 控制器负责严格输入和 HTTP 映射，服务负责提交密码事务。
    PasswordController(PasswordChangeService passwords, ObjectMapper mapper) {
        this.passwords = passwords;
        this.mapper = mapper;
    }

    // 管理员重置入口先验证路径，避免把非法编号当作不存在的账号。
    @PostMapping("/api/admin/users/{id}/reset-password")
    ResponseEntity<?> reset(@PathVariable String id, @AuthenticationPrincipal SessionPrincipal actor,
                            HttpServletRequest request) throws IOException {
        long targetId;
        try {
            if (!id.matches("[1-9][0-9]*")) throw new NumberFormatException();
            targetId = Long.parseLong(id);
        } catch (NumberFormatException failure) {
            return error(400, "INVALID_USER_ID", "用户编号有误。", request);
        }
        return write(actor, targetId, true, request);
    }

    // 强制改密只作用于当前身份，不接受客户端指定目标账号。
    @PostMapping("/api/auth/change-password")
    ResponseEntity<?> change(@AuthenticationPrincipal SessionPrincipal actor, HttpServletRequest request)
            throws IOException {
        return write(actor, actor.getUserId(), false, request);
    }

    // 两个入口共用输入规则；只有确认提交后才返回成功。
    private ResponseEntity<?> write(SessionPrincipal actor, long targetId, boolean reset, HttpServletRequest request)
            throws IOException {
        try {
            if (request.getContentType() == null || !MediaType.APPLICATION_JSON.equalsTypeAndSubtype(
                    MediaType.parseMediaType(request.getContentType()))) {
                return error(415, "UNSUPPORTED_MEDIA_TYPE", "请求内容类型有误，请检查 Content-Type。", request);
            }
        } catch (InvalidMediaTypeException failure) {
            return error(415, "UNSUPPORTED_MEDIA_TYPE", "请求内容类型有误，请检查 Content-Type。", request);
        }
        String field = reset ? "temporaryPassword" : "newPassword";
        String password = readPassword(request, field);
        if (password == null) return error(400, "INVALID_REQUEST", "请求格式有误，请检查提交内容。", request);
        if (!IdentityValidation.isValidPassword(password)) return fieldError(field, "TOO_SHORT", "密码至少需要 12 个字符。", request);
        long started = System.nanoTime();
        PasswordChangeService.Result result;
        try {
            Instant expiresAt = (Instant) request.getAttribute("expiresAt");
            result = reset ? passwords.reset(actor, expiresAt, targetId, password)
                    : passwords.change(actor, expiresAt, password);
        } catch (ManagementAuthority.Rejected failure) {
            log(failure.code, actor, targetId, started, request);
            throw failure;
        }
        String prefix = reset ? "PASSWORD_RESET" : "PASSWORD_CHANGE";
        log(result.failure() == null ? prefix + "_SUCCEEDED" : prefix + "_" + result.failure(),
                actor, targetId, started, request);
        if (result.failure() == null) {
            if (!reset) clearSession(request);
            return ResponseEntity.noContent().build();
        }
        return switch (result.failure()) {
            case SAME_PASSWORD -> fieldError(field, "MUST_DIFFER", "新密码必须与当前密码不同。", request);
            case NOT_FOUND -> error(404, "USER_NOT_FOUND", "用户不存在。", request);
            case SELF_RESET -> error(409, "SELF_RESET_FORBIDDEN", "不能重置自己的密码。", request);
            case ROLLED_BACK -> error(503, prefix + "_FAILED", "本次操作未完成，请稍后重试。", request);
            case OUTCOME_UNKNOWN -> error(503, prefix + "_OUTCOME_UNKNOWN", "暂时无法确认操作结果，请先核对。", request);
        };
    }

    // 密码已提交，清理失败不能声称密码未改；版本校验仍会拒绝所有原会话。
    private void clearSession(HttpServletRequest request) {
        SecurityContextHolder.clearContext();
        try {
            var session = request.getSession(false);
            if (session != null) session.invalidate();
        } catch (DataAccessException | TransactionException failure) {
            request.setAttribute(AuthController.LOGOUT_REVOCATION_FAILED_ATTRIBUTE, true);
            LOGGER.warn("SESSION_CLEANUP_FAILED request_id={} exception_type={}",
                    ErrorResponses.requestId(request), failure.getClass().getSimpleName());
        }
    }

    // 顺序读取完整 JSON，只接受指定的单一字符串字段，密码原值不裁剪。
    private String readPassword(HttpServletRequest request, String field) throws IOException {
        if (request.getQueryString() != null) return null;
        try (var parser = mapper.createParser(request.getInputStream())) {
            if (parser.nextToken() != JsonToken.START_OBJECT || parser.nextToken() != JsonToken.PROPERTY_NAME
                    || !field.equals(parser.currentName()) || parser.nextToken() != JsonToken.VALUE_STRING) return null;
            String password = parser.getString();
            return parser.nextToken() == JsonToken.END_OBJECT && parser.nextToken() == null ? password : null;
        } catch (JacksonException failure) {
            return null;
        }
    }

    // 审计仅记录主体编号与结果，密码和摘要不进入日志。
    private void log(String outcome, SessionPrincipal actor, long targetId, long started, HttpServletRequest request) {
        LOGGER.info("{} request_id={} actor_id={} target_id={} duration_ms={}", outcome,
                ErrorResponses.requestId(request), actor.getUserId(), targetId,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    // 使用既有公共错误响应格式。
    private ResponseEntity<?> error(int status, String code, String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new ErrorResponses.ErrorResponse(code, message, ErrorResponses.requestId(request)));
    }

    // 字段错误返回字段名与稳定字段码，不包含原始密码。
    private ResponseEntity<?> fieldError(String field, String code, String message, HttpServletRequest request) {
        return ResponseEntity.badRequest().body(new ErrorResponses.ValidationErrorResponse("VALIDATION_FAILED",
                "请检查密码。", ErrorResponses.requestId(request), List.of(new ErrorResponses.FieldError(field, code, message))));
    }
}
