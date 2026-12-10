package platform.identity;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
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

// 通过真实管理 HTTP、独立 PostgreSQL 和可计数上游验证公开调用边界。
@Testcontainers
@Import({InvocationTestFaults.class, SessionFault.Configuration.class})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class ApiInvocationBoundaryTests {
    private static final String PASSWORD = "invocation-boundary-password";
    private static final String TEMPORARY = "invocation-temporary-password";
    private static final String CHANGED = "invocation-changed-password";
    private static final String DRAFTS = "/api/admin/api-drafts";
    private static final String STRING_FIELD = """
            [{"location":"QUERY","name":"sku","type":"STRING","required":true}]
            """;
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired AuthApiTests.MutableClock clock;
    private HttpClient caller;

    private record Fixture(String apiId, String draftId, String keyId, String secret, String username,
                           String userId, Browser admin, Browser owner) implements AutoCloseable {
        // 夹具诊断不能把完整 Key、账号或 Cookie 输出到失败日志。
        @Override public String toString() { return "Fixture[redacted]"; }

        // 关闭两个独立管理客户端，不删除共享或本地验收数据。
        @Override public void close() { owner.close(); admin.close(); }
    }

    private record Observed(String path, String rawQuery, boolean credentials, boolean csrf) { }

    // 每个测试类只访问自己的临时 PostgreSQL，账号由正式初始化创建。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("bootstrap.admin.username", () -> "admin");
        registry.add("bootstrap.admin.password", () -> PASSWORD);
    }

    // 调用客户端不安装 Cookie 管理器，网页会话只在明确指定的请求中发送。
    @BeforeEach
    void prepareCaller() {
        clock.setInstant(AuthApiTests.TEST_NOW);
        caller = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    }

    // 释放客户端并恢复测试时钟，避免会话期限影响下一条用例。
    @AfterEach
    void closeCaller() {
        caller.close();
        clock.setInstant(AuthApiTests.TEST_NOW);
    }

    // 缺失、畸形、公开编号、未知和已撤销凭证必须统一拒绝，Cookie 不能替代 Key。
    @Test
    void invalidKeysAndCookieOnlyNeverReachUpstream() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            String path = invocation(fixture) + "?sku=A";
            var missing = send(request(path));
            assertProblem(missing, 401, "API_KEY_INVALID", false);
            assertThat(missing.headers().firstValue("WWW-Authenticate").orElseThrow()).isEqualTo("Bearer");
            InvocationDocumentation.document("invoke-key-invalid", missing, null);
            for (String header : List.of("Basic invalid", "Bearer " + fixture.keyId(), "Bearer apk_short",
                    "Bearer apk_" + "A".repeat(43), "Bearer " + fixture.secret() + ",extra",
                    "Bearer " + fixture.secret() + " extra")) {
                assertProblem(send(request(path).header("Authorization", header)), 401, "API_KEY_INVALID", false);
            }
            assertProblem(send(request(path).header("Authorization", "Bearer " + fixture.secret())
                    .header("Authorization", "Bearer " + fixture.secret())), 401, "API_KEY_INVALID", false);
            assertProblem(send(request(path).header("Cookie", fixture.owner().cookie())), 401, "API_KEY_INVALID", false);
            assertProblem(send(request(path + "&key=not-a-header-credential")), 401, "API_KEY_INVALID", false);
            assertJson(fixture.owner().post("/api/keys/" + fixture.keyId() + "/revoke", ""), 200);
            assertProblem(invoke(fixture, "?sku=A"), 401, "API_KEY_INVALID", false);
            assertThat(upstream.calls.get()).isZero();
        }
    }

    // 撤销仅影响指定 Key，第二个 Key 和另一位普通用户的 Key 都继续有效。
    @Test
    void revokingOneKeyDoesNotRevokeOtherKeysOrOtherOwners() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5);
             var anotherOwner = new Browser()) {
            String secondId = UUID.randomUUID().toString();
            var second = fixture.owner().post("/api/keys", mapper.createObjectNode().put("id", secondId).toString());
            assertJson(second, 201);
            String secondSecret = json(second).path("secret").asText();
            String username = "invocation-independent-" + UUID.randomUUID();
            assertJson(fixture.admin().post("/api/admin/users", mapper.createObjectNode()
                    .put("username", username).put("password", PASSWORD).toString()), 201);
            assertJson(anotherOwner.login(username, PASSWORD), 200);
            var other = anotherOwner.post("/api/keys", mapper.createObjectNode().put("id", UUID.randomUUID().toString()).toString());
            assertJson(other, 201);
            String otherSecret = json(other).path("secret").asText();
            assertJson(fixture.owner().post("/api/keys/" + fixture.keyId() + "/revoke", ""), 200);
            assertProblem(invoke(fixture, "?sku=A"), 401, "API_KEY_INVALID", false);
            assertThat(upstream.calls.get()).isZero();
            for (String secret : List.of(secondSecret, otherSecret)) {
                assertUpstream(send(request(invocation(fixture) + "?sku=A").header("Authorization", "bEaReR   " + secret)),
                        200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            }
            assertThat(upstream.calls.get()).isEqualTo(2);
        }
    }

    // 方法检查在凭证和 CSRF 之前，HEAD 不能通过 MVC 隐式执行 GET。
    @Test
    void unsupportedMethodsReturnAllowGetWithoutAdmission() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            for (String method : List.of("HEAD", "OPTIONS", "POST", "PUT", "DELETE", "PATCH")) {
                var response = send(request(invocation(fixture) + "?sku=A")
                        .method(method, HttpRequest.BodyPublishers.noBody()));
                assertCommon(response, 405, "platform");
                assertThat(response.headers().firstValue("Allow").orElseThrow()).isEqualTo("GET");
                assertThat(response.headers().allValues("X-API-ID")).isEmpty();
                if (!method.equals("HEAD")) assertProblem(response, 405, "INVOCATION_METHOD_NOT_ALLOWED", false);
            }
            assertThat(upstream.calls.get()).isZero();
        }
    }

    // 非规范路径、不兼容 Accept、重复和未知查询以及非空正文都在调用前拒绝。
    @Test
    void malformedHttpBoundariesNeverReachUpstream() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            for (String suffix : List.of("?sku=A&sku=B", "?sku=A&%73ku=B", "?sku=A&unknown=1",
                    "?sku=A&&", "?sku=%C3%28", "?=A", "?SKU=A")) {
                assertProblem(invoke(fixture, suffix), 400, "INVALID_INVOCATION_REQUEST", false);
            }
            for (String path : List.of("/api/invoke", "/api/invoke/", "/api/invoke/not-an-id",
                    "/api/invoke/" + fixture.apiId().toUpperCase(), invocation(fixture) + "/extra")) {
                assertProblem(send(authorized(path, fixture)), 400, "INVALID_INVOCATION_REQUEST", false);
            }
            for (String accept : List.of("text/html", "application/xml", "application/json;q=0")) {
                assertProblem(send(authorized(invocation(fixture) + "?sku=A", fixture).header("Accept", accept)),
                        406, "INVOCATION_NOT_ACCEPTABLE", false);
            }
            for (String body : List.of("x", " ", "{}", "sku=A")) {
                var response = send(authorized(invocation(fixture) + "?sku=A", fixture)
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .method("GET", HttpRequest.BodyPublishers.ofString(body)));
                assertProblem(response, 400, "INVALID_INVOCATION_REQUEST", false);
            }
            var chunked = HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(new byte[] {1}));
            assertProblem(send(authorized(invocation(fixture) + "?sku=A", fixture).method("GET", chunked)),
                    400, "INVALID_INVOCATION_REQUEST", false);
            assertThat(upstream.calls.get()).isZero();
        }
    }

    // 原始非法百分号由真实 Servlet 容器处理，任何处理结果均不得触发上游。
    @Test
    void malformedPercentEscapesNeverExecuteUpstream() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            for (String query : List.of("sku=%ZZ", "sku=%", "sku=%C3%28")) {
                try (var socket = new Socket()) {
                    socket.connect(new InetSocketAddress("127.0.0.1", port), 15000);
                    socket.setSoTimeout(15000);
                    String wire = "GET " + invocation(fixture) + "?" + query + " HTTP/1.0\r\nHost: localhost\r\n"
                            + "Authorization: Bearer " + fixture.secret() + "\r\nConnection: close\r\n\r\n";
                    socket.getOutputStream().write(wire.getBytes(StandardCharsets.US_ASCII));
                    String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    assertThat(response.startsWith("HTTP/1.1 400 ") || response.startsWith("HTTP/1.0 400 "))
                            .as("Malformed wire request receives 400; raw response omitted").isTrue();
                }
            }
            assertThat(upstream.calls.get()).isZero();
        }
    }

    // 字段缺失和类型不符返回稳定 422，容器 JSON 也禁止重复成员和尾随值。
    @Test
    void requiredAndTypedInputFailuresDoNotExecuteUpstream() throws Exception {
        String fields = """
                [{"location":"QUERY","name":"sku","type":"STRING","required":true},
                 {"location":"QUERY","name":"number","type":"NUMBER","required":false},
                 {"location":"QUERY","name":"flag","type":"BOOLEAN","required":false},
                 {"location":"QUERY","name":"array","type":"ARRAY","required":false},
                 {"location":"QUERY","name":"object","type":"OBJECT","required":false}]
                """;
        try (var upstream = new Upstream(); var fixture = fixture(upstream, fields, 5)) {
            for (String query : List.of("", "?number=1", "?sku=A&number=null", "?sku=A&number=01",
                    "?sku=A&number=NaN", "?sku=A&number=1+2", "?sku=A&flag=True", "?sku=A&flag=1",
                    "?sku=A&array=%7B%7D", "?sku=A&array=null", "?sku=A&object=%5B%5D",
                    "?sku=A&object=%7B%22a%22%3A1%2C%22a%22%3A2%7D", "?sku=A&array=%5B%5D+true")) {
                var response = invoke(fixture, query);
                assertProblem(response, 422, "INVOCATION_INPUT_INVALID", false);
                assertThat(json(response).path("errors").isArray()).isTrue();
            }
            assertThat(upstream.calls.get()).isZero();
            assertUpstream(invoke(fixture, "?sku"), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.observed.get().rawQuery()).isEqualTo("sku=");
            assertUpstream(invoke(fixture, "?sku=null"), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.calls.get()).isEqualTo(2);
        }
    }

    // 严格解码一次并按配置顺序编码，保留数字词法、空白和容器原文。
    @Test
    void forwardsEncodedValuesLexicallyAndPreservesRawUpstreamJson() throws Exception {
        String fields = """
                [{"location":"QUERY","name":"sku","type":"STRING","required":true},
                 {"location":"QUERY","name":"number","type":"NUMBER","required":true},
                 {"location":"QUERY","name":"array","type":"ARRAY","required":true},
                 {"location":"QUERY","name":"object","type":"OBJECT","required":true},
                 {"location":"QUERY","name":"flag","type":"BOOLEAN","required":false}]
                """;
        byte[] payload = " {\n\"count\":9007199254740993,\"warehouse\":\"上海\"\n} \n".getBytes(StandardCharsets.UTF_8);
        try (var upstream = new Upstream(); var fixture = fixture(upstream, fields, 5)) {
            upstream.reply = exchange -> respond(exchange, 200, "application/problem+json;charset=UTF-8", payload);
            String query = "?object=%7B%22z%22%3A2%2C%20%22a%22%3A1%7D&flag=false"
                    + "&array=%5B1%2C%20null%2C%22%E4%B8%AD%22%5D&number=%201.00e%2B2%20"
                    + "&sku=A+B%2BC%252F%E4%B8%AD%26%3D";
            var response = send(authorized(invocation(fixture) + query, fixture)
                    .header("Cookie", fixture.owner().cookie()).header("X-CSRF-TOKEN", "do-not-forward")
                    .header("X-Request-ID", "untrusted-request-id"));
            assertUpstream(response, 200, payload, fixture);
            assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotEqualTo("untrusted-request-id");
            assertThat(upstream.observed.get()).isEqualTo(new Observed("/private-stock",
                    "sku=A%20B%2BC%252F%E4%B8%AD%26%3D&number=%201.00e%2B2%20"
                            + "&array=%5B1%2C%20null%2C%22%E4%B8%AD%22%5D&object=%7B%22z%22%3A2%2C%20%22a%22%3A1%7D&flag=false",
                    false, false));
            assertThat(upstream.calls.get()).isEqualTo(1);
            InvocationDocumentation.document("invoke-success", response, fixture.secret());
        }
    }

    // API 身份按发布编号区分，同名配置和未发布草稿不能相互替代。
    @Test
    void sameNameApisAreDistinctAndMissingOrUnpublishedIdsAreNotFound() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            String second = publish(fixture.admin(), upstream.origin(), "/other-stock", STRING_FIELD, 5);
            String draft = createDraft(fixture.admin(), upstream.origin(), "/unpublished", STRING_FIELD, 5);
            assertThat(second).isNotEqualTo(fixture.apiId());
            for (String absent : List.of(UUID.randomUUID().toString(), draft)) {
                assertProblem(send(authorized("/api/invoke/" + absent + "?sku=A", fixture)),
                        404, "INVOCATION_API_NOT_FOUND", false);
            }
            assertThat(upstream.calls.get()).isZero();
            assertUpstream(invoke(fixture, "?sku=A"), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.observed.get().path()).isEqualTo("/private-stock");
            var response = send(authorized("/api/invoke/" + second + "?sku=A", fixture));
            assertCommon(response, 200, "upstream");
            assertThat(response.headers().firstValue("X-API-ID").orElseThrow()).isEqualTo(second);
            assertThat(upstream.observed.get().path()).isEqualTo("/other-stock");
            assertThat(upstream.calls.get()).isEqualTo(2);
            String escaped = publish(fixture.admin(), upstream.origin(), "/raw%2Fpath//%252F", STRING_FIELD, 5);
            assertCommon(send(authorized("/api/invoke/" + escaped + "?sku=A", fixture)), 200, "upstream");
            assertThat(upstream.observed.get().path()).isEqualTo("/raw%2Fpath//%252F");
            assertThat(upstream.calls.get()).isEqualTo(3);
        }
    }

    // 从真实插入到提交或回滚，同一编号的并发调用必须等待发布结果。
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void invocationWaitsForPublicationCommitOrRollback(boolean commit) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            var admin = fixture.admin();
            String draft = createDraft(admin, upstream.origin(), "/pending-stock", STRING_FIELD, 5);
            var request = request(DRAFTS + "/" + draft + "/publication").header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", admin.csrf()).header(InvocationTestFaults.HEADER,
                            commit ? "pause-publication-commit" : "pause-publication-rollback")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"revision\":0}")).build();
            var gate = new AccountStatusTestFaults.Gate();
            InvocationTestFaults.publication = gate;
            try {
                var publishing = admin.client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
                gate.awaitReached();
                String apiId = gate.publicationApiId.toString();
                var invoking = caller.sendAsync(authorized("/api/invoke/" + apiId + "?sku=A", fixture).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(4)).until(() -> jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM pg_locks waiting
                          JOIN pg_stat_activity publisher ON publisher.pid = ANY(pg_blocking_pids(waiting.pid))
                          WHERE waiting.locktype = 'advisory' AND waiting.classid = 348345 AND waiting.objid = 1
                            AND NOT waiting.granted AND publisher.state = 'idle in transaction'
                            AND publisher.query LIKE 'INSERT INTO api_config_version%')
                        """, Boolean.class));
                assertThat(invoking.isDone()).isFalse();
                assertThat(upstream.calls.get()).isZero();
                gate.resume.countDown();
                var publication = publishing.get(15, TimeUnit.SECONDS);
                var response = invoking.get(15, TimeUnit.SECONDS);
                if (commit) {
                    assertJson(publication, 200);
                    assertThat(json(publication).path("apiId").asText()).isEqualTo(apiId);
                    assertThat(json(publication).path("versionNumber").asInt()).isEqualTo(1);
                    assertCommon(response, 200, "upstream");
                    assertThat(response.headers().allValues("X-API-ID")).containsExactly(apiId);
                    assertThat(response.headers().allValues("X-API-Version")).containsExactly("1");
                    assertThat(upstream.observed.get()).isEqualTo(new Observed("/pending-stock", "sku=A", false, false));
                    assertThat(upstream.calls.get()).isEqualTo(1);
                } else {
                    assertJson(publication, 503);
                    assertThat(json(publication).path("code").asText()).isEqualTo("DRAFT_PUBLISH_FAILED");
                    assertProblem(response, 404, "INVOCATION_API_NOT_FOUND", false);
                    assertThat(upstream.calls.get()).isZero();
                }
            } finally {
                gate.resume.countDown();
                InvocationTestFaults.publication = null;
            }
        }
    }

    // 仅损坏当前用例的已发布版本，恢复原文后用相同 Key 和编号复验。
    @ParameterizedTest(name = "{0}")
    @MethodSource("corruptSnapshots")
    void corruptPublishedSnapshotFailsBeforeUpstream(String label, String column, String badValue) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, "[]", 5)) {
            UUID id = UUID.fromString(fixture.apiId());
            String version = " WHERE api_id = ? AND version_number = 1";
            String original = jdbc.queryForObject("SELECT " + column + " FROM api_config_version" + version, String.class, id);
            String update = "UPDATE api_config_version SET " + column + " = ?" + version;
            try {
                assertThat(jdbc.update(update, badValue, id)).isOne();
                assertProblem(invoke(fixture, ""), 503, "INVOCATION_READ_FAILED", false);
                assertThat(upstream.calls.get()).isZero();
            } finally {
                assertThat(jdbc.update(update, original, id)).isOne();
            }
            assertUpstream(invoke(fixture, ""), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.calls.get()).isOne();
        }
    }

    // 列名为测试常量，仅选择 V8 约束允许存入的损坏值。
    private static Stream<Arguments> corruptSnapshots() {
        String fields = "input_fields_json";
        String field = "{\"location\":\"QUERY\",\"name\":\"sku\",\"type\":\"STRING\",\"required\":false}";
        return Stream.of(
                Arguments.of("malformed JSON", fields, "["),
                Arguments.of("non-array fields", fields, "{}"),
                Arguments.of("duplicate field name", fields, "[" + field + "," + field + "]"),
                Arguments.of("duplicate JSON member", fields, "[" + field.replace("\"sku\"", "\"sku\",\"name\":\"sku\"") + "]"),
                Arguments.of("blank name", fields, "[" + field.replace("sku", " ") + "]"),
                Arguments.of("unknown type", fields, "[" + field.replace("STRING", "UNKNOWN") + "]"),
                Arguments.of("missing required flag", fields, "[" + field.replace(",\"required\":false", "") + "]"),
                Arguments.of("query in target path", "upstream_path", "/private-stock?hidden=1"),
                Arguments.of("relative target origin", "upstream_base_url", "/private-stock"));
    }

    // 读取和事务确认故障不得伪装成无 Key、未发布或输入拒绝，也不得执行上游。
    @Test
    void storageAndTransactionEndFailuresAreReadFailures() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            for (String marker : List.of("key-read", "version-read", "end")) {
                assertProblem(send(authorized(invocation(fixture) + "?sku=A", fixture)
                        .header(InvocationTestFaults.HEADER, marker)), 503, "INVOCATION_READ_FAILED", false);
            }
            assertProblem(send(authorized(invocation(fixture), fixture).header(InvocationTestFaults.HEADER, "end")),
                    503, "INVOCATION_READ_FAILED", false);
            assertThat(upstream.calls.get()).isZero();
            assertUpstream(invoke(fixture, "?sku=A"), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.calls.get()).isEqualTo(1);
        }
    }

    // 无效或无法读取的 Cookie 不影响 Key 调用，调用既不读取也不续发网页会话。
    @Test
    void keyInvocationIgnoresInvalidAndUnreadableSessions() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            var calibration = fixture.owner().client.send(SessionFault.READ.mark(request("/api/keys")),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertJson(calibration, 503);
            assertThat(json(calibration).path("code").asText().equals("SESSION_READ_FAILED")).isTrue();
            for (String cookie : List.of("SESSION=not-a-session", fixture.owner().cookie())) {
                var response = caller.send(SessionFault.READ.mark(authorized(invocation(fixture) + "?sku=A", fixture)
                        .header("Cookie", cookie)), HttpResponse.BodyHandlers.ofByteArray());
                assertUpstream(response, 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            }
            assertThat(fixture.owner().get("/api/keys").statusCode()).isEqualTo(200);
            assertThat(upstream.calls.get()).isEqualTo(2);
        }
    }

    // 重置、待改密和完成改密只撤销网页会话，原有 Key 在全过程仍可调用。
    @Test
    void passwordResetAndChangePreserveKeyWhileManagementSessionsRemainRestricted() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5);
             var restricted = new Browser(); var fresh = new Browser()) {
            String oldCookie = fixture.owner().cookie();
            assertJson(fixture.admin().post("/api/admin/users/" + fixture.userId() + "/reset-password",
                    mapper.createObjectNode().put("temporaryPassword", TEMPORARY).toString()), 204);
            assertUpstream(send(authorized(invocation(fixture) + "?sku=A", fixture).header("Cookie", oldCookie)),
                    200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(fixture.owner().get("/api/keys").statusCode()).isEqualTo(401);
            var login = restricted.login(fixture.username(), TEMPORARY);
            assertJson(login, 200);
            assertThat(json(login).path("mustChangePassword").asBoolean()).isTrue();
            assertThat(restricted.get("/api/keys").statusCode()).isEqualTo(403);
            assertUpstream(send(authorized(invocation(fixture) + "?sku=A", fixture).header("Cookie", restricted.cookie())),
                    200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertJson(restricted.post("/api/auth/change-password", mapper.createObjectNode().put("newPassword", CHANGED).toString()), 204);
            assertThat(restricted.get("/api/keys").statusCode()).isEqualTo(401);
            assertUpstream(invoke(fixture, "?sku=A"), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertJson(fresh.login(fixture.username(), CHANGED), 200);
            assertJson(fresh.get("/api/keys"), 200);
            assertThat(upstream.calls.get()).isEqualTo(3);
        }
    }

    // 晋升、降级、退出和期限不撤销 Key，但管理员身份仍不能管理个人 Key。
    @Test
    void rolesLogoutAndSessionExpiryPreserveKeyWithoutRelaxingManagementRules() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5);
             var promoted = new Browser(); var demoted = new Browser()) {
            String account = "/api/admin/users/" + fixture.userId();
            assertJson(fixture.admin().write(account + "/role", "PUT", "{\"role\":\"ADMIN\"}"), 200);
            assertThat(fixture.owner().get("/api/keys").statusCode()).isEqualTo(401);
            assertUpstream(invoke(fixture, "?sku=A"), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertJson(promoted.login(fixture.username(), PASSWORD), 200);
            assertThat(promoted.get("/api/keys").statusCode()).isEqualTo(403);
            assertThat(promoted.post("/api/keys", mapper.createObjectNode().put("id", UUID.randomUUID().toString()).toString()).statusCode())
                    .isEqualTo(403);
            assertJson(fixture.admin().write(account + "/role", "PUT", "{\"role\":\"USER\"}"), 200);
            assertThat(promoted.get("/api/keys").statusCode()).isEqualTo(401);
            assertUpstream(invoke(fixture, "?sku=A"), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertJson(demoted.login(fixture.username(), PASSWORD), 200);
            assertJson(demoted.post("/api/auth/logout", "{}"), 204);
            assertUpstream(invoke(fixture, "?sku=A"), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            var login = demoted.login(fixture.username(), PASSWORD);
            assertJson(login, 200);
            String expiredCookie = demoted.cookie();
            clock.setInstant(java.time.Instant.parse(json(login).path("expiresAt").asText()));
            assertUpstream(send(authorized(invocation(fixture) + "?sku=A", fixture).header("Cookie", expiredCookie)),
                    200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(demoted.get("/api/keys").statusCode()).isEqualTo(401);
            assertThat(upstream.calls.get()).isEqualTo(4);
        }
    }

    // Key 不能充当网页登录或管理凭证，即使对应账号已成为管理员。
    @Test
    void keyDoesNotAuthenticateManagementEndpoints() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            assertJson(fixture.admin().write("/api/admin/users/" + fixture.userId() + "/role", "PUT", "{\"role\":\"ADMIN\"}"), 200);
            for (String path : List.of("/api/auth/me", "/api/keys", "/api/admin/users", DRAFTS)) {
                assertThat(send(authorized(path, fixture)).statusCode()).isEqualTo(401);
            }
            assertThat(upstream.calls.get()).isZero();
        }
    }

    // 上游业务失败保留原始 JSON 和状态，响应头不能冒充平台可信元数据。
    @Test
    void upstreamStatusesAndJsonScalarsRemainRawAndHeadersStayTrusted() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            for (int status : List.of(200, 404, 500)) {
                byte[] payload = " {\"code\":\"API_KEY_INVALID\",\"message\":\"upstream\",\"request_id\":\"forged\"} \n"
                        .getBytes(StandardCharsets.UTF_8);
                upstream.reply = exchange -> {
                    exchange.getResponseHeaders().set("X-API-Response-Source", "platform");
                    exchange.getResponseHeaders().set("X-API-ID", "forged");
                    exchange.getResponseHeaders().set("X-API-Version", "999");
                    exchange.getResponseHeaders().set("X-Request-ID", "forged");
                    exchange.getResponseHeaders().set("Set-Cookie", "SESSION=forged");
                    exchange.getResponseHeaders().set("WWW-Authenticate", "Basic");
                    exchange.getResponseHeaders().set("Location", "/forged");
                    exchange.getResponseHeaders().set("Cache-Control", "public");
                    respond(exchange, status, "application/json", payload);
                };
                var response = invoke(fixture, "?sku=A");
                assertUpstream(response, status, payload, fixture);
                assertThat(response.headers().allValues("WWW-Authenticate")).isEmpty();
                assertThat(response.headers().allValues("Location")).isEmpty();
                assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotEqualTo("forged");
            }
            for (String scalar : List.of("null", "true", "9007199254740993", "\"上海\"", "[1,2]")) {
                byte[] payload = scalar.getBytes(StandardCharsets.UTF_8);
                upstream.reply = exchange -> respond(exchange, 200, "application/json", payload);
                assertUpstream(invoke(fixture, "?sku=A"), 200, payload, fixture);
            }
            assertThat(upstream.calls.get()).isEqualTo(8);
        }
    }

    // 204 保持无正文且无 JSON 类型，重定向不跟随且不泄露 Location。
    @Test
    void noContentAndRedirectResponsesRespectInvocationContract() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            upstream.reply = exchange -> respond(exchange, 204, null, new byte[0]);
            var empty = invoke(fixture, "?sku=A");
            assertUpstream(empty, 204, new byte[0], fixture);
            assertThat(empty.headers().allValues("Content-Type")).isEmpty();
            upstream.reply = exchange -> {
                exchange.getResponseHeaders().set("Location", upstream.origin() + "/redirect-target");
                respond(exchange, 302, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            };
            var redirected = invoke(fixture, "?sku=A");
            assertProblem(redirected, 502, "UPSTREAM_REDIRECT_REJECTED", true);
            assertThat(redirected.headers().allValues("Location")).isEmpty();
            assertThat(upstream.calls.get()).isEqualTo(2);
        }
    }

    // 上游媒体、UTF-8 和单个严格 JSON 校验失败时不能交付预备成功。
    @Test
    void invalidUpstreamBodiesAndMediaArePlatformFailuresWithoutRetry() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            for (String media : new String[] {null, "text/html", "application/json;charset=ISO-8859-1"}) {
                upstream.reply = exchange -> respond(exchange, 200, media, "{}".getBytes(StandardCharsets.UTF_8));
                assertProblem(invoke(fixture, "?sku=A"), 502, "UPSTREAM_RESPONSE_INVALID", true);
            }
            for (byte[] payload : List.of(new byte[] {(byte) 0xc3, 0x28},
                    "{\"a\":1,\"a\":2}".getBytes(StandardCharsets.UTF_8),
                    "{} true".getBytes(StandardCharsets.UTF_8), "not-json".getBytes(StandardCharsets.UTF_8), new byte[0])) {
                upstream.reply = exchange -> respond(exchange, 200, "application/json", payload);
                assertProblem(invoke(fixture, "?sku=A"), 502, "UPSTREAM_RESPONSE_INVALID", true);
            }
            upstream.reply = exchange -> {
                exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                respond(exchange, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            };
            assertProblem(invoke(fixture, "?sku=A"), 502, "UPSTREAM_RESPONSE_INVALID", true);
            assertThat(upstream.calls.get()).isEqualTo(9);
        }
    }

    // 总截止时间同时限制首字节等待和持续滴流，不能退化为空闲读取超时。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oneSecondDeadlineBoundsFirstByteAndSlowDripWithoutRetry(boolean drip) throws Exception {
        var release = new CountDownLatch(1);
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 1)) {
            upstream.reply = exchange -> {
                if (!drip) {
                    await(release);
                    respond(exchange, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                } else {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write('[');
                    exchange.getResponseBody().flush();
                    for (int index = 0; index < 30 && release.getCount() != 0; index++) {
                        if (release.await(100, TimeUnit.MILLISECONDS)) break;
                        exchange.getResponseBody().write(' ');
                        exchange.getResponseBody().flush();
                    }
                    exchange.getResponseBody().write(']');
                }
            };
            long started = System.nanoTime();
            var response = invoke(fixture, "?sku=A");
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertProblem(response, 504, "UPSTREAM_TIMEOUT", true);
            assertThat(elapsedMillis).as("Published one-second total deadline including body reading").isBetween(700L, 3000L);
            assertThat(upstream.calls.get()).isEqualTo(1);
            if (!drip) InvocationDocumentation.document("invoke-timeout", response, fixture.secret());
            release.countDown();
        } finally {
            release.countDown();
        }
    }

    // 完整响应前断开不能自动重发，缺少响应和截断正文都属于连接故障。
    @Test
    void droppedAndTruncatedResponsesAreConnectionFailuresWithoutRetry() throws Exception {
        try (var raw = new ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"));
             var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            raw.setSoTimeout(15000);
            var calls = new AtomicInteger();
            String api = publish(fixture.admin(), "http://127.0.0.1:" + raw.getLocalPort(), "/broken", STRING_FIELD, 5);
            for (boolean truncated : List.of(false, true)) {
                var served = executor.submit(() -> {
                    try (var socket = raw.accept()) {
                        calls.incrementAndGet();
                        socket.setSoTimeout(15000);
                        consumeHeaders(socket);
                        if (truncated) {
                            socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                    + "Content-Length: 100\r\nConnection: close\r\n\r\n{\"partial\":")
                                    .getBytes(StandardCharsets.US_ASCII));
                            socket.getOutputStream().flush();
                        }
                    }
                    return true;
                });
                assertProblem(send(authorized("/api/invoke/" + api + "?sku=A", fixture)),
                        502, "UPSTREAM_CONNECTION_FAILED", true);
                assertThat(served.get(15, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(calls.get()).isEqualTo(2);
            raw.setSoTimeout(250);
            boolean retried;
            try (var unexpected = raw.accept()) { retried = true; }
            catch (java.net.SocketTimeoutException expected) { retried = false; }
            assertThat(retried).as("No queued automatic retry reaches the upstream listener").isFalse();
        }
    }

    // 已关闭监听端口的连接失败返回固定错误，不能泄露内部地址或异常。
    @Test
    void refusedConnectionReturnsStablePlatformFailure() throws Exception {
        int closedPort;
        try (var closed = new ServerSocket(0)) { closedPort = closed.getLocalPort(); }
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            String api = publish(fixture.admin(), "http://127.0.0.1:" + closedPort, "/absent", STRING_FIELD, 5);
            var response = send(authorized("/api/invoke/" + api + "?sku=A", fixture));
            assertProblem(response, 502, "UPSTREAM_CONNECTION_FAILED", true);
            assertThat(new String(response.body(), StandardCharsets.UTF_8).contains("127.0.0.1")).isFalse();
            assertThat(upstream.calls.get()).isZero();
        }
    }

    // 上游响应暂停时撤销或禁用必须可提交，在途调用完成后新调用被拒绝。
    @ParameterizedTest
    @ValueSource(strings = {"revoke", "disable"})
    void admissionReleasesManagementLockBeforePausedUpstreamResponse(String change) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 10);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            upstream.reply = exchange -> {
                entered.countDown();
                await(release);
                respond(exchange, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            };
            try {
                var inFlight = executor.submit(() -> invoke(fixture, "?sku=A"));
                await(entered);
                var management = executor.submit(() -> change.equals("revoke")
                        ? fixture.owner().post("/api/keys/" + fixture.keyId() + "/revoke", "")
                        : fixture.admin().write("/api/admin/users/" + fixture.userId() + "/enabled", "PUT", "{\"enabled\":false}"));
                assertJson(management.get(3, TimeUnit.SECONDS), 200);
                assertThat(inFlight.isDone()).isFalse();
                assertProblem(invoke(fixture, "?sku=A"), 401, "API_KEY_INVALID", false);
                assertThat(upstream.calls.get()).isEqualTo(1);
                release.countDown();
                assertUpstream(inFlight.get(15, TimeUnit.SECONDS), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            } finally {
                release.countDown();
            }
        } finally {
            release.countDown();
        }
    }

    // 禁用先提交时拒绝调用，重新启用恢复原 Key；撤销仍保持永久。
    @Test
    void disableFirstRejectsAndEnableRestoresOnlyUnrevokedKeys() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            String account = "/api/admin/users/" + fixture.userId() + "/enabled";
            assertJson(fixture.admin().write(account, "PUT", "{\"enabled\":false}"), 200);
            assertProblem(invoke(fixture, "?sku=A"), 401, "API_KEY_INVALID", false);
            assertThat(upstream.calls.get()).isZero();
            assertJson(fixture.admin().write(account, "PUT", "{\"enabled\":true}"), 200);
            assertUpstream(invoke(fixture, "?sku=A"), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertJson(fixture.owner().login(fixture.username(), PASSWORD), 200);
            assertJson(fixture.owner().post("/api/keys/" + fixture.keyId() + "/revoke", ""), 200);
            assertProblem(invoke(fixture, "?sku=A"), 401, "API_KEY_INVALID", false);
            assertThat(upstream.calls.get()).isEqualTo(1);
        }
    }

    // 通过管理员发布完整配置并通过普通用户创建 Key，不直接写入数据库。
    private Fixture fixture(Upstream upstream, String fields, int timeout) throws Exception {
        var admin = new Browser();
        var owner = new Browser();
        try {
            assertJson(admin.login("admin", PASSWORD), 200);
            String username = "invocation-boundary-" + UUID.randomUUID();
            var user = admin.post("/api/admin/users", mapper.createObjectNode().put("username", username).put("password", PASSWORD).toString());
            assertJson(user, 201);
            String userId = json(user).path("id").asText();
            String draftId = createDraft(admin, upstream.origin(), "/private-stock", fields, timeout);
            var published = admin.post(DRAFTS + "/" + draftId + "/publication", "{\"revision\":0}");
            assertJson(published, 200);
            String apiId = json(published).path("apiId").asText();
            assertJson(owner.login(username, PASSWORD), 200);
            String keyId = UUID.randomUUID().toString();
            var key = owner.post("/api/keys", mapper.createObjectNode().put("id", keyId).toString());
            assertJson(key, 201);
            String secret = json(key).path("secret").asText();
            assertThat(secret.matches("apk_[A-Za-z0-9_-]{43}")).as("Key has canonical public format; value omitted").isTrue();
            return new Fixture(apiId, draftId, keyId, secret, username, userId, admin, owner);
        } catch (Throwable failure) {
            owner.close();
            admin.close();
            throw failure;
        }
    }

    // 多个配置使用相同名称，调用只能依据各自发布后的 API 编号。
    private String createDraft(Browser admin, String origin, String path, String fields, int timeout) throws Exception {
        String id = UUID.randomUUID().toString();
        var draft = mapper.createObjectNode().put("id", id).put("name", "库存查询")
                .put("description", "独立 HTTP 边界验证").put("method", "GET")
                .put("upstreamBaseUrl", origin).put("upstreamPath", path).put("upstreamAuth", "NONE")
                .put("timeoutSeconds", timeout).put("requestExample", "{}").put("responseExample", "{}");
        draft.set("inputFields", mapper.readTree(fields));
        assertJson(admin.post(DRAFTS, draft.toString()), 201);
        return id;
    }

    // 返回公开发布编号，不把草稿编号误用为调用标识。
    private String publish(Browser admin, String origin, String path, String fields, int timeout) throws Exception {
        String draft = createDraft(admin, origin, path, fields, timeout);
        var response = admin.post(DRAFTS + "/" + draft + "/publication", "{\"revision\":0}");
        assertJson(response, 200);
        return json(response).path("apiId").asText();
    }

    // 调用路径只由公开 API 编号生成。
    private String invocation(Fixture fixture) { return "/api/invoke/" + fixture.apiId(); }

    // 所有请求只访问本次应用的随机端口，并有有限的客户端等待时间。
    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(15));
    }

    // 仅在调用请求头携带完整 Key，测试诊断不持有可打印的请求记录。
    private HttpRequest.Builder authorized(String path, Fixture fixture) {
        return request(path).header("Authorization", "Bearer " + fixture.secret());
    }

    // 保留响应原始字节，以验证上游 JSON 未被重新序列化。
    private HttpResponse<byte[]> send(HttpRequest.Builder request) throws Exception {
        return caller.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    // 无 Cookie 的普通调用客户端只依赖 Key。
    private HttpResponse<byte[]> invoke(Fixture fixture, String query) throws Exception {
        return send(authorized(invocation(fixture) + query, fixture));
    }

    // 所有状态断言仅报告数值，不把可能含秘密的管理回执输出到日志。
    private void assertJson(HttpResponse<byte[]> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        if (status != 204) assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
    }

    // JSON 解析失败时只给出固定诊断，避免管理回执中的秘密被异常回显。
    private JsonNode json(HttpResponse<byte[]> response) {
        try { return mapper.readTree(response.body()); }
        catch (RuntimeException failure) { throw new AssertionError("Expected JSON response; body omitted"); }
    }

    // 平台统一负责来源、缓存和请求编号，调用响应不能签发 Cookie。
    private void assertCommon(HttpResponse<byte[]> response, int status, String source) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).isEqualTo("no-store");
        assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotBlank();
        assertThat(response.headers().allValues("X-API-Response-Source")).containsExactly(source);
        assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
    }

    // 拒绝必须保留稳定错误码，受理前后用版本头区别，错误正文不回显秘密。
    private void assertProblem(HttpResponse<byte[]> response, int status, String code, boolean admitted) {
        assertCommon(response, status, "platform");
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        JsonNode body = json(response);
        assertThat(code.equals(body.path("code").asText())).as("Expected %s; body omitted", code).isTrue();
        assertThat(body.path("message").isString()).isTrue();
        assertThat(response.headers().firstValue("X-Request-ID").filter(body.path("request_id").asText()::equals).isPresent()).isTrue();
        assertThat(response.headers().firstValue("X-API-ID").isPresent()).isEqualTo(admitted);
        assertThat(response.headers().firstValue("X-API-Version").isPresent()).isEqualTo(admitted);
    }

    // 已受理结果保留原始状态与字节，绑定本次读取的配置版本。
    private void assertUpstream(HttpResponse<byte[]> response, int status, byte[] bytes, Fixture fixture) {
        assertCommon(response, status, "upstream");
        assertThat(response.body()).containsExactly(bytes);
        if (status != 204) assertThat(response.headers().firstValue("Content-Type").orElseThrow()).isEqualTo("application/json");
        assertThat(response.headers().allValues("X-API-ID")).containsExactly(fixture.apiId());
        assertThat(response.headers().allValues("X-API-Version")).containsExactly("1");
    }

    // 同步点有明确上限，不根据 sleep 或墙上时间推测管理提交顺序。
    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(15, TimeUnit.SECONDS)).as("Request reaches its synchronization point").isTrue();
    }

    // 原始 TCP 上游读取到请求头末尾才断开，以证明平台确实发送了一次请求。
    private static void consumeHeaders(Socket socket) throws IOException {
        int matched = 0;
        byte[] ending = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        while (matched < ending.length) {
            int value = socket.getInputStream().read();
            if (value < 0) throw new IOException("test upstream received incomplete headers");
            matched = value == ending[matched] ? matched + 1 : value == ending[0] ? 1 : 0;
        }
    }

    // 模拟上游只提供 HTTP 响应，不代替任何生产调用代码。
    @FunctionalInterface
    private interface Reply { void send(HttpExchange exchange) throws Exception; }

    private static class Upstream implements AutoCloseable {
        private final HttpServer server;
        private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<Observed> observed = new AtomicReference<>();
        volatile Reply reply = exchange -> respond(exchange, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8));

        // 每次上游请求记录真实路径、查询和敏感头是否存在，不保存凭证值。
        Upstream() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                calls.incrementAndGet();
                var headers = exchange.getRequestHeaders();
                observed.set(new Observed(exchange.getRequestURI().getRawPath(), exchange.getRequestURI().getRawQuery(),
                        headers.containsKey("Authorization") || headers.containsKey("Proxy-Authorization")
                                || headers.containsKey("Cookie") || headers.containsKey("Cookie2"),
                        headers.containsKey("X-CSRF-TOKEN") || headers.containsKey("X-XSRF-TOKEN")));
                try { reply.send(exchange); }
                catch (IOException failure) { }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
                catch (Exception failure) { throw new IllegalStateException("test upstream failed", failure); }
                finally { exchange.close(); }
            });
            server.start();
        }

        // 管理配置使用本机临时上游端口。
        String origin() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        // 失败清理也中断暂停上游，避免同步点占用后续用例。
        @Override public void close() { server.stop(0); executor.shutdownNow(); }
    }

    // 204 不发送正文，其他响应按给定 UTF-8 原始字节写入。
    private static void respond(HttpExchange exchange, int status, String media, byte[] bytes) throws IOException {
        if (media != null) exchange.getResponseHeaders().set("Content-Type", media);
        exchange.sendResponseHeaders(status, status == 204 ? -1 : bytes.length == 0 ? 0 : bytes.length);
        if (status != 204) exchange.getResponseBody().write(bytes);
    }

    private class Browser implements AutoCloseable {
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        // 网页读取保留独立 Cookie 容器。
        HttpResponse<byte[]> get(String path) throws Exception {
            return client.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        }

        // 登录和管理写请求使用当前会话的真实 CSRF 令牌。
        String csrf() throws Exception {
            var response = get("/api/auth/csrf");
            assertJson(response, 200);
            String token = json(response).path("token").asText();
            assertThat(!token.isBlank()).as("CSRF token present; value omitted").isTrue();
            return token;
        }

        // 登录只通过公开表单端点建立会话。
        HttpResponse<byte[]> login(String username, String password) throws Exception {
            return client.send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(
                            "username=" + username + "&password=" + password)).build(), HttpResponse.BodyHandlers.ofByteArray());
        }

        // 保持已有管理 HTTP 契约，POST 不绕过 CSRF。
        HttpResponse<byte[]> post(String path, String body) throws Exception { return write(path, "POST", body); }

        // 账号角色和启用状态通过真实 PUT 提交。
        HttpResponse<byte[]> write(String path, String method, String body) throws Exception {
            return client.send(request(path).header("Content-Type", "application/json").header("X-CSRF-TOKEN", csrf())
                    .method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofByteArray());
        }

        // 只在需要验证 Cookie 隔离时取会话值，绝不用于断言诊断。
        String cookie() {
            return cookies.getCookieStore().getCookies().stream().filter(cookie -> cookie.getName().equals("SESSION"))
                    .map(cookie -> cookie.getName() + "=" + cookie.getValue()).findFirst().orElseThrow();
        }

        // 释放网页客户端网络资源。
        @Override public void close() { client.close(); }
    }
}
