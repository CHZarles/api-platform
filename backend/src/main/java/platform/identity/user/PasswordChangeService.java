package platform.identity.user;

import java.time.Instant;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;
import platform.identity.auth.SessionPrincipal;

@Service
class PasswordChangeService {
    enum Failure { SAME_PASSWORD, NOT_FOUND, SELF_RESET, ROLLED_BACK, OUTCOME_UNKNOWN }
    record Result(Failure failure, Throwable cause) { }

    private final JdbcTemplate jdbc;
    private final ManagementAuthority authority;
    private final PasswordEncoder passwords;
    private final TransactionTemplate transaction;

    // 密码事务沿用管理写入的隔离级别和五秒超时。
    PasswordChangeService(JdbcTemplate jdbc, ManagementAuthority authority, PasswordEncoder passwords,
                          PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.authority = authority;
        this.passwords = passwords;
        transaction = new TransactionTemplate(manager);
        transaction.setName("password-change");
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
    }

    // 管理员只能重置别人；操作人本身保证至少还有一名有效管理员。
    Result reset(SessionPrincipal actor, Instant expiresAt, long targetId, String temporaryPassword) {
        return replace(actor, expiresAt, targetId, temporaryPassword, true);
    }

    // 用户只能用自己的待改密会话设置新密码。
    Result change(SessionPrincipal actor, Instant expiresAt, String newPassword) {
        return replace(actor, expiresAt, actor.getUserId(), newPassword, false);
    }

    // 摘要、待改密标志和认证版本在一个事务中替换，提交结果未知时单独报告。
    private Result replace(SessionPrincipal actor, Instant expiresAt, long targetId, String password, boolean reset) {
        String hash;
        try {
            hash = passwords.encode(password);
        } catch (RuntimeException failure) {
            return new Result(Failure.ROLLED_BACK, failure);
        }
        try {
            return transaction.execute(status -> {
                try {
                    if (reset) {
                        authority.lockAndCheck(actor, expiresAt);
                    } else {
                        authority.lockAndCheckExpiry(expiresAt);
                    }
                    List<String> hashes;
                    if (reset) {
                        hashes = jdbc.queryForList("SELECT password_hash FROM platform_user WHERE id = ?",
                                String.class, targetId);
                        if (hashes.isEmpty()) return new Result(Failure.NOT_FOUND, null);
                        if (actor.getUserId() == targetId) return new Result(Failure.SELF_RESET, null);
                    } else {
                        hashes = jdbc.queryForList("""
                                SELECT password_hash FROM platform_user
                                WHERE id = ? AND enabled AND must_change_password AND auth_version = ?
                                """, String.class, targetId, actor.getAuthVersion());
                        if (!actor.mustChangePassword() || hashes.isEmpty()) {
                            throw new ManagementAuthority.Rejected("AUTHENTICATION_REQUIRED", "请先登录。");
                        }
                    }
                    if (passwords.matches(password, hashes.getFirst())) return new Result(Failure.SAME_PASSWORD, null);
                    authority.checkExpiry(expiresAt);
                    if (reset) {
                        jdbc.update("""
                                UPDATE platform_user SET password_hash = ?, must_change_password = TRUE,
                                auth_version = auth_version + 1 WHERE id = ?
                                """, hash, targetId);
                    } else if (jdbc.update("""
                            UPDATE platform_user SET password_hash = ?, must_change_password = FALSE,
                            auth_version = auth_version + 1
                            WHERE id = ? AND enabled AND must_change_password AND auth_version = ?
                            """, hash, targetId, actor.getAuthVersion()) != 1) {
                        throw new ManagementAuthority.Rejected("AUTHENTICATION_REQUIRED", "请先登录。");
                    }
                    return new Result(null, null);
                } catch (DataAccessException | TransactionException failure) {
                    status.setRollbackOnly();
                    return new Result(Failure.ROLLED_BACK, failure);
                }
            });
        } catch (CannotCreateTransactionException | UnexpectedRollbackException failure) {
            return new Result(Failure.ROLLED_BACK, failure);
        } catch (TransactionException | DataAccessException failure) {
            return new Result(Failure.OUTCOME_UNKNOWN, failure);
        }
    }
}
