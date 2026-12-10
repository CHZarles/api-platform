package platform.api.key;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.SQLInsert;
import org.hibernate.jdbc.Expectation;

@Entity
@Table(name = "api_key")
@SQLInsert(sql = "INSERT INTO api_key (created_at,owner_id,secret_digest,id) VALUES (?,?,?,?) "
        + "ON CONFLICT ON CONSTRAINT uk_api_key_secret_digest DO NOTHING", verify = Expectation.RowCount.class)
class ApiKey {
    @Id private UUID id;
    @Column(name = "owner_id", nullable = false, updatable = false) private long ownerId;
    @Column(name = "secret_digest", nullable = false, updatable = false) private byte[] secretDigest;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    @Column(name = "revoked_at", insertable = false, updatable = false) private Instant revokedAt;

    // 仅供 JPA 装载，不持有完整凭证。
    protected ApiKey() { }

    // 实体只接收摘要和不可变归属，完整凭证不进入持久化上下文。
    ApiKey(UUID id, long ownerId, byte[] secretDigest, Instant createdAt) {
        this.id = id;
        this.ownerId = ownerId;
        this.secretDigest = secretDigest.clone();
        this.createdAt = createdAt;
    }

    // 创建回执只使用明确允许公开的元数据。
    KeyMetadata metadata() {
        return new KeyMetadata(id, createdAt, revokedAt);
    }
}
