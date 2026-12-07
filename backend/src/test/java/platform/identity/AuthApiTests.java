package platform.identity;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import platform.identity.auth.PlatformUserDetailsService;
import platform.identity.config.SecurityConfig;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;

// 登录/身份/退出接口的契约测试。每步先写红测试，再实现。
@Testcontainers
@Import(SessionFault.Configuration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class AuthApiTests {

    private static final String UPGRADE_USER = "upgrade-user";
    private static final String UPGRADE_PASSWORD = "test-password-for-upgrade";
    private static final String ACCOUNT_FAULT_HEADER = "X-Test-Account-Fault";

    // 测试用的固定时间起点：2026-12-04 00:00:00 UTC。
    static final Instant TEST_NOW = Instant.parse("2026-12-04T00:00:00Z");

    // 让测试可以拨动时钟，验证固定 12 小时期限。
    @TestConfiguration
    static class TestClockConfig {
        @Bean
        @Primary
        MutableClock fixedClock() {
            return new MutableClock(TEST_NOW);
        }

        @Bean
        static BeanPostProcessor accountCreationFaults() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof ConfigurableTransactionManager manager) {
                        manager.addListener(new TransactionExecutionListener() {
                            @Override
                            public void beforeBegin(TransactionExecution transaction) {
                                if (hasAccountFault(transaction, "begin")) {
                                    throw new CannotCreateTransactionException("测试开户无法开启事务");
                                }
                            }

                            @Override
                            public void afterCommit(TransactionExecution transaction, Throwable failure) {
                                if (failure == null && hasAccountFault(transaction, "confirmation")) {
                                    throw new TransactionSystemException("测试开户提交结果未知");
                                }
                            }
                        });
                    }
                    return bean;
                }
            };
        }

        private static boolean hasAccountFault(TransactionExecution transaction, String fault) {
            return "account-creation".equals(transaction.getTransactionName())
                    && RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                    && fault.equals(attributes.getRequest().getHeader(ACCOUNT_FAULT_HEADER));
        }
    }

    // 可拨动时间的时钟：测试里改 instant，应用读到的“当前时间”就变。
    static final class MutableClock extends Clock {
        private volatile Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void setInstant(Instant instant) {
            this.instant = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    // 测试专用的 PostgreSQL 容器（Docker）。
    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    // 在应用启动前，把数据源和首个管理员配置指向测试环境。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("bootstrap.admin.username", () -> "admin");
        registry.add("bootstrap.admin.password", () -> "correct-horse-battery-staple");
    }

    // 测试时应用跑在随机端口上，这里读取那个端口号。
    @LocalServerPort
    int port;

    @Autowired
    SessionRepository sessionRepository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    PasswordEncoder passwordEncoder;

    @MockitoSpyBean
    PlatformUserDetailsService users;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    MutableClock clock;

    @Autowired
    CookieSerializer cookieSerializer;

    // HttpClient 带 Cookie 罐，模拟一个浏览器。
    HttpClient client;

    @BeforeEach
    void setUp() {
        clock.setInstant(TEST_NOW);
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        client = HttpClient.newBuilder().cookieHandler(cookies).build();
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    @Test
    void administratorCreatesUserWhoCanSignInIndependently() throws Exception {
        HttpResponse<String> adminLogin = login("admin", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(adminLogin.statusCode()).isEqualTo(200);
        HttpClient administrator = client;
        String body = "{\"username\":\"new-colleague\",\"password\":\"abcdefghijkl\"}";
        HttpResponse<String> created = createUser(body, csrfToken(getCsrf()));

        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode account = objectMapper.readTree(created.body());
        assertThat(account.size()).isEqualTo(3);
        assertThat(account.get("id").asText()).isNotBlank();
        assertThat(account.get("id").isString()).isTrue();
        assertThat(account.get("username").asText()).isEqualTo("new-colleague");
        assertThat(account.get("role").asText()).isEqualTo("USER");
        AuthDocumentation.documentJson("create-user", created, sessionCookieValue(adminLogin), body, objectMapper);

        client = freshClient();
        HttpResponse<String> colleagueLogin = login("new-colleague", "abcdefghijkl", csrfToken(getCsrf()));
        assertThat(colleagueLogin.statusCode()).isEqualTo(200);
        HttpResponse<String> identity = get("/api/auth/me");
        assertThat(identity.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(identity.body()).get("user")).isEqualTo(account);

        String unauthorizedBody = """
                {"username":"should-not-exist","password":"short"}
                """;
        HttpResponse<String> missingCsrf = createUser(unauthorizedBody, null);
        assertThat(missingCsrf.statusCode()).isEqualTo(403);
        assertThat(objectMapper.readTree(missingCsrf.body()).path("code").asText()).isEqualTo("CSRF_TOKEN_INVALID");
        HttpResponse<String> forbidden = createUser(unauthorizedBody, csrfToken(getCsrf()));
        assertThat(forbidden.statusCode()).isEqualTo(403);
        JsonNode denied = objectMapper.readTree(forbidden.body());
        assertThat(denied.path("code").asText()).isEqualTo("ADMIN_REQUIRED");
        assertThat(denied.path("message").asText()).isEqualTo("只有管理员可以创建账号，请联系管理员。");
        assertThat(denied.has("errors")).isFalse();
        AuthDocumentation.documentJson("create-user-forbidden", forbidden, sessionCookieValue(colleagueLogin),
                unauthorizedBody, objectMapper);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM platform_user WHERE username = ?",
                Long.class, "should-not-exist")).isZero();

        client = administrator;
        assertThat(objectMapper.readTree(get("/api/auth/me").body()).path("user").path("role").asText())
                .isEqualTo("ADMIN");
    }

    @Test
    void accountCreationRequiresAnAuthenticatedNonExpiredSession() throws Exception {
        HttpClient administrator = client;
        client = freshClient();
        HttpResponse<String> anonymous = createUser(
                "{\"username\":\"anonymous-attempt\",\"password\":\"abcdefghijkl\"}", null);
        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(objectMapper.readTree(anonymous.body()).path("code").asText())
                .isEqualTo("AUTHENTICATION_REQUIRED");
        assertThat(userCount("anonymous-attempt")).isZero();

        client = administrator;
        HttpResponse<String> login = login("admin", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(login.statusCode()).isEqualTo(200);
        String csrf = csrfToken(getCsrf());
        clock.setInstant(TEST_NOW.plus(Duration.ofHours(12)));
        HttpResponse<String> expired = createUser(
                "{\"username\":\"expired-attempt\",\"password\":\"abcdefghijkl\"}", csrf);
        assertThat(expired.statusCode()).isEqualTo(401);
        assertThat(objectMapper.readTree(expired.body()).path("code").asText()).isEqualTo("SESSION_EXPIRED");
        assertThat(userCount("expired-attempt")).isZero();
    }

    @Test
    void accountCreationRejectsDuplicateUsername() throws Exception {
        HttpResponse<String> login = login("admin", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(login.statusCode()).isEqualTo(200);
        String csrf = csrfToken(getCsrf());
        String body = "{\"username\":\"duplicate-colleague\",\"password\":\"zyxwvutsrqpo\"}";
        HttpRequest request = createUserRequest(body, csrf, "application/json");
        var first = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        var second = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> firstResponse = first.get(10, TimeUnit.SECONDS);
        HttpResponse<String> secondResponse = second.get(10, TimeUnit.SECONDS);
        assertThat(List.of(firstResponse.statusCode(), secondResponse.statusCode())).containsExactlyInAnyOrder(201, 409);
        HttpResponse<String> duplicate = firstResponse.statusCode() == 409 ? firstResponse : secondResponse;
        assertThat(duplicate.statusCode()).isEqualTo(409);
        JsonNode error = objectMapper.readTree(duplicate.body());
        assertThat(error.path("code").asText()).isEqualTo("USERNAME_ALREADY_EXISTS");
        assertThat(error.path("message").asText()).isEqualTo("用户名已存在");
        assertThat(error.path("errors").path(0).path("field").asText()).isEqualTo("username");
        assertThat(error.path("errors").path(0).path("code").asText()).isEqualTo("ALREADY_EXISTS");
        assertThat(userCount("duplicate-colleague")).isEqualTo(1);
        AuthDocumentation.documentJson("create-user-conflict", duplicate, sessionCookieValue(login), body, objectMapper);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void accountCreationTreatsTransactionStartFailureAsConfirmedRollback(CapturedOutput output) throws Exception {
        HttpResponse<String> login = login("admin", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(login.statusCode()).isEqualTo(200);
        String csrf = csrfToken(getCsrf());
        String body = "{\"username\":\"transaction-start-failure\",\"password\":\"abcdefghijkl\"}";
        HttpResponse<String> response = createUserWithFault(body, csrf, "begin");
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(objectMapper.readTree(response.body()).path("code").asText()).isEqualTo("ACCOUNT_CREATE_FAILED");
        assertThat(objectMapper.readTree(response.body()).path("message").asText())
                .isEqualTo("本次开户未完成，请稍后重试。");
        assertAccountFailureLog(output, response, "ACCOUNT_CREATE_FAILED", "CannotCreateTransactionException");
        assertThat(userCount("transaction-start-failure")).isZero();
        AuthDocumentation.documentJson("create-user-failed", response, sessionCookieValue(login), body, objectMapper);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void accountCreationReportsUnknownOutcomeWhenCommitConfirmationIsLost(CapturedOutput output) throws Exception {
        HttpResponse<String> login = login("admin", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(login.statusCode()).isEqualTo(200);
        String csrf = csrfToken(getCsrf());
        String body = "{\"username\":\"outcome-unknown\",\"password\":\"abcdefghijkl\"}";
        HttpResponse<String> response = createUserWithFault(body, csrf, "confirmation");
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(objectMapper.readTree(response.body()).path("code").asText())
                .isEqualTo("ACCOUNT_CREATE_OUTCOME_UNKNOWN");
        assertThat(objectMapper.readTree(response.body()).path("message").asText())
                .isEqualTo("暂时无法确认开户结果，请先核对原账号。");
        assertAccountFailureLog(output, response, "ACCOUNT_CREATE_OUTCOME_UNKNOWN", "TransactionSystemException");
        assertThat(userCount("outcome-unknown")).isEqualTo(1);
        AuthDocumentation.documentJson("create-user-outcome-unknown", response, sessionCookieValue(login), body,
                objectMapper);
    }

    @Test
    void accountCreationValidatesRequestShapeAndFields() throws Exception {
        assertThat(login("admin", "correct-horse-battery-staple", csrfToken(getCsrf())).statusCode()).isEqualTo(200);
        String csrf = csrfToken(getCsrf());

        HttpResponse<String> unsupported = createUser("{}", csrf, "text/plain");
        assertThat(unsupported.statusCode()).isEqualTo(415);
        assertThat(objectMapper.readTree(unsupported.body()).path("code").asText()).isEqualTo("UNSUPPORTED_MEDIA_TYPE");

        HttpResponse<String> array = createUser("[]", csrf);
        assertThat(array.statusCode()).isEqualTo(400);
        assertThat(objectMapper.readTree(array.body()).path("code").asText()).isEqualTo("INVALID_REQUEST");

        HttpResponse<String> malformed = createUser("{", csrf);
        assertThat(malformed.statusCode()).isEqualTo(400);
        assertThat(objectMapper.readTree(malformed.body()).path("code").asText()).isEqualTo("INVALID_REQUEST");
        HttpResponse<String> empty = createUser("", csrf);
        assertThat(empty.statusCode()).isEqualTo(400);
        assertThat(objectMapper.readTree(empty.body()).path("message").asText()).isEqualTo("请求格式有误，请检查提交内容。");
        HttpResponse<String> jsonNull = createUser("null", csrf);
        assertThat(jsonNull.statusCode()).isEqualTo(400);
        assertThat(objectMapper.readTree(jsonNull.body()).path("message").asText()).isEqualTo("请求正文应为 JSON 对象。");

        HttpResponse<String> duplicate = createUser(
                "{\"username\":\"first\",\"password\":\"abcdefghijkl\",\"username\":\"second\"}", csrf);
        assertThat(duplicate.statusCode()).isEqualTo(400);
        assertThat(objectMapper.readTree(duplicate.body()).path("code").asText()).isEqualTo("INVALID_REQUEST");

        HttpResponse<String> unexpected = createUser(
                "{\"username\":\"role-user\",\"password\":\"abcdefghijkl\",\"role\":\"USER\",\"role\":\"ADMIN\"}", csrf);
        assertThat(unexpected.statusCode()).isEqualTo(400);
        JsonNode unexpectedError = objectMapper.readTree(unexpected.body());
        assertThat(unexpectedError.path("code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(unexpectedError.path("errors").path(0).path("field").asText()).isEqualTo("role");
        assertThat(unexpectedError.path("errors").path(0).path("code").asText()).isEqualTo("UNEXPECTED_FIELD");

        HttpResponse<String> missing = createUser("{}", csrf);
        assertThat(missing.statusCode()).isEqualTo(400);
        JsonNode missingFields = objectMapper.readTree(missing.body()).path("errors");
        assertThat(missingFields.size()).isEqualTo(2);
        assertThat(missingFields.path(0).path("field").asText()).isEqualTo("username");
        assertThat(missingFields.path(1).path("field").asText()).isEqualTo("password");

        HttpResponse<String> tooLong = createUser(
                "{\"username\":\"%s\",\"password\":\"abcdefghijkl\"}".formatted("a".repeat(65)), csrf);
        assertThat(tooLong.statusCode()).isEqualTo(400);
        JsonNode tooLongError = objectMapper.readTree(tooLong.body());
        assertThat(tooLongError.path("errors").path(0).path("field").asText()).isEqualTo("username");
        assertThat(tooLongError.path("errors").path(0).path("code").asText()).isEqualTo("TOO_LONG");
        assertThat(userCount("role-user")).isZero();
        assertThat(userCount("a".repeat(65))).isZero();
    }

    @Test
    void accountCreationRejectsShortPasswordsAndDuplicateFields() throws Exception {
        HttpResponse<String> login = login("admin", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(login.statusCode()).isEqualTo(200);
        String csrf = csrfToken(getCsrf());
        String elevenCodePoints = "😀".repeat(11);
        String body = """
                {"username":"invalid-colleague","password":"%s"}
                """.formatted(elevenCodePoints);
        HttpResponse<String> shortPassword = createUser(body, csrf);
        assertThat(shortPassword.statusCode()).isEqualTo(400);
        JsonNode error = objectMapper.readTree(shortPassword.body());
        assertThat(error.path("code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(error.path("errors").path(0).path("field").asText()).isEqualTo("password");
        assertThat(error.path("errors").path(0).path("code").asText()).isEqualTo("TOO_SHORT");
        AuthDocumentation.documentJson("create-user-invalid", shortPassword, sessionCookieValue(login), body, objectMapper);
        HttpResponse<String> duplicate = createUser("""
                {"username":"invalid-colleague","password":"abcdefghijkl","password":"abcdefghijkl"}
                """, csrf);
        assertThat(duplicate.statusCode()).isEqualTo(400);
        assertThat(objectMapper.readTree(duplicate.body()).path("code").asText()).isEqualTo("INVALID_REQUEST");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM platform_user WHERE username = ?",
                Long.class, "invalid-colleague")).isZero();
    }

    @Test
    void accountCreationPreservesValidUsernamesAndRejectsInvalidOnes() throws Exception {
        assertThat(login("admin", "correct-horse-battery-staple", csrfToken(getCsrf())).statusCode()).isEqualTo(200);
        String csrf = csrfToken(getCsrf());
        for (String username : List.of("A", "a", "alice bob", "😀".repeat(64))) {
            String body = objectMapper.createObjectNode().put("username", username)
                    .put("password", "abcdefghijkl").toString();
            HttpResponse<String> response = createUser(body, csrf);
            assertThat(response.statusCode()).isEqualTo(201);
            assertThat(objectMapper.readTree(response.body()).path("username").asText()).isEqualTo(username);
        }
        for (String username : List.of("", "\u00a0alice", "alice\u00a0", "alice\tbob")) {
            String body = objectMapper.createObjectNode().put("username", username)
                    .put("password", "abcdefghijkl").toString();
            HttpResponse<String> response = createUser(body, csrf);
            assertThat(response.statusCode()).isEqualTo(400);
            JsonNode error = objectMapper.readTree(response.body()).path("errors").path(0);
            assertThat(error.path("field").asText()).isEqualTo("username");
            assertThat(error.path("code").asText()).isEqualTo(username.isEmpty() ? "TOO_SHORT" : "INVALID_FORMAT");
        }
    }

    private HttpResponse<String> createUser(String body, String csrf) throws Exception {
        return createUser(body, csrf, "application/json");
    }

    private HttpResponse<String> createUser(String body, String csrf, String contentType) throws Exception {
        return client.send(createUserRequest(body, csrf, contentType), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest createUserRequest(String body, String csrf, String contentType) {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri("/api/admin/users"))
                .header("Content-Type", contentType).POST(HttpRequest.BodyPublishers.ofString(body));
        if (csrf != null) {
            request.header("X-CSRF-TOKEN", csrf);
        }
        return request.build();
    }

    private long userCount(String username) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM platform_user WHERE username = ?",
                Long.class, username);
    }

    private HttpResponse<String> createUserWithFault(String body, String csrf, String fault) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(createUserRequest(body, csrf, "application/json"),
                (name, value) -> true).header(ACCOUNT_FAULT_HEADER, fault).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void assertAccountFailureLog(CapturedOutput output, HttpResponse<String> response,
                                         String event, String exceptionType) throws Exception {
        String requestId = objectMapper.readTree(response.body()).path("request_id").asText();
        assertThat(output.getAll().lines().filter(line -> line.contains(event)).toList())
                .singleElement().satisfies(line -> assertThat(line)
                        .contains("request_id=" + requestId, "route=/api/admin/users", "status=503", "duration_ms=",
                                "exception_type=" + exceptionType)
                        .doesNotContain("abcdefghijkl"));
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri(path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getCsrf() throws Exception {
        return get("/api/auth/csrf");
    }

    private String csrfToken(HttpResponse<String> csrfResponse) throws Exception {
        return objectMapper.readTree(csrfResponse.body()).get("token").asText();
    }

    private String sessionCookieValue(HttpResponse<String> response) {
        for (String value : response.headers().allValues("set-cookie")) {
            if (value.startsWith("SESSION=")) {
                return value.substring("SESSION=".length(), value.indexOf(';'));
            }
        }
        return null;
    }

    private HttpResponse<String> login(String username, String password, String csrfToken) throws Exception {
        return postLogin(loginForm(username, password), "application/x-www-form-urlencoded", csrfToken);
    }

    private String loginForm(String username, String password) {
        return "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
    }

    private HttpResponse<String> postLogin(String body, String contentType, String csrfToken) throws Exception {
        return client.send(loginRequest(body, contentType, csrfToken).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder loginRequest(String body, String contentType, String csrfToken) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri("/api/auth/login"))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        if (csrfToken != null) {
            builder.header("X-CSRF-TOKEN", csrfToken);
        }
        return builder;
    }

    private HttpResponse<String> post(String path, String csrfToken) throws Exception {
        return client.send(postRequest(path, csrfToken).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder postRequest(String path, String csrfToken) {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).POST(HttpRequest.BodyPublishers.noBody());
        if (csrfToken != null) {
            request.header("X-CSRF-TOKEN", csrfToken);
        }
        return request;
    }

    private HttpClient freshClient() {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        return HttpClient.newBuilder().cookieHandler(cookies).build();
    }

    private String seedOldPasswordHash() {
        String oldHash = new Argon2PasswordEncoder(16, 32, 1, 1024, 1).encode(UPGRADE_PASSWORD);
        jdbcTemplate.update("""
                INSERT INTO platform_user (username, password_hash, role) VALUES (?, ?, 'USER')
                ON CONFLICT (username) DO UPDATE SET password_hash = EXCLUDED.password_hash
                """, UPGRADE_USER, oldHash);
        return oldHash;
    }

    private String storedPasswordHash() {
        return storedPasswordHashFor(UPGRADE_USER);
    }

    private String storedPasswordHashFor(String username) {
        return jdbcTemplate.queryForObject("SELECT password_hash FROM platform_user WHERE username = ?",
                String.class, username);
    }

    @Test
    void loginUpgradesOldPasswordHashBeforeEstablishingSession() throws Exception {
        String oldHash = seedOldPasswordHash();

        HttpResponse<String> response = login(UPGRADE_USER, UPGRADE_PASSWORD, csrfToken(getCsrf()));

        assertThat(response.statusCode()).isEqualTo(200);
        String upgradedHash = storedPasswordHash();
        assertThat(upgradedHash).isNotEqualTo(oldHash).contains("m=19456,t=2,p=1");
        assertThat(passwordEncoder.matches(UPGRADE_PASSWORD, upgradedHash)).isTrue();
        assertThat(get("/api/auth/me").statusCode()).isEqualTo(200);
    }

    @Test
    void loginDoesNotRewriteCurrentHash() throws Exception {
        String currentHash = storedPasswordHashFor("admin");

        assertThat(login("admin", "correct-horse-battery-staple", csrfToken(getCsrf())).statusCode()).isEqualTo(200);
        assertThat(storedPasswordHashFor("admin")).isEqualTo(currentHash);
    }

    @Test
    void wrongPasswordDoesNotUpgradeHash() throws Exception {
        String oldHash = seedOldPasswordHash();

        HttpResponse<String> response = login(UPGRADE_USER, "wrong-password", csrfToken(getCsrf()));

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(objectMapper.readTree(response.body()).get("code").asText()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(storedPasswordHash()).isEqualTo(oldHash);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void failedPasswordHashUpdateDoesNotCreateSessionAndCanBeRetried(CapturedOutput output) throws Exception {
        String oldHash = seedOldPasswordHash();
        jdbcTemplate.execute("""
                ALTER TABLE platform_user ADD CONSTRAINT reject_upgrade
                CHECK (username <> 'upgrade-user') NOT VALID
                """);
        try {
            HttpResponse<String> response = login(UPGRADE_USER, UPGRADE_PASSWORD, csrfToken(getCsrf()));

            assertThat(response.statusCode()).isEqualTo(503);
            JsonNode error = objectMapper.readTree(response.body());
            assertThat(error.get("code").asText()).isEqualTo("CREDENTIAL_UPDATE_FAILED");
            String requestId = response.headers().firstValue("X-Request-ID").orElseThrow();
            assertThat(error.get("request_id").asText()).isEqualTo(requestId);
            assertThat(output.getAll().lines().filter(line -> line.contains("CREDENTIAL_UPDATE_FAILED")).toList())
                    .singleElement().satisfies(line -> assertThat(line).contains("request_id=" + requestId));
            assertThat(response.body()).doesNotContain(oldHash, UPGRADE_PASSWORD);
            assertThat(output.getAll()).doesNotContain(oldHash, UPGRADE_PASSWORD, "$argon2id$");
            assertThat(storedPasswordHash()).isEqualTo(oldHash);
            HttpResponse<String> identity = get("/api/auth/me");
            assertThat(identity.statusCode()).isEqualTo(401);
            assertThat(objectMapper.readTree(identity.body()).get("code").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
        } finally {
            jdbcTemplate.execute("ALTER TABLE platform_user DROP CONSTRAINT reject_upgrade");
        }
        assertThat(login(UPGRADE_USER, UPGRADE_PASSWORD, csrfToken(getCsrf())).statusCode()).isEqualTo(200);
        assertThat(storedPasswordHash()).isNotEqualTo(oldHash);
    }

    @ParameterizedTest
    @CsvSource({"test-password-for-upgrade, 200", "different-password-after-change, 401"})
    void loginRechecksConcurrentPasswordHashUpdate(String concurrentPassword, int expectedStatus) throws Exception {
        seedOldPasswordHash();
        String concurrentHash = passwordEncoder.encode(concurrentPassword);
        saveConcurrentHashBeforeUpgrade(concurrentHash);

        HttpResponse<String> response = login(UPGRADE_USER, UPGRADE_PASSWORD, csrfToken(getCsrf()));

        assertThat(response.statusCode()).isEqualTo(expectedStatus);
        assertThat(storedPasswordHash()).isEqualTo(concurrentHash);
        assertThat(get("/api/auth/me").statusCode()).isEqualTo(expectedStatus);
        if (expectedStatus == 401) {
            assertThat(objectMapper.readTree(response.body()).get("code").asText()).isEqualTo("INVALID_CREDENTIALS");
        }
    }

    @Test
    void failedCredentialRereadAfterConcurrentUpgradeLeavesClientUnauthenticated() throws Exception {
        seedOldPasswordHash();
        String concurrentHash = passwordEncoder.encode(UPGRADE_PASSWORD);
        saveConcurrentHashBeforeUpgrade(concurrentHash);
        doCallRealMethod().doThrow(new CannotCreateTransactionException("test read transaction unavailable"))
                .when(users).loadUserByUsername(UPGRADE_USER);

        HttpResponse<String> response = login(UPGRADE_USER, UPGRADE_PASSWORD, csrfToken(getCsrf()));

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(objectMapper.readTree(response.body()).get("code").asText()).isEqualTo("CREDENTIAL_READ_FAILED");
        assertThat(storedPasswordHash()).isEqualTo(concurrentHash);
        HttpResponse<String> identity = get("/api/auth/me");
        assertThat(identity.statusCode()).isEqualTo(401);
        assertThat(objectMapper.readTree(identity.body()).get("code").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
    }

    private void saveConcurrentHashBeforeUpgrade(String concurrentHash) {
        doAnswer(invocation -> {
            jdbcTemplate.update("UPDATE platform_user SET password_hash = ? WHERE username = ?",
                    concurrentHash, UPGRADE_USER);
            return invocation.callRealMethod();
        }).when(passwordEncoder).encode(UPGRADE_PASSWORD);
    }

    // A 步：会话表已建好，一次匿名会话能写入并读回。
    @Test
    void anonymousSessionRoundTripsThroughJdbcRepository() {
        Session session = sessionRepository.createSession();
        session.setAttribute("probe", "ok");
        sessionRepository.save(session);

        Session loaded = sessionRepository.findById(session.getId());
        assertThat(loaded).isNotNull();
        assertThat(loaded.<String>getAttribute("probe")).isEqualTo("ok");
    }

    // B 步：GET /api/auth/csrf 返回令牌、头名和公共响应头。
    @Test
    void csrfEndpointReturnsTokenHeaderNameAndCommonHeaders() throws Exception {
        HttpResponse<String> response = get("/api/auth/csrf");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(response.headers().firstValue("X-Request-ID")).isPresent();

        JsonNode body = objectMapper.readTree(response.body());
        assertThat(body.get("headerName").asText()).isEqualTo("X-CSRF-TOKEN");
        assertThat(body.get("token").asText()).isNotBlank();

        // 响应必须下发一个会话 Cookie，路径为 /api。
        List<String> setCookies = response.headers().allValues("set-cookie");
        assertThat(setCookies).anySatisfy(value -> assertThat(value)
                .contains("Path=/api", "HttpOnly").doesNotContain("Max-Age=", "Expires=", "; Secure"));
        AuthDocumentation.document("csrf", response, null, "", objectMapper);
    }

    // C 步：登录成功返回身份、到期时间，并轮换会话 ID。
    @Test
    void loginReturnsIdentityExpiryAndRotatesSession() throws Exception {
        HttpResponse<String> csrfResponse = getCsrf();
        String anonymousSession = sessionCookieValue(csrfResponse);

        String form = loginForm("admin", "correct-horse-battery-staple");
        HttpResponse<String> response = postLogin(form, "application/x-www-form-urlencoded", csrfToken(csrfResponse));

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(response.body());
        assertThat(body.get("user").get("id").asText()).isNotBlank();
        assertThat(body.get("user").get("username").asText()).isEqualTo("admin");
        assertThat(body.get("user").get("role").asText()).isEqualTo("ADMIN");
        assertThat(body.get("expiresAt").asText()).isEqualTo("2026-12-04T12:00:00Z");

        String authenticatedSession = sessionCookieValue(response);
        assertThat(authenticatedSession).isNotNull();
        assertThat(authenticatedSession).isNotEqualTo(anonymousSession);
        assertThat(response.headers().allValues("set-cookie")).anySatisfy(value -> assertThat(value)
                .startsWith("SESSION=").contains("Max-Age=43200;", "Expires=", "Path=/api", "HttpOnly")
                .doesNotContain("; Secure"));
        AuthDocumentation.document("login", response, anonymousSession, form, objectMapper);
    }

    // HTTPS 下重新签发时，Cookie 只保留原截止时间前的剩余整秒。
    @Test
    void reissuedSecureCookieUsesRemainingSessionLifetime() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSecure(true);
        request.getSession().setAttribute("expiresAt", TEST_NOW.plus(Duration.ofHours(12)));
        clock.setInstant(TEST_NOW.plus(Duration.ofHours(6)).plusMillis(250));
        MockHttpServletResponse response = new MockHttpServletResponse();

        cookieSerializer.writeCookieValue(new CookieSerializer.CookieValue(request, response, "session-id"));

        assertThat(response.getHeader("Set-Cookie")).startsWith("SESSION=")
                .contains("Max-Age=21599;", "Expires=", "Path=/api", "HttpOnly", "; Secure");
    }

    // TLS 由代理终止时，强制 Secure 也适用于后端收到的 HTTP 请求和退出清除。
    @Test
    void configuredSecureCookieAlsoAppliesBehindTlsProxy() {
        CookieSerializer secureSerializer = new SecurityConfig().cookieSerializer(clock, true);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.getSession().setAttribute("expiresAt", TEST_NOW.plus(Duration.ofHours(12)));
        MockHttpServletResponse response = new MockHttpServletResponse();

        secureSerializer.writeCookieValue(new CookieSerializer.CookieValue(request, response, "session-id"));
        secureSerializer.writeCookieValue(new CookieSerializer.CookieValue(request, response, ""));

        assertThat(response.getHeaders("Set-Cookie")).satisfiesExactly(
                value -> assertThat(value).contains("Max-Age=43200;", "Path=/api", "; Secure"),
                value -> assertThat(value).startsWith("SESSION=;").contains("Max-Age=0;", "Path=/api", "; Secure"));
    }

    // 模拟会话存储失败，验证原 Cookie 在存储恢复后仍无法读取认证身份。
    @Test
    void loginReturnsServiceUnavailableWhenSessionCannotBeSaved() throws Exception {
        HttpResponse<String> csrfResponse = getCsrf();
        HttpRequest request = SessionFault.SAVE.mark(loginRequest(loginForm("admin", "correct-horse-battery-staple"),
                "application/x-www-form-urlencoded", csrfToken(csrfResponse)));

        HttpResponse<String> loginResponse = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(loginResponse.statusCode()).isEqualTo(503);
        assertThat(objectMapper.readTree(loginResponse.body()).get("code").asText()).isEqualTo("SESSION_SAVE_FAILED");
        assertThat(get("/api/auth/me").statusCode()).isEqualTo(401);
        HttpResponse<String> originalSession = freshClient().send(
                HttpRequest.newBuilder(uri("/api/auth/me"))
                        .header("Cookie", "SESSION=" + sessionCookieValue(csrfResponse)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(originalSession.statusCode()).isEqualTo(401);
    }

    // D 步：已登录时 GET /api/auth/me 返回同一身份结构和到期时间。
    @Test
    void meReturnsIdentityForAuthenticatedSession() throws Exception {
        HttpResponse<String> csrfResponse = getCsrf();
        HttpResponse<String> loginResponse = login("admin", "correct-horse-battery-staple", csrfToken(csrfResponse));
        assertThat(loginResponse.statusCode()).isEqualTo(200);

        HttpResponse<String> meResponse = get("/api/auth/me");
        assertThat(meResponse.statusCode()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(meResponse.body());
        assertThat(body.get("user").get("username").asText()).isEqualTo("admin");
        assertThat(body.get("user").get("role").asText()).isEqualTo("ADMIN");
        assertThat(body.get("expiresAt").asText()).isEqualTo("2026-12-04T12:00:00Z");
        AuthDocumentation.document("me", meResponse, sessionCookieValue(loginResponse), "", objectMapper);
    }

    // D 步：匿名访问 /api/auth/me 返回 401 AUTHENTICATION_REQUIRED。
    @Test
    void meReturnsAuthenticationRequiredWhenAnonymous() throws Exception {
        HttpResponse<String> response = freshClient().send(
                HttpRequest.newBuilder(uri("/api/auth/me")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(401);
        JsonNode body = objectMapper.readTree(response.body());
        assertThat(body.get("code").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
        assertThat(body.get("message").asText()).isEqualTo("请先登录。");
        AuthDocumentation.document("me-anonymous", response, null, "", objectMapper);
    }

    // 模拟旧会话的截止时间缺失或类型错误，验证接口拒绝请求并撤销原会话。
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "2026-12-04T12:00:00Z")
    void meRevokesSessionWithInvalidDeadline(String invalidDeadline) throws Exception {
        HttpResponse<String> loginResponse = login("admin", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(loginResponse.statusCode()).isEqualTo(200);
        String sessionId = new String(Base64.getDecoder().decode(sessionCookieValue(loginResponse)),
                StandardCharsets.UTF_8);
        Session session = sessionRepository.findById(sessionId);
        assertThat(session).isNotNull();
        session.setAttribute("expiresAt", invalidDeadline);
        sessionRepository.save(session);

        HttpResponse<String> response = get("/api/auth/me");

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(objectMapper.readTree(response.body()).get("code").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
        assertThat(response.headers().allValues("set-cookie")).anySatisfy(value -> assertThat(value)
                .startsWith("SESSION=;").contains("Max-Age=0;", "Path=/api"));
        assertThat(sessionRepository.findById(sessionId)).isNull();
    }

    // 模拟数据库中的旧认证数据已无法读取，验证只撤销受影响的会话。
    @Test
    void meRevokesSessionWithUnreadableAuthentication() throws Exception {
        HttpResponse<String> loginResponse = login("admin", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(loginResponse.statusCode()).isEqualTo(200);
        String oldCookie = sessionCookieValue(loginResponse);
        String sessionId = new String(Base64.getDecoder().decode(oldCookie), StandardCharsets.UTF_8);

        client = freshClient();
        HttpResponse<String> otherLogin = login("admin", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(otherLogin.statusCode()).isEqualTo(200);
        assertThat(sessionCookieValue(otherLogin)).isNotEqualTo(oldCookie);

        assertThat(jdbcTemplate.update("""
                UPDATE SPRING_SESSION_ATTRIBUTES SET ATTRIBUTE_BYTES = ?
                WHERE SESSION_PRIMARY_ID = (SELECT PRIMARY_ID FROM SPRING_SESSION WHERE SESSION_ID = ?)
                  AND ATTRIBUTE_NAME = ?
                """, new byte[0], sessionId,
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY)).isEqualTo(1);

        HttpRequest oldSessionRequest = HttpRequest.newBuilder(uri("/api/auth/me"))
                .header("Cookie", "SESSION=" + oldCookie).GET().build();
        HttpClient oldClient = freshClient();
        HttpResponse<String> response = oldClient.send(oldSessionRequest, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(objectMapper.readTree(response.body()).get("code").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
        assertThat(response.headers().allValues("set-cookie")).anySatisfy(value -> assertThat(value)
                .startsWith("SESSION=;").contains("Max-Age=0;", "Path=/api"));
        assertThat(sessionRepository.findById(sessionId)).isNull();
        assertThat(oldClient.send(oldSessionRequest, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
        assertThat(get("/api/auth/me").statusCode()).isEqualTo(200);

        client = oldClient;
        assertThat(login("admin", "correct-horse-battery-staple", csrfToken(getCsrf())).statusCode()).isEqualTo(200);
        assertThat(get("/api/auth/me").statusCode()).isEqualTo(200);
    }

    // 模拟一次存储读取失败，验证客户端能用原 Cookie 恢复同一会话。
    @ParameterizedTest
    @ExtendWith(OutputCaptureExtension.class)
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void sessionReadFailurePreservesSession(boolean logout, boolean transactionFailure, CapturedOutput output)
            throws Exception {
        SessionFault fault = transactionFailure ? SessionFault.READ_TRANSACTION : SessionFault.READ;
        RuntimeException failure = fault.exception();
        HttpResponse<String> loginResponse = login("admin", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(loginResponse.statusCode()).isEqualTo(200);
        String cookie = sessionCookieValue(loginResponse);
        HttpRequest.Builder request = logout ? postRequest("/api/auth/logout", csrfToken(getCsrf()))
                : HttpRequest.newBuilder(uri("/api/auth/me")).GET();

        HttpResponse<String> response = client.send(fault.mark(request), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(503);
        JsonNode error = objectMapper.readTree(response.body());
        assertThat(error.get("code").asText()).isEqualTo("SESSION_READ_FAILED");
        assertThat(error.get("message").asText()).isEqualTo("暂时无法读取登录状态，请重试。");
        String requestId = error.get("request_id").asText();
        assertThat(requestId).isEqualTo(response.headers().firstValue("X-Request-ID").orElseThrow());
        assertThat(output.getAll().lines().filter(line -> line.contains("SESSION_READ_FAILED")).toList())
                .singleElement().satisfies(line -> assertThat(line)
                        .contains("request_id=" + requestId, "exception_type=" + failure.getClass().getSimpleName())
                        .doesNotContain(failure.getMessage(), cookie));
        assertThat(response.headers().allValues("Set-Cookie")).isEmpty();

        HttpResponse<String> recovered = freshClient().send(
                HttpRequest.newBuilder(uri("/api/auth/me")).header("Cookie", "SESSION=" + cookie).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(recovered.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(recovered.body())).isEqualTo(objectMapper.readTree(loginResponse.body()));
    }

    // D 步：退出返回 204、清除会话 Cookie，之后 /api/auth/me 变为匿名。
    @Test
    void logoutRevokesSessionAndClearsCookie() throws Exception {
        HttpResponse<String> csrfResponse = getCsrf();
        HttpResponse<String> loginResponse = login("admin", "correct-horse-battery-staple", csrfToken(csrfResponse));
        assertThat(loginResponse.statusCode()).isEqualTo(200);

        HttpClient firstClient = client;
        client = freshClient();
        assertThat(login("admin", "correct-horse-battery-staple", csrfToken(getCsrf())).statusCode()).isEqualTo(200);
        HttpClient otherClient = client;
        client = firstClient;

        // 登录后会话已轮换，需要重新取一个属于当前会话的 CSRF 令牌。
        String authenticatedCsrf = csrfToken(getCsrf());
        HttpResponse<String> logoutResponse = post("/api/auth/logout", authenticatedCsrf);

        assertThat(logoutResponse.statusCode()).isEqualTo(204);
        List<String> setCookies = logoutResponse.headers().allValues("set-cookie");
        assertThat(setCookies).anySatisfy(value -> assertThat(value)
                .startsWith("SESSION=;").contains("Max-Age=0;", "Path=/api", "HttpOnly"));

        HttpResponse<String> meResponse = get("/api/auth/me");
        assertThat(meResponse.statusCode()).isEqualTo(401);
        assertThat(objectMapper.readTree(meResponse.body()).get("code").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
        client = otherClient;
        assertThat(get("/api/auth/me").statusCode()).isEqualTo(200);
        AuthDocumentation.document("logout", logoutResponse, sessionCookieValue(loginResponse), "", objectMapper);
    }

    // 分别模拟删除失败和删除后丢失确认，两者都要保留原 Cookie。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void logoutPreservesCookieWhenRevocationIsUnconfirmed(boolean deleted) throws Exception {
        HttpResponse<String> loginResponse = login("admin", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(loginResponse.statusCode()).isEqualTo(200);
        String cookie = sessionCookieValue(loginResponse);
        String csrf = csrfToken(getCsrf());

        SessionFault fault = deleted ? SessionFault.DELETE_CONFIRMATION : SessionFault.DELETE;
        HttpResponse<String> failed = client.send(fault.mark(postRequest("/api/auth/logout", csrf)),
                HttpResponse.BodyHandlers.ofString());
        assertThat(failed.statusCode()).isEqualTo(503);
        assertThat(objectMapper.readTree(failed.body()).get("code").asText()).isEqualTo("SESSION_REVOCATION_FAILED");
        assertThat(failed.headers().allValues("Set-Cookie")).isEmpty();

        if (deleted) {
            HttpResponse<String> retry = post("/api/auth/logout", csrf);
            assertThat(retry.statusCode()).isEqualTo(401);
            assertThat(objectMapper.readTree(retry.body()).get("code").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
        } else {
            assertThat(get("/api/auth/me").statusCode()).isEqualTo(200);
            HttpResponse<String> retry = post("/api/auth/logout", csrf);
            assertThat(retry.statusCode()).isEqualTo(204);
            assertThat(retry.headers().allValues("Set-Cookie")).anySatisfy(value -> assertThat(value)
                    .startsWith("SESSION=;").contains("Max-Age=0;", "Path=/api"));
        }

        HttpResponse<String> revoked = freshClient().send(HttpRequest.newBuilder(uri("/api/auth/me"))
                .header("Cookie", "SESSION=" + cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(revoked.statusCode()).isEqualTo(401);
    }

    // 匿名退出先返回未登录，即使没有 CSRF 令牌。
    @Test
    void logoutRequiresAuthenticationBeforeCsrf() throws Exception {
        HttpResponse<String> response = post("/api/auth/logout", null);
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(objectMapper.readTree(response.body()).get("code").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
    }

    // 同一个会话到期前缺少令牌返回 403，到期后无论是否携带令牌都返回 401。
    @Test
    void logoutChecksAbsoluteDeadlineBeforeCsrf() throws Exception {
        HttpResponse<String> loginResponse = login("admin", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(loginResponse.statusCode()).isEqualTo(200);
        String authenticatedCsrf = csrfToken(getCsrf());
        Instant deadline = TEST_NOW.plus(Duration.ofHours(12));

        clock.setInstant(deadline.minusMillis(1));
        HttpResponse<String> missingCsrf = post("/api/auth/logout", null);
        assertThat(missingCsrf.statusCode()).isEqualTo(403);
        assertThat(objectMapper.readTree(missingCsrf.body()).get("code").asText()).isEqualTo("CSRF_TOKEN_INVALID");

        clock.setInstant(deadline);
        HttpResponse<String> expiredWithoutCsrf = post("/api/auth/logout", null);
        assertThat(expiredWithoutCsrf.statusCode()).isEqualTo(401);
        assertThat(objectMapper.readTree(expiredWithoutCsrf.body()).get("code").asText()).isEqualTo("SESSION_EXPIRED");
        HttpResponse<String> expiredWithCsrf = post("/api/auth/logout", authenticatedCsrf);
        assertThat(expiredWithCsrf.statusCode()).isEqualTo(401);
        assertThat(objectMapper.readTree(expiredWithCsrf.body()).get("code").asText()).isEqualTo("SESSION_EXPIRED");
    }

    // D 步：达到固定 12 小时期限后返回 SESSION_EXPIRED，期间操作不延长截止时间。
    @Test
    void meReturnsSessionExpiredAtAbsoluteDeadline() throws Exception {
        Instant authenticatedAt = TEST_NOW.plusMillis(250);
        clock.setInstant(authenticatedAt);
        HttpResponse<String> csrfResponse = getCsrf();
        HttpResponse<String> loginResponse = login("admin", "correct-horse-battery-staple", csrfToken(csrfResponse));
        assertThat(loginResponse.statusCode()).isEqualTo(200);

        // 6 小时后仍然有效（这也会让空闲计时重置）。
        clock.setInstant(TEST_NOW.plus(Duration.ofHours(6)));
        assertThat(get("/api/auth/me").statusCode()).isEqualTo(200);

        // 到期前一毫秒仍有效，满 12 小时时用原会话访问必须重新登录。
        Instant expiresAt = authenticatedAt.plus(Duration.ofHours(12));
        clock.setInstant(expiresAt.minusMillis(1));
        assertThat(get("/api/auth/me").statusCode()).isEqualTo(200);
        clock.setInstant(expiresAt);
        HttpResponse<String> expired = get("/api/auth/me");
        assertThat(expired.statusCode()).isEqualTo(401);
        JsonNode body = objectMapper.readTree(expired.body());
        assertThat(body.get("code").asText()).isEqualTo("SESSION_EXPIRED");
        assertThat(body.get("message").asText()).isEqualTo("登录已过期，请重新登录。");
        AuthDocumentation.document("me-expired", expired, sessionCookieValue(loginResponse), "", objectMapper);
    }

    // E 步：未知账号和错误密码都返回 401 INVALID_CREDENTIALS。
    @Test
    void loginRejectsUnknownAccountWithInvalidCredentials() throws Exception {
        HttpResponse<String> csrfResponse = getCsrf();
        HttpResponse<String> response = login("nosuchuser", "whatever-password", csrfToken(csrfResponse));

        assertThat(response.statusCode()).isEqualTo(401);
        JsonNode body = objectMapper.readTree(response.body());
        assertThat(body.get("code").asText()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(body.get("message").asText()).isEqualTo("无法登录，请检查用户名、密码或联系管理员");
        assertThat(body.has("errors")).isFalse();
    }

    @Test
    void loginRejectsWrongPasswordWithInvalidCredentials() throws Exception {
        HttpResponse<String> csrfResponse = getCsrf();
        HttpResponse<String> response = login("admin", "wrong-password", csrfToken(csrfResponse));

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(objectMapper.readTree(response.body()).get("code").asText()).isEqualTo("INVALID_CREDENTIALS");
    }

    // E 步：用户名首尾空白返回字段错误 username/INVALID_FORMAT。
    @Test
    void loginRejectsLeadingSpaceUsernameAsValidationFailed() throws Exception {
        HttpResponse<String> csrfResponse = getCsrf();
        HttpResponse<String> response = login(" admin", "correct-horse-battery-staple", csrfToken(csrfResponse));

        assertThat(response.statusCode()).isEqualTo(400);
        JsonNode body = objectMapper.readTree(response.body());
        assertThat(body.get("code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(body.get("errors").get(0).get("field").asText()).isEqualTo("username");
        assertThat(body.get("errors").get(0).get("code").asText()).isEqualTo("INVALID_FORMAT");
    }

    // Unicode 不换行空格在用户名首尾也属于格式错误。
    @Test
    void loginRejectsTrailingNonBreakingSpace() throws Exception {
        HttpResponse<String> response = login("admin\u00a0", "correct-horse-battery-staple", csrfToken(getCsrf()));
        assertThat(response.statusCode()).isEqualTo(400);
        JsonNode error = objectMapper.readTree(response.body()).get("errors").get(0);
        assertThat(error.get("field").asText()).isEqualTo("username");
        assertThat(error.get("code").asText()).isEqualTo("INVALID_FORMAT");
    }

    // E 步：登录时空密码返回字段错误 password/REQUIRED。
    @Test
    void loginRejectsEmptyPasswordAsValidationFailed() throws Exception {
        HttpResponse<String> csrfResponse = getCsrf();
        HttpResponse<String> response = login("admin", "", csrfToken(csrfResponse));

        assertThat(response.statusCode()).isEqualTo(400);
        JsonNode body = objectMapper.readTree(response.body());
        assertThat(body.get("code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(body.get("errors").get(0).get("field").asText()).isEqualTo("password");
        assertThat(body.get("errors").get(0).get("code").asText()).isEqualTo("REQUIRED");
    }

    // E 步：登录缺少 CSRF 头返回 403 CSRF_TOKEN_INVALID。
    @Test
    void loginRejectsMissingCsrfToken() throws Exception {
        getCsrf();
        HttpResponse<String> response = postLogin(
                "username=admin&password=correct-horse-battery-staple",
                "application/x-www-form-urlencoded", null);

        assertThat(response.statusCode()).isEqualTo(403);
        JsonNode body = objectMapper.readTree(response.body());
        assertThat(body.get("code").asText()).isEqualTo("CSRF_TOKEN_INVALID");
    }

    // E 步：登录媒体类型错误返回 415 UNSUPPORTED_MEDIA_TYPE。
    @Test
    void loginRejectsUnsupportedMediaType() throws Exception {
        HttpResponse<String> csrfResponse = getCsrf();
        HttpResponse<String> response = postLogin(
                "username=admin&password=correct-horse-battery-staple",
                "application/json", csrfToken(csrfResponse));

        assertThat(response.statusCode()).isEqualTo(415);
        JsonNode body = objectMapper.readTree(response.body());
        assertThat(body.get("code").asText()).isEqualTo("UNSUPPORTED_MEDIA_TYPE");
    }

    // E 步：凭证出现在查询串里返回 400 INVALID_REQUEST。
    @Test
    void loginRejectsCredentialsInQueryStringAsInvalidRequest() throws Exception {
        HttpResponse<String> csrfResponse = getCsrf();
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/auth/login?username=x"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-CSRF-TOKEN", csrfToken(csrfResponse))
                .POST(HttpRequest.BodyPublishers.ofString(
                        "username=admin&password=correct-horse-battery-staple"))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(objectMapper.readTree(response.body()).get("code").asText()).isEqualTo("INVALID_REQUEST");
    }
}
