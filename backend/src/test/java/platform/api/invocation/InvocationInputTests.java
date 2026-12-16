package platform.api.invocation;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import platform.api.ApiInputs.*;
import platform.api.PathTemplate;
import tools.jackson.core.JsonToken;
import static org.assertj.core.api.Assertions.*;
import static platform.api.invocation.InvocationModels.*;

// 纯输入测试固定一次解码、原文保留和基本类型边界。
class InvocationInputTests {
    // 上游查询使用发布顺序，原始转义路径和已解码百分号保持各自语义。
    @Test
    void preservesLexicalValuesAndRawPathWhileEncodingComponents() {
        var version = version(List.of(new InputField(Location.QUERY, "sku", InputType.STRING, true),
                new InputField(Location.QUERY, "number", InputType.NUMBER, false)));
        var query = InvocationInput.decode("number=%201.00%20&sku=%E4%B8%8A%E6%B5%B7%2B+%2520%26%3D");
        assertThat(target(version, query).toASCIIString())
                .isEqualTo("http://example.test/a%2Fb//./c?sku=%E4%B8%8A%E6%B5%B7%2B%20%2520%26%3D&number=%201.00%20");
    }

    // 不同编码的同名字段、畸形转义和无效 UTF-8 均在查询边界拒绝。
    @Test
    void rejectsDuplicateNamesMalformedEscapesAndInvalidUtf8() {
        for (String raw : List.of("sku=a&%73ku=b", "sku=%", "sku=%G0", "sku=%C3%28", "sku=x&", "&"))
            assertThatThrownBy(() -> InvocationInput.decode(raw)).isInstanceOf(InvocationProblem.class);
    }

    // 必填只要求名称出现，STRING 空值和字面 null 都合法。
    @Test
    void requiredStringAllowsEmptyAndNullText() {
        var version = version(List.of(new InputField(Location.QUERY, "sku", InputType.STRING, true)));
        assertThat(target(version, InvocationInput.decode("sku")).getRawQuery()).isEqualTo("sku=");
        assertThat(target(version, InvocationInput.decode("sku=null")).getRawQuery()).isEqualTo("sku=null");
        assertThatThrownBy(() -> target(version, Map.of()))
                .isInstanceOfSatisfying(InvocationProblem.class, problem -> assertThat(problem.status).isEqualTo(422));
    }

    // 数字不转浮点数，并拒绝非标准 JSON、空值、重复成员和尾随值。
    @Test
    void validatesStrictJsonTypesWithoutNumericConversion() {
        var number = version(List.of(new InputField(Location.QUERY, "value", InputType.NUMBER, true)));
        String huge = "9".repeat(2000);
        assertThat(target(number, Map.of("value", huge)).getRawQuery())
                .isEqualTo("value=" + huge);
        for (String value : List.of("null", "01", "NaN", "1 2", "true"))
            assertThatThrownBy(() -> target(number, Map.of("value", value)))
                    .isInstanceOfSatisfying(InvocationProblem.class, problem -> assertThat(problem.status).isEqualTo(422));
        var object = version(List.of(new InputField(Location.QUERY, "value", InputType.OBJECT, true)));
        for (String value : List.of("{\"a\":1,\"a\":2}", "{} []", "null", "[]"))
            assertThatThrownBy(() -> target(object, Map.of("value", value)))
                    .isInstanceOf(InvocationProblem.class);
    }

