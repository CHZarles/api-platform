package platform.api.invocation;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;
import platform.api.ApiInputs.*;
import platform.api.PathTemplate;
import platform.identity.auth.web.ErrorResponses.FieldError;
import tools.jackson.core.JsonToken;
import static platform.api.invocation.InvocationModels.*;

// 查询解码与纯字段校验不依赖数据库或网络。
final class InvocationInput {
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    // 调用模块只使用静态纯函数。
    private InvocationInput() { }

    // 先按原始斜杠分段，名称和值各解码一次，不接受重复名称。
    static Map<String, String> decodePath(String raw) {
        if (raw == null) return Map.of();
        String[] parts = raw.split("/", -1);
        if (parts.length % 2 != 0) throw InvocationProblem.invalidRequest();
        var values = new HashMap<String, String>();
        for (int index = 0; index < parts.length; index += 2) {
            String name = component(parts[index], Location.PATH);
            String value = component(parts[index + 1], Location.PATH);
            if (!PathTemplate.validSegment(name) || !PathTemplate.validSegment(value)
                    || values.putIfAbsent(name, value) != null) throw InvocationProblem.invalidRequest();
        }
        return Map.copyOf(values);
    }

    // 原始查询严格解码一次，在解码后检查重复字段。
    static Map<String, String> decode(String raw) {
        if (raw == null || raw.isEmpty()) return Map.of();
        var values = new HashMap<String, String>();
        for (String item : raw.split("&", -1)) {
            if (item.isEmpty()) throw InvocationProblem.invalidRequest();
            int separator = item.indexOf('=');
            String name = component(separator < 0 ? item : item.substring(0, separator), Location.QUERY);
            String value = component(separator < 0 ? "" : item.substring(separator + 1), Location.QUERY);
            if (values.putIfAbsent(name, value) != null) throw InvocationProblem.invalidRequest();
        }
        return Map.copyOf(values);
    }

    // 百分号按字节解码，最后统一检查 UTF-8。
    private static String component(String raw, Location location) {
        var bytes = new ByteArrayOutputStream();
        for (int index = 0; index < raw.length();) {
            char character = raw.charAt(index);
            if (character == '%') {
                if (index + 2 >= raw.length()) throw InvocationProblem.invalidRequest();
                int high = Character.digit(raw.charAt(index + 1), 16);
                int low = Character.digit(raw.charAt(index + 2), 16);
                if (high < 0 || low < 0) throw InvocationProblem.invalidRequest();
                bytes.write(high * 16 + low);
                index += 3;
            } else {
                int point = raw.codePointAt(index);
                bytes.writeBytes((character == '+' && location == Location.QUERY ? " " : new String(Character.toChars(point))).getBytes(StandardCharsets.UTF_8));
                index += Character.charCount(point);
            }
        }
        try { return InvocationJson.utf8(bytes.toByteArray()); }
        catch (CharacterCodingException failure) { throw InvocationProblem.invalidRequest(); }
    }

    // 分位置拒绝未知字段，按发布顺序汇总错误和查询，最后绑定上游原点。
    static URI validateAndEncode(PublishedInvocation published, InvocationPayload payload) {
        var body = payload.body().map(JsonBody::fields).orElse(Map.of());
        var secondary = published.fields().stream().filter(field -> field.location() != Location.PATH)
                .map(InputField::name).collect(Collectors.toSet());
        if (!published.template().names().containsAll(payload.path().keySet())
                || !secondary.containsAll(body.keySet()) || !secondary.containsAll(payload.query().keySet()))
            throw InvocationProblem.invalidRequest();
        var errors = new ArrayList<FieldError>();
        var path = new HashMap<String, String>();
        var query = new ArrayList<String>();
        for (var field : published.fields()) {
            String name = field.name();
            boolean inPath = field.location() == Location.PATH;
            boolean inBody = field.location() == Location.BODY;
            String value = (inPath ? payload.path() : payload.query()).get(name);
            boolean missing = inBody ? !body.containsKey(name) : value == null;
            if (missing && !field.required()) continue;
            if (missing || !(inBody ? matches(field.type(), body.get(name)) : matches(field.type(), value))) {
                errors.add(new FieldError(inPath ? "path." + name : name, missing ? "REQUIRED" : "INVALID_TYPE",
                        missing ? "请提供此字段。" : "此字段的类型有误。",
                        published.template().names().isEmpty() ? null : field.location().name()));
            } else if (inPath) {
                path.put(name, encode(value));
            } else if (!inBody) {
                query.add(encode(name) + "=" + encode(value));
            }
        }
        if (!errors.isEmpty()) throw new InvocationProblem(422, "INVOCATION_INPUT_INVALID", errors);
        URI origin = published.origin();
        return URI.create(origin.getScheme() + "://" + origin.getRawAuthority() + published.template().expand(path)
                + (query.isEmpty() ? "" : "?" + String.join("&", query)));
    }

    // STRING 保留任意原文，其他类型须为完整且类型正确的 JSON。
    private static boolean matches(InputType type, String value) {
        if (type == InputType.STRING) return true;
        try { return matches(type, InvocationJson.check(value)); }
        catch (RuntimeException failure) { return false; }
    }

    // 只按 JSON token 匹配类型，显式 null 不属于任何字段类型。
    private static boolean matches(InputType type, JsonToken token) {
        return switch (type) {
            case STRING -> token == JsonToken.VALUE_STRING;
            case NUMBER -> token == JsonToken.VALUE_NUMBER_INT || token == JsonToken.VALUE_NUMBER_FLOAT;
            case BOOLEAN -> token == JsonToken.VALUE_TRUE || token == JsonToken.VALUE_FALSE;
            case ARRAY -> token == JsonToken.START_ARRAY;
            case OBJECT -> token == JsonToken.START_OBJECT;
        };
    }

    // RFC 3986 查询组件仅保留 ASCII 非保留字符。
    private static String encode(String value) {
        var encoded = new StringBuilder();
        for (byte signed : value.getBytes(StandardCharsets.UTF_8)) {
            int octet = signed & 255;
            if (octet >= 'a' && octet <= 'z' || octet >= 'A' && octet <= 'Z'
                    || octet >= '0' && octet <= '9' || octet == '-' || octet == '.' || octet == '_' || octet == '~')
                encoded.append((char) octet);
            else encoded.append('%').append(HEX[octet >>> 4]).append(HEX[octet & 15]);
        }
        return encoded.toString();
    }
}
