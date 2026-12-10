package platform.api.key;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;
import platform.identity.auth.SessionPrincipal;
import platform.identity.user.PersonalKeyAuthority;

@Service
class ApiKeyService {
    enum CreateFailure { ID_EXISTS, ROLLED_BACK, OUTCOME_UNKNOWN }
    sealed interface CreateResult permits Created, CreateRejected { }
    record Created(KeyMetadata key, String secret) implements CreateResult {
        // 创建结果的诊断表示不得包含本次完整凭证。
        @Override public String toString() { return "Created[key=" + key + ", secret=REDACTED]"; }
    }
    record CreateRejected(CreateFailure reason) implements CreateResult { }
    enum RevokeFailure { NOT_FOUND, ROLLED_BACK, OUTCOME_UNKNOWN }
    sealed interface RevokeResult permits Revoked, RevokeRejected { }
    record Revoked(KeyMetadata key) implements RevokeResult { }
    record RevokeRejected(RevokeFailure reason) implements RevokeResult { }

    private final EntityManager entities;
    private final JdbcTemplate jdbc;
    private final PersonalKeyAuthority authority;
    private final ApiKeyMaterial materials;
    private final Clock clock;
    private final TransactionTemplate creates;
    private final TransactionTemplate revokes;
    private final TransactionTemplate reads;

    // JDBC 权限检查、撤销和 JPA 插入参加主数据源的同一物理事务。
    ApiKeyService(EntityManager entities, JdbcTemplate jdbc, PersonalKeyAuthority authority,
                  ApiKeyMaterial materials, Clock clock, PlatformTransactionManager manager) {
        this.entities = entities;
        this.jdbc = jdbc;
        this.authority = authority;
        this.materials = materials;
        this.clock = clock;
        creates = transaction(manager, "api-key-create");
        revokes = transaction(manager, "api-key-revoke");
        reads = transaction(manager, "api-key-read");
        reads.setReadOnly(true);
    }

    // 每个操作拥有具名且有界的 READ_COMMITTED 事务。
    private static TransactionTemplate transaction(PlatformTransactionManager manager, String name) {
        var transaction = new TransactionTemplate(manager);
        transaction.setName(name);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
        return transaction;
    }

    // 生成失败明确未创建，只有事务确认提交后才向调用者交付完整凭证。
    CreateResult create(SessionPrincipal actor, Instant expiresAt, CreateKey command) {
        ApiKeyMaterial.Candidate candidate;
        try {
            candidate = materials.generate();
        } catch (RuntimeException failure) {
            return new CreateRejected(CreateFailure.ROLLED_BACK);
        }
        try {
            return creates.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    var key = new ApiKey(command.id(), actor.getUserId(), candidate.digest(),
                            clock.instant().truncatedTo(ChronoUnit.MICROS));
                    authority.checkExpiry(expiresAt);
                    entities.persist(key);
                    entities.flush();
                    return new Created(key.metadata(), candidate.secret());
                } catch (DataAccessException | PersistenceException | TransactionException failure) {
                    status.setRollbackOnly();
                    return new CreateRejected(isIdConflict(failure) ? CreateFailure.ID_EXISTS : CreateFailure.ROLLED_BACK);
                }
            });
        } catch (CannotCreateTransactionException | UnexpectedRollbackException failure) {
            return new CreateRejected(CreateFailure.ROLLED_BACK);
        } catch (TransactionException | DataAccessException | PersistenceException failure) {
            return new CreateRejected(CreateFailure.OUTCOME_UNKNOWN);
        }
    }

    // 只更新本人尚未撤销的记录；重复撤销保留首次时间，结果等待事务结束。
    RevokeResult revoke(SessionPrincipal actor, Instant expiresAt, UUID id) {
        try {
            return revokes.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    Instant revokedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
                    authority.checkExpiry(expiresAt);
                    var changed = jdbc.query("UPDATE api_key SET revoked_at=? WHERE owner_id=? AND id=? AND revoked_at IS NULL "
                                    + "RETURNING id, created_at, revoked_at", (row, index) -> metadata(row),
                            java.sql.Timestamp.from(revokedAt), actor.getUserId(), id);
                    var found = changed.isEmpty() ? findMetadata(actor.getUserId(), id) : changed.getFirst();
                    return found == null ? new RevokeRejected(RevokeFailure.NOT_FOUND) : new Revoked(found);
                } catch (DataAccessException | PersistenceException | TransactionException failure) {
                    status.setRollbackOnly();
                    return new RevokeRejected(RevokeFailure.ROLLED_BACK);
                }
            });
        } catch (CannotCreateTransactionException | UnexpectedRollbackException failure) {
            return new RevokeRejected(RevokeFailure.ROLLED_BACK);
        } catch (TransactionException | DataAccessException | PersistenceException failure) {
            return new RevokeRejected(RevokeFailure.OUTCOME_UNKNOWN);
        }
    }

    // 元数据投影始终按当前用户过滤，第 51 行只决定下一页游标。
    KeyPage list(long ownerId, UUID after) {
        return reads.execute(status -> {
            var items = after == null
                    ? jdbc.query("SELECT id, created_at, revoked_at FROM api_key WHERE owner_id=? ORDER BY id LIMIT 51",
                            (row, index) -> metadata(row), ownerId)
                    : jdbc.query("SELECT id, created_at, revoked_at FROM api_key WHERE owner_id=? AND id>? ORDER BY id LIMIT 51",
                            (row, index) -> metadata(row), ownerId, after);
            return new KeyPage(List.copyOf(items.subList(0, Math.min(50, items.size()))),
                    items.size() > 50 ? items.get(49).id() : null);
        });
    }

    // 独立的只读事务允许按原编号核对，不依赖列表位置。
    KeyMetadata find(long ownerId, UUID id) {
        return reads.execute(status -> findMetadata(ownerId, id));
    }

    // 详情和重复撤销只读取本人的公开列，永不装载摘要。
    private KeyMetadata findMetadata(long ownerId, UUID id) {
        var found = jdbc.query("SELECT id, created_at, revoked_at FROM api_key WHERE owner_id=? AND id=?",
                (row, index) -> metadata(row), ownerId, id);
        return found.isEmpty() ? null : found.getFirst();
    }

    // 数据库的 UTC 时间只映射到元数据白名单。
    private static KeyMetadata metadata(ResultSet row) throws SQLException {
        var revoked = row.getTimestamp("revoked_at");
        return new KeyMetadata(row.getObject("id", UUID.class), row.getTimestamp("created_at").toInstant(),
                revoked == null ? null : revoked.toInstant());
    }

    // 只有公开编号的主键冲突属于编号已存在，摘要冲突属于保存失败。
    private static boolean isIdConflict(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation
                    && "pk_api_key".equalsIgnoreCase(violation.getConstraintName())) return true;
        }
        return false;
    }
}
