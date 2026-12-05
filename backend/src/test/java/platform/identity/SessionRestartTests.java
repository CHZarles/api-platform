package platform.identity;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class SessionRestartTests {

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    // 关闭第一个应用后，第二个应用须从同一数据库恢复身份与原截止时间。
    @Test
    void originalCookieRecoversSessionAfterRestartUntilOriginalDeadline() throws Exception {
        String cookie;
        JsonNode loginBody;
        try (var application = startApplication();
             var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build()) {
            ObjectMapper mapper = application.getBean(ObjectMapper.class);
            HttpResponse<String> csrf = client.send(HttpRequest.newBuilder(uri(application, "/api/auth/csrf"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(csrf.statusCode()).isEqualTo(200);
            JsonNode token = mapper.readTree(csrf.body());
            HttpResponse<String> login = client.send(HttpRequest.newBuilder(uri(application, "/api/auth/login"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header(token.get("headerName").asText(), token.get("token").asText())
                    .POST(HttpRequest.BodyPublishers.ofString("username=admin&password=test-admin-password")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(login.statusCode()).isEqualTo(200);
            cookie = login.headers().allValues("Set-Cookie").stream()
                    .filter(value -> value.startsWith("SESSION="))
                    .findFirst().orElseThrow().split(";", 2)[0];
            loginBody = mapper.readTree(login.body());
        }

        try (var restarted = startApplication(); var client = HttpClient.newHttpClient()) {
            ObjectMapper mapper = restarted.getBean(ObjectMapper.class);
            var clock = restarted.getBean(AuthApiTests.MutableClock.class);
            Instant deadline = Instant.parse(loginBody.get("expiresAt").asText());
            HttpRequest currentIdentity = HttpRequest.newBuilder(uri(restarted, "/api/auth/me"))
                    .header("Cookie", cookie).GET().build();

            clock.setInstant(deadline.minusMillis(1));
            HttpResponse<String> recovered = client.send(currentIdentity, HttpResponse.BodyHandlers.ofString());
            assertThat(recovered.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(recovered.body())).isEqualTo(loginBody);

            clock.setInstant(deadline);
            HttpResponse<String> expired = client.send(currentIdentity, HttpResponse.BodyHandlers.ofString());
            assertThat(expired.statusCode()).isEqualTo(401);
            assertThat(mapper.readTree(expired.body()).get("code").asText()).isEqualTo("SESSION_EXPIRED");
        }
    }

    // 为每次启动创建独立应用，并保留同一个 PostgreSQL 容器。
    private ConfigurableApplicationContext startApplication() {
        return new SpringApplicationBuilder(IdentityApplication.class, AuthApiTests.TestClockConfig.class)
                .registerShutdownHook(false)
                .run("--server.port=0", "--spring.datasource.url=" + postgres.getJdbcUrl(),
                        "--spring.datasource.username=" + postgres.getUsername(),
                        "--spring.datasource.password=" + postgres.getPassword(),
                        "--bootstrap.admin.username=admin", "--bootstrap.admin.password=test-admin-password",
                        "--identity.session.secure-cookie=false");
    }

    // 随机端口由当前应用实例提供。
    private URI uri(ConfigurableApplicationContext application, String path) {
        return URI.create("http://localhost:" + application.getEnvironment().getRequiredProperty("local.server.port") + path);
    }
}
