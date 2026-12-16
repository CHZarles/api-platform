package platform.api.draft;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import platform.api.ApiInputs;
import platform.api.PathTemplate;
import platform.api.UpstreamToken;
import platform.identity.auth.web.ErrorResponses.FieldError;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import static platform.api.draft.DraftModels.*;

final class DraftValidation {
    static final int MAX_BYTES = 256 * 1024;
    private static final Pattern UUID_V4 = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    private static final Pattern WHITE_SPACE = Pattern.compile("\\p{IsWhite_Space}*");
    private static final Set<String> FIELDS = Set.of("id", "name", "description", "method", "upstreamBaseUrl",
            "upstreamPath", "inputFields", "upstreamAuth", "upstreamToken", "timeoutSeconds", "requestExample", "responseExample");
    private static final Set<String> UPDATE_FIELDS = Set.of("revision", "name", "description", "method", "upstreamBaseUrl",
            "upstreamPath", "inputFields", "upstreamAuth", "upstreamToken", "timeoutSeconds", "requestExample", "responseExample");
    private static final Set<String> INPUT_FIELDS = Set.of("location", "name", "type", "required");
    private static final JsonMapper STRICT_JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64)
                    .maxNumberLength(MAX_BYTES).maxStringLength(MAX_BYTES).maxNameLength(MAX_BYTES).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    // 只在 HTTP 边界验证输入，不向内部传递未校验节点。
    private DraftValidation() { }

    // 路径、正文和游标使用同一种规范编号。
    static boolean isId(String value) {
        return value != null && UUID_V4.matcher(value).matches();
    }

    // 外层严格 JSON 拒绝重复成员、过深容器和尾随值。
    static JsonNode readBody(String source) {
        return STRICT_JSON.readTree(source);
    }

    // 汇总所有能够独立判断的字段问题，保留缺项和显式空集合。
    static CreateDraft validateCreate(JsonNode body, List<FieldError> errors) {
        unexpected(body, FIELDS, "$", errors);
        String id = string(body, "id", "id", true, errors);
        if (id != null && !isId(id)) add(errors, "id", "INVALID_FORMAT");
        var content = validateContent(body, errors);
        var replacement = validateToken(body, errors);
        return errors.isEmpty() ? new CreateDraft(UUID.fromString(id), content, replacement) : null;
    }

    // 修订必须是安全范围内的整数字面量，不能由客户端指定新修订。
    static UpdateDraft validateUpdate(JsonNode body, List<FieldError> errors) {
        unexpected(body, UPDATE_FIELDS, "$", errors);
        JsonNode revision = body.get("revision");
        if (revision == null) add(errors, "revision", "REQUIRED");
        else if (!revision.isIntegralNumber()) add(errors, "revision", "INVALID_TYPE");
        else if (!revision.canConvertToLong() || revision.longValue() < 0 || revision.longValue() > 9007199254740991L)
            add(errors, "revision", "OUT_OF_RANGE");
        var content = validateContent(body, errors);
        var replacement = validateToken(body, errors);
        return errors.isEmpty() ? new UpdateDraft(revision.longValue(), content, replacement) : null;
    }

    // 省略表示没有新值；显式 null 和错误类型不能当作保持原值。
    static Optional<UpstreamToken> validateToken(JsonNode body, List<FieldError> errors) {
        if (!body.has("upstreamToken")) return Optional.empty();
        JsonNode token = body.get("upstreamToken");
        if (!token.isString()) {
            add(errors, "upstreamToken", "INVALID_TYPE");
            return Optional.empty();
        }
        var replacement = UpstreamToken.parse(token.asText());
        if (replacement.isEmpty() || !"BEARER".equals(body.path("upstreamAuth").asText())
                && errors.stream().noneMatch(error -> error.field().equals("upstreamAuth")))
            add(errors, "upstreamToken", "INVALID_FORMAT");
        return replacement;
    }

    // 发布命令仅接受安全整数修订，不能携带配置或版本身份。
    static PublishCommand validatePublish(JsonNode body, List<FieldError> errors) {
        unexpected(body, Set.of("revision"), "$", errors);
        JsonNode revision = body.get("revision");
        if (revision == null) add(errors, "revision", "REQUIRED");
        else if (!revision.isIntegralNumber()) add(errors, "revision", "INVALID_TYPE");
        else if (!revision.canConvertToLong() || revision.longValue() < 0 || revision.longValue() > 9007199254740991L)
            add(errors, "revision", "OUT_OF_RANGE");
        return errors.isEmpty() ? new PublishCommand(revision.longValue()) : null;
    }

    // 存储重验只重建可写的普通配置，认证标志和凭据均不参与 JSON 转换。
    static ObjectNode writableFields(DraftContent saved, ObjectMapper mapper) {
        ObjectNode body = mapper.createObjectNode().put("name", saved.name()).put("description", saved.description())
                .put("method", saved.method()).put("upstreamBaseUrl", saved.upstreamBaseUrl())
                .put("upstreamPath", saved.upstreamPath()).put("upstreamAuth", saved.upstreamAuth())
                .put("timeoutSeconds", saved.timeoutSeconds()).put("requestExample", saved.requestExample())
                .put("responseExample", saved.responseExample());
        if (saved.inputFields() != null) body.set("inputFields", mapper.valueToTree(saved.inputFields()));
        return body;
    }

    // 已保存内容先复用格式规则，再检查发布完整性并计算一次生效超时。
    static PublishableContent forPublication(DraftContent saved, List<FieldError> errors) {
        JsonNode body = writableFields(saved, STRICT_JSON);
        validateContent(body, errors);
        for (String field : List.of("method", "upstreamBaseUrl", "upstreamPath", "inputFields", "upstreamAuth")) {
            if (!present(body.get(field))) add(errors, field, "REQUIRED");
        }
        if ("BEARER".equals(saved.upstreamAuth())) {
            if (!Boolean.TRUE.equals(saved.upstreamTokenConfigured())) add(errors, "upstreamToken", "REQUIRED");
            if (saved.upstreamBaseUrl() != null && errors.stream().noneMatch(error -> error.field().equals("upstreamBaseUrl"))
                    && !"https".equalsIgnoreCase(URI.create(saved.upstreamBaseUrl()).getScheme()))
                add(errors, "upstreamBaseUrl", "INVALID_FORMAT");
        }
        if (saved.inputFields() != null) {
            var method = saved.method() != null && ApiInputs.METHODS.contains(saved.method())
                    ? ApiInputs.InvocationMethod.valueOf(saved.method()) : null;
            var pathNames = new HashSet<String>();
            Set<List<String>> names = new HashSet<>();
            for (int index = 0; index < saved.inputFields().size(); index++) {
                var row = saved.inputFields().get(index);
                String prefix = "inputFields[" + index + "]";
                if (row.location() == null) add(errors, prefix + ".location", "REQUIRED");
                else if (method != null && !method.supports(row.location()))
                    add(errors, prefix + ".location", "UNSUPPORTED_LOCATION");
                if (row.name() == null) add(errors, prefix + ".name", "REQUIRED");
                if (row.type() == null) add(errors, prefix + ".type", "REQUIRED");
                if (row.required() == null) add(errors, prefix + ".required", "REQUIRED");
                if ("PATH".equals(row.location())) {
                    if (row.name() != null) {
                        pathNames.add(row.name());
                        if (!PathTemplate.publishableName(row.name())) add(errors, prefix + ".name", "INVALID_FORMAT");
                    }
                    if (Boolean.FALSE.equals(row.required())) add(errors, prefix + ".required", "INVALID_FORMAT");
                }
                if (row.location() != null && row.name() != null && !names.add(List.of(row.location(), row.name())))
                    add(errors, prefix + ".name", "DUPLICATE_NAME");
            }
            if (saved.upstreamPath() != null && errors.stream().noneMatch(error -> error.field().equals("upstreamPath"))
                    && !PathTemplate.parse(saved.upstreamPath()).names().equals(pathNames))
                add(errors, "upstreamPath", "INVALID_FORMAT");
        }
        if (!errors.isEmpty()) return null;
        return new PublishableContent(saved.name(), saved.description(), saved.method(), saved.upstreamBaseUrl(),
                saved.upstreamPath(), saved.inputFields().stream().map(row ->
                new PublishedInputField(row.location(), row.name(), row.type(), row.required())).toList(),
                saved.upstreamAuth(), saved.upstreamTokenConfigured(), saved.timeoutSeconds() == null ? 30 : saved.timeoutSeconds(),
                saved.timeoutSeconds() == null, saved.requestExample(), saved.responseExample());
    }

    // 创建和修改共享配置规则，缺项保持为空且允许部分配置。
    static DraftContent validateContent(JsonNode body, List<FieldError> errors) {
        String name = name(body, "name", "name", true, errors);
        String description = string(body, "description", "description", false, errors);
        if (description != null && description.codePointCount(0, description.length()) > 4096) add(errors, "description", "OUT_OF_RANGE");
        if ("".equals(description)) description = null;
        String method = enumeration(body, "method", "method", ApiInputs.METHODS, errors);
        String base = string(body, "upstreamBaseUrl", "upstreamBaseUrl", false, errors);
        if (base != null && !isOrigin(base)) add(errors, "upstreamBaseUrl", "INVALID_FORMAT");
        String path = string(body, "upstreamPath", "upstreamPath", false, errors);
        if (path != null && !isPath(path)) add(errors, "upstreamPath", "INVALID_FORMAT");
        String auth = enumeration(body, "upstreamAuth", "upstreamAuth", Set.of("NONE", "BEARER"), errors);
        Integer timeout = null;
        JsonNode number = body.get("timeoutSeconds");
        if (present(number)) {
            if (!number.isIntegralNumber()) add(errors, "timeoutSeconds", "INVALID_TYPE");
            else if (!number.canConvertToInt() || number.intValue() < 1 || number.intValue() > 120) add(errors, "timeoutSeconds", "OUT_OF_RANGE");
            else timeout = number.intValue();
        }
        String request = example(body, "requestExample", errors);
        String response = example(body, "responseExample", errors);
        List<InputField> fields = inputs(body.get("inputFields"), errors);
        return errors.isEmpty() ? new DraftContent(name, description, method, base, path,
                fields, auth, null, timeout, request, response) : null;
    }

    // 行内缺项保持为空，不执行发布阶段的跨字段完整性校验。
    private static List<InputField> inputs(JsonNode value, List<FieldError> errors) {
        if (!present(value)) return null;
        if (!value.isArray()) {
            add(errors, "inputFields", "INVALID_TYPE");
            return null;
        }
        if (value.size() > 100) add(errors, "inputFields", "OUT_OF_RANGE");
        List<InputField> fields = new ArrayList<>();
        for (int index = 0; index < value.size(); index++) {
            String field = "inputFields[" + index + "]";
            JsonNode row = value.get(index);
            if (!row.isObject()) {
                add(errors, field, "INVALID_TYPE");
                continue;
            }
            unexpected(row, INPUT_FIELDS, field, errors);
            String location = enumeration(row, "location", field + ".location", Set.of("PATH", "QUERY", "BODY"), errors);
            String name = name(row, "name", field + ".name", false, errors);
            String type = enumeration(row, "type", field + ".type", Set.of("STRING", "NUMBER", "BOOLEAN", "ARRAY", "OBJECT"), errors);
            Boolean required = null;
            JsonNode flag = row.get("required");
            if (present(flag)) {
                if (!flag.isBoolean()) add(errors, field + ".required", "INVALID_TYPE");
                else required = flag.booleanValue();
            }
            fields.add(new InputField(location, name, type, required));
        }
        return List.copyOf(fields);
    }

    // 名称按 Unicode 码点计数，保留合法空白和原值。
    private static String name(JsonNode body, String member, String field, boolean mandatory, List<FieldError> errors) {
        String value = string(body, member, field, mandatory, errors);
        if (value != null) {
            if (WHITE_SPACE.matcher(value).matches()) add(errors, field, mandatory ? "REQUIRED" : "INVALID_FORMAT");
            else if (value.codePointCount(0, value.length()) > 128) add(errors, field, "OUT_OF_RANGE");
        }
        return value;
    }

    // 禁止类型转换及 PostgreSQL 文本不能表示的字符。
    private static String string(JsonNode body, String member, String field, boolean mandatory, List<FieldError> errors) {
        JsonNode value = body.get(member);
        if (!present(value)) {
            if (mandatory) add(errors, field, "REQUIRED");
            return null;
        }
        if (!value.isString()) {
            add(errors, field, "INVALID_TYPE");
            return null;
        }
        String text = value.asText();
        if (!isText(text)) {
            add(errors, field, "INVALID_FORMAT");
            return null;
        }
        return text;
    }

    // 只接受已公开的枚举值，不补默认值。
    private static String enumeration(JsonNode body, String member, String field, Set<String> allowed, List<FieldError> errors) {
        String value = string(body, member, field, false, errors);
        if (value != null && !allowed.contains(value)) add(errors, field, "INVALID_FORMAT");
        return value;
    }

    // 示例只做词法校验，避免数字转换改变原文或拒绝合法大数。
    private static String example(JsonNode body, String field, List<FieldError> errors) {
        String value = string(body, field, field, false, errors);
        if (value == null) return null;
        try (var parser = STRICT_JSON.createParser(value)) {
            if (parser.nextToken() == null) {
                add(errors, field, "INVALID_FORMAT");
                return value;
            }
            parser.skipChildren();
            if (parser.nextToken() != null) add(errors, field, "INVALID_FORMAT");
        } catch (JacksonException failure) {
            add(errors, field, "INVALID_FORMAT");
        }
        return value;
    }

    // URI 解析不解析 DNS，也不发起上游请求。
    private static boolean isOrigin(String value) {
        try {
            URI uri = new URI(value).parseServerAuthority();
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null && (uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))
                    && !uri.getRawAuthority().endsWith(":")
                    && (uri.getPort() == -1 || uri.getPort() >= 1 && uri.getPort() <= 65535);
        } catch (URISyntaxException failure) {
            return false;
        }
    }

    // 草稿只检查模板语法，保存时不检查字段对应关系。
    private static boolean isPath(String value) {
        try {
            PathTemplate.parse(value);
            return true;
        } catch (IllegalArgumentException failure) {
            return false;
        }
    }

    // Java 字符串中的代理码元必须成对，零字符不能存入 PostgreSQL。
    private static boolean isText(String value) {
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == 0 || Character.isLowSurrogate(character)) return false;
            if (Character.isHighSurrogate(character)) {
                if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(++index))) return false;
            }
        }
        return true;
    }

    // 未知成员仅定位所属对象，避免把任意提交内容回显。
    static void unexpected(JsonNode object, Set<String> allowed, String field, List<FieldError> errors) {
        if (object.propertyNames().stream().anyMatch(member -> !allowed.contains(member))) add(errors, field, "UNEXPECTED_FIELD");
    }

    // 可选字段的 null 与缺项具有相同语义。
    private static boolean present(JsonNode value) {
        return value != null && !value.isNull();
    }

    // 错误消息只描述字段规则，不附带提交值。
    static void add(List<FieldError> errors, String field, String code) {
        String message = switch (code) {
            case "REQUIRED" -> "请填写此字段。";
            case "INVALID_TYPE" -> "此字段的类型有误。";
            case "OUT_OF_RANGE" -> "此字段超出允许范围。";
            case "UNEXPECTED_FIELD" -> "请移除此对象中未定义的字段。";
            case "UNSUPPORTED_LOCATION" -> "此方法不支持该字段位置。";
            case "DUPLICATE_NAME" -> "请使用同一位置内不重复的字段名称。";
            default -> "此字段的格式有误。";
        };
        errors.add(new FieldError(field, code, message));
    }
}
