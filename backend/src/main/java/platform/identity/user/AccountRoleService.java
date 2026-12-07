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
import platform.identity.user.AccountStatusService.Account;

@Service
class AccountRoleService {

    enum Failure { NOT_FOUND, SELF_CHANGE, ROLLED_BACK, OUTCOME_UNKNOWN }

    record Result(Account account, Failure failure, Throwable cause) { }

    private final JdbcTemplate jdbc;
    private final ManagementAuthority authority;
    private final TransactionTemplate transaction;

    // 沿用管理写入的隔离级别和有界等待，所有管理员操作共用同一把锁。
    AccountRoleService(JdbcTemplate jdbc, ManagementAuthority authority, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.authority = authority;
        transaction = new TransactionTemplate(manager);
        transaction.setName("account-role");
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
    }

    // 角色、版本和变更记录共同提交；确认丢失不能当作已回滚。
    Result change(SessionPrincipal actor, Instant expiresAt, long targetId, Role role) {
        try {
            return transaction.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    List<Account> targets = jdbc.query("SELECT id, username, role, enabled FROM platform_user WHERE id = ?",
                            (row, index) -> new Account(row.getString("id"), row.getString("username"),
                                    row.getString("role"), row.getBoolean("enabled")), targetId);
                    if (targets.isEmpty()) {
                        return new Result(null, Failure.NOT_FOUND, null);
                    }
                    if (actor.getUserId() == targetId) {
                        return new Result(null, Failure.SELF_CHANGE, null);
                    }
                    Account target = targets.getFirst();
                    if (target.role().equals(role.name())) {
                        return new Result(target, null, null);
                    }
                    Account updated = jdbc.queryForObject("""
                            UPDATE platform_user SET role = ?, auth_version = auth_version + 1 WHERE id = ?
                            RETURNING id, username, role, enabled
                            """, (row, index) -> new Account(row.getString("id"), row.getString("username"),
                                    row.getString("role"), row.getBoolean("enabled")), role.name(), targetId);
                    jdbc.update("""
                            INSERT INTO account_role_change (actor_id, target_id, old_role, new_role) VALUES (?, ?, ?, ?)
                            """, actor.getUserId(), targetId, target.role(), role.name());
                    return new Result(updated, null, null);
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
