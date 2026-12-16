package platform.api;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.regex.Pattern;

public final class UpstreamToken {
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._~+/-]+=*");
    private final String value;

    // 只有完整通过语法校验的原文才能进入调用快照。
    private UpstreamToken(String value) {
        this.value = value;
    }

    // 不裁剪、解码或补全认证方案。
    public static Optional<UpstreamToken> parse(String text) {
        return TOKEN.matcher(text).matches() ? Optional.of(new UpstreamToken(text)) : Optional.empty();
    }

    // 仅供同包编解码器加密，不暴露可序列化的取值属性。
    byte[] plaintext() {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    // 只在发往上游的本次请求上生成认证头。
    public String authorizationValue() {
        return "Bearer " + value;
    }

    // 诊断不输出凭据。
    @Override public String toString() { return "UpstreamToken[REDACTED]"; }
}