    // 保留超长数字、指数和原始编码，只按顶层类型验证，嵌套值不套用字段定义。
    @ParameterizedTest
    @EnumSource(value = InvocationMethod.class, names = {"POST", "PUT", "PATCH"})
    void bodyPreservesBytesAndOnlyIndexesTopLevelTypes(InvocationMethod method) {
        var version = bodyVersion(method, List.of(new InputField(Location.BODY, "sku", InputType.STRING, true),
                new InputField(Location.BODY, "amount", InputType.NUMBER, true), new InputField(Location.BODY, "gift", InputType.BOOLEAN, false),
                new InputField(Location.BODY, "tags", InputType.ARRAY, false), new InputField(Location.BODY, "extra", InputType.OBJECT, false)));
        for (String number : List.of("9007199254740993", "1e400", "9".repeat(10000), "1.00")) {
            String json = " {\"sku\":\"上海\",\"amount\":" + number + ",\"gift\":false,\"tags\":[null],\"extra\":{\"x\":null}}\n";
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            var body = InvocationJson.readBody(method, bytes);
            target(version, body);
            assertThat(body.fields()).containsOnlyKeys("sku", "amount", "gift", "tags", "extra");
            bytes[0] = 0;
            body.bytes()[1] = 0;
            assertThat(body.bytes()).containsExactly(json.getBytes(StandardCharsets.UTF_8));
            assertThat(body.toString()).doesNotContain("sku", "上海", number);
            assertThatThrownBy(() -> body.fields().clear()).isInstanceOf(UnsupportedOperationException.class);
        }
    }

    // 显式空值与缺项不同，未知字段先于已知字段的语义错误。
    @ParameterizedTest
    @EnumSource(value = InvocationMethod.class, names = {"POST", "PUT", "PATCH"})
    void bodyRejectsNullAndIncorrectTypesWithoutEchoingInput(InvocationMethod method) {
        var version = bodyVersion(method, List.of(new InputField(Location.BODY, "sku", InputType.STRING, true),
                new InputField(Location.BODY, "amount", InputType.NUMBER, false)));
        target(version, parseBody(method, "{\"sku\":\"\"}"));
        target(bodyVersion(method, List.of()), parseBody(method, "{}"));
        var body = parseBody(method, "{\"amount\":null}");
        assertThat(body.fields().get("amount")).isEqualTo(JsonToken.VALUE_NULL);
        assertThatThrownBy(() -> target(version, body))
                .isInstanceOfSatisfying(InvocationProblem.class, problem -> {
                    assertThat(problem.status).isEqualTo(422);
                    assertThat(problem.errors).extracting("field", "code")
                            .containsExactly(tuple("sku", "REQUIRED"), tuple("amount", "INVALID_TYPE"));
                });
        assertThatThrownBy(() -> target(version, parseBody(method, "{\"sku\":1,\"amount\":\"private\"}")))
                .isInstanceOfSatisfying(InvocationProblem.class, problem -> {
                    assertThat(problem.status).isEqualTo(422);
                    assertThat(problem.errors).hasSize(2);
                    assertThat(problem.errors.toString()).doesNotContain("private");
                });
        assertThatThrownBy(() -> target(version, parseBody(method, "{\"unknown\":null}")))
                .isInstanceOfSatisfying(InvocationProblem.class, problem -> assertThat(problem.status).isEqualTo(400));
    }

    // 根对象计入嵌套上限，转义后同名和嵌套重复均须拒绝。
    @ParameterizedTest
    @EnumSource(value = InvocationMethod.class, names = {"POST", "PUT", "PATCH"})
    void bodyEnforcesStrictJsonDepthUtf8AndByteLimit(InvocationMethod method) {
        parseBody(method, "{\"a\":" + "[".repeat(63) + "]".repeat(63) + "}");
        for (String invalid : List.of("", "null", "2", "[]", "{} []", "{\"a\":1,\"\\u0061\":2}",
                "{\"a\":[{\"b\":1,\"b\":2}]}", "{\"a\":01}", "{\"a\":" + "[".repeat(64) + "]".repeat(64) + "}"))
            assertThatThrownBy(() -> parseBody(method, invalid)).isInstanceOfSatisfying(InvocationProblem.class,
                    problem -> assertThat(problem.status).isEqualTo(400));
        assertThatThrownBy(() -> InvocationJson.readBody(method, new byte[]{(byte) 0xc3, 0x28}))
                .isInstanceOfSatisfying(InvocationProblem.class, problem -> assertThat(problem.status).isEqualTo(400));
        String large = "{\"" + "x".repeat(256 * 1024 - 6) + "\":0}";
        parseBody(method, large);
        assertThatThrownBy(() -> parseBody(method, large + " "))
                .isInstanceOfSatisfying(InvocationProblem.class, problem -> assertThat(problem.status).isEqualTo(413));
    }

