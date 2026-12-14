package platform.identity;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

// 通过真实 HTTP 和独立 Cookie 验证角色变化、会话撤销及同事务记录。
@Testcontainers
@Import(AccountStatusTestFaults.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class AccountRoleApiTests {

    static final String PASSWORD = "account-role-test-password";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @DynamicPropertySource
    // 每组测试使用独立数据库，不修改本地验收服务。
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("bootstrap.admin.username", () -> "admin");
        registry.add("bootstrap.admin.password", () -> PASSWORD);
    }

    @LocalServerPort
    int port;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    AuthApiTests.MutableClock clock;

    @BeforeEach
    // 各用例恢复固定时间，期限交错不污染后续登录。
    void resetClock() {
        clock.setInstant(AuthApiTests.TEST_NOW);
    }

    @Test
    // 撤权同时撤销两份旧身份，原密码只能重新取得普通用户身份。
    void demotionRevokesBothSessionsAndRecordsTheCommittedChange() throws Exception {
        try (var admin = new Browser(); var first = new Browser(); var second = new Browser();
             var fresh = new Browser(); var control = new Browser()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String username = uniqueName();
            String id = create(admin, username);
            jdbc.update("UPDATE platform_user SET role = 'ADMIN' WHERE id = ?", Long.parseLong(id));
            String controlName = uniqueName();
            create(admin, controlName);
            JsonNode controlIdentity = mapper.readTree(control.login(controlName).body());
            assertThat(first.login(username).statusCode()).isEqualTo(200);
            assertThat(second.login(username).statusCode()).isEqualTo(200);
            var original = state(id);
            long count = records();
            Instant before = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class).toInstant();

            var changed = admin.role(id, "USER");
            assertThat(changed.statusCode()).isEqualTo(200);
            AuthDocumentation.documentRole("revoke-admin", changed, admin.cookie(), "USER", mapper);
            assertThat(mapper.readTree(changed.body())).isEqualTo(mapper.readTree(
                    "{\"id\":\"" + id + "\",\"username\":\"" + username + "\",\"role\":\"USER\",\"enabled\":true}"));
            assertProblem(first.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(second.get("/api/admin/users"), 401, "AUTHENTICATION_REQUIRED");
            assertThat(mapper.readTree(fresh.login(username).body()).path("user").path("role").asText()).isEqualTo("USER");
            assertProblem(fresh.get("/api/admin/users"), 403, "ADMIN_REQUIRED");
            assertThat(admin.get("/api/admin/users").statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(control.get("/api/auth/me").body())).isEqualTo(controlIdentity);
            assertThat(state(id)).containsEntry("role", "USER")
                    .containsEntry("auth_version", ((Long) original.get("auth_version")) + 1)
                    .containsEntry("password_hash", original.get("password_hash"))
                    .containsEntry("must_change_password", false).containsEntry("enabled", true);
            assertThat(records()).isEqualTo(count + 1);
            var record = jdbc.queryForMap("SELECT * FROM account_role_change WHERE target_id = ?", Long.parseLong(id));
            assertThat(record).containsEntry("target_id", Long.parseLong(id)).containsEntry("old_role", "ADMIN")
                    .containsEntry("new_role", "USER").containsEntry("actor_id", userId("admin"));
            Instant after = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class).toInstant();
            assertThat(((java.sql.Timestamp) record.get("changed_at")).toInstant()).isBetween(before, after);
        }
    }

    @Test
    // 授权撤销旧会话，同值重提不能多加版本或多记一次变化。
    void promotionAndNoOpPreserveUnchangedState() throws Exception {
        try (var admin = new Browser(); var old = new Browser(); var fresh = new Browser()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String name = uniqueName();
            String id = create(admin, name);
            assertThat(old.login(name).statusCode()).isEqualTo(200);
            var original = state(id);
            long count = records();
            assertThat(admin.role(id, "USER").statusCode()).isEqualTo(200);
            assertThat(state(id)).isEqualTo(original);
            assertThat(records()).isEqualTo(count);
            assertThat(old.get("/api/auth/me").statusCode()).isEqualTo(200);
            var promoted = admin.role(id, "ADMIN");
            assertThat(promoted.statusCode()).isEqualTo(200);
            AuthDocumentation.documentRole("grant-admin", promoted, admin.cookie(), "ADMIN", mapper);
            assertProblem(old.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            assertThat(mapper.readTree(fresh.login(name).body()).path("user").path("role").asText()).isEqualTo("ADMIN");
            assertThat(admin.role(id, "ADMIN").statusCode()).isEqualTo(200);
            assertThat(fresh.get("/api/admin/users").statusCode()).isEqualTo(200);
            assertThat(state(id).get("auth_version")).isEqualTo(1L);
            assertThat(records()).isEqualTo(count + 1);
            String ownId = Long.toString(userId("admin"));
            var own = state(ownId);
            assertProblem(admin.role(ownId, "ADMIN"), 409, "SELF_ROLE_CHANGE_FORBIDDEN");
            assertProblem(admin.role(ownId, "USER"), 409, "SELF_ROLE_CHANGE_FORBIDDEN");
            assertThat(state(ownId)).isEqualTo(own);
            assertThat(records()).isEqualTo(count + 1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "{}", "{", "{\"role\":null}", "{\"role\":true}",
            "{\"role\":1}", "{\"role\":[]}", "{\"role\":{}}", "{\"role\":\"admin\"}",
            "{\"role\":\"OWNER\"}", "{\"role\":\"ADMIN\",\"role\":\"ADMIN\"}",
            "{\"role\":\"ADMIN\",\"other\":1}", "{\"role\":\"ADMIN\"}{}"})
    // 拒绝不明确的输入，不能用隐式类型转换改变管理意图。
    void rejectsMalformedRoleBodies(String body) throws Exception {
        try (var admin = new Browser()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String id = create(admin, uniqueName());
            var original = state(id);
            long count = records();
            assertProblem(admin.write("/api/admin/users/" + id + "/role", "PUT", body), 400, "INVALID_REQUEST");
            assertThat(state(id)).isEqualTo(original);
            assertThat(records()).isEqualTo(count);
        }
    }

    @Test
    // 会话、CSRF 和权限先于格式检查，坏输入不能绕过权限。
    void enforcesPermissionAndInputOrder() throws Exception {
        try (var admin = new Browser(); var anonymous = new Browser(); var user = new Browser()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String name = uniqueName();
            String id = create(admin, name);
            assertThat(user.login(name).statusCode()).isEqualTo(200);
            String invalid = "/api/admin/users/0/role";
            assertProblem(anonymous.write(invalid, "PUT", "bad"), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(user.send(user.request(invalid).PUT(HttpRequest.BodyPublishers.ofString("bad"))),
                    403, "CSRF_TOKEN_INVALID");
            assertProblem(user.write(invalid, "PUT", "bad"), 403, "ADMIN_REQUIRED");
            assertProblem(admin.write(invalid, "PUT", "{}"), 400, "INVALID_USER_ID");
            assertProblem(admin.role("9223372036854775808", "ADMIN"), 400, "INVALID_USER_ID");
            assertProblem(admin.send(admin.request("/api/admin/users/" + id + "/role")
                    .header("Content-Type", "text/plain").header("X-CSRF-TOKEN", admin.csrf())
                    .PUT(HttpRequest.BodyPublishers.ofString("{}"))), 415, "UNSUPPORTED_MEDIA_TYPE");
            assertProblem(admin.write("/api/admin/users/" + id + "/role?role=USER", "PUT", "{\"role\":\"ADMIN\"}"),
                    400, "INVALID_REQUEST");
            assertProblem(admin.role("9223372036854775807", "ADMIN"), 404, "USER_NOT_FOUND");
            assertThat(admin.write("/api/admin/users/" + id + "/reset-password", "POST",
                    "{\"temporaryPassword\":\"role-temporary-password\"}").statusCode()).isEqualTo(204);
            assertThat(user.login(name, "role-temporary-password").statusCode()).isEqualTo(200);
            assertProblem(user.write(invalid, "PUT", "bad"), 403, "PASSWORD_CHANGE_REQUIRED");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    // 授权保留禁用和待改密状态，不能绕过受限身份的访问范围。
    void promotionPreservesDisabledOrPasswordChangeState(boolean disabled) throws Exception {
        try (var admin = new Browser(); var target = new Browser(); var fresh = new Browser()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String name = uniqueName();
            String id = create(admin, name);
            String password = disabled ? PASSWORD : "role-temporary-password";
            if (disabled) {
                assertThat(admin.write("/api/admin/users/" + id + "/enabled", "PUT", "{\"enabled\":false}").statusCode()).isEqualTo(200);
            } else {
                assertThat(admin.write("/api/admin/users/" + id + "/reset-password", "POST",
                        "{\"temporaryPassword\":\"role-temporary-password\"}").statusCode()).isEqualTo(204);
                assertThat(target.login(name, password).statusCode()).isEqualTo(200);
            }
            var original = state(id);
            long count = records();
            assertThat(admin.role(id, "ADMIN").statusCode()).isEqualTo(200);
            assertThat(state(id)).containsEntry("enabled", original.get("enabled"))
                    .containsEntry("must_change_password", original.get("must_change_password"))
                    .containsEntry("password_hash", original.get("password_hash"))
                    .containsEntry("auth_version", ((Long) original.get("auth_version")) + 1);
            assertThat(records()).isEqualTo(count + 1);
            if (disabled) {
                assertProblem(fresh.login(name), 401, "INVALID_CREDENTIALS");
            } else {
                assertProblem(target.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
                assertThat(mapper.readTree(fresh.login(name, password).body()).path("mustChangePassword").asBoolean()).isTrue();
                assertProblem(fresh.get("/api/admin/users"), 403, "PASSWORD_CHANGE_REQUIRED");
            }
        }
    }

    @Test
    // 在真实数据库插入失败，验证已执行的角色更新也全部回滚。
    void auditInsertFailureRollsBackRoleAndVersion() throws Exception {
        try (var admin = new Browser(); var first = new Browser(); var second = new Browser()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String name = uniqueName();
            String id = create(admin, name);
            jdbc.update("UPDATE platform_user SET role = 'ADMIN' WHERE id = ?", Long.parseLong(id));
            assertThat(first.login(name).statusCode()).isEqualTo(200);
            assertThat(second.login(name).statusCode()).isEqualTo(200);
            var original = state(id);
            long count = records();
            jdbc.execute("""
                    CREATE FUNCTION reject_role_record() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN RAISE EXCEPTION 'test role record failure'; END $$
                    """);
            jdbc.execute("CREATE TRIGGER reject_role_record BEFORE INSERT ON account_role_change FOR EACH ROW EXECUTE FUNCTION reject_role_record()");
            try {
                assertProblem(admin.role(id, "USER"), 503, "ROLE_UPDATE_FAILED");
                assertThat(state(id)).isEqualTo(original);
                assertThat(records()).isEqualTo(count);
                assertThat(first.get("/api/admin/users").statusCode()).isEqualTo(200);
                assertThat(second.get("/api/admin/users").statusCode()).isEqualTo(200);
            } finally {
                jdbc.execute("DROP TRIGGER reject_role_record ON account_role_change");
                jdbc.execute("DROP FUNCTION reject_role_record()");
            }
            assertThat(admin.role(id, "USER").statusCode()).isEqualTo(200);
            assertThat(records()).isEqualTo(count + 1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"begin", "locked-read", "write", "commit"})
    // 提交确认丢失保留实际提交；其余已确认失败保持原状态。
    void distinguishesRollbackFromLostCommitConfirmation(String fault) throws Exception {
        try (var admin = new Browser(); var target = new Browser()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String name = uniqueName();
            String id = create(admin, name);
            assertThat(target.login(name).statusCode()).isEqualTo(200);
            var original = state(id);
            long count = records();
            var response = admin.send(admin.json("/api/admin/users/" + id + "/role", "PUT", "{\"role\":\"ADMIN\"}", admin.csrf())
                    .header(AccountStatusTestFaults.HEADER, fault));
            assertProblem(response, 503, fault.equals("commit") ? "ROLE_UPDATE_OUTCOME_UNKNOWN" : "ROLE_UPDATE_FAILED");
            if (fault.equals("commit")) {
                assertThat(state(id)).containsEntry("role", "ADMIN").containsEntry("auth_version", 1L);
                assertThat(records()).isEqualTo(count + 1);
                assertProblem(target.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            } else {
                assertThat(state(id)).isEqualTo(original);
                assertThat(records()).isEqualTo(count);
                assertThat(target.get("/api/auth/me").statusCode()).isEqualTo(200);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"role,role", "role,enabled", "enabled,role", "role,reset-password", "reset-password,role"})
    // 用真实锁等待固定执行顺序，后行者不能沿用过滤器先前的权限。
    void concurrentAdministratorsRetainOneEffectiveAdministrator(String firstOperation, String secondOperation) throws Exception {
        try (var admin = new Browser(); var first = new Browser(); var second = new Browser();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String firstName = uniqueName();
            String secondName = uniqueName();
            String firstId = create(admin, firstName);
            String secondId = create(admin, secondName);
            jdbc.update("UPDATE platform_user SET role = 'ADMIN' WHERE id IN (?, ?)", Long.parseLong(firstId), Long.parseLong(secondId));
            assertThat(first.login(firstName).statusCode()).isEqualTo(200);
            assertThat(second.login(secondName).statusCode()).isEqualTo(200);
            var previouslyEnabled = jdbc.queryForList("SELECT id FROM platform_user WHERE enabled AND id NOT IN (?, ?)",
                    Long.class, Long.parseLong(firstId), Long.parseLong(secondId));
            jdbc.update("UPDATE platform_user SET enabled = false WHERE id NOT IN (?, ?)", Long.parseLong(firstId), Long.parseLong(secondId));
            long count = records();
            try {
                String firstToken = first.csrf();
                String secondToken = second.csrf();
                var gate = new AccountStatusTestFaults.Gate();
                AccountStatusTestFaults.gate = gate;
                var winner = executor.submit(() -> first.send(operation(first, secondId, firstOperation, firstToken)
                        .header(AccountStatusTestFaults.HEADER, "hold-management-lock")));
                java.util.concurrent.Future<HttpResponse<String>> loser;
                try {
                    gate.awaitReached();
                    loser = executor.submit(() -> second.send(operation(second, firstId, secondOperation, secondToken)));
                    awaitLockWaiter();
                } finally {
                    gate.resume.countDown();
                }
                assertThat(winner.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(firstOperation.equals("reset-password") ? 204 : 200);
                assertProblem(loser.get(15, TimeUnit.SECONDS), 401, "AUTHENTICATION_REQUIRED");
                assertThat(first.get("/api/admin/users").statusCode()).isEqualTo(200);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_user WHERE enabled AND role = 'ADMIN' AND NOT must_change_password", Long.class))
                        .isEqualTo(1L);
                assertThat(state(firstId).get("auth_version")).isEqualTo(0L);
                assertThat(state(secondId).get("auth_version")).isEqualTo(1L);
                assertThat(records()).isEqualTo(count + (firstOperation.equals("role") ? 1 : 0));
            } finally {
                jdbc.update("UPDATE platform_user SET enabled = false WHERE id IN (?, ?)", Long.parseLong(firstId), Long.parseLong(secondId));
                for (Long id : previouslyEnabled) {
                    jdbc.update("UPDATE platform_user SET enabled = true WHERE id = ?", id);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"final-before", "final-after"})
    // 登录读到旧角色时，即使来得及保存 Cookie，也不能访问受保护资源。
    void loginInterleavedWithDemotionCannotRetainOldAuthority(String stage) throws Exception {
        try (var admin = new Browser(); var target = new Browser(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String name = uniqueName();
            String id = create(admin, name);
            jdbc.update("UPDATE platform_user SET role = 'ADMIN' WHERE id = ?", Long.parseLong(id));
            var request = target.request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", target.csrf()).header(AccountStatusTestFaults.HEADER, stage)
                    .POST(HttpRequest.BodyPublishers.ofString("username=" + name + "&password=" + PASSWORD));
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var login = executor.submit(() -> target.send(request));
            try {
                gate.awaitReached();
                assertThat(admin.role(id, "USER").statusCode()).isEqualTo(200);
            } finally {
                gate.resume.countDown();
            }
            assertThat(login.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(stage.equals("final-before") ? 401 : 200);
            assertProblem(target.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
        }
    }

    @Test
    // 等待锁期间到期，角色事务不能借用过滤器通过时的旧时间。
    void lockWaitRechecksFixedExpiry() throws Exception {
        try (var admin = new Browser(); var executor = Executors.newVirtualThreadPerTaskExecutor();
             var connection = java.sql.DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            JsonNode identity = mapper.readTree(admin.login("admin").body());
            String id = create(admin, uniqueName());
            var original = state(id);
            long count = records();
            var request = admin.json("/api/admin/users/" + id + "/role", "PUT", "{\"role\":\"ADMIN\"}", admin.csrf());
            connection.setAutoCommit(false);
            connection.createStatement().execute("SELECT pg_advisory_xact_lock(348345, 1)");
            var response = executor.submit(() -> admin.send(request));
            try {
                awaitLockWaiter();
                clock.setInstant(Instant.parse(identity.path("expiresAt").asText()));
            } finally {
                connection.rollback();
            }
            assertProblem(response.get(15, TimeUnit.SECONDS), 401, "SESSION_EXPIRED");
            assertThat(state(id)).isEqualTo(original);
            assertThat(records()).isEqualTo(count);
        }
    }

    @Test
    // 版本上限必须明确失败，不能把认证版本回绕而复活旧会话。
    void versionOverflowLeavesRoleAndRecordUnchanged() throws Exception {
        try (var admin = new Browser()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String id = create(admin, uniqueName());
            jdbc.update("UPDATE platform_user SET auth_version = ? WHERE id = ?", Long.MAX_VALUE, Long.parseLong(id));
            var original = state(id);
            long count = records();
            assertProblem(admin.role(id, "ADMIN"), 503, "ROLE_UPDATE_FAILED");
            assertThat(state(id)).isEqualTo(original);
            assertThat(records()).isEqualTo(count);
        }
    }

    @Test
    // 真正等待至数据库超时，不能将尚未提交的失败误报为结果未知。
    void lockTimeoutKeepsRoleAndRecordUnchanged() throws Exception {
        try (var admin = new Browser();
             var connection = java.sql.DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String id = create(admin, uniqueName());
            var original = state(id);
            long count = records();
            connection.setAutoCommit(false);
            connection.createStatement().execute("SELECT pg_advisory_xact_lock(348345, 1)");
            try {
                assertProblem(admin.role(id, "ADMIN"), 503, "ROLE_UPDATE_FAILED");
            } finally {
                connection.rollback();
            }
            assertThat(state(id)).isEqualTo(original);
            assertThat(records()).isEqualTo(count);
        }
    }

    @Test
    // 客户端在提交之后真正断开，核对读取不能造成第二次角色写入。
    void disconnectedClientLeavesOneCommittedChange() throws Exception {
        try (var admin = new Browser(); var socket = new java.net.Socket("localhost", port)) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String id = create(admin, uniqueName());
            long count = records();
            String token = admin.csrf();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            String body = "{\"role\":\"ADMIN\"}";
            String request = "PUT /api/admin/users/" + id + "/role HTTP/1.1\r\nHost: localhost\r\n"
                    + "Content-Type: application/json\r\nContent-Length: " + body.length() + "\r\n"
                    + "Cookie: SESSION=" + admin.cookie() + "\r\nX-CSRF-TOKEN: " + token + "\r\n"
                    + AccountStatusTestFaults.HEADER + ": response-lost\r\nConnection: close\r\n\r\n" + body;
            socket.getOutputStream().write(request.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            try {
                gate.awaitReached();
                socket.close();
            } finally {
                gate.resume.countDown();
            }
            assertThat(admin.get("/api/admin/users").body()).contains("\"id\":\"" + id + "\"");
            assertThat(state(id)).containsEntry("role", "ADMIN").containsEntry("auth_version", 1L);
            assertThat(records()).isEqualTo(count + 1);
        }
    }

    // 同一并发测试覆盖角色、状态和凭证写入的交叉顺序。
    HttpRequest.Builder operation(Browser browser, String id, String operation, String token) {
        String body = switch (operation) {
            case "role" -> "{\"role\":\"USER\"}";
            case "enabled" -> "{\"enabled\":false}";
            default -> "{\"temporaryPassword\":\"role-concurrent-temporary\"}";
        };
        return browser.json("/api/admin/users/" + id + "/" + operation, operation.equals("reset-password") ? "POST" : "PUT", body, token);
    }

    // 只有 PostgreSQL 确认存在锁等待，才继续推进并发场景。
    void awaitLockWaiter() throws Exception {
        Instant deadline = Instant.now().plusSeconds(5);
        while (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT FROM pg_locks WHERE locktype = 'advisory' AND NOT granted)", Boolean.class))) {
            assertThat(Instant.now()).isBefore(deadline);
            Thread.sleep(20);
        }
    }

    // 经既有开户接口建立目标，保留数据库分配的稳定 ID。
    String create(Browser admin, String username) throws Exception {
        var response = admin.write("/api/admin/users", "POST", "{\"username\":\"" + username
                + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        return mapper.readTree(response.body()).path("id").asText();
    }

    // 数据库断言补充 HTTP 看不到的版本和原子记录。
    java.util.Map<String, Object> state(String id) {
        return jdbc.queryForMap("SELECT role, auth_version, password_hash, enabled, must_change_password FROM platform_user WHERE id = ?",
                Long.parseLong(id));
    }

    // 以总记录数为基线，验证失败及无变化请求没有新增记录。
    long records() {
        return jdbc.queryForObject("SELECT count(*) FROM account_role_change", Long.class);
    }

    // 获取测试账号 ID，避免假定数据库序列的当前值。
    long userId(String username) {
        return jdbc.queryForObject("SELECT id FROM platform_user WHERE username = ?", Long.class, username);
    }

    // 使用唯一用户名，避免各场景的数据相互覆盖。
    String uniqueName() {
        return "role-" + UUID.randomUUID();
    }

    // 检查公开错误结构和缓存、追踪响应头。
    void assertProblem(HttpResponse<String> response, int status, String code) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        if (status == 401) assertThat(response.headers().allValues("WWW-Authenticate"))
                .containsExactly("Session realm=\"api-platform\"");
        else assertThat(response.headers().allValues("WWW-Authenticate")).isEmpty();
        assertThat(mapper.readTree(response.body()).path("code").asText()).isEqualTo(code);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(mapper.readTree(response.body()).path("request_id").asText())
                .isEqualTo(response.headers().firstValue("X-Request-ID").orElseThrow());
    }

    class Browser implements AutoCloseable {
        final HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();

        // 各客户端的 Cookie 容器互相独立。
        HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        }

        // 读取当前客户端的受保护资源或匿名令牌。
        HttpResponse<String> get(String path) throws Exception {
            return send(request(path).GET());
        }

        // 写请求必须使用本会话的令牌。
        String csrf() throws Exception {
            var response = get("/api/auth/csrf");
            assertThat(response.statusCode()).isEqualTo(200);
            return mapper.readTree(response.body()).path("token").asText();
        }

        // 通过真实认证链路登录，避免直接伪造安全上下文。
        HttpResponse<String> login(String username) throws Exception {
            return login(username, PASSWORD);
        }

        // 临时密码场景仍走同一认证入口。
        HttpResponse<String> login(String username, String password) throws Exception {
            return send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(
                            "username=" + username + "&password=" + password)));
        }

        // 文档脱敏前保存当前会话 Cookie。
        String cookie() {
            return ((CookieManager) client.cookieHandler().orElseThrow()).getCookieStore().getCookies().stream()
                    .filter(cookie -> cookie.getName().equals("SESSION")).findFirst().orElseThrow().getValue();
        }

        // 角色请求发送明确的期望值，不根据旧列表自动翻转。
        HttpResponse<String> role(String id, String role) throws Exception {
            return write("/api/admin/users/" + id + "/role", "PUT", "{\"role\":\"" + role + "\"}");
        }

        // 普通管理写入与故障用例共用同一个 HTTP 构造入口。
        HttpResponse<String> write(String path, String method, String body) throws Exception {
            return send(json(path, method, body, csrf()));
        }

        // 显式令牌支持并发请求在进入事务前准备完毕。
        HttpRequest.Builder json(String path, String method, String body, String token) {
            return request(path).header("Content-Type", "application/json").header("X-CSRF-TOKEN", token)
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        }

        // 返回原始响应供 HTTP 与文档断言使用。
        HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        @Override
        // 释放客户端连接和线程。
        public void close() {
            client.close();
        }
    }
}
