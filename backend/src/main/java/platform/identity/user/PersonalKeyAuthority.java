package platform.identity.user;

import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import platform.identity.auth.SessionPrincipal;

@Component
public class PersonalKeyAuthority {
    private final ManagementAuthority management;
    private final JdbcTemplate jdbc;

    // 个人 Key 与账号写入共用现有锁和固定期限规则。
    PersonalKeyAuthority(ManagementAuthority management, JdbcTemplate jdbc) {
        this.management = management;
        this.jdbc = jdbc;
    }

    // 同一写事务取得管理锁后，只接受仍有效的正常普通用户。
    public void lockAndCheck(SessionPrincipal actor, Instant expiresAt) {
        management.lockAndCheckExpiry(expiresAt);
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM platform_user
                WHERE id = ? AND enabled AND role = 'USER' AND NOT must_change_password AND auth_version = ?)
                """, Boolean.class, actor.getUserId(), actor.getAuthVersion()))) {
            throw new ManagementAuthority.Rejected("AUTHENTICATION_REQUIRED", "请先登录。");
        }
    }

    // 真正写入前复核期限，防止等锁期间越过截止时间。
    public void checkExpiry(Instant expiresAt) {
        management.checkExpiry(expiresAt);
    }
}