    // 正文不能绑定 GET，受理也不得丢失正文、混用方法或附加查询。
    @Test
    void rejectsInconsistentAdmittedBodies() {
        var key = UUID.randomUUID();
        var get = version(List.of());
        var put = bodyVersion(InvocationMethod.PUT, List.of());
        var body = Optional.of(parseBody(InvocationMethod.PUT, "{}"));
        assertThatThrownBy(() -> parseBody(InvocationMethod.GET, "{}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdmittedCall(key, 1, get, get.origin(), body))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdmittedCall(key, 1, put, put.origin(), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdmittedCall(key, 1, put, put.origin(), Optional.of(parseBody(InvocationMethod.PATCH, "{}"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdmittedCall(key, 1, put, URI.create(put.origin() + "?sku=A"), body))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // 防火墙之前无法承诺的编码只在纯绑定层验证一次解码和单段转义。
    @Test
    void bindsPercentOnceAndRejectsInvalidSegments() {
        var version = new PublishedInvocation(UUID.randomUUID(), 1, InvocationMethod.GET, URI.create("https://example.test/"),
                PathTemplate.parse("/%7Bstatic%7D/{id}"), List.of(new InputField(Location.PATH, "id", InputType.STRING, true)), 5, Optional.empty());
        var input = new InvocationPayload(InvocationMethod.GET, InvocationInput.decodePath("id/%252F+%25"), Map.of(), Optional.empty());
        assertThat(InvocationInput.validateAndEncode(version, input).toASCIIString()).isEqualTo("https://example.test/%7Bstatic%7D/%252F%2B%25");
        assertThat(input.toString()).doesNotContain("%2F");
        for (String invalid : List.of("", ".", "..", "%2e.", "%2F", "%5C", "%00", "%7F", "%C2%80", "%C3%28", "%", "%zz")) {
            assertThatThrownBy(() -> InvocationInput.decodePath("id/" + invalid)).isInstanceOf(InvocationProblem.class);
            assertThatThrownBy(() -> InvocationInput.decodePath(invalid + "/id")).isInstanceOf(InvocationProblem.class);
        }
    }

    // 用查询材料走统一目标绑定。
    private URI target(PublishedInvocation version, Map<String, String> query) {
        return InvocationInput.validateAndEncode(version, new InvocationPayload(version.method(), Map.of(), query, Optional.empty()));
    }

    // 用原文正文走统一目标绑定。
    private URI target(PublishedInvocation version, JsonBody body) {
        return InvocationInput.validateAndEncode(version, new InvocationPayload(version.method(), Map.of(), Map.of(), Optional.of(body)));
    }

    // 通过与 HTTP 相同的字节入口解析测试正文。
    private JsonBody parseBody(InvocationMethod method, String json) {
        return InvocationJson.readBody(method, json.getBytes(StandardCharsets.UTF_8));
    }

    // 正文版本不包含查询字段。
    private PublishedInvocation bodyVersion(InvocationMethod method, List<InputField> fields) {
        return new PublishedInvocation(UUID.randomUUID(), 1, method, URI.create("http://example.test"), PathTemplate.parse("/orders"), fields, 5, Optional.empty());
    }

    // 测试配置只提供受理后纯函数所需的数据。
    private PublishedInvocation version(List<InputField> fields) {
        return new PublishedInvocation(UUID.randomUUID(), 1, InvocationMethod.GET, URI.create("http://example.test"), PathTemplate.parse("/a%2Fb//./c"), fields, 5, Optional.empty());
    }
}
