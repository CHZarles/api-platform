package platform.identity;

import jakarta.persistence.EntityManager;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import platform.identity.bootstrap.BootstrapService;
import platform.identity.bootstrap.BootstrapState;
import platform.identity.user.PlatformUser;
import platform.identity.user.Role;

import static org.assertj.core.api.Assertions.assertThat;

// @Testcontainers：为这些测试在 Docker 里启动一个临时 PostgreSQL 数据库。
// @SpringBootTest：像生产环境一样启动整个应用。
@Testcontainers
@SpringBootTest
class BootstrapInitializationTests {

    // @Container 是测试要使用的数据库。
    // "postgres:16-alpine" 是要下载并运行的 Docker 镜像。
    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    // 在应用启动前，把它的数据库配置指向测试数据库。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("bootstrap.admin.username", () -> "admin");
        registry.add("bootstrap.admin.password", () -> "correct-horse-battery-staple");
    }

    // @Autowired 表示：Spring 会把这些对象交给我们，供测试使用。
    @Autowired
    EntityManager entityManager;

    @Autowired
    BootstrapService bootstrapService;

    @Autowired
    PasswordEncoder passwordEncoder;

    // 测试 1：应用启动后，必须恰好存在一个管理员用户。
    @Test
    void firstBootCreatesOneAdminAndMarksBootstrapCompleted() {
        List<PlatformUser> users = entityManager
                .createQuery("select u from PlatformUser u", PlatformUser.class)
                .getResultList();

        // assertThat(...) 检查某个条件是否为真；不满足则测试失败。
        assertThat(users).hasSize(1);
        assertThat(users.get(0).getUsername()).isEqualTo("admin");
        assertThat(users.get(0).getRole()).isEqualTo(Role.ADMIN);
        // 存下来的哈希必须能匹配真实密码。
        assertThat(passwordEncoder.matches("correct-horse-battery-staple", users.get(0).getPasswordHash())).isTrue();

        // bootstrap_state 这一行现在必须是 "completed"。
        BootstrapState state = entityManager.find(BootstrapState.class, 1);
        assertThat(state).isNotNull();
        assertThat(state.isCompleted()).isTrue();
    }

    // 测试 2：再次执行初始化不能创建第二个管理员，
    // 也不能改变原来的密码哈希。
    @Test
    void reinitializationKeepsSingleAdminAndOriginalCredential() {
        String hashBefore = entityManager
                .createQuery("select u.passwordHash from PlatformUser u", String.class)
                .getSingleResult();

        bootstrapService.initialize();

        List<PlatformUser> users = entityManager
                .createQuery("select u from PlatformUser u", PlatformUser.class)
                .getResultList();

        assertThat(users).hasSize(1);
        assertThat(users.get(0).getPasswordHash()).isEqualTo(hashBefore);
        assertThat(passwordEncoder.matches("correct-horse-battery-staple", users.get(0).getPasswordHash())).isTrue();
    }
}
