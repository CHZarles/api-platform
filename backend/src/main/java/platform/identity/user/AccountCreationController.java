package platform.identity.user;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import platform.identity.auth.web.ErrorResponses;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.web.ErrorResponses.FieldError;
import platform.identity.validation.IdentityValidation;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

@RestController
class AccountCreationController {

    private static final Logger LOGGER = LoggerFactory.getLogger(AccountCreationController.class);

    private final AccountCreationService accounts;
    private final ObjectMapper json;
    private final ObjectReader jsonValue;

    AccountCreationController(AccountCreationService accounts, ObjectMapper mapper) {
        this.accounts = accounts;
        this.json = mapper;
        this.jsonValue = mapper.reader().without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping("/api/admin/users")
    ResponseEntity<?> create(HttpServletRequest request, @AuthenticationPrincipal SessionPrincipal actor) throws IOException {
        long started = System.nanoTime();
        String requestId = ErrorResponses.requestId(request);
        String contentType = request.getContentType();
        if (!isJson(contentType)) {
            return error(415, "UNSUPPORTED_MEDIA_TYPE", "请求内容类型有误，请检查 Content-Type。", requestId);
        }

        JsonNode body;
        try {
            body = readBody(request);
        } catch (JacksonException failure) {
            body = null;
        }
        if (body == null) {
            return error(400, "INVALID_REQUEST", "请求格式有误，请检查提交内容。", requestId);
        }
        if (!body.isObject()) {
            return error(400, "INVALID_REQUEST", "请求正文应为 JSON 对象。", requestId);
        }

        List<FieldError> errors = new ArrayList<>();
        String username = stringField(body, "username", "用户名", errors);
        String password = stringField(body, "password", "密码", errors);
        if (username != null) {
            String code = IdentityValidation.usernameError(username);
            if (code != null) {
                String message = switch (code) {
                    case "TOO_SHORT" -> "用户名至少需要 1 个字符。";
                    case "TOO_LONG" -> "用户名最多允许 64 个字符。";
                    default -> "请移除用户名首尾的空白和其中的控制字符。";
                };
                errors.add(new FieldError("username", code, message));
            }
        }
        if (password != null && !IdentityValidation.isValidPassword(password)) {
            errors.add(new FieldError("password", "TOO_SHORT", "密码至少需要 12 个字符。"));
        }
        for (String name : body.propertyNames()) {
            if (!isAccountField(name)) {
                errors.add(new FieldError(name, "UNEXPECTED_FIELD", "请移除此字段。"));
            }
        }
        if (!errors.isEmpty()) {
            return ResponseEntity.badRequest().body(new ErrorResponses.ValidationErrorResponse(
                    "VALIDATION_FAILED", "请检查账号信息。", requestId, errors));
        }

        var result = accounts.create(username, password, actor, (Instant) request.getAttribute("expiresAt"));
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        String route = request.getRequestURI();
        if (result.user() != null) {
            LOGGER.info("ACCOUNT_CREATED request_id={} route={} status=201 duration_ms={} user_id={}",
                    requestId, route, durationMs, result.user().id());
            return ResponseEntity.status(201).body(result.user());
        }
        return switch (result.failure()) {
            case USERNAME_EXISTS -> {
                LOGGER.info("USERNAME_ALREADY_EXISTS request_id={} route={} status=409 duration_ms={}",
                        requestId, route, durationMs);
                yield ResponseEntity.status(409).body(new ErrorResponses.ValidationErrorResponse(
                        "USERNAME_ALREADY_EXISTS", "用户名已存在", requestId,
                        List.of(new FieldError("username", "ALREADY_EXISTS", "此用户名已被使用。"))));
            }
            case ROLLED_BACK -> {
                LOGGER.warn("ACCOUNT_CREATE_FAILED request_id={} route={} status=503 duration_ms={} exception_type={}",
                        requestId, route, durationMs, result.cause().getClass().getSimpleName());
                yield error(503, "ACCOUNT_CREATE_FAILED", "本次开户未完成，请稍后重试。", requestId);
            }
            case OUTCOME_UNKNOWN -> {
                LOGGER.warn("ACCOUNT_CREATE_OUTCOME_UNKNOWN request_id={} route={} status=503 duration_ms={} exception_type={}",
                        requestId, route, durationMs, result.cause().getClass().getSimpleName());
                yield error(503, "ACCOUNT_CREATE_OUTCOME_UNKNOWN", "暂时无法确认开户结果，请先核对原账号。", requestId);
            }
        };
    }

    private JsonNode readBody(HttpServletRequest request) throws IOException {
        try (var parser = json.createParser(request.getInputStream())) {
            JsonToken token = parser.nextToken();
            if (token == null) {
                return null;
            }
            if (token != JsonToken.START_OBJECT) {
                JsonNode value = jsonValue.readTree(parser);
                return parser.nextToken() == null ? value : null;
            }
            var body = json.createObjectNode();
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String name = parser.currentName();
                if (isAccountField(name) && body.has(name)) {
                    return null;
                }
                parser.nextToken();
                body.set(name, jsonValue.readTree(parser));
            }
            return parser.currentToken() == JsonToken.END_OBJECT && parser.nextToken() == null ? body : null;
        }
    }

    private static boolean isAccountField(String name) {
        return name.equals("username") || name.equals("password");
    }

    private static boolean isJson(String contentType) {
        try {
            return contentType != null && MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(contentType));
        } catch (InvalidMediaTypeException failure) {
            return false;
        }
    }

    private static String stringField(JsonNode body, String name, String label, List<FieldError> errors) {
        JsonNode value = body.get(name);
        if (value == null) {
            errors.add(new FieldError(name, "REQUIRED", "请输入" + label + "。"));
        } else if (!value.isString()) {
            errors.add(new FieldError(name, "INVALID_TYPE", label + "必须是字符串。"));
        } else {
            return value.asText();
        }
        return null;
    }

    private static ResponseEntity<ErrorResponses.ErrorResponse> error(int status, String code, String message,
                                                                       String requestId) {
        return ResponseEntity.status(status).body(new ErrorResponses.ErrorResponse(code, message, requestId));
    }
}
