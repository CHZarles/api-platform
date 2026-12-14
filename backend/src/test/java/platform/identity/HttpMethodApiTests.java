package platform.identity;

import java.net.http.HttpRequest;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class HttpMethodApiTests extends WorkingDraftHttpTestSupport {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    // 每组协议检查使用隔离数据库和真实 Servlet、安全过滤链。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        database(registry, postgres);
    }

    // 非 POST 登录必须给出方法错误，不能解析密码或建立认证会话。
    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD", "PUT", "PATCH", "DELETE", "OPTIONS"})
    void loginRejectsUnsupportedMethodsWithoutAuthenticating(String method) throws Exception {
        try (var browser = new Browser()) {
            var response = browser.send(browser.request("/api/auth/login")
                    .header("X-CSRF-TOKEN", browser.csrf())
                    .method(method, HttpRequest.BodyPublishers.noBody()));
            assertThat(response.statusCode()).isEqualTo(405);
            assertThat(response.headers().firstValue("Allow")).contains("POST");
            if (method.equals("HEAD")) assertThat(response.body()).isEmpty();
            else problem(response, 405, "METHOD_NOT_ALLOWED");
            assertThat(browser.get("/api/auth/me").statusCode()).isEqualTo(401);
        }
    }

    // MVC 方法拒绝须保留 Allow 和公共错误信封，不转成登录错误。
    @ParameterizedTest
    @CsvSource({
            "/api/auth/csrf,GET HEAD OPTIONS", "/api/auth/me,GET HEAD OPTIONS", "/api/auth/logout,POST OPTIONS",
            "/api/auth/change-password,POST OPTIONS", "/api/admin/users,GET HEAD POST OPTIONS",
            "/api/admin/users/123/enabled,PUT OPTIONS", "/api/admin/users/123/role,PUT OPTIONS",
            "/api/admin/users/123/reset-password,POST OPTIONS", "/api/keys,GET HEAD POST OPTIONS",
            "/api/keys/123,GET HEAD OPTIONS", "/api/keys/123/revoke,POST OPTIONS",
            "/api/admin/api-drafts,GET HEAD POST OPTIONS", "/api/admin/api-drafts/123,GET HEAD PUT OPTIONS",
            "/api/admin/api-drafts/123/edit,GET HEAD OPTIONS", "/api/admin/api-drafts/123/publication,GET HEAD POST OPTIONS",
            "/api/admin/apis/123,GET HEAD OPTIONS", "/api/admin/apis/123/unpublish,POST OPTIONS",
            "/api/admin/apis/123/archive,POST OPTIONS", "/api/admin/apis/123/working-drafts,POST OPTIONS",
            "/api/admin/apis/123/working-draft,GET HEAD OPTIONS", "/api/admin/apis/123/working-drafts/456,GET HEAD PUT OPTIONS",
            "/api/admin/apis/123/working-drafts/456/publication,POST OPTIONS",
            "/api/admin/apis/123/publications/456,GET HEAD OPTIONS", "/api/catalog,GET HEAD OPTIONS",
            "/api/catalog/123,GET HEAD OPTIONS"
    })
    void mvcMethodErrorsRetainAllowAndPublicEnvelope(String path, String allowed) throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var response = admin.write(path, "DELETE", "");
            if (path.startsWith("/api/keys")) {
                assertThat(response.statusCode()).isEqualTo(403);
                String username = "method" + UUID.randomUUID().toString().replace("-", "");
                json(admin.write("/api/admin/users", "POST", "{\"username\":\"" + username
                        + "\",\"password\":\"" + PASSWORD + "\"}"), 201);
                try (var user = new Browser()) {
                    user.login(username);
                    response = user.write(path, "DELETE", "");
                }
            }
            assertThat(response.statusCode()).as(path).isEqualTo(405);
            assertThat(Arrays.asList(response.headers().firstValue("Allow").orElseThrow().split(",\\s*")))
                    .containsExactlyInAnyOrder(allowed.split(" "));
            problem(response, 405, "METHOD_NOT_ALLOWED");
        }
    }

    // 安全链仍先保护身份，已认证的未知路由才返回 404，且 HEAD 没有正文。
    @Test
    void unknownApiPathIsNotAnAuthenticationFailure() throws Exception {
        try (var anonymous = new Browser(); var admin = new Browser()) {
            assertThat(anonymous.get("/api/missing-endpoint").statusCode()).isEqualTo(401);
            admin.login("admin");
            problem(admin.get("/api/missing-endpoint"), 404, "ENDPOINT_NOT_FOUND");
            var head = admin.send(admin.request("/api/missing-endpoint").method("HEAD", HttpRequest.BodyPublishers.noBody()));
            assertThat(head.statusCode()).isEqualTo(404);
            assertThat(head.body()).isEmpty();
            assertThat(admin.write("/api/auth/me", "DELETE", "").statusCode()).isEqualTo(405);
            assertThat(admin.send(admin.request("/api/auth/me").DELETE()).statusCode()).isEqualTo(403);
            problem(admin.write("/api/missing-endpoint", "DELETE", ""), 404, "ENDPOINT_NOT_FOUND");
            problem(admin.send(admin.request("/api/auth/me").header("Accept", "text/plain")
                    .header("X-CSRF-TOKEN", admin.csrf()).DELETE()), 405, "METHOD_NOT_ALLOWED");
        }
    }

    // 媒体协商失败应保持 406，不能被错误分派转换成会话失效。
    @Test
    void unacceptableResponseMediaDoesNotDiscardAuthenticatedSession() throws Exception {
        try (var admin = new Browser(); var user = new Browser()) {
            admin.login("admin");
            String username = "media" + UUID.randomUUID().toString().replace("-", "");
            json(admin.write("/api/admin/users", "POST", "{\"username\":\"" + username
                    + "\",\"password\":\"" + PASSWORD + "\"}"), 201);
            user.login(username);
            var response = user.send(user.request("/api/keys").header("Accept", "text/plain").GET());
            assertThat(response.statusCode()).isEqualTo(406);
            problem(response, 406, "NOT_ACCEPTABLE");
            assertThat(user.get("/api/auth/me").statusCode()).isEqualTo(200);
        }
    }

    // 网页挑战覆盖过滤器拒绝与登录失败，不接受客户端用 Bearer 绕过 Cookie 登录。
    @Test
    void webUnauthorizedResponsesAdvertiseOnlySessionChallenge() throws Exception {
        try (var browser = new Browser()) {
            for (String path : java.util.List.of("/api/auth/me", "/api/admin/users", "/api/keys")) {
                var response = browser.get(path);
                problem(response, 401, "AUTHENTICATION_REQUIRED");
                assertThat(response.headers().allValues("WWW-Authenticate")).containsExactly("Session realm=\"api-platform\"");
            }
            var rejectedLogin = browser.send(browser.request("/api/auth/login")
                    .header("Content-Type", "application/x-www-form-urlencoded").header("X-CSRF-TOKEN", browser.csrf())
                    .POST(HttpRequest.BodyPublishers.ofString("username=admin&password=wrong-password")));
            problem(rejectedLogin, 401, "INVALID_CREDENTIALS");
            assertThat(rejectedLogin.headers().allValues("WWW-Authenticate")).containsExactly("Session realm=\"api-platform\"");
            AuthDocumentation.document("login-session-challenge", rejectedLogin, browser.session(),
                    "username=admin&password=wrong-password", mapper);
            var bearer = browser.send(browser.request("/api/auth/me").header("Authorization", "Bearer fixture").GET());
            problem(bearer, 401, "AUTHENTICATION_REQUIRED");
            assertThat(bearer.headers().allValues("WWW-Authenticate")).containsExactly("Session realm=\"api-platform\"");
            browser.login("admin");
            assertThat(browser.get("/api/auth/me").headers().allValues("WWW-Authenticate")).isEmpty();
            assertThat(browser.write("/api/auth/me", "DELETE", "").headers().allValues("WWW-Authenticate")).isEmpty();
        }
    }

    // HEAD 保留只读状态、媒体类型及长度，OPTIONS 只声明能力而不执行写入。
    @Test
    void headAndOptionsDoNotCreateDraftsOrPublications() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var get = admin.get(DRAFTS);
            var head = admin.send(admin.request(DRAFTS).method("HEAD", HttpRequest.BodyPublishers.noBody()));
            assertThat(head.statusCode()).isEqualTo(get.statusCode());
            assertThat(head.body()).isEmpty();
            assertThat(head.headers().firstValue("Content-Type")).isEqualTo(get.headers().firstValue("Content-Type"));
            head.headers().firstValue("Content-Length").ifPresent(length ->
                    assertThat(length).isEqualTo(Integer.toString(get.body().getBytes(java.nio.charset.StandardCharsets.UTF_8).length)));
            var options = admin.send(admin.request(DRAFTS).method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
            assertThat(options.statusCode()).isEqualTo(200);
            assertThat(Arrays.asList(options.headers().firstValue("Allow").orElseThrow().split(",\\s*")))
                    .containsExactlyInAnyOrder("GET", "HEAD", "POST", "OPTIONS");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isZero();
        }
    }
}
