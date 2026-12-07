package platform.identity;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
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

// 通过真实 HTTP 和独立 Cookie 验证密码恢复，不用数据库状态代替业务结果。
@Testcontainers
@Import({AccountStatusTestFaults.class, SessionFault.Configuration.class})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class PasswordApiTests {
    static final String ORIGINAL = "original-password-for-tests";
    static final String TEMPORARY = "temporary-password-for-tests";
    static final String NEW_PASSWORD = "new-password-for-tests";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    // 本测试使用独立数据库，初始化管理员不与用户验收服务共享。
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("bootstrap.admin.username", () -> "admin");
        registry.add("bootstrap.admin.password", () -> ORIGINAL);
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired AuthApiTests.MutableClock clock;

    // 固定时钟仅用于有界期限和交错测试，每例结束不影响下一例。
    @BeforeEach
    void resetClock() { clock.setInstant(AuthApiTests.TEST_NOW); }

    // 管理员重置后，已访问和未访问的原会话均失效，对照用户不受影响。
    @Test
    void resetRevokesEveryOldSessionAndCredential() throws Exception {
        try (var admin = admin(); var first = new Browser(); var second = new Browser();
             var control = new Browser(); var fresh = new Browser()) {
            String username = uniqueName();
            String id = admin.create(username);
            String controlName = uniqueName();
            admin.create(controlName);
            assertThat(first.login(username, ORIGINAL).statusCode()).isEqualTo(200);
            assertThat(second.login(username, ORIGINAL).statusCode()).isEqualTo(200);
            var controlLogin = mapper.readTree(control.login(controlName, ORIGINAL).body());
            var reset = admin.reset(id, TEMPORARY);
            assertThat(reset.statusCode()).isEqualTo(204);
            assertProblem(first.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(second.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(fresh.login(username, ORIGINAL), 401, "INVALID_CREDENTIALS");
            assertThat(mapper.readTree(fresh.login(username, TEMPORARY).body())
                    .path("mustChangePassword").asBoolean()).isTrue();
            assertThat(mapper.readTree(control.get("/api/auth/me").body())).isEqualTo(controlLogin);
            assertThat(admin.get("/api/admin/users").statusCode()).isEqualTo(200);
        }
    }

    // 临时密码只进入受限身份；一次改密撤销所有受限会话，随后用新密码重新登录。
    @Test
    void restrictedLoginChangesPasswordAndRequiresFreshLogin() throws Exception {
        try (var admin = admin(); var first = new Browser(); var second = new Browser(); var logout = new Browser();
             var fresh = new Browser()) {
            String username = uniqueName();
            String id = admin.create(username);
            String resetBody = mapper.writeValueAsString(Map.of("temporaryPassword", TEMPORARY));
            var reset = admin.reset(id, TEMPORARY);
            assertThat(reset.statusCode()).isEqualTo(204);
            AuthDocumentation.documentJson("reset-password", reset, admin.cookie(), resetBody, mapper);
            var restricted = first.login(username, TEMPORARY);
            assertThat(restricted.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(restricted.body()).path("mustChangePassword").asBoolean()).isTrue();
            AuthDocumentation.document("restricted-login", restricted, first.cookie(),
                    "username=" + username + "&password=" + TEMPORARY, mapper);
            assertThat(mapper.readTree(first.get("/api/auth/me").body())).isEqualTo(mapper.readTree(restricted.body()));
            assertThat(second.login(username, TEMPORARY).statusCode()).isEqualTo(200);
            assertThat(logout.login(username, TEMPORARY).statusCode()).isEqualTo(200);
            assertThat(logout.post("/api/auth/logout", Map.of()).statusCode()).isEqualTo(204);
            var denied = first.get("/api/admin/users");
            assertProblem(denied, 403, "PASSWORD_CHANGE_REQUIRED");
            AuthDocumentation.document("restricted-access", denied, first.cookie(), "", mapper);
            assertProblem(first.post("/api/admin/users", Map.of()), 403, "PASSWORD_CHANGE_REQUIRED");
            assertProblem(first.reset(id, ORIGINAL), 403, "PASSWORD_CHANGE_REQUIRED");
            assertProblem(first.status(id, false), 403, "PASSWORD_CHANGE_REQUIRED");
            assertProblem(first.post("/api/future-business", Map.of()), 403, "PASSWORD_CHANGE_REQUIRED");
            assertProblem(first.login(username, TEMPORARY), 403, "PASSWORD_CHANGE_REQUIRED");
            assertThat(first.send(first.request("/api/auth/me").method("HEAD", HttpRequest.BodyPublishers.noBody())).statusCode()).isEqualTo(200);
            assertThat(first.send(first.request("/api/auth/csrf").method("HEAD", HttpRequest.BodyPublishers.noBody())).statusCode()).isEqualTo(200);
            assertProblem(first.send(first.json("/api/auth/change-password", "{}", "invalid")), 403, "CSRF_TOKEN_INVALID");
            assertProblem(first.change(TEMPORARY), 400, "VALIDATION_FAILED");
            assertThat(second.get("/api/auth/me").statusCode()).isEqualTo(200);
            String changingCookie = first.cookie();
            var changed = first.change(NEW_PASSWORD);
            assertThat(changed.statusCode()).isEqualTo(204);
            AuthDocumentation.documentJson("change-password", changed, changingCookie,
                    mapper.writeValueAsString(Map.of("newPassword", NEW_PASSWORD)), mapper);
            assertProblem(first.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(second.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(fresh.login(username, ORIGINAL), 401, "INVALID_CREDENTIALS");
            assertProblem(fresh.login(username, TEMPORARY), 401, "INVALID_CREDENTIALS");
            var normal = fresh.login(username, NEW_PASSWORD);
            assertThat(normal.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(normal.body()).path("mustChangePassword").asBoolean()).isFalse();
            AuthDocumentation.document("new-password-login", normal, fresh.cookie(),
                    "username=" + username + "&password=" + NEW_PASSWORD, mapper);
            assertProblem(fresh.change(ORIGINAL), 403, "PASSWORD_CHANGE_NOT_REQUIRED");
        }
    }

    // 已禁用账号可以被重置，但只有重新启用后才能用临时密码进入受限身份。
    @Test
    void repeatedResetAndDisabledResetPreserveRules() throws Exception {
        try (var admin = admin(); var target = new Browser(); var fresh = new Browser()) {
            String username = uniqueName();
            String id = admin.create(username);
            assertProblem(admin.reset(id, ORIGINAL), 400, "VALIDATION_FAILED");
            assertThat(admin.reset(id, TEMPORARY).statusCode()).isEqualTo(204);
            assertThat(target.login(username, TEMPORARY).statusCode()).isEqualTo(200);
            assertProblem(admin.reset(id, TEMPORARY), 400, "VALIDATION_FAILED");
            assertThat(target.get("/api/auth/me").statusCode()).isEqualTo(200);
            assertThat(admin.reset(id, NEW_PASSWORD).statusCode()).isEqualTo(204);
            assertProblem(target.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(fresh.login(username, TEMPORARY), 401, "INVALID_CREDENTIALS");
            assertThat(admin.status(id, false).statusCode()).isEqualTo(200);
            assertThat(admin.reset(id, TEMPORARY).statusCode()).isEqualTo(204);
            assertProblem(fresh.login(username, TEMPORARY), 401, "INVALID_CREDENTIALS");
            assertThat(admin.status(id, true).statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(fresh.login(username, TEMPORARY).body()).path("mustChangePassword").asBoolean()).isTrue();
        }
    }

    // 权限优先于输入检查，自我重置不会破坏唯一管理员的原凭证和会话。
    @Test
    void rejectsUnauthorizedAndSelfResetWithoutSideEffects() throws Exception {
        try (var admin = admin(); var user = new Browser(); var anonymous = new Browser(); var fresh = new Browser()) {
            String name = uniqueName();
            String id = admin.create(name);
            assertThat(user.login(name, ORIGINAL).statusCode()).isEqualTo(200);
            assertProblem(anonymous.reset(id, TEMPORARY), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(anonymous.change(NEW_PASSWORD), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(user.reset("bad", "short"), 403, "ADMIN_REQUIRED");
            assertProblem(admin.send(admin.json("/api/admin/users/" + id + "/reset-password", "{}", "bad")),
                    403, "CSRF_TOKEN_INVALID");
            String ownId = mapper.readTree(admin.get("/api/auth/me").body()).path("user").path("id").asText();
            assertProblem(admin.reset(ownId, TEMPORARY), 409, "SELF_RESET_FORBIDDEN");
            assertThat(admin.get("/api/admin/users").statusCode()).isEqualTo(200);
            assertThat(fresh.login("admin", ORIGINAL).statusCode()).isEqualTo(200);
            assertProblem(fresh.login("admin", TEMPORARY), 401, "INVALID_CREDENTIALS");
        }
    }

    // 两个密码入口都严格读取单一 JSON 字符串，长度以 Unicode 码点计算。
    @Test
    void validatesBothPasswordInputsAndPreservesUnicodeAndSpaces() throws Exception {
        try (var admin = admin(); var target = new Browser()) {
            String name = uniqueName();
            String id = admin.create(name);
            for (String badId : List.of("0", "01", "-1", "abc", "9223372036854775808")) {
                assertProblem(admin.reset(badId, TEMPORARY), 400, "INVALID_USER_ID");
            }
            assertProblem(admin.reset("9223372036854775807", TEMPORARY), 404, "USER_NOT_FOUND");
            assertThat(admin.reset(id, TEMPORARY).statusCode()).isEqualTo(204);
            assertThat(target.login(name, TEMPORARY).statusCode()).isEqualTo(200);
            for (boolean reset : List.of(true, false)) {
                Browser actor = reset ? admin : target;
                String field = reset ? "temporaryPassword" : "newPassword";
                String path = reset ? "/api/admin/users/" + id + "/reset-password" : "/api/auth/change-password";
                for (String body : List.of("", "{", "null", "[]", "{}", "{\"" + field + "\":null}",
                        "{\"" + field + "\":12}", "{\"" + field + "\":\"value\",\"extra\":true}",
                        "{\"" + field + "\":\"value\",\"" + field + "\":\"other\"}", "{\"" + field + "\":\"value\"} {}")) {
                    assertProblem(actor.send(actor.json(path, body, actor.csrf())), 400, "INVALID_REQUEST");
                }
                assertProblem(actor.send(actor.json(path + "?extra=1", "{}", actor.csrf())), 400, "INVALID_REQUEST");
                assertProblem(actor.send(actor.request(path).header("X-CSRF-TOKEN", actor.csrf())
                        .header("Content-Type", "text/plain").POST(HttpRequest.BodyPublishers.ofString("{}"))),
                        415, "UNSUPPORTED_MEDIA_TYPE");
                assertProblem(actor.post(path, Map.of(field, "😀".repeat(11))), 400, "VALIDATION_FAILED");
            }
            String unicode = "😀".repeat(12);
            assertThat(target.change(unicode).statusCode()).isEqualTo(204);
            assertThat(target.login(name, unicode).statusCode()).isEqualTo(200);
            String spaced = "  twelve-char-password  ";
            assertThat(admin.reset(id, spaced).statusCode()).isEqualTo(204);
            assertProblem(target.login(name, spaced.strip()), 401, "INVALID_CREDENTIALS");
            assertThat(target.login(name, spaced).statusCode()).isEqualTo(200);
        }
    }

    // 提交确认丢失不能当作回滚，实际凭证通过独立登录核对。
    @ParameterizedTest
    @ValueSource(strings = {"begin", "write", "locked-read", "commit"})
    void passwordTransactionsDistinguishRollbackAndUnknownOutcome(String fault) throws Exception {
        try (var admin = admin(); var target = new Browser(); var other = new Browser(); var fresh = new Browser()) {
            String name = uniqueName();
            String id = admin.create(name);
            assertThat(target.login(name, ORIGINAL).statusCode()).isEqualTo(200);
            String resetPath = "/api/admin/users/" + id + "/reset-password";
            var reset = admin.send(admin.json(resetPath, mapper.writeValueAsString(Map.of("temporaryPassword", TEMPORARY)), admin.csrf())
                    .header(AccountStatusTestFaults.HEADER, fault));
            assertProblem(reset, 503, fault.equals("commit") ? "PASSWORD_RESET_OUTCOME_UNKNOWN" : "PASSWORD_RESET_FAILED");
            assertThat(target.get("/api/auth/me").statusCode()).isEqualTo(fault.equals("commit") ? 401 : 200);
            if (!fault.equals("commit")) assertThat(admin.reset(id, TEMPORARY).statusCode()).isEqualTo(204);
            assertThat(target.login(name, TEMPORARY).statusCode()).isEqualTo(200);
            assertThat(other.login(name, TEMPORARY).statusCode()).isEqualTo(200);
            var change = target.send(target.json("/api/auth/change-password",
                    mapper.writeValueAsString(Map.of("newPassword", NEW_PASSWORD)), target.csrf())
                    .header(AccountStatusTestFaults.HEADER, fault));
            assertProblem(change, 503, fault.equals("commit") ? "PASSWORD_CHANGE_OUTCOME_UNKNOWN" : "PASSWORD_CHANGE_FAILED");
            assertThat(other.get("/api/auth/me").statusCode()).isEqualTo(fault.equals("commit") ? 401 : 200);
            assertThat(fresh.login(name, fault.equals("commit") ? NEW_PASSWORD : TEMPORARY).statusCode()).isEqualTo(200);
        }
    }

    // 改密已提交但当前会话删除失败，残留 Cookie 不能卡住后续新密码登录。
    @Test
    void successfulChangeWithCleanupFailureCanLoginDirectly() throws Exception {
        try (var admin = admin(); var target = new Browser()) {
            String name = uniqueName();
            String id = admin.create(name);
            admin.reset(id, TEMPORARY);
            target.login(name, TEMPORARY);
            String cookie = target.cookie();
            var change = target.client.send(SessionFault.DELETE.mark(target.json("/api/auth/change-password",
                    mapper.writeValueAsString(Map.of("newPassword", NEW_PASSWORD)), target.csrf())), HttpResponse.BodyHandlers.ofString());
            assertThat(change.statusCode()).isEqualTo(204);
            assertThat(target.cookie()).isEqualTo(cookie);
            // 此处故意不读 /me，令牌入口也不能抢先清除残留身份。
            var login = target.login(name, NEW_PASSWORD);
            assertProblem(login, 401, "AUTHENTICATION_REQUIRED");
            assertThat(login.headers().allValues("Set-Cookie")).anyMatch(value -> value.contains("Max-Age=0"));
            assertThat(target.login(name, NEW_PASSWORD).statusCode()).isEqualTo(200);
        }
    }

    // 真实锁等待确保两个已通过过滤器的改密确实重叠，只有先提交的密码可用。
    @Test
    void concurrentPasswordChangesHaveOnlyOneWinner() throws Exception {
        try (var admin = admin(); var first = new Browser(); var second = new Browser(); var fresh = new Browser();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String name = uniqueName();
            String id = admin.create(name);
            admin.reset(id, TEMPORARY);
            first.login(name, TEMPORARY);
            second.login(name, TEMPORARY);
            String firstToken = first.csrf();
            String secondToken = second.csrf();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var winner = executor.submit(() -> first.send(first.json("/api/auth/change-password",
                    mapper.writeValueAsString(Map.of("newPassword", NEW_PASSWORD)), firstToken)
                    .header(AccountStatusTestFaults.HEADER, "hold-management-lock")));
            java.util.concurrent.Future<HttpResponse<String>> loser;
            try {
                gate.awaitReached();
                loser = executor.submit(() -> second.send(second.json("/api/auth/change-password",
                        mapper.writeValueAsString(Map.of("newPassword", ORIGINAL)), secondToken)));
                awaitLockWaiter();
            } finally { gate.resume.countDown(); }
            assertThat(winner.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(204);
            assertProblem(loser.get(15, TimeUnit.SECONDS), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(fresh.login(name, ORIGINAL), 401, "INVALID_CREDENTIALS");
            assertThat(fresh.login(name, NEW_PASSWORD).statusCode()).isEqualTo(200);
        }
    }

    // 两个管理员互相重置，或重置与禁用交错，都不能把最后一名有效管理员移除。
    @ParameterizedTest
    @CsvSource({"true,false", "true,true", "false,false"})
    void concurrentAdministratorChangesRetainEffectiveAdministrator(boolean resetFirst, boolean disableSecond) throws Exception {
        String firstName = uniqueName();
        String secondName = uniqueName();
        try (var bootstrap = admin(); var first = new Browser(); var second = new Browser();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String firstId = bootstrap.create(firstName);
            String secondId = bootstrap.create(secondName);
            jdbc.update("UPDATE platform_user SET role = 'ADMIN' WHERE id IN (?, ?)", Long.parseLong(firstId), Long.parseLong(secondId));
            jdbc.update("UPDATE platform_user SET enabled = false WHERE username = 'admin'");
            first.login(firstName, ORIGINAL);
            second.login(secondName, ORIGINAL);
            String firstToken = first.csrf();
            String secondToken = second.csrf();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var winner = executor.submit(() -> first.send((resetFirst
                    ? first.json("/api/admin/users/" + secondId + "/reset-password", mapper.writeValueAsString(Map.of("temporaryPassword", TEMPORARY)), firstToken)
                    : first.statusRequest(secondId, false, firstToken)).header(AccountStatusTestFaults.HEADER, "hold-management-lock")));
            java.util.concurrent.Future<HttpResponse<String>> loser;
            try {
                gate.awaitReached();
                loser = executor.submit(() -> second.send(disableSecond ? second.statusRequest(firstId, false, secondToken)
                        : second.json("/api/admin/users/" + firstId + "/reset-password", mapper.writeValueAsString(Map.of("temporaryPassword", TEMPORARY)), secondToken)));
                awaitLockWaiter();
            } finally { gate.resume.countDown(); }
            assertThat(winner.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(resetFirst ? 204 : 200);
            assertProblem(loser.get(15, TimeUnit.SECONDS), 401, "AUTHENTICATION_REQUIRED");
            assertThat(first.get("/api/admin/users").statusCode()).isEqualTo(200);
            assertProblem(second.get("/api/admin/users"), 401, "AUTHENTICATION_REQUIRED");
            if (resetFirst) {
                assertThat(second.login(secondName, TEMPORARY).statusCode()).isEqualTo(200);
                assertProblem(second.get("/api/admin/users"), 403, "PASSWORD_CHANGE_REQUIRED");
                assertThat(second.change(NEW_PASSWORD).statusCode()).isEqualTo(204);
                assertThat(second.login(secondName, NEW_PASSWORD).statusCode()).isEqualTo(200);
                assertThat(second.get("/api/admin/users").statusCode()).isEqualTo(200);
            }
        } finally {
            jdbc.update("UPDATE platform_user SET enabled = true WHERE username = 'admin'");
            jdbc.update("DELETE FROM platform_user WHERE username IN (?, ?)", firstName, secondName);
        }
    }

    // 改密与管理员再次重置或禁用共用锁，每一种先后顺序都按最新版本复核。
    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void passwordChangeSerializesWithResetAndDisable(boolean managementFirst, boolean reset) throws Exception {
        try (var admin = admin(); var target = new Browser(); var fresh = new Browser();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String name = uniqueName();
            String id = admin.create(name);
            admin.reset(id, TEMPORARY);
            target.login(name, TEMPORARY);
            var management = reset ? admin.json("/api/admin/users/" + id + "/reset-password",
                    mapper.writeValueAsString(Map.of("temporaryPassword", ORIGINAL)), admin.csrf())
                    : admin.statusRequest(id, false, admin.csrf());
            var change = target.json("/api/auth/change-password", mapper.writeValueAsString(Map.of("newPassword", NEW_PASSWORD)), target.csrf());
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var first = executor.submit(() -> (managementFirst ? admin : target).send((managementFirst ? management : change)
                    .header(AccountStatusTestFaults.HEADER, "hold-management-lock")));
            java.util.concurrent.Future<HttpResponse<String>> second;
            try {
                gate.awaitReached();
                second = executor.submit(() -> (managementFirst ? target : admin).send(managementFirst ? change : management));
                awaitLockWaiter();
            } finally { gate.resume.countDown(); }
            assertThat(first.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(managementFirst && !reset ? 200 : 204);
            assertThat(second.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(managementFirst ? 401 : reset ? 204 : 200);
            assertProblem(fresh.login(name, NEW_PASSWORD), 401, "INVALID_CREDENTIALS");
            if (reset) {
                assertThat(mapper.readTree(fresh.login(name, ORIGINAL).body()).path("mustChangePassword").asBoolean()).isTrue();
            } else {
                assertProblem(fresh.login(name, TEMPORARY), 401, "INVALID_CREDENTIALS");
            }
        }
    }

    // 已通过过滤器的开户、状态写入和重置，仍须在锁内拒绝刚被重置的操作人。
    @ParameterizedTest
    @ValueSource(strings = {"create", "status", "reset"})
    void managementWritesRecheckResetActor(String operation) throws Exception {
        try (var admin = admin(); var actor = new Browser(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String actorName = uniqueName();
            String actorId = admin.create(actorName);
            String targetId = admin.create(uniqueName());
            String createdName = uniqueName();
            jdbc.update("UPDATE platform_user SET role = 'ADMIN' WHERE id = ?", Long.parseLong(actorId));
            actor.login(actorName, ORIGINAL);
            String token = actor.csrf();
            var request = switch (operation) {
                case "create" -> actor.json("/api/admin/users", mapper.writeValueAsString(Map.of("username", createdName, "password", ORIGINAL)), token);
                case "status" -> actor.statusRequest(targetId, false, token);
                default -> actor.json("/api/admin/users/" + targetId + "/reset-password", mapper.writeValueAsString(Map.of("temporaryPassword", TEMPORARY)), token);
            };
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var result = executor.submit(() -> actor.send(request.header(AccountStatusTestFaults.HEADER, "before-management")));
            try {
                gate.awaitReached();
                assertThat(admin.reset(actorId, TEMPORARY).statusCode()).isEqualTo(204);
            } finally { gate.resume.countDown(); }
            assertProblem(result.get(15, TimeUnit.SECONDS), 401, "AUTHENTICATION_REQUIRED");
            String list = admin.get("/api/admin/users").body();
            assertThat(list).doesNotContain(createdName);
        }
    }

    // 登录在最终复查前或复查后遇到重置，均不能产生可用的旧版本会话。
    @ParameterizedTest
    @CsvSource({"final-before,false", "final-after,false", "final-before,true", "final-after,true"})
    void loginCannotSurviveConcurrentCredentialReplacement(String point, boolean change) throws Exception {
        try (var admin = admin(); var target = new Browser(); var login = new Browser();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String name = uniqueName();
            String id = admin.create(name);
            if (change) { admin.reset(id, TEMPORARY); target.login(name, TEMPORARY); }
            String token = login.csrf();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var result = executor.submit(() -> login.send(login.loginRequest(name, change ? TEMPORARY : ORIGINAL, token)
                    .header(AccountStatusTestFaults.HEADER, point)));
            try {
                gate.awaitReached();
                assertThat((change ? target.change(NEW_PASSWORD) : admin.reset(id, TEMPORARY)).statusCode()).isEqualTo(204);
            } finally { gate.resume.countDown(); }
            assertThat(result.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(point.equals("final-before") ? 401 : 200);
            assertProblem(login.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
        }
    }

    // 摘要升级不能跨越重置版本，即使两次重置让密码回到原值也不能接受旧认证。
    @ParameterizedTest
    @ValueSource(strings = {"upgrade-before", "upgrade-after", "upgrade-before-aba"})
    void hashUpgradeUsesFirstCredentialVersion(String point) throws Exception {
        try (var admin = admin(); var login = new Browser(); var fresh = new Browser();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String name = uniqueName();
            String id = admin.create(name);
            jdbc.update("UPDATE platform_user SET password_hash = ? WHERE id = ?",
                    new Argon2PasswordEncoder(16, 32, 1, 1024, 1).encode(ORIGINAL), Long.parseLong(id));
            String token = login.csrf();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var result = executor.submit(() -> login.send(login.loginRequest(name, ORIGINAL, token)
                    .header(AccountStatusTestFaults.HEADER, point)));
            try {
                gate.awaitReached();
                assertThat(admin.reset(id, TEMPORARY).statusCode()).isEqualTo(204);
                if (point.endsWith("aba")) assertThat(admin.reset(id, ORIGINAL).statusCode()).isEqualTo(204);
            } finally { gate.resume.countDown(); }
            assertProblem(result.get(15, TimeUnit.SECONDS), 401, "INVALID_CREDENTIALS");
            assertThat(mapper.readTree(fresh.login(name, point.endsWith("aba") ? ORIGINAL : TEMPORARY).body())
                    .path("mustChangePassword").asBoolean()).isTrue();
        }
    }

    // 管理员重置和本人改密都在真实锁等待后复核固定期限。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void passwordWritesWaitingForLockRespectFixedDeadline(boolean change) throws Exception {
        try (var admin = admin(); var target = new Browser(); var executor = Executors.newVirtualThreadPerTaskExecutor();
             var blocker = jdbc.getDataSource().getConnection()) {
            String name = uniqueName();
            String id = admin.create(name);
            if (change) { admin.reset(id, TEMPORARY); target.login(name, TEMPORARY); }
            Browser actor = change ? target : admin;
            var request = actor.json(change ? "/api/auth/change-password" : "/api/admin/users/" + id + "/reset-password",
                    mapper.writeValueAsString(change ? Map.of("newPassword", NEW_PASSWORD) : Map.of("temporaryPassword", TEMPORARY)), actor.csrf());
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("SELECT pg_advisory_xact_lock(348345, 1)");
            var result = executor.submit(() -> actor.send(request));
            try {
                awaitLockWaiter();
                clock.setInstant(AuthApiTests.TEST_NOW.plus(Duration.ofHours(12)));
            } finally { blocker.rollback(); }
            assertProblem(result.get(15, TimeUnit.SECONDS), 401, "SESSION_EXPIRED");
            clock.setInstant(AuthApiTests.TEST_NOW);
            try (var fresh = new Browser()) {
                assertThat(fresh.login(name, change ? TEMPORARY : ORIGINAL).statusCode()).isEqualTo(200);
            }
        }
    }

    // 真正的锁超时意味着本次尚未提交，两类密码写入都应保留原凭证。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void passwordLockTimeoutIsConfirmedRollback(boolean change) throws Exception {
        try (var admin = admin(); var target = new Browser(); var fresh = new Browser();
             var blocker = jdbc.getDataSource().getConnection()) {
            String name = uniqueName();
            String id = admin.create(name);
            if (change) { admin.reset(id, TEMPORARY); target.login(name, TEMPORARY); }
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("SELECT pg_advisory_xact_lock(348345, 1)");
            try {
                assertProblem(change ? target.change(NEW_PASSWORD) : admin.reset(id, TEMPORARY), 503,
                        change ? "PASSWORD_CHANGE_FAILED" : "PASSWORD_RESET_FAILED");
            } finally { blocker.rollback(); }
            assertThat(fresh.login(name, change ? TEMPORARY : ORIGINAL).statusCode()).isEqualTo(200);
        }
    }

    // 待改密会话读取和账号读取失败不清除 Cookie，恢复后身份及原期限不变。
    @Test
    void restrictedReadAndLoginStorageFailuresKeepRecoveryBoundaries() throws Exception {
        try (var admin = admin(); var target = new Browser(); var fresh = new Browser()) {
            String name = uniqueName();
            String id = admin.create(name);
            admin.reset(id, TEMPORARY);
            JsonNode identity = mapper.readTree(target.login(name, TEMPORARY).body());
            for (SessionFault fault : List.of(SessionFault.READ, SessionFault.READ_TRANSACTION)) {
                var failed = target.client.send(fault.mark(target.request("/api/auth/me").GET()), HttpResponse.BodyHandlers.ofString());
                assertProblem(failed, 503, "SESSION_READ_FAILED");
                assertThat(failed.headers().allValues("Set-Cookie")).noneMatch(cookie -> cookie.contains("Max-Age=0"));
            }
            assertProblem(target.send(target.request("/api/auth/me").header(AccountStatusTestFaults.HEADER, "state-read").GET()),
                    503, "ACCOUNT_STATUS_READ_FAILED");
            assertThat(mapper.readTree(target.get("/api/auth/me").body())).isEqualTo(identity);
            String token = fresh.csrf();
            assertProblem(fresh.send(fresh.loginRequest(name, TEMPORARY, token).header(AccountStatusTestFaults.HEADER, "final-fail")),
                    503, "CREDENTIAL_READ_FAILED");
            assertProblem(fresh.client.send(SessionFault.SAVE.mark(fresh.loginRequest(name, TEMPORARY, fresh.csrf())),
                    HttpResponse.BodyHandlers.ofString()), 503, "SESSION_SAVE_FAILED");
            assertProblem(fresh.get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            assertThat(fresh.login(name, TEMPORARY).statusCode()).isEqualTo(200);
        }
    }

    // 残留受限身份同时到期且版本过时时，登录在 CSRF 前优先报告到期并清 Cookie。
    @Test
    void expiredRestrictedLoginWinsOverStaleVersionAndCsrf() throws Exception {
        try (var admin = admin(); var target = new Browser()) {
            String name = uniqueName();
            String id = admin.create(name);
            admin.reset(id, TEMPORARY);
            target.login(name, TEMPORARY);
            admin.reset(id, NEW_PASSWORD);
            clock.setInstant(AuthApiTests.TEST_NOW.plus(Duration.ofHours(12)));
            var failed = target.send(target.loginRequest(name, NEW_PASSWORD, "invalid-token"));
            assertProblem(failed, 401, "SESSION_EXPIRED");
            assertThat(failed.headers().allValues("Set-Cookie")).anyMatch(cookie -> cookie.contains("Max-Age=0"));
        }
    }

    // 已提交后的真实客户端断连不能触发自动写重试，实际凭证在独立会话核对。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void disconnectedClientCanResolveCommittedPasswordThroughFreshLogin(boolean change) throws Exception {
        try (var admin = admin(); var target = new Browser(); var fresh = new Browser();
             var socket = new java.net.Socket("localhost", port)) {
            String name = uniqueName();
            String id = admin.create(name);
            if (change) { admin.reset(id, TEMPORARY); target.login(name, TEMPORARY); }
            Browser actor = change ? target : admin;
            String token = actor.csrf();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            String body = mapper.writeValueAsString(change ? Map.of("newPassword", NEW_PASSWORD) : Map.of("temporaryPassword", TEMPORARY));
            String path = change ? "/api/auth/change-password" : "/api/admin/users/" + id + "/reset-password";
            String request = "POST " + path + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + body.length() + "\r\nCookie: SESSION=" + actor.cookie() + "\r\nX-CSRF-TOKEN: " + token
                    + "\r\n" + AccountStatusTestFaults.HEADER + ": response-lost\r\nConnection: close\r\n\r\n" + body;
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            try { gate.awaitReached(); socket.close(); } finally { gate.resume.countDown(); }
            assertThat(fresh.login(name, change ? NEW_PASSWORD : TEMPORARY).statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(fresh.get("/api/auth/me").body()).path("mustChangePassword").asBoolean()).isEqualTo(!change);
        }
    }

    // 轮询的是数据库已观察到的锁等待，不靠固定延迟猜测交错顺序。
    void awaitLockWaiter() throws Exception {
        Instant deadline = Instant.now().plusSeconds(4);
        while (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT FROM pg_locks WHERE locktype = 'advisory' AND NOT granted)", Boolean.class))) {
            assertThat(Instant.now()).isBefore(deadline);
            Thread.sleep(20);
        }
    }

    // 每个账号使用唯一登录名，避免不同用例共享密码状态。
    String uniqueName() { return "password-" + UUID.randomUUID(); }

    // 返回已完成正常登录的初始化管理员。
    Browser admin() throws Exception {
        var browser = new Browser();
        assertThat(browser.login("admin", ORIGINAL).statusCode()).isEqualTo(200);
        return browser;
    }

    // 同时检查 HTTP 状态和调用方用于恢复的稳定错误码。
    void assertProblem(HttpResponse<String> response, int status, String code) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode body = mapper.readTree(response.body());
        assertThat(body.path("code").asText()).isEqualTo(code);
        assertThat(body.path("request_id").asText())
                .isEqualTo(response.headers().firstValue("X-Request-ID").orElseThrow());
    }

    // 每个实例对应一个独立浏览器，可保留未访问的旧会话。
    class Browser implements AutoCloseable {
        final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        // 构造指向本次应用随机端口的请求。
        HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        }

        // 发送真实请求并保存本浏览器的 Cookie。
        HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        // 读取接口，不自动恢复身份或重试写入。
        HttpResponse<String> get(String path) throws Exception { return send(request(path).GET()); }

        // 获取当前 Cookie 对应的 CSRF 令牌。
        String csrf() throws Exception {
            var response = get("/api/auth/csrf");
            assertThat(response.statusCode()).isEqualTo(200);
            return mapper.readTree(response.body()).path("token").asText();
        }

        // 登录使用原始密码表单编码，支持空格和非 ASCII 输入。
        HttpResponse<String> login(String username, String password) throws Exception {
            return send(loginRequest(username, password, csrf()));
        }

        // 可在密码认证最终复查处暂停的登录请求。
        HttpRequest.Builder loginRequest(String username, String password, String token) {
            return request("/api/auth/login").header("X-CSRF-TOKEN", token)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                            + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8)));
        }

        // 通过已有 HTTP 开户入口构造普通用户数据。
        String create(String username) throws Exception {
            var response = post("/api/admin/users", Map.of("username", username, "password", ORIGINAL));
            assertThat(response.statusCode()).isEqualTo(201);
            return mapper.readTree(response.body()).path("id").asText();
        }

        // 管理员为其他账号指定临时密码。
        HttpResponse<String> reset(String id, String password) throws Exception {
            return post("/api/admin/users/" + id + "/reset-password", Map.of("temporaryPassword", password));
        }

        // 受限身份提交新密码。
        HttpResponse<String> change(String password) throws Exception {
            return post("/api/auth/change-password", Map.of("newPassword", password));
        }

        // 用已有状态入口构造禁用和重新启用场景。
        HttpResponse<String> status(String id, boolean enabled) throws Exception {
            return send(statusRequest(id, enabled, csrf()));
        }

        // 预先固定令牌，避免并发写入前夹入额外读取。
        HttpRequest.Builder statusRequest(String id, boolean enabled, String token) {
            return request("/api/admin/users/" + id + "/enabled").header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", token).PUT(HttpRequest.BodyPublishers.ofString("{\"enabled\":" + enabled + "}"));
        }

        // JSON 写入始终携带本会话当前令牌。
        HttpResponse<String> post(String path, Object body) throws Exception {
            return send(json(path, mapper.writeValueAsString(body), csrf()));
        }

        // 允许故障与并发用例在发送前附加测试标记。
        HttpRequest.Builder json(String path, String body, String token) {
            return request(path).header("Content-Type", "application/json").header("X-CSRF-TOKEN", token)
                    .POST(HttpRequest.BodyPublishers.ofString(body));
        }

        // 读取会话标识，仅用于旧 Cookie 重放和文档脱敏。
        String cookie() {
            return cookies.getCookieStore().getCookies().stream().filter(cookie -> cookie.getName().equals("SESSION"))
                    .findFirst().orElseThrow().getValue();
        }

        // 释放客户端的连接与线程。
        @Override public void close() { client.close(); }
    }
}
