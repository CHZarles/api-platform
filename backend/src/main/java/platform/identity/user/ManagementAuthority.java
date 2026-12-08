package platform.identity.user;

import java.time.Clock;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import platform.identity.auth.SessionPrincipal;

// 所有管理写入共用一把事务锁，在锁内复核操作人，避免使用过时的管理员权限。
@Component
public class ManagementAuthority {

    private final JdbcTemplate jdbc;
    private final Clock clock;

    // 使用主数据源读取权限，以应用时钟核对固定期限。
    ManagementAuthority(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    // 必须在写入的同一物理事务中调用；事务结束时 PostgreSQL 自动释放锁。
    public void lockAndCheck(SessionPrincipal actor, Instant expiresAt) {
        lockAndCheckExpiry(expiresAt);
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM platform_user
                WHERE id = ? AND enabled AND role = 'ADMIN' AND NOT must_change_password AND auth_version = ?)
                """, Boolean.class, actor.getUserId(), actor.getAuthVersion()))) {
            throw new Rejected("AUTHENTICATION_REQUIRED", "请先登录。");
        }
    }

    // 本人改密也取同一把锁，避免与重置、禁用互相覆盖。
    void lockAndCheckExpiry(Instant expiresAt) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(348345, 1)");
        checkExpiry(expiresAt);
    }

    // 摘要计算后、真正写入前再次核对固定期限。
    void checkExpiry(Instant expiresAt) {
        if (!clock.instant().isBefore(expiresAt)) {
            throw new Rejected("SESSION_EXPIRED", "登录已过期，请重新登录。");
        }
    }

    static final class Rejected extends RuntimeException {
        final String code;

        // 携带稳定错误码，由管理接口转换为认证失败响应。
        Rejected(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
