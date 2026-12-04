package platform.identity.auth;

import jakarta.persistence.EntityManager;
import java.util.List;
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

    // 接收数据库访问入口，供查询用户时使用。
    public PlatformUserDetailsService(EntityManager entityManager) {
        this.entityManager = entityManager;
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
            return new PlatformUserPrincipal(user.getId(), user.getUsername(), user.getPasswordHash(), user.getRole());
        } catch (UsernameNotFoundException ex) {
            throw ex;                              // 用户名不存在：原样抛出，映射为 401。
        } catch (RuntimeException ex) {
            throw new CredentialReadException(ex); // 查库故障：映射为 503。
        }
    }
}
