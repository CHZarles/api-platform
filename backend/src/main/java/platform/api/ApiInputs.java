package platform.api;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;

// 发布、公开目录和调用受理共用方法与字段位置规则。
public final class ApiInputs {
    public enum Location { PATH, QUERY, BODY }
    public enum InputType { STRING, NUMBER, BOOLEAN, ARRAY, OBJECT }
    public enum InvocationMethod {
        GET(Location.QUERY), POST(Location.BODY), PUT(Location.BODY), PATCH(Location.BODY), DELETE(Location.QUERY);

        private final Location secondary;

        // 除 PATH 外，每种方法只允许一种材料。
        InvocationMethod(Location secondary) { this.secondary = secondary; }

        // 查询方法不得附带正文。
        public boolean hasJsonBody() { return secondary == Location.BODY; }

        // 草稿保留字符串输入，非法值交由原字段校验报告。
        public boolean supports(String location) {
            return Location.PATH.name().equals(location) || secondary.name().equals(location);
        }
    }

    public record InputField(Location location, String name, InputType type, boolean required) { }
    private record Identity(Location location, String name) { }
    public static final Set<String> METHODS = java.util.Arrays.stream(InvocationMethod.values())
            .map(Enum::name).collect(Collectors.toUnmodifiableSet());

    // 只提供无状态的快照读取规则。
    private ApiInputs() { }

    // 两个投影都须拒绝损坏字段，目录不需要读取私有模板。
    public static List<InputField> read(InvocationMethod method, JsonNode stored) {
        if (stored == null || !stored.isArray() || stored.size() > 100) throw new IllegalArgumentException("Invalid fields");
        var fields = new ArrayList<InputField>();
        var identities = new HashSet<Identity>();
        for (var field : stored) {
            if (!field.isObject() || field.size() != 4 || !field.path("location").isString() || !field.path("name").isString()
                    || !field.path("type").isString() || !field.path("required").isBoolean()
                    || !method.supports(field.path("location").asText())) throw new IllegalArgumentException("Invalid field");
            var location = Location.valueOf(field.path("location").asText());
            String name = field.path("name").asText();
            boolean required = field.path("required").booleanValue();
            if (name.matches("\\p{IsWhite_Space}*") || name.codePointCount(0, name.length()) > 128
                    || name.indexOf(0) >= 0 || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(name)
                    || !identities.add(new Identity(location, name))
                    || location == Location.PATH && (!required || !PathTemplate.publishableName(name)))
                throw new IllegalArgumentException("Invalid field definition");
            fields.add(new InputField(location, name, InputType.valueOf(field.path("type").asText()), required));
        }
        return List.copyOf(fields);
    }
}
