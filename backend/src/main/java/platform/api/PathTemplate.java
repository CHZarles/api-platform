package platform.api;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

// 字面段保留存储时的转义，只有完整占位段参与绑定。
public final class PathTemplate {
    private static final HexFormat HEX = HexFormat.of().withUpperCase();
    private sealed interface Segment permits Literal, Placeholder { }
    private record Literal(String raw) implements Segment { }
    private record Placeholder(String name) implements Segment { }
    private final List<Segment> segments;
    private final Set<String> names;

    // 解析后冻结段顺序和去重后的字段集合。
    private PathTemplate(List<Segment> segments, Set<String> names) {
        this.segments = List.copyOf(segments);
        this.names = Set.copyOf(names);
    }

    // 只把字面路径交给 URI 校验，编码的大括号仍是字面数据。
    public static PathTemplate parse(String path) {
        if (!path.startsWith("/") || path.startsWith("//")) throw new IllegalArgumentException("Invalid path");
        var segments = new ArrayList<Segment>();
        var names = new HashSet<String>();
        var syntax = new StringJoiner("/", "/", "");
        for (String segment : path.substring(1).split("/", -1)) {
            if (segment.startsWith("{") && segment.endsWith("}")) {
                String name = segment.substring(1, segment.length() - 1);
                if (!validName(name)) throw new IllegalArgumentException("Invalid placeholder");
                names.add(name);
                segments.add(new Placeholder(name));
                syntax.add("x");
            } else {
                segments.add(new Literal(asciiLiteral(segment)));
                syntax.add(segment);
            }
        }
        URI literal = URI.create(syntax.toString());
        if (literal.getRawQuery() != null || literal.getRawFragment() != null)
            throw new IllegalArgumentException("Invalid path");
        return new PathTemplate(segments, names);
    }

    // 仅转义非 ASCII 字节，保留原有百分号转义并避免 URI 对整段做 Unicode 规范化。
    private static String asciiLiteral(String segment) {
        var encoded = new StringBuilder(segment.length());
        for (byte octet : segment.getBytes(StandardCharsets.UTF_8)) {
            if (octet >= 0) encoded.append((char) octet);
            else encoded.append('%').append(HEX.toHexDigits(octet));
        }
        return encoded.toString();
    }

    // 已解码的单段不可改变路径层级或包含控制字符。
    public static boolean validSegment(String value) {
        return !value.isEmpty() && !value.equals(".") && !value.equals("..") && !value.contains("/")
                && !value.contains("\\") && value.codePoints().noneMatch(Character::isISOControl);
    }

    // 名称还须能无歧义地放入模板定界符。
    public static boolean validName(String name) {
        return validSegment(name) && !name.contains("{") && !name.contains("}") && !name.matches("\\p{IsWhite_Space}*");
    }

    // 发布和读取快照时排除调用入口会拒绝的名称，草稿仍按模板语法保存。
    public static boolean publishableName(String name) {
        return validName(name) && !name.contains("%") && !name.contains(";");
    }

    // 发布和受理按不同名称核对定义，允许同名段重复引用。
    public Set<String> names() { return names; }

    // 按原顺序拼接字面段和已编码的单段，不解析相对地址或规范化路径。
    public String expand(Map<String, String> encoded) {
        if (!names.equals(encoded.keySet())) throw new IllegalArgumentException("Incomplete path");
        var path = new StringJoiner("/", "/", "");
        for (var segment : segments) path.add(switch (segment) {
            case Literal literal -> literal.raw();
            case Placeholder placeholder -> encoded.get(placeholder.name());
        });
        return path.toString();
    }
}
