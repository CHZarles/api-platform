package platform.identity.user;

import java.time.Instant;
import java.util.List;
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

@Service
class AccountStatusService {

    enum Failure { NOT_FOUND, SELF_DISABLE, ROLLED_BACK, OUTCOME_UNKNOWN }

    record Account(String id, String username, String role, boolean enabled) { }

    record Result(Account account, Failure failure, Throwable cause) { }

    private final JdbcTemplate jdbc;
    private final ManagementAuthority authority;
    private final TransactionTemplate transaction;

    // 管理事务使用同一隔离级别和有界等待，避免请求无限占用连接。
    AccountStatusService(JdbcTemplate jdbc, ManagementAuthority authority, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.authority = authority;
        transaction = new TransactionTemplate(manager);
        transaction.setName("account-status");
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
    }

    // 按稳定 ID 返回管理视图，不读取凭证或序列化会话。
    List<Account> list() {
        return jdbc.query("SELECT id, username, role, enabled FROM platform_user ORDER BY id", (row, index) ->
                new Account(row.getString("id"), row.getString("username"), row.getString("role"),
                        row.getBoolean("enabled")));
    }

    // 锁内原子修改状态和认证版本；提交确认失败时不能声称回滚。
    Result change(SessionPrincipal actor, Instant expiresAt, long targetId, boolean enabled) {
        try {
            return transaction.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    List<Account> targets = jdbc.query("""
                            SELECT id, username, role, enabled FROM platform_user WHERE id = ?
                            """, (row, index) -> new Account(row.getString("id"), row.getString("username"),
                                    row.getString("role"), row.getBoolean("enabled")), targetId);
                    if (targets.isEmpty()) {
                        return new Result(null, Failure.NOT_FOUND, null);
                    }
                    if (!enabled && actor.getUserId() == targetId) {
                        return new Result(null, Failure.SELF_DISABLE, null);
                    }
                    Account target = targets.getFirst();
                    if (target.enabled() != enabled) {
                        jdbc.update("""
                                UPDATE platform_user SET enabled = ?, auth_version = auth_version + 1 WHERE id = ?
                                """, enabled, targetId);
                    }
                    return new Result(new Account(target.id(), target.username(), target.role(), enabled), null, null);
                } catch (DataAccessException | TransactionException failure) {
                    status.setRollbackOnly();
                    return new Result(null, Failure.ROLLED_BACK, failure);
                }
            });
        } catch (CannotCreateTransactionException | UnexpectedRollbackException failure) {
            return new Result(null, Failure.ROLLED_BACK, failure);
        } catch (TransactionException | DataAccessException failure) {
            return new Result(null, Failure.OUTCOME_UNKNOWN, failure);
        }
    }
}
