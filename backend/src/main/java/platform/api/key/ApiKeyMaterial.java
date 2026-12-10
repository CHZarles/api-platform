package platform.api.key;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import org.springframework.stereotype.Component;

@Component
class ApiKeyMaterial {
    private final SecureRandom random;

    record Candidate(String secret, byte[] digest) {
        // 含完整凭证的候选对象不能通过诊断字符串泄露材料。
        @Override public String toString() { return "Candidate[REDACTED]"; }
    }

    // 生产使用 JDK 安全随机源，不接收外部提供的凭证。
    ApiKeyMaterial() { this(new SecureRandom()); }

    // 测试可以替换随机源以验证字节数、摘要及生成失败。
    ApiKeyMaterial(SecureRandom random) { this.random = random; }

    // 独立生成 256 位随机材料，并对整个 ASCII 凭证计算 SHA-256。
    Candidate generate() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String secret = "apk_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        try {
            return new Candidate(secret, MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }
}
