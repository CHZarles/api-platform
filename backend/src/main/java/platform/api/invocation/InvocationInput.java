package platform.api.invocation;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import platform.identity.auth.web.ErrorResponses.FieldError;
import tools.jackson.core.JsonToken;
import static platform.api.invocation.InvocationModels.*;

// 查询解码与纯字段校验不依赖数据库或网络。
final class InvocationInput {
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    // 调用模块只使用静态纯函数。
    private InvocationInput() { }

    // 原始查询严格解码一次，列表保留重复字段证据。
    static List<QueryValue> decode(String raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        var values = new ArrayList<QueryValue>();
        for (String item : raw.split("&", -1)) {
            if (item.isEmpty()) throw InvocationProblem.invalidRequest();
            int separator = item.indexOf('=');
            values.add(new QueryValue(component(separator < 0 ? item : item.substring(0, separator)),
                    component(separator < 0 ? "" : item.substring(separator + 1))));
        }
        var names = new java.util.HashSet<String>();
        for (var value : values) if (!names.add(value.name())) throw InvocationProblem.invalidRequest();
        return List.copyOf(values);
    }

    // 百分号按字节解码，最后统一检查 UTF-8。
    private static String component(String raw) {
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
                bytes.writeBytes((character == '+' ? " " : new String(Character.toChars(point))).getBytes(StandardCharsets.UTF_8));
                index += Character.charCount(point);
            }
        }
        try { return InvocationJson.utf8(bytes.toByteArray()); }
        catch (CharacterCodingException failure) { throw InvocationProblem.invalidRequest(); }
    }

    // 只按发布顺序编码出现的字段，不补默认值或改写 JSON 文本。
    static URI validateAndEncode(PublishedInvocation published, List<QueryValue> values) {
        var supplied = new HashMap<String, String>();
        for (var value : values) {
            if (supplied.putIfAbsent(value.name(), value.value()) != null) throw InvocationProblem.invalidRequest();
        }
        var defined = published.fields().stream().map(InputField::name).collect(java.util.stream.Collectors.toSet());
        if (!defined.containsAll(supplied.keySet())) throw InvocationProblem.invalidRequest();
        var errors = new ArrayList<FieldError>();
        var encoded = new ArrayList<String>();
        for (var field : published.fields()) {
            String value = supplied.get(field.name());
            if (value == null) {
                if (field.required()) errors.add(new FieldError(field.name(), "REQUIRED", "请提供此字段。"));
            } else {
                if (!matches(field.type(), value)) errors.add(new FieldError(field.name(), "INVALID_TYPE", "此字段的类型有误。"));
                encoded.add(encode(field.name()) + "=" + encode(value));
            }
        }
        if (!errors.isEmpty()) throw new InvocationProblem(422, "INVOCATION_INPUT_INVALID", errors);
        return URI.create(published.target().toASCIIString() + (encoded.isEmpty() ? "" : "?" + String.join("&", encoded)));
    }

    // 未知顶层名称优先拒绝，其余错误只定位公开字段，不检查嵌套模式。
    static void validatePost(PublishedInvocation published, PostJson body) {
        var defined = published.fields().stream().map(InputField::name).collect(java.util.stream.Collectors.toSet());
        if (!defined.containsAll(body.fields().keySet())) throw InvocationProblem.invalidRequest();
        var errors = new ArrayList<FieldError>();
        for (var field : published.fields()) {
            var token = body.fields().get(field.name());
            if (token == null) {
                if (field.required()) errors.add(new FieldError(field.name(), "REQUIRED", "请提供此字段。"));
            } else if (!matches(field.type(), token)) {
                errors.add(new FieldError(field.name(), "INVALID_TYPE", "此字段的类型有误。"));
            }
        }
        if (!errors.isEmpty()) throw new InvocationProblem(422, "INVOCATION_INPUT_INVALID", errors);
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
