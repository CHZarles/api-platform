package platform.identity.auth;

import jakarta.persistence.EntityManager;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import platform.identity.user.PlatformUser;

// 按用户名查找用户，交给 Spring Security 校验密码。
@Service
public class PlatformUserDetailsService implements UserDetailsService {

    private final EntityManager entityManager;
    private final JdbcTemplate jdbcTemplate;

    // 接收数据库访问入口，供查询用户时使用。
    public PlatformUserDetailsService(EntityManager entityManager, JdbcTemplate jdbcTemplate) {
        this.entityManager = entityManager;
        this.jdbcTemplate = jdbcTemplate;
    }

    // 只读查询：按“原始用户名”精确查找（区分大小写）。
    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        try {
            List<PlatformUser> users = entityManager
                    .createQuery("select u from PlatformUser u where u.username = :username", PlatformUser.class)
                    .setParameter("username", username)
                    .getResultList();
            if (users.isEmpty()) {
                throw new UsernameNotFoundException("unknown user");
            }
            PlatformUser user = users.get(0);
            return new PlatformUserPrincipal(user.getId(), user.getUsername(), user.getPasswordHash(), user.getRole(),
                    user.isEnabled(), user.getAuthVersion(), user.mustChangePassword());
        } catch (UsernameNotFoundException ex) {
            throw ex;                              // 用户名不存在：原样抛出，映射为 401。
        } catch (RuntimeException ex) {
            throw new CredentialReadException(ex); // 查库故障：映射为 503。
        }
    }

    @Transactional
    // 只升级首次验证版本的摘要，不能覆盖重置后的凭证。
    public boolean replacePasswordHashIfUnchanged(PlatformUserPrincipal user, String newHash) {
        return jdbcTemplate.update("""
                UPDATE platform_user SET password_hash = ? WHERE id = ? AND password_hash = ? AND auth_version = ?
                """, newHash, user.getId(), user.getPassword(), user.getAuthVersion()) == 1;
    }

    // 最终检查只比较原版本，不把并发变更后的新版本赋给旧凭证。
    public boolean isAuthenticationCurrent(PlatformUserPrincipal user) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT FROM platform_user WHERE id = ? AND enabled AND auth_version = ?)
                """, Boolean.class, user.getId(), user.getAuthVersion()));
    }
}
