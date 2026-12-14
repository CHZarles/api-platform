package platform.identity;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.Socket;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.List;
import java.time.Instant;
import java.time.Duration;
import java.sql.Connection;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

// 用真实 HTTP、独立 Cookie 和 PostgreSQL 验证账号状态管理。
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@Import({AccountStatusTestFaults.class, SessionFault.Configuration.class})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class AccountStatusApiTests {

    static final String PASSWORD = "account-status-test-password";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @DynamicPropertySource
    // 将应用指向本测试独立的 PostgreSQL 数据库。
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
    // 每个用例从相同的固定时间开始，避免期限测试互相影响。
    void resetClock() {
        clock.setInstant(AuthApiTests.TEST_NOW);
    }

    // 管理员从列表选取目标；禁用只撤销目标的两份会话，不改变对照账号。
    @Test
    void administratorListsAndDisablesUserWithTwoSessions() throws Exception {
        try (var administrator = new Browser(); var first = new Browser(); var second = new Browser();
             var control = new Browser(); var blocked = new Browser()) {
            assertThat(administrator.login("admin").statusCode()).isEqualTo(200);
            String target = uniqueName();
            String controlName = uniqueName();
            JsonNode created = mapper.readTree(administrator.create(target).body());
            assertThat(administrator.create(controlName).statusCode()).isEqualTo(201);
            var listed = administrator.get("/api/admin/users");
            assertThat(listed.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(listed.body()).path("users").toString()).contains(target);
            assertCommonHeaders(listed);
            long previousId = 0;
            for (JsonNode account : mapper.readTree(listed.body()).path("users")) {
                assertThat(account.size()).isEqualTo(4);
                assertThat(account.path("id").asLong()).isGreaterThan(previousId);
                previousId = account.path("id").asLong();
            }
            AuthDocumentation.document("list-users", listed, administrator.cookie(), "", mapper);
            assertThat(first.login(target).statusCode()).isEqualTo(200);
            assertThat(second.login(target).statusCode()).isEqualTo(200);
            var controlLogin = control.login(controlName);
            assertThat(controlLogin.statusCode()).isEqualTo(200);
            assertThat(first.get("/api/auth/me").statusCode()).isEqualTo(200);
            assertThat(second.get("/api/auth/me").statusCode()).isEqualTo(200);

            var disabled = administrator.status(created.path("id").asText(), false);
            assertThat(disabled.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(disabled.body()).path("enabled").asBoolean()).isFalse();
            assertCommonHeaders(disabled);
            AuthDocumentation.documentStatus("disable-user", disabled, administrator.cookie(), false, mapper);
            String firstCookie = first.cookie();
            var rejected = first.get("/api/auth/me");
            assertProblem(rejected, 401, "AUTHENTICATION_REQUIRED");
            AuthDocumentation.document("me-disabled-session", rejected, firstCookie, "", mapper);
            assertProblem(second.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(blocked.login(target), 401, "INVALID_CREDENTIALS");
            assertThat(mapper.readTree(control.get("/api/auth/me").body()))
                    .isEqualTo(mapper.readTree(controlLogin.body()));
        }
    }

    // 重新启用不会复活未使用的旧 Cookie，重复设置也不撤销新登录。
    @Test
    void reenableRequiresFreshLoginAndRepeatedStatePreservesNewSession() throws Exception {
        try (var administrator = admin(); var dormant = new Browser(); var fresh = new Browser()) {
            String target = uniqueName();
            String id = mapper.readTree(administrator.create(target).body()).path("id").asText();
            assertThat(dormant.login(target).statusCode()).isEqualTo(200);
            assertThat(administrator.status(id, false).statusCode()).isEqualTo(200);
            var enabled = administrator.status(id, true);
            assertThat(enabled.statusCode()).isEqualTo(200);
            assertCommonHeaders(enabled);
            AuthDocumentation.documentStatus("enable-user", enabled, administrator.cookie(), true, mapper);
            assertProblem(dormant.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            assertThat(fresh.login(target).statusCode()).isEqualTo(200);
            assertThat(administrator.status(id, true).statusCode()).isEqualTo(200);
            assertThat(fresh.get("/api/auth/me").statusCode()).isEqualTo(200);
            assertThat(administrator.status(id, false).statusCode()).isEqualTo(200);
            assertProblem(fresh.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
        }
    }

    // 权限检查先于输入，GET 自动对应的 HEAD 也必须受同样保护。
    @Test
    void protectsGetHeadAndStatusWritesAndRejectsSelfDisable() throws Exception {
        try (var administrator = admin(); var user = new Browser(); var anonymous = new Browser()) {
            String username = uniqueName();
            String id = mapper.readTree(administrator.create(username).body()).path("id").asText();
            assertThat(user.login(username).statusCode()).isEqualTo(200);
            assertProblem(anonymous.get("/api/admin/users"), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(user.get("/api/admin/users"), 403, "ADMIN_REQUIRED");
            assertThat(anonymous.send(anonymous.request("/api/admin/users").method("HEAD",
                    HttpRequest.BodyPublishers.noBody())).statusCode()).isEqualTo(401);
            assertThat(user.send(user.request("/api/admin/users").method("HEAD",
                    HttpRequest.BodyPublishers.noBody())).statusCode()).isEqualTo(403);
            var head = administrator.send(administrator.request("/api/admin/users").method("HEAD",
                    HttpRequest.BodyPublishers.noBody()));
            assertThat(head.statusCode()).isEqualTo(200);
            assertThat(head.body()).isEmpty();
            assertProblem(user.status("bad-id", false), 403, "ADMIN_REQUIRED");
            assertProblem(administrator.send(administrator.request("/api/admin/users/" + id + "/enabled")
                    .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(
                            "{\"enabled\":false}"))), 403, "CSRF_TOKEN_INVALID");
            String adminId = mapper.readTree(administrator.get("/api/auth/me").body()).path("user").path("id").asText();
            assertProblem(administrator.status(adminId, false), 409, "SELF_DISABLE_FORBIDDEN");
            assertThat(administrator.get("/api/admin/users").statusCode()).isEqualTo(200);
        }
    }

    // 输入形态和路径编号必须严格，不能让隐式转换改变操作意图。
    @Test
    void rejectsInvalidIdsAndRequestShapes() throws Exception {
        try (var administrator = admin()) {
            String id = mapper.readTree(administrator.create(uniqueName()).body()).path("id").asText();
            for (String invalid : List.of("0", "01", "-1", "1.0", "abc", "9223372036854775808")) {
                assertProblem(administrator.status(invalid, false), 400, "INVALID_USER_ID");
            }
            assertProblem(administrator.status("9223372036854775807", false), 404, "USER_NOT_FOUND");
            for (String body : List.of("", "{", "null", "[]", "{}", "{\"enabled\":null}",
                    "{\"enabled\":\"false\"}", "{\"enabled\":0}", "{\"enabled\":false,\"enabled\":true}",
                    "{\"enabled\":false,\"extra\":true}", "{\"enabled\":false} {}")) {
                assertProblem(administrator.statusRequest(id, body, "application/json", null), 400, "INVALID_REQUEST");
            }
            assertProblem(administrator.statusRequest(id, "{\"enabled\":false}", "text/plain", null),
                    415, "UNSUPPORTED_MEDIA_TYPE");
            assertProblem(administrator.statusRequest(id, "enabled=false", "application/x-www-form-urlencoded", null),
                    415, "UNSUPPORTED_MEDIA_TYPE");
        }
    }

    // 显式回滚保留原会话；提交确认丢失后通过列表核对已提交状态。
    @ParameterizedTest
    @ValueSource(strings = {"begin", "write", "locked-read", "commit"})
    void distinguishesConfirmedRollbackFromUnknownCommit(String fault) throws Exception {
        try (var administrator = admin(); var target = new Browser()) {
            String username = uniqueName();
            String id = mapper.readTree(administrator.create(username).body()).path("id").asText();
            assertThat(target.login(username).statusCode()).isEqualTo(200);
            assertProblem(administrator.statusRequest(id, "{\"enabled\":false}", "application/json", fault),
                    503, fault.equals("commit") ? "ACCOUNT_STATUS_OUTCOME_UNKNOWN" : "ACCOUNT_STATUS_UPDATE_FAILED");
            JsonNode account = listedAccount(administrator, id);
            assertThat(account.path("enabled").asBoolean()).isEqualTo(!fault.equals("commit"));
            assertThat(target.get("/api/auth/me").statusCode()).isEqualTo(fault.equals("commit") ? 401 : 200);
        }
    }

    // 无需重新登录即可恢复账号读取故障，Cookie 和原期限必须保留。
    @Test
    void stateReadFailureAndListFailurePreserveCookie() throws Exception {
        try (var administrator = admin()) {
            var original = mapper.readTree(administrator.get("/api/auth/me").body());
            for (String fault : List.of("state-read", "list-read")) {
                var failed = administrator.send(administrator.request("/api/admin/users")
                        .header(AccountStatusTestFaults.HEADER, fault).GET());
                assertProblem(failed, 503, "ACCOUNT_STATUS_READ_FAILED");
                assertThat(failed.headers().allValues("Set-Cookie")).noneMatch(value -> value.contains("Max-Age=0"));
                assertThat(mapper.readTree(administrator.get("/api/auth/me").body())).isEqualTo(original);
            }
        }
    }

    // 无论匿名还是已登录 A，B 的最终复查失败都不能把 B 写入响应或原 Cookie。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void finalAuthenticationReadFailureNeverPersistsNewIdentity(boolean alreadyAuthenticated) throws Exception {
        try (var administrator = admin(); var browser = new Browser(); var raw = HttpClient.newHttpClient()) {
            String username = uniqueName();
            administrator.create(username);
            if (alreadyAuthenticated) {
                assertThat(browser.login("admin").statusCode()).isEqualTo(200);
            }
            String csrf = browser.csrf();
            String originalCookie = browser.cookie();
            var failed = browser.send(browser.loginRequest(username, csrf)
                    .header(AccountStatusTestFaults.HEADER, "final-fail"));
            assertProblem(failed, 503, "CREDENTIAL_READ_FAILED");
            var current = browser.get("/api/auth/me");
            if (current.statusCode() == 200) {
                assertThat(mapper.readTree(current.body()).path("user").path("username").asText()).isNotEqualTo(username);
            } else {
                assertThat(current.statusCode()).isEqualTo(401);
            }
            var original = raw.send(browser.request("/api/auth/me").header("Cookie", "SESSION=" + originalCookie)
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(original.body()).doesNotContain(username);
        }
    }

    // 两个确定交错点分别覆盖最终复查前和复查后、会话保存前发生禁用。
    @ParameterizedTest
    @ValueSource(strings = {"final-before", "final-after"})
    void concurrentDisableRejectsLoginOrItsLateSession(String stage) throws Exception {
        try (var administrator = admin(); var browser = new Browser();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String username = uniqueName();
            String id = mapper.readTree(administrator.create(username).body()).path("id").asText();
            String token = browser.csrf();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var login = executor.submit(() -> browser.send(browser.loginRequest(username, token)
                    .header(AccountStatusTestFaults.HEADER, stage)));
            try {
                gate.awaitReached();
                assertThat(administrator.status(id, false).statusCode()).isEqualTo(200);
            } finally {
                gate.resume.countDown();
            }
            var response = login.get(15, TimeUnit.SECONDS);
            assertThat(response.statusCode()).isEqualTo(stage.equals("final-before") ? 401 : 200);
            assertProblem(browser.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
        }
    }

    // 两名独立管理员互禁，等待锁的请求必须按提交后的身份再次授权。
    @Test
    void concurrentAdministratorsCannotDisableEachOtherSuccessfully() throws Exception {
        String firstName = seedAdministrator();
        String secondName = seedAdministrator();
        try (var first = new Browser(); var second = new Browser(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            JsonNode firstIdentity = mapper.readTree(first.login(firstName).body());
            JsonNode secondIdentity = mapper.readTree(second.login(secondName).body());
            String firstToken = first.csrf();
            String secondToken = second.csrf();
            String firstId = firstIdentity.path("user").path("id").asText();
            String secondId = secondIdentity.path("user").path("id").asText();
            jdbc.update("UPDATE platform_user SET enabled = false WHERE username = 'admin'");
            try {
                var gate = new AccountStatusTestFaults.Gate();
                AccountStatusTestFaults.gate = gate;
                var firstResult = executor.submit(() -> first.send(first.statusBuilder(secondId, false, firstToken)
                        .header(AccountStatusTestFaults.HEADER, "hold-management-lock")));
                java.util.concurrent.Future<HttpResponse<String>> secondResult;
                try {
                    gate.awaitReached();
                    secondResult = executor.submit(() -> second.send(second.statusBuilder(firstId, false, secondToken)));
                    awaitLockWaiter();
                } finally {
                    gate.resume.countDown();
                }
                assertThat(List.of(firstResult.get(15, TimeUnit.SECONDS).statusCode(),
                        secondResult.get(15, TimeUnit.SECONDS).statusCode())).containsExactlyInAnyOrder(200, 401);
                assertThat(List.of(first.get("/api/auth/me").statusCode(), second.get("/api/auth/me").statusCode()))
                        .containsExactlyInAnyOrder(200, 401);
            } finally {
                jdbc.update("UPDATE platform_user SET enabled = true WHERE username = 'admin'");
                jdbc.update("DELETE FROM platform_user WHERE username IN (?, ?)", firstName, secondName);
            }
        }
    }

    // 通过过滤器后失权，状态写入和旧开户都必须在事务里再次拒绝。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void managementWritesRecheckActorAfterFilter(boolean creation, CapturedOutput output) throws Exception {
        String actorName = seedAdministrator();
        try (var administrator = admin(); var actor = new Browser(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String actorId = mapper.readTree(actor.login(actorName).body()).path("user").path("id").asText();
            String targetId = mapper.readTree(administrator.create(uniqueName()).body()).path("id").asText();
            String createdName = uniqueName();
            String token = actor.csrf();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var result = executor.submit(() -> actor.send((creation ? actor.createBuilder(createdName, token)
                    : actor.statusBuilder(targetId, false, token)).header(AccountStatusTestFaults.HEADER, "before-management")));
            try {
                gate.awaitReached();
                assertThat(administrator.status(actorId, false).statusCode()).isEqualTo(200);
            } finally {
                gate.resume.countDown();
            }
            var rejected = result.get(15, TimeUnit.SECONDS);
            assertProblem(rejected, 401, "AUTHENTICATION_REQUIRED");
            if (!creation) {
                String requestId = rejected.headers().firstValue("X-Request-ID").orElseThrow();
                assertThat(output.getAll()).contains("AUTHENTICATION_REQUIRED request_id=" + requestId
                        + " actor_id=" + actorId + " target_id=" + targetId + " duration_ms=");
            }
            assertThat(listedAccount(administrator, targetId).path("enabled").asBoolean()).isTrue();
            assertThat(administrator.get("/api/admin/users").body()).doesNotContain(createdName);
        }
    }

    // 同值请求确实在数据库锁上重叠，只有第一个请求改变认证版本。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void overlappingIdenticalStateChangesIncrementVersionOnlyOnce(boolean enabled) throws Exception {
        try (var administrator = admin(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = mapper.readTree(administrator.create(uniqueName()).body()).path("id").asText();
            if (enabled) {
                assertThat(administrator.status(id, false).statusCode()).isEqualTo(200);
            }
            String token = administrator.csrf();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var first = executor.submit(() -> administrator.send(administrator.statusBuilder(id, enabled, token)
                    .header(AccountStatusTestFaults.HEADER, "hold-management-lock")));
            java.util.concurrent.Future<HttpResponse<String>> second;
            try {
                gate.awaitReached();
                second = executor.submit(() -> administrator.send(administrator.statusBuilder(id, enabled, token)));
                awaitLockWaiter();
            } finally {
                gate.resume.countDown();
            }
            assertThat(first.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            assertThat(second.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            assertThat(listedAccount(administrator, id).path("enabled").asBoolean()).isEqualTo(enabled);
            assertThat(jdbc.queryForObject("SELECT auth_version FROM platform_user WHERE id = ?", Long.class,
                    Long.parseLong(id))).isEqualTo(enabled ? 2L : 1L);
        }
    }

    // 使用真实数据库锁观察等待，再拨动时钟，确保锁后期限复核有效。
    @Test
    void waitingManagementRequestExpiresBeforeItCanWrite() throws Exception {
        try (var administrator = admin(); var executor = Executors.newVirtualThreadPerTaskExecutor();
             Connection blocker = jdbc.getDataSource().getConnection()) {
            String id = mapper.readTree(administrator.create(uniqueName()).body()).path("id").asText();
            String token = administrator.csrf();
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("SELECT pg_advisory_xact_lock(348345, 1)");
            var write = executor.submit(() -> administrator.send(administrator.statusBuilder(id, false, token)));
            try {
                awaitLockWaiter();
                clock.setInstant(AuthApiTests.TEST_NOW.plus(Duration.ofHours(12)));
            } finally {
                blocker.rollback();
            }
            assertProblem(write.get(15, TimeUnit.SECONDS), 401, "SESSION_EXPIRED");
            clock.setInstant(AuthApiTests.TEST_NOW);
            assertThat(listedAccount(administrator, id).path("enabled").asBoolean()).isTrue();
        }
    }

    // 真正的锁超时属于未提交失败，不应被误报为提交结果未知。
    @Test
    void lockTimeoutIsConfirmedRollback() throws Exception {
        try (var administrator = admin(); Connection blocker = jdbc.getDataSource().getConnection()) {
            String id = mapper.readTree(administrator.create(uniqueName()).body()).path("id").asText();
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("SELECT pg_advisory_xact_lock(348345, 1)");
            try {
                assertProblem(administrator.status(id, false), 503, "ACCOUNT_STATUS_UPDATE_FAILED");
            } finally {
                blocker.rollback();
            }
            assertThat(listedAccount(administrator, id).path("enabled").asBoolean()).isTrue();
        }
    }

    // 客户端在提交确认后主动断开连接，之后用列表核对，不重发写入。
    @Test
    void lostHttpResponseCanBeResolvedThroughUserList() throws Exception {
        try (var administrator = admin(); var socket = new Socket("localhost", port)) {
            String id = mapper.readTree(administrator.create(uniqueName()).body()).path("id").asText();
            String token = administrator.csrf();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            String body = "{\"enabled\":false}";
            String request = "PUT /api/admin/users/" + id + "/enabled HTTP/1.1\r\nHost: localhost\r\n"
                    + "Content-Type: application/json\r\nContent-Length: " + body.length() + "\r\n"
                    + "Cookie: SESSION=" + administrator.cookie() + "\r\nX-CSRF-TOKEN: " + token + "\r\n"
                    + AccountStatusTestFaults.HEADER + ": response-lost\r\nConnection: close\r\n\r\n" + body;
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            try {
                gate.awaitReached();
                socket.close();
            } finally {
                gate.resume.countDown();
            }
            assertThat(listedAccount(administrator, id).path("enabled").asBoolean()).isFalse();
        }
    }

    // 清理旧会话失败也不能让已禁用账号重新取得访问资格。
    @Test
    void disabledSessionIsRejectedEvenWhenSessionCleanupFails() throws Exception {
        try (var administrator = admin(); var target = new Browser(); var raw = HttpClient.newHttpClient()) {
            String username = uniqueName();
            String id = mapper.readTree(administrator.create(username).body()).path("id").asText();
            assertThat(target.login(username).statusCode()).isEqualTo(200);
            String cookie = target.cookie();
            assertThat(administrator.status(id, false).statusCode()).isEqualTo(200);
            assertProblem(target.send(target.request("/api/auth/me").header("X-Test-Session-Fault", "DELETE").GET()),
                    401, "AUTHENTICATION_REQUIRED");
            var stillRejected = raw.send(target.request("/api/auth/me").header("Cookie", "SESSION=" + cookie)
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertProblem(stillRejected, 401, "AUTHENTICATION_REQUIRED");
        }
    }

    // 观察 PostgreSQL 确认请求已等待锁，轮询只等待真实状态而非猜测延迟。
    private void awaitLockWaiter() throws Exception {
        Instant deadline = Instant.now().plusSeconds(5);
        while (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM pg_locks WHERE locktype = 'advisory' AND NOT granted)
                """, Boolean.class))) {
            assertThat(Instant.now()).isBefore(deadline);
            Thread.sleep(20);
        }
    }

    // 预置另一名管理员，仅用于没有授予角色接口时的并发夹具。
    private String seedAdministrator() {
        String username = uniqueName();
        jdbc.update("""
                INSERT INTO platform_user (username, password_hash, role)
                SELECT ?, password_hash, 'ADMIN' FROM platform_user WHERE username = 'admin'
                """, username);
        return username;
    }

    // 返回已通过真实登录接口认证的独立管理员浏览器。
    private Browser admin() throws Exception {
        var administrator = new Browser();
        assertThat(administrator.login("admin").statusCode()).isEqualTo(200);
        return administrator;
    }

    // 通过公开列表查找目标，避免用存储状态替代用户可观察结果。
    private JsonNode listedAccount(Browser administrator, String id) throws Exception {
        var response = administrator.get("/api/admin/users");
        assertThat(response.statusCode()).isEqualTo(200);
        for (JsonNode account : mapper.readTree(response.body()).path("users")) {
            if (account.path("id").asText().equals(id)) {
                return account;
            }
        }
        throw new AssertionError("target missing from list");
    }

    // 生成示例前确认公共缓存和请求追踪约定。
    private void assertCommonHeaders(HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(response.headers().firstValue("X-Request-ID")).isPresent();
    }

    // 用唯一用户名隔离同一数据库内的测试账号。
    private String uniqueName() {
        return "status-" + UUID.randomUUID();
    }

    // 同时核对错误状态码、稳定错误码和请求编号。
    private void assertProblem(HttpResponse<String> response, int status, String code) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(mapper.readTree(response.body()).path("code").asText()).isEqualTo(code);
        assertThat(mapper.readTree(response.body()).path("request_id").asText())
                .isEqualTo(response.headers().firstValue("X-Request-ID").orElseThrow());
    }

    // 一个实例对应一个浏览器，所有请求共享自己的 Cookie 容器。
    class Browser implements AutoCloseable {
        final HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();

        // 所有测试请求使用应用的随机端口。
        HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        }

        // 使用本浏览器 Cookie 读取资源。
        HttpResponse<String> get(String path) throws Exception {
            return send(request(path).GET());
        }

        // 获取本浏览器自己的 CSRF 令牌。
        String csrf() throws Exception {
            var response = get("/api/auth/csrf");
            assertThat(response.statusCode()).isEqualTo(200);
            return mapper.readTree(response.body()).path("token").asText();
        }

        // 获取令牌后走完整登录链路。
        HttpResponse<String> login(String username) throws Exception {
            return send(loginRequest(username, csrf()));
        }

        // 构造可附加测试故障标记的登录请求。
        HttpRequest.Builder loginRequest(String username, String token) {
            return request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", token).POST(HttpRequest.BodyPublishers.ofString("username="
                            + URLEncoder.encode(username, StandardCharsets.UTF_8) + "&password=" + PASSWORD));
        }

        // 使用已有开户接口创建普通用户。
        HttpResponse<String> create(String username) throws Exception {
            return send(createBuilder(username, csrf()));
        }

        // 构造开户请求，供权限变化交错用例暂停。
        HttpRequest.Builder createBuilder(String username, String token) {
            return request("/api/admin/users").header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", token).POST(HttpRequest.BodyPublishers.ofString(
                            "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}"));
        }

        // 提交目标账号的期望启用状态。
        HttpResponse<String> status(String id, boolean enabled) throws Exception {
            return statusRequest(id, "{\"enabled\":" + enabled + "}", "application/json", null);
        }

        // 构造共享指定令牌的并发状态写入请求。
        HttpRequest.Builder statusBuilder(String id, boolean enabled, String token) {
            return request("/api/admin/users/" + id + "/enabled").header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", token).PUT(HttpRequest.BodyPublishers.ofString(
                            "{\"enabled\":" + enabled + "}"));
        }

        // 允许用例显式设置请求格式或一次性故障标记。
        HttpResponse<String> statusRequest(String id, String body, String mediaType, String fault) throws Exception {
            var request = request("/api/admin/users/" + id + "/enabled").header("Content-Type", mediaType)
                    .header("X-CSRF-TOKEN", csrf()).PUT(HttpRequest.BodyPublishers.ofString(body));
            if (fault != null) {
                request.header(AccountStatusTestFaults.HEADER, fault);
            }
            return send(request);
        }

        // 取出当前 Cookie，用于重放旧会话及脱敏文档记录。
        String cookie() {
            return ((CookieManager) client.cookieHandler().orElseThrow()).getCookieStore().getCookies().stream()
                    .filter(cookie -> cookie.getName().equals("SESSION")).findFirst().orElseThrow().getValue();
        }

        // 真正发送 HTTP 请求，保留响应状态和正文供断言。
        HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        @Override
        // 释放 HTTP 客户端线程和连接。
        public void close() {
            client.close();
        }
    }
}
