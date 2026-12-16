package platform.api.invocation;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import platform.api.ApiInputs.InvocationMethod;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

// 严格 JSON 词法检查不转换数字或重建正文。
final class InvocationJson {
    static final int MAX_BODY_BYTES = 256 * 1024;
    private static final JsonMapper BODY = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64)
                    .maxNumberLength(MAX_BODY_BYTES).maxStringLength(MAX_BODY_BYTES).maxNameLength(MAX_BODY_BYTES)
                    .build()).build()).build();
    static final JsonMapper MAPPER = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNumberLength(Integer.MAX_VALUE)
                    .maxStringLength(Integer.MAX_VALUE).maxNameLength(Integer.MAX_VALUE).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    // 仅供调用模块的边界共用。
    private InvocationJson() { }

    // 流式检查整个根对象，仅索引顶层类型，不读取或转换数值。
    static InvocationModels.JsonBody readBody(InvocationMethod method, byte[] bytes) {
        if (bytes.length > MAX_BODY_BYTES) throw new InvocationProblem(413, "INVOCATION_BODY_TOO_LARGE");
        var fields = new HashMap<String, JsonToken>();
        try (var parser = BODY.createParser(utf8(bytes))) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw InvocationProblem.invalidRequest();
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() != JsonToken.PROPERTY_NAME) throw InvocationProblem.invalidRequest();
                String name = parser.currentName();
                fields.put(name, parser.nextToken());
                parser.skipChildren();
            }
            if (parser.nextToken() != null) throw InvocationProblem.invalidRequest();
            return new InvocationModels.JsonBody(method, bytes, fields);
        } catch (CharacterCodingException | JacksonException failure) { throw InvocationProblem.invalidRequest(); }
    }

    // 无效 UTF-8 必须拒绝，不能用替换字符掩盖传输错误。
    static String utf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }

    // 完整消费一个 JSON 值，保留首 token 供基本类型判断。
    static JsonToken check(String value) {
        try (var parser = MAPPER.createParser(value)) {
            JsonToken first = parser.nextToken();
            if (first == null) throw new IllegalArgumentException("Empty JSON");
            parser.skipChildren();
            if (parser.nextToken() != null) throw new IllegalArgumentException("Trailing JSON");
            return first;
        }
    }
}
