package platform.api.invocation;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static platform.api.invocation.InvocationModels.*;

// 纯输入测试固定一次解码、原文保留和基本类型边界。
class InvocationInputTests {
    // 上游查询使用发布顺序，原始转义路径和已解码百分号保持各自语义。
    @Test
    void preservesLexicalValuesAndRawPathWhileEncodingComponents() {
        var version = version(List.of(new InputField("sku", InputType.STRING, true),
                new InputField("number", InputType.NUMBER, false)));
        var query = InvocationInput.decode("number=%201.00%20&sku=%E4%B8%8A%E6%B5%B7%2B+%2520%26%3D");
        assertThat(InvocationInput.validateAndEncode(version, query).toASCIIString())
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
        var version = version(List.of(new InputField("sku", InputType.STRING, true)));
        assertThat(InvocationInput.validateAndEncode(version, InvocationInput.decode("sku")).getRawQuery()).isEqualTo("sku=");
        assertThat(InvocationInput.validateAndEncode(version, InvocationInput.decode("sku=null")).getRawQuery()).isEqualTo("sku=null");
        assertThatThrownBy(() -> InvocationInput.validateAndEncode(version, List.of()))
                .isInstanceOfSatisfying(InvocationProblem.class, problem -> assertThat(problem.status).isEqualTo(422));
    }

    // 数字不转浮点数，并拒绝非标准 JSON、空值、重复成员和尾随值。
    @Test
    void validatesStrictJsonTypesWithoutNumericConversion() {
        var number = version(List.of(new InputField("value", InputType.NUMBER, true)));
        String huge = "9".repeat(2000);
        assertThat(InvocationInput.validateAndEncode(number, List.of(new QueryValue("value", huge))).getRawQuery())
                .isEqualTo("value=" + huge);
        for (String value : List.of("null", "01", "NaN", "1 2", "true"))
            assertThatThrownBy(() -> InvocationInput.validateAndEncode(number, List.of(new QueryValue("value", value))))
                    .isInstanceOfSatisfying(InvocationProblem.class, problem -> assertThat(problem.status).isEqualTo(422));
        var object = version(List.of(new InputField("value", InputType.OBJECT, true)));
        for (String value : List.of("{\"a\":1,\"a\":2}", "{} []", "null", "[]"))
            assertThatThrownBy(() -> InvocationInput.validateAndEncode(object, List.of(new QueryValue("value", value))))
                    .isInstanceOf(InvocationProblem.class);
    }

    // 测试配置只提供受理后纯函数所需的数据。
    private PublishedGet version(List<InputField> fields) {
        return new PublishedGet(UUID.randomUUID(), 1, URI.create("http://example.test/a%2Fb//./c"), fields, 5);
    }
}
