package platform.api.key;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

// 机器调用只核对规范秘密、永久撤销状态和账号启用状态。
@Component
public class ApiKeyVerifier {
    private final JdbcTemplate jdbc;

    public record ActiveOwner(UUID keyId, long ownerId) { }

    // 查询参加调用方已经开启的主库事务。
    ApiKeyVerifier(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    // 重新编码确认 Base64url 规范性后，对完整 ASCII Key 计算摘要。
    public Optional<KeyDigest> digest(String secret) {
        if (secret == null || !secret.matches("apk_[A-Za-z0-9_-]{43}")) return Optional.empty();
        byte[] material = Base64.getUrlDecoder().decode(secret.substring(4));
        if (material.length != 32 || !Base64.getUrlEncoder().withoutPadding().encodeToString(material)
                .equals(secret.substring(4))) return Optional.empty();
        try {
            return Optional.of(new KeyDigest(MessageDigest.getInstance("SHA-256")
                    .digest(secret.getBytes(StandardCharsets.US_ASCII))));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    // 不读取角色、改密状态、认证版本或网页登录会话。
    public Optional<ActiveOwner> findActiveOwner(KeyDigest digest) {
        return jdbc.query("""
                SELECT k.id, k.owner_id FROM api_key k JOIN platform_user u ON u.id = k.owner_id
                WHERE k.secret_digest = ? AND k.revoked_at IS NULL AND u.enabled
                """, (row, index) -> new ActiveOwner(row.getObject("id", UUID.class), row.getLong("owner_id")),
                digest.bytes()).stream().findFirst();
    }
}
