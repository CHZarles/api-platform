package platform.api.key;

import jakarta.persistence.PersistenceException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.net.URLDecoder;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DataAccessException;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.web.ErrorResponses;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@RestController
public class ApiKeyController {
    private static final String PATH = "/api/keys";
    private static final int MAX_BYTES = 1024;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    private static final Pattern JSON_TYPE = Pattern.compile("(?i)application/json\\s*(?:;\\s*charset\\s*=\\s*(?:[a-z0-9._-]+|\"[a-z0-9._-]+\")\\s*)?");
    private static final JsonMapper STRICT_JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(8)
                    .maxStringLength(MAX_BYTES).maxNameLength(MAX_BYTES).maxNumberLength(MAX_BYTES).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final ApiKeyService keys;

    // HTTP 边界只接收公开编号，凭证与事务由服务拥有。
    ApiKeyController(ApiKeyService keys) { this.keys = keys; }

    // 创建拒绝任何额外输入，完整值仅随确认提交的创建结果返回。
    @PostMapping(path = PATH, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> create(HttpServletRequest request, @AuthenticationPrincipal SessionPrincipal actor) throws IOException {
        if (request.getQueryString() != null) return invalid(request);
        if (!isJson(request.getContentType())) return error(415, "UNSUPPORTED_MEDIA_TYPE", "请求内容类型有误。", request);
        byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) return tooLarge(request);
        CreateKey command;
        try {
            var body = STRICT_JSON.readTree(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString());
            if (body == null || !body.isObject() || body.size() != 1 || !body.has("id")
                    || !body.get("id").isString() || !isId(body.get("id").asText())) return invalid(request);
            command = new CreateKey(UUID.fromString(body.get("id").asText()));
        } catch (JacksonException | CharacterCodingException failure) {
            return invalid(request);
        }
        var result = keys.create(actor, (Instant) request.getAttribute("expiresAt"), command);
        if (result instanceof ApiKeyService.Created created)
            return ResponseEntity.status(201).header("Location", PATH + "/" + command.id()).body(created);
        return switch (((ApiKeyService.CreateRejected) result).reason()) {
            case ID_EXISTS -> error(409, "KEY_ID_EXISTS", "编号已存在，本次未创建。", request);
            case ROLLED_BACK -> error(503, "KEY_CREATE_FAILED", "本次 Key 未保存，请稍后重试。", request);
            case OUTCOME_UNKNOWN -> error(503, "KEY_CREATE_OUTCOME_UNKNOWN", "暂时无法确认此次创建，请按编号核对。", request);
        };
    }

    // 列表只允许一个非空规范游标，归属取自当前已认证会话。
    @GetMapping(path = PATH, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> list(HttpServletRequest request, @AuthenticationPrincipal SessionPrincipal actor) {
        UUID after = null;
        if (request.getQueryString() != null) {
            String query = request.getQueryString();
            int separator = query.indexOf('=');
            if (separator < 0 || query.indexOf('&') >= 0) return invalid(request);
            try {
                String name = URLDecoder.decode(query.substring(0, separator), StandardCharsets.UTF_8);
                String value = URLDecoder.decode(query.substring(separator + 1), StandardCharsets.UTF_8);
                if (!name.equals("after") || !isId(value)) return invalid(request);
                after = UUID.fromString(value);
            } catch (IllegalArgumentException failure) { return invalid(request); }
        }
        try {
            return ResponseEntity.ok(keys.list(actor.getUserId(), after));
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return readFailed(request);
        }
    }

    // 按编号读取只返回当前用户的元数据，不区分他人编号和不存在。
    @GetMapping(path = PATH + "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> detail(@PathVariable String id, HttpServletRequest request,
                             @AuthenticationPrincipal SessionPrincipal actor) {
        if (!isId(id) || request.getQueryString() != null) return invalid(request);
        try {
            var found = keys.find(actor.getUserId(), UUID.fromString(id));
            return found == null ? notFound(request) : ResponseEntity.ok(found);
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return readFailed(request);
        }
    }

    // 撤销必须无正文，重复命令在确认事务结束后返回首次撤销时间。
    @PostMapping(path = PATH + "/{id}/revoke", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> revoke(@PathVariable String id, HttpServletRequest request,
                             @AuthenticationPrincipal SessionPrincipal actor) throws IOException {
        if (!isId(id) || request.getQueryString() != null) return invalid(request);
        byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) return tooLarge(request);
        if (bytes.length != 0) return invalid(request);
        var result = keys.revoke(actor, (Instant) request.getAttribute("expiresAt"), UUID.fromString(id));
        if (result instanceof ApiKeyService.Revoked revoked) return ResponseEntity.ok(revoked.key());
        return switch (((ApiKeyService.RevokeRejected) result).reason()) {
            case NOT_FOUND -> notFound(request);
            case ROLLED_BACK -> error(503, "KEY_REVOKE_FAILED", "本次撤销未生效，请读取后重试。", request);
            case OUTCOME_UNKNOWN -> error(503, "KEY_REVOKE_OUTCOME_UNKNOWN", "暂时无法确认此次撤销，请按编号核对。", request);
        };
    }

    // 所有外部编号只接受小写规范 UUID v4。
    private static boolean isId(String value) { return value != null && ID.matcher(value).matches(); }

    // 创建只接受 JSON 和可选 UTF-8 字符集，拒绝其他媒体参数。
    private static boolean isJson(String value) {
        if (value == null || !JSON_TYPE.matcher(value.trim()).matches()) return false;
        try {
            var type = MediaType.parseMediaType(value);
            return "application".equalsIgnoreCase(type.getType()) && "json".equalsIgnoreCase(type.getSubtype())
                    && type.getParameters().keySet().stream().allMatch("charset"::equalsIgnoreCase)
                    && (type.getCharset() == null || StandardCharsets.UTF_8.equals(type.getCharset()));
        } catch (InvalidMediaTypeException | java.nio.charset.UnsupportedCharsetException failure) {
            return false;
        }
    }

    // 请求错误不回显任意提交内容。
    private static ResponseEntity<?> invalid(HttpServletRequest request) {
        return error(400, "INVALID_REQUEST", "请求格式有误。", request);
    }

    // 两种写请求使用相同实际字节上限。
    private static ResponseEntity<?> tooLarge(HttpServletRequest request) {
        return error(413, "KEY_BODY_TOO_LARGE", "请求正文超出大小限制。", request);
    }

    // 未找到只表达本次本人范围内查询结果。
    private static ResponseEntity<?> notFound(HttpServletRequest request) {
        return error(404, "KEY_NOT_FOUND", "本次未查到 Key。", request);
    }

    // 读取失败不能转换为空集合或不存在。
    private static ResponseEntity<?> readFailed(HttpServletRequest request) {
        return error(503, "KEY_READ_FAILED", "暂时无法读取 Key，请稍后重试。", request);
    }

    // 复用现有错误结构与请求关联编号。
    private static ResponseEntity<?> error(int status, String code, String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new ErrorResponses.ErrorResponse(code, message, ErrorResponses.requestId(request)));
    }
}
