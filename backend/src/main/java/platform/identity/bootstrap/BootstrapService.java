package platform.identity.bootstrap;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import platform.identity.user.PlatformUser;
import platform.identity.user.Role;
import platform.identity.validation.IdentityValidation;

// @Service：这个类存放业务逻辑，由 Spring 管理。
@Service
public class BootstrapService {

    // EntityManager 是我们读写数据库的工具。
    private final EntityManager entityManager;
    // 配置的管理员用户名和密码。
    private final BootstrapProperties properties;
    // 负责密码哈希的对象。
    private final PasswordEncoder passwordEncoder;

    // Spring 会调用这个构造器，并自动传入三个依赖。
    public BootstrapService(EntityManager entityManager, BootstrapProperties properties, PasswordEncoder passwordEncoder) {
        this.entityManager = entityManager;
        this.properties = properties;
        this.passwordEncoder = passwordEncoder;
    }

    // @Transactional：这个方法里的所有操作都在同一个数据库事务里执行。
    // 任何一步抛出异常，所有改动都会回滚。
    @Transactional
    public void initialize() {
        // 锁住 bootstrap_state 这一行，避免两个实例同时初始化。
        BootstrapState state = entityManager.find(BootstrapState.class, 1, LockModeType.PESSIMISTIC_WRITE);
        if (state == null) {
            // Flyway 迁移应该已经插入这一行；如果没有，就停下来。
            throw new IllegalStateException("bootstrap_state row missing");
        }
        if (state.isCompleted()) {
            // 之前已经初始化过，什么都不做，保留原来的管理员。
            return;
        }
        String username = properties.username();
        String password = properties.password();
        if (!IdentityValidation.isValidUsername(username)) {
            throw new IllegalStateException("bootstrap admin username is invalid");
        }
        if (!IdentityValidation.isValidPassword(password)) {
            throw new IllegalStateException("bootstrap admin password is invalid");
        }
        // 对真实密码做哈希，并创建首个管理员用户。
        PlatformUser admin = new PlatformUser(username, passwordEncoder.encode(password), Role.ADMIN);
        entityManager.persist(admin);
        // 在同一个事务里把初始化标记为完成（和上面的插入一起提交）。
        state.setCompleted(true);
    }
}
