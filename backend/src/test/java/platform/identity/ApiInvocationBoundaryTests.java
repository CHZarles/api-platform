package platform.identity;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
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
import java.nio.ByteBuffer;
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
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

// 通过真实管理 HTTP、独立 PostgreSQL 和可计数上游验证公开调用边界。
@Testcontainers
@Import({InvocationTestFaults.class, SessionFault.Configuration.class})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"identity.session.secure-cookie=false", "api.publication.republish-enabled=true"})
class ApiInvocationBoundaryTests {
    private static final String PASSWORD = "invocation-boundary-password";
    private static final String TEMPORARY = "invocation-temporary-password";
    private static final String CHANGED = "invocation-changed-password";
    private static final String DRAFTS = "/api/admin/api-drafts";
    private static final String STRING_FIELD = """
            [{"location":"QUERY","name":"sku","type":"STRING","required":true}]
            """;
    private static final String BODY_FIELD = STRING_FIELD.replace("QUERY", "BODY");
    private static final String PATH_FIELD = STRING_FIELD.replace("QUERY", "PATH");
    private static final String SKU_BODY = "{\"sku\":\"A\"}";
    private static final String ORDER_FIELDS = """
            [{"location":"BODY","name":"sku","type":"STRING","required":true},
             {"location":"BODY","name":"quantity","type":"NUMBER","required":false},
             {"location":"BODY","name":"gift","type":"BOOLEAN","required":false},
             {"location":"BODY","name":"tags","type":"ARRAY","required":false},
             {"location":"BODY","name":"attributes","type":"OBJECT","required":false}]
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

    private record Observed(String path, String rawQuery, boolean credentials, boolean csrf,
                            String method, String media, ByteBuffer body) {
        // GET 期望没有正文和媒体类型。
        Observed(String path, String rawQuery, boolean credentials, boolean csrf) {
            this(path, rawQuery, credentials, csrf, "GET", null, ByteBuffer.allocate(0));
        }

        // JSON 正文期望没有查询或凭证，且完整保留 UTF-8 字节。
        static Observed body(String method, String path, String body) {
            return new Observed(path, null, false, false, method, "application/json", StandardCharsets.UTF_8.encode(body));
        }
    }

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

    // 独立会话只读公开参数，用无 Cookie 的 Key 客户端按名称乱序提交资源和查询。
    @Test
    void namedGetUsesCatalogBaseAndBindsRawTargetOnce() throws Exception {
        String fields = """
                [{"location":"PATH","name":"warehouse","type":"STRING","required":true},
                 {"location":"PATH","name":"sku","type":"STRING","required":true},
                 {"location":"QUERY","name":"sku","type":"STRING","required":true}]
                """;
        try (var upstream = new Upstream(); var fixture = fixture(upstream, "GET", fields, 5,
                "/private%2fstock/{warehouse}/{sku}/{sku}")) {
            String catalog = "/api/catalog/" + fixture.apiId();
            var detail = json(fixture.owner().get(catalog));
            assertThat(detail.path("invocationPath").asText()).isEqualTo(invocation(fixture));
            assertThat(detail.path("inputFields")).isEqualTo(mapper.readTree(fields));
            assertThat(detail.toString()).doesNotContain("private", upstream.origin(), "upstreamPath");
            assertThat(json(fixture.owner().get(catalog))).isEqualTo(detail);
            assertThat(caller.cookieHandler()).isEmpty();
            var response = send(authorized(detail.path("invocationPath").asText()
                    + "/sku/A+B%20C/warehouse/%E4%B8%AD?sku=A+B%2B%252F", fixture));
            assertUpstream(response, 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.calls.get()).isOne();
            assertThat(upstream.observed.get()).isEqualTo(new Observed(
                    "/private%2fstock/%E4%B8%AD/A%2BB%20C/A%2BB%20C", "sku=A%20B%2B%252F", false, false));
            InvocationDocumentation.document("invoke-path-get", response, fixture.secret());
        }
    }

    // 五种方法均按原始 UTF-8 发送字面段和参数，保留空段、已有转义及其大小写。
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH", "DELETE"})
    void preservesDecomposedUnicodeInRawUpstreamPath(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, namedSkuFields(method), 5,
                "/cafe\u0301/{sku}//%2f%2F/")) {
            var result = send(skuRequest(fixture, fixture.apiId() + "/sku/A%CC%81", method));
            assertUpstream(result, 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.calls.get()).isOne();
            assertThat(upstream.observed.get()).isEqualTo(observedSku(method, "/cafe%CC%81/A%CC%81//%2f%2F/"));
        }
    }

    // 五种 PATH 类型均保留单段原文，严格 JSON 拒绝根空值、重复成员和尾随值。
    @Test
    void pathTypesKeepOriginalLexemes() throws Exception {
        String fields = """
                [{"location":"PATH","name":"sku","type":"STRING","required":true},
                 {"location":"PATH","name":"num","type":"NUMBER","required":true},
                 {"location":"PATH","name":"flag","type":"BOOLEAN","required":true},
                 {"location":"PATH","name":"arr","type":"ARRAY","required":true},
                 {"location":"PATH","name":"obj","type":"OBJECT","required":true}]
                """;
        try (var upstream = new Upstream(); var fixture = fixture(upstream, "GET", fields, 5,
                "/%7Bstatic%7D/{sku}/{num}/{flag}/{arr}/{obj}")) {
            String number = "9007199254740993.00e%2B400";
            String array = "%5B1%2C%20null%5D";
            String object = "%7B%22x%22%3A1.00%7D";
            String path = "/%73ku/null/num/" + number + "/flag/true/arr/" + array + "/obj/" + object;
            for (String bad : List.of(path.replace(number, "null"), path.replace(number, "01"),
                    path.replace("true", "1"), path.replace(array, "null"), path.replace(object, array),
                    path.replace(object, object + "%20true"), path.replace(object, "%7B%22x%22:1,%22x%22:2%7D")))
                assertProblem(invoke(fixture, bad), 422, "INVOCATION_INPUT_INVALID", false);
            assertThat(upstream.calls.get()).isZero();
            assertUpstream(invoke(fixture, path), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.observed.get()).isEqualTo(new Observed("/%7Bstatic%7D/null/" + number
                    + "/true/" + array + "/" + object, null, false, false));
            assertThat(upstream.calls.get()).isOne();
        }
    }

    // 入口设施可先拒绝危险编码，应用可见的错误使用固定代码，任何拒绝都不能触发上游。
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void rejectsInvalidOrAmbiguousNamedSegments(CapturedOutput output) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, "GET", PATH_FIELD, 5, "/private/{sku}")) {
            String marker = UUID.randomUUID().toString();
            for (String suffix : List.of("/sku/", "/sku", "/SKU/A", "/sku/A/%73ku/B", "/sku/A?sku=A", "/" + marker + "/A")) {
                var rejected = invoke(fixture, suffix);
                assertProblem(rejected, 400, "INVALID_INVOCATION_REQUEST", false);
                assertThat(json(rejected).toString()).doesNotContain(marker, "private");
            }
            for (String raw : List.of(".", "..", "%2e%2e", "%2F", "%5C", "%C3%28", "%00", "%25", "%252F", "%7F", "%C2%80")) {
                for (String suffix : List.of("/sku/" + raw, "/" + raw + "/A")) {
                    var rejected = invoke(fixture, suffix);
                    assertThat(rejected.statusCode()).as(suffix).isIn(400, 401);
                    assertThat(rejected.headers().allValues("X-API-Version")).isEmpty();
                }
            }
            var missing = invoke(fixture, "");
            assertProblem(missing, 422, "INVOCATION_INPUT_INVALID", false);
            assertThat(json(missing).at("/errors/0/field").asText()).isEqualTo("path.sku");
            assertThat(json(missing).at("/errors/0/location").asText()).isEqualTo("PATH");
            assertThat(json(missing).at("/errors/0/code").asText()).isEqualTo("REQUIRED");
            assertThat(upstream.calls.get()).isZero();
            InvocationDocumentation.document("invoke-path-missing", missing, fixture.secret());
            var response = send(authorized(invocation(fixture) + "/sku/" + marker, fixture)
                    .header("Cookie", fixture.owner().cookie()).header("X-CSRF-TOKEN", marker));
            assertUpstream(response, 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.observed.get()).isEqualTo(new Observed("/private/" + marker, null, false, false));
            assertThat(output.getAll().contains(marker) || output.getAll().contains(fixture.secret())).isFalse();
        }
    }

    // PATH 与正文同名时独立验证，连 path. 前缀相同的错误也按位置区分。
    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH"})
    void pathAndJsonAreIndependent(String method) throws Exception {
        String fields = """
                [{"location":"PATH","name":"sku","type":"NUMBER","required":true},
                 {"location":"BODY","name":"sku","type":"STRING","required":true},
                 {"location":"BODY","name":"path.sku","type":"BOOLEAN","required":true}]
                """;
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, fields, 5, "/orders/{sku}")) {
            String path = invocation(fixture) + "/sku/1.00";
            String body = " {\"path.sku\":false, \"sku\":\"上海\"} \n";
            var rejected = send(authorized(invocation(fixture) + "/sku/false", fixture).header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString("{\"sku\":null}")));
            assertProblem(rejected, 422, "INVOCATION_INPUT_INVALID", false);
            assertThat(json(rejected).path("errors").valueStream().map(error -> error.path("location").asText() + ":"
                    + error.path("field").asText() + ":" + error.path("code").asText()).toList())
                    .containsExactly("PATH:path.sku:INVALID_TYPE", "BODY:sku:INVALID_TYPE", "BODY:path.sku:REQUIRED");
            assertProblem(send(authorized(path + "?sku=1", fixture).method(method, HttpRequest.BodyPublishers.ofString(body))),
                    400, "INVALID_INVOCATION_REQUEST", false);
            assertProblem(send(authorized(path, fixture).method(method, HttpRequest.BodyPublishers.ofString(body))),
                    415, "INVOCATION_UNSUPPORTED_MEDIA_TYPE", false);
            assertThat(upstream.calls.get()).isZero();
            var response = send(authorized(path, fixture).header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body)));
            assertUpstream(response, 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.observed.get()).isEqualTo(Observed.body(method, "/orders/1.00", body));
            assertThat(upstream.calls.get()).isOne();
        }
    }

    // 匹配模板的特殊名称可原样暂存，初始和工作草稿均在发布时定位到名称。
    @ParameterizedTest
    @ValueSource(strings = {"discount%", "discount;"})
    void reservedPathNamesCanBeSavedButNotPublished(String name) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, "DELETE", PATH_FIELD, 5, "/items/{sku}")) {
            var admin = fixture.admin();
            String template = "/items/{" + name + "}";
            String fields = PATH_FIELD.replace("sku", name);
            String draft = DRAFTS + "/" + createDraft(admin, upstream.origin(), template, "DELETE", fields, 5);
            var read = admin.get(draft + "/edit");
            assertJson(read, 200);
            assertThat(json(read).at("/draft/upstreamPath").asText()).isEqualTo(template);
            assertThat(json(read).at("/draft/inputFields")).isEqualTo(mapper.readTree(fields));
            assertInvalidPathName(admin.post(draft + "/publication", "{\"revision\":0}"), "inputFields[0].name");

            String collection = "/api/admin/apis/" + fixture.apiId() + "/working-drafts";
            String id = UUID.randomUUID().toString();
            String working = collection + "/" + id;
            var created = admin.post(collection, mapper.createObjectNode().put("id", id).put("baseVersionNumber", 1).toString());
            assertJson(created, 201);
            var content = (ObjectNode) json(created).path("configuration");
            content.put("upstreamPath", template).set("inputFields", mapper.readTree(fields));
            var save = mapper.createObjectNode().put("revision", 0).set("configuration", content);
            assertJson(admin.write(working, "PUT", save.toString()), 200);
            assertThat(json(admin.get(working)).path("configuration")).isEqualTo(content);
            assertInvalidPathName(admin.post(working + "/publication", "{\"revision\":1}"), "configuration.inputFields[0].name");
            assertThat(upstream.calls.get()).isZero();
        }
    }

    // 同名占位符与字段匹配时，只报告字段名格式错误。
    private void assertInvalidPathName(HttpResponse<byte[]> response, String field) {
        assertJson(response, 422);
        var failure = json(response);
        assertThat(failure.path("code").asText()).isEqualTo("DRAFT_NOT_PUBLISHABLE");
        assertThat(failure.path("errors").size()).isOne();
        assertThat(failure.at("/errors/0/field").asText()).isEqualTo(field);
        assertThat(failure.at("/errors/0/code").asText()).isEqualTo("INVALID_FORMAT");
    }

    // 模板不匹配可以暂存；已发布模板损坏则先于方法或输入错误拒绝。
    @Test
    void damagedTemplateIsNotAnInputError() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, "GET", PATH_FIELD, 5, "/private/{sku}")) {
            String draft = createDraft(fixture.admin(), upstream.origin(), "/private/{SKU}", PATH_FIELD, 5);
            var failure = fixture.admin().post(DRAFTS + "/" + draft + "/publication", "{\"revision\":0}");
            assertJson(failure, 422);
            assertThat(json(failure).at("/errors/0/field").asText()).isEqualTo("upstreamPath");
            UUID id = UUID.fromString(fixture.apiId());
            String sql = "UPDATE api_config_version SET upstream_path=?, input_fields_json=? WHERE api_id=?";
            try {
                for (String path : List.of("/private", "//other/{sku}", "/private/{id}", "/private/x{sku}")) {
                    assertThat(jdbc.update(sql, path, PATH_FIELD, id)).isOne();
                    assertProblem(send(bodyRequest(fixture, "POST", "{}")), 503, "INVOCATION_READ_FAILED", false);
                }
                for (String fields : List.of("[]", PATH_FIELD.replace("true", "false"), PATH_FIELD.replace("true", "null"))) {
                    assertThat(jdbc.update(sql, "/private/{sku}", fields, id)).isOne();
                    assertProblem(invoke(fixture, ""), 503, "INVOCATION_READ_FAILED", false);
                }
                for (String name : List.of("discount%", "discount;")) {
                    assertThat(jdbc.update(sql, "/private/{" + name + "}", PATH_FIELD.replace("sku", name), id)).isOne();
                    assertProblem(invoke(fixture, ""), 503, "INVOCATION_READ_FAILED", false);
                    var catalog = fixture.owner().get("/api/catalog/" + id);
                    assertJson(catalog, 503);
                    assertThat(json(catalog).path("code").asText()).isEqualTo("CATALOG_READ_FAILED");
                }
            } finally {
                jdbc.update(sql, "/private/{sku}", PATH_FIELD, id);
            }
            assertThat(upstream.calls.get()).isZero();
        }
    }

    // DELETE 不依赖查询和正文，按目录基础路径调用一次并保留上游空响应。
    @Test
    void deleteNamedResourceWithoutQueryOrBody() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, "DELETE", PATH_FIELD, 5, "/items/{sku}")) {
            var catalog = json(fixture.owner().get("/api/catalog/" + fixture.apiId()));
            assertThat(catalog.path("method").asText()).isEqualTo("DELETE");
            assertThat(catalog.path("inputFields")).isEqualTo(mapper.readTree(PATH_FIELD));
            upstream.reply = exchange -> respond(exchange, 204, null, new byte[0]);
            var result = send(authorized(catalog.path("invocationPath").asText() + "/sku/A-100", fixture).DELETE());
            assertUpstream(result, 204, new byte[0], fixture);
            assertThat(result.headers().allValues("Content-Type")).isEmpty();
            assertThat(upstream.calls.get()).isOne();
            assertThat(upstream.observed.get()).isEqualTo(new Observed("/items/A-100", null, false, false,
                    "DELETE", null, ByteBuffer.allocate(0)));
            InvocationDocumentation.document("invoke-delete-success", result, fixture.secret());
        }
    }

    // 固定和具名 DELETE 都按实际字节拒绝表单正文，空正文不受媒体头影响。
    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void deleteRejectsFormBodyBeforeUpstream(boolean named, boolean chunked) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, "DELETE", named ? PATH_FIELD : "[]", 5,
                named ? "/items/{sku}" : "/fixed")) {
            var request = authorized(invocation(fixture) + (named ? "/sku/A" : ""), fixture)
                    .version(HttpClient.Version.HTTP_1_1).header("Content-Type", "application/x-www-form-urlencoded");
            byte[] form = "force=true".getBytes(StandardCharsets.UTF_8);
            var body = chunked ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(form))
                    : HttpRequest.BodyPublishers.ofByteArray(form);
            assertProblem(send(request.method("DELETE", body)), 400, "INVALID_INVOCATION_REQUEST", false);
            assertThat(upstream.calls.get()).isZero();
            assertUpstream(send(request.DELETE()), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.calls.get()).isOne();
            assertThat(upstream.observed.get()).isEqualTo(new Observed(named ? "/items/A" : "/fixed", null,
                    false, false, "DELETE", null, ByteBuffer.allocate(0)));
        }
    }

    // 可选查询仅接受声明的字段，DELETE 按实际字节拒绝正文，也允许无 PATH 的固定目标。
    @Test
    void deleteAllowsOnlyDeclaredQueriesAndEmptyBody() throws Exception {
        String fields = """
                [{"location":"PATH","name":"sku","type":"STRING","required":true},
                 {"location":"QUERY","name":"force","type":"BOOLEAN","required":false}]
                """;
        try (var upstream = new Upstream(); var fixture = fixture(upstream, "DELETE", fields, 5, "/items/{sku}")) {
            String path = invocation(fixture) + "/sku/A";
            assertProblem(send(request(path).DELETE()), 401, "API_KEY_INVALID", false);
            assertProblem(send(authorized(path + "?sku=A", fixture).DELETE()), 400, "INVALID_INVOCATION_REQUEST", false);
            assertProblem(send(authorized(path + "?force=true&force=false", fixture).DELETE()), 400, "INVALID_INVOCATION_REQUEST", false);
            var bad = send(authorized(path + "?force=null", fixture).DELETE());
            assertProblem(bad, 422, "INVOCATION_INPUT_INVALID", false);
            assertThat(json(bad).at("/errors/0/location").asText()).isEqualTo("QUERY");
            assertThat(json(bad).at("/errors/0/field").asText()).isEqualTo("force");
            for (var body : List.of(HttpRequest.BodyPublishers.ofString(" "),
                    HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(new byte[]{1}))))
                assertProblem(send(authorized(path, fixture).method("DELETE", body)), 400, "INVALID_INVOCATION_REQUEST", false);
            String fixed = "/api/invoke/" + publish(fixture.admin(), upstream.origin(), "/fixed", "DELETE", "[]", 5);
            assertProblem(send(authorized(fixed + "?force=true", fixture).DELETE()), 400, "INVALID_INVOCATION_REQUEST", false);
            String draft = createDraft(fixture.admin(), upstream.origin(), "/fixed", "DELETE", BODY_FIELD, 5);
            assertInvalidLocation(fixture.admin().post(DRAFTS + "/" + draft + "/publication", "{\"revision\":0}"), "inputFields[0].location");
            assertThat(upstream.calls.get()).isZero();
            for (String suffix : List.of("", "?force=false")) {
                assertUpstream(send(authorized(path + suffix, fixture).DELETE()), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
                assertThat(upstream.observed.get()).isEqualTo(new Observed("/items/A", suffix.isEmpty() ? null : "force=false",
                        false, false, "DELETE", null, ByteBuffer.allocate(0)));
            }
            assertCommon(send(authorized(fixed, fixture).DELETE()), 200, "upstream");
            assertThat(upstream.observed.get()).isEqualTo(new Observed("/fixed", null, false, false, "DELETE", null, ByteBuffer.allocate(0)));
            assertThat(upstream.calls.get()).isEqualTo(3);
        }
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
    void unsupportedMethodsReturnAllAllowedMethodsBeforeCredentials() throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            for (String method : List.of("HEAD", "OPTIONS")) {
                var response = send(request(invocation(fixture) + "?sku=A")
                        .method(method, HttpRequest.BodyPublishers.noBody()));
                assertCommon(response, 405, "platform");
                assertThat(response.headers().allValues("Allow")).containsExactly("GET, POST, PUT, PATCH, DELETE");
                assertThat(response.headers().allValues("X-API-ID")).isEmpty();
                assertThat(response.headers().allValues("X-API-Version")).isEmpty();
                if (!method.equals("HEAD")) assertProblem(response, 405, "INVOCATION_METHOD_NOT_ALLOWED", false);
            }
            assertThat(upstream.calls.get()).isZero();
        }
    }

    // 每种版本拒绝其他方法，缺少必填字段也不得先于方法检查。
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH", "DELETE"})
    void mismatchedMethodsReturnOnlyPublishedMethod(String published) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, published, skuFields(published), 5)) {
            for (String method : List.of("GET", "POST", "PUT", "PATCH", "DELETE")) {
                if (method.equals(published)) continue;
                var response = noBody(method) ? send(authorized(invocation(fixture), fixture)
                        .method(method, HttpRequest.BodyPublishers.noBody())) : send(bodyRequest(fixture, method, "{}"));
                assertProblem(response, 405, "INVOCATION_METHOD_NOT_ALLOWED", false);
                assertThat(response.headers().allValues("Allow")).containsExactly(published);
            }
            assertThat(upstream.calls.get()).isZero();
        }
    }

    // 正文、Key、Cookie 和 CSRF 不进入平台错误或应用日志，上游仅收到原正文。
    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH"})
    @ExtendWith(OutputCaptureExtension.class)
    void bodyAndCredentialsStayOutOfErrorsAndLogs(String method, CapturedOutput output) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, BODY_FIELD, 5)) {
            String marker = UUID.randomUUID().toString();
            String token = UUID.randomUUID().toString();
            String cookie = fixture.owner().cookie();
            String payload = "{\"sku\":\"" + marker + "\"}";
            var rejected = send(bodyRequest(fixture, method, "{\"sku\":[\"" + marker + "\"]}"));
            assertProblem(rejected, 422, "INVOCATION_INPUT_INVALID", false);
            assertThat(upstream.calls.get()).isZero();
            upstream.reply = exchange -> respond(exchange, 200, "text/plain", payload.getBytes(StandardCharsets.UTF_8));
            var failure = send(bodyRequest(fixture, method, payload).header("Cookie", cookie).header("X-CSRF-TOKEN", token));
            assertProblem(failure, 502, "UPSTREAM_RESPONSE_INVALID", true);
            assertThat(upstream.observed.get()).isEqualTo(Observed.body(method, "/private-stock", payload));
            assertThat(upstream.calls.get()).isOne();
            upstream.reply = exchange -> respond(exchange, 200, "application/json", payload.getBytes(StandardCharsets.UTF_8));
            var success = send(bodyRequest(fixture, method, payload).header("Cookie", cookie).header("X-CSRF-TOKEN", token));
            assertUpstream(success, 200, payload.getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.observed.get()).isEqualTo(Observed.body(method, "/private-stock", payload));
            assertThat(upstream.calls.get()).isEqualTo(2);
            for (var response : List.of(rejected, failure, success)) {
                String requestId = response.headers().firstValue("X-Request-ID").orElseThrow();
                org.awaitility.Awaitility.await().until(() -> output.getAll().contains("API_INVOCATION request_id=" + requestId));
                for (String sensitive : List.of(marker, token, cookie.substring(cookie.indexOf('=') + 1), fixture.secret()))
                    assertThat(output.getAll().contains(sensitive)).as("Sensitive value in application logs").isFalse();
            }
            for (var response : List.of(rejected, failure)) {
                String diagnostics = output.getAll() + new String(response.body(), StandardCharsets.UTF_8);
                for (String sensitive : List.of(marker, token, cookie.substring(cookie.indexOf('=') + 1), fixture.secret()))
                    assertThat(diagnostics.contains(sensitive)).as("Sensitive value in diagnostics").isFalse();
            }
        }
    }

    // 五种类型仅校验顶层，超长数字、转义和嵌套 null 原样转发。
    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH"})
    void bodyPreservesOrderBytesAndOmitsUnspecifiedFields(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, ORDER_FIELDS, 5)) {
            byte[] receipt = " {\"orderId\":\"上海\", \"total\":1.00} \n".getBytes(StandardCharsets.UTF_8);
            upstream.reply = exchange -> respond(exchange, 201, "application/json", receipt);
            String order = """
                     { "quantity": 9007199254740993, "sku":"上海-\\u0041", "gift":false,
                       "attributes":{"other":null}, "tags":[null, 1e400, 0.%s] }
                    """.formatted("12345".repeat(300));
            for (String body : List.of(order, "{\"sku\":\"\"}", "{\"sku\":\"null\",\"quantity\":1e400}",
                    "{\"sku\":\"A\",\"quantity\":0." + "12345".repeat(300) + "}")) {
                var response = send(bodyRequest(fixture, method, body).setHeader("Content-Type", "application/order+json; charset=UTF-8")
                        .header("Content-Encoding", "identity").header("Cookie", fixture.owner().cookie())
                        .header("X-CSRF-TOKEN", "do-not-forward"));
                assertUpstream(response, 201, receipt, fixture);
                assertThat(upstream.observed.get()).isEqualTo(Observed.body(method, "/private-stock", body));
            }
            assertThat(upstream.calls.get()).isEqualTo(4);
        }
    }

    // 字段错误只定位公开字段，未知名称优先于缺失和类型错误。
    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH"})
    void bodyRejectsUnknownMissingNullAndMistypedFields(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, ORDER_FIELDS, 5)) {
            for (String body : List.of("{\"SKU\":1}", "{\"sku \":null}", "{\"sku\":1,\"other\":true}")) {
                assertProblem(send(bodyRequest(fixture, method, body)), 400, "INVALID_INVOCATION_REQUEST", false);
            }
            var missing = send(bodyRequest(fixture, method, "{}"));
            assertProblem(missing, 422, "INVOCATION_INPUT_INVALID", false);
            assertThat(json(missing).at("/errors/0").propertyNames()).containsExactlyInAnyOrder("field", "code", "message");
            assertThat(json(missing).at("/errors/0/field").asText()).isEqualTo("sku");
            assertThat(json(missing).at("/errors/0/code").asText()).isEqualTo("REQUIRED");
            for (String body : List.of(
                    "{\"sku\":1,\"quantity\":\"1\",\"gift\":0,\"tags\":{},\"attributes\":[]}",
                    "{\"sku\":null,\"quantity\":null,\"gift\":null,\"tags\":null,\"attributes\":null}")) {
                var response = send(bodyRequest(fixture, method, body));
                assertProblem(response, 422, "INVOCATION_INPUT_INVALID", false);
                assertThat(json(response).path("errors").valueStream().map(error ->
                        error.path("field").asText() + ":" + error.path("code").asText()).toList()).containsExactlyInAnyOrder(
                        "sku:INVALID_TYPE", "quantity:INVALID_TYPE", "gift:INVALID_TYPE", "tags:INVALID_TYPE", "attributes:INVALID_TYPE");
            }
            String empty = publish(fixture.admin(), upstream.origin(), "/empty", method, "[]", 5);
            assertProblem(send(skuRequest(fixture, empty, method)), 400, "INVALID_INVOCATION_REQUEST", false);
            assertThat(upstream.calls.get()).isZero();
            var response = send(authorized("/api/invoke/" + empty, fixture).header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString("{}")));
            assertUpstream(response, 200, "{}".getBytes(StandardCharsets.UTF_8), empty, 1);
            assertThat(upstream.observed.get()).isEqualTo(Observed.body(method, "/empty", "{}"));
            assertThat(upstream.calls.get()).isOne();
        }
    }

    // 先检查查询和媒体，再严格检查 UTF-8、根对象、重复名称及嵌套深度。
    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH"})
    void bodyRejectsInvalidTransportAndJsonBeforeAdmission(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, ORDER_FIELDS, 5)) {
            var body = HttpRequest.BodyPublishers.ofString(SKU_BODY);
            assertProblem(send(authorized(invocation(fixture) + "?sku=A", fixture).method(method, body)),
                    400, "INVALID_INVOCATION_REQUEST", false);
            assertProblem(send(authorized(invocation(fixture) + "?sku=A", fixture).header("Content-Type", "application/json").method(method, body)),
                    400, "INVALID_INVOCATION_REQUEST", false);
            assertProblem(send(authorized(invocation(fixture), fixture).method(method, body)),
                    415, "INVOCATION_UNSUPPORTED_MEDIA_TYPE", false);
            assertProblem(send(bodyRequest(fixture, method, "sku=A").setHeader("Content-Type", "application/x-www-form-urlencoded")),
                    415, "INVOCATION_UNSUPPORTED_MEDIA_TYPE", false);
            for (String media : List.of("broken", "text/plain", "application/*", "application/*+json", "application/+json",
                    "text/order+json", "application/json; charset=ISO-8859-1", "application/json; charset=unknown")) {
                assertProblem(send(bodyRequest(fixture, method, SKU_BODY).setHeader("Content-Type", media)),
                        415, "INVOCATION_UNSUPPORTED_MEDIA_TYPE", false);
            }
            assertProblem(send(bodyRequest(fixture, method, SKU_BODY).header("Content-Encoding", "gzip")),
                    415, "INVOCATION_UNSUPPORTED_MEDIA_TYPE", false);
            String nested = "{\"sku\":\"A\",\"tags\":";
            for (String invalid : List.of("", " ", "[]", "42", "true", "\"text\"", "null", "{", SKU_BODY + " {}",
                    "{\"sku\":\"A\",\"\\u0073ku\":\"B\"}", nested + "[{\"x\":1,\"x\":2}]}",
                    nested + "[{\"a\":1,\"\\u0061\":2}]}", nested + "[NaN]}", nested + "[".repeat(64) + "]".repeat(64) + "}")) {
                assertProblem(send(bodyRequest(fixture, method, invalid)), 400, "INVALID_INVOCATION_REQUEST", false);
            }
            byte[] malformed = SKU_BODY.getBytes(StandardCharsets.UTF_8);
            malformed[SKU_BODY.indexOf('A')] = (byte) 0xff;
            assertProblem(send(bodyRequest(fixture, method, HttpRequest.BodyPublishers.ofByteArray(malformed))),
                    400, "INVALID_INVOCATION_REQUEST", false);
            assertThat(upstream.calls.get()).isZero();
            String allowed = nested + "[".repeat(63) + "]".repeat(63) + "}";
            assertUpstream(send(bodyRequest(fixture, method, allowed)), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.observed.get()).isEqualTo(Observed.body(method, "/private-stock", allowed));
            assertThat(upstream.calls.get()).isOne();
        }
    }

    // 定长和未知长度的 UTF-8 正文都按实际字节数判定 256 KiB 边界。
    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH"})
    void bodyCountsActualBytesIncludingChunkedBodies(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, BODY_FIELD, 5)) {
            String base = "{\"sku\":\"中\"}";
            String limit = base + " ".repeat(262144 - base.getBytes(StandardCharsets.UTF_8).length);
            byte[] excess = (limit + " ").getBytes(StandardCharsets.UTF_8);
            var chunked = HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(excess));
            assertProblem(send(bodyRequest(fixture, method, chunked)), 413, "INVOCATION_BODY_TOO_LARGE", false);
            assertProblem(send(bodyRequest(fixture, method, HttpRequest.BodyPublishers.ofByteArray(excess))),
                    413, "INVOCATION_BODY_TOO_LARGE", false);
            assertThat(upstream.calls.get()).isZero();
            var allowed = HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(excess, 0, 262144));
            for (var publisher : List.of(allowed, HttpRequest.BodyPublishers.ofString(limit))) {
                assertUpstream(send(bodyRequest(fixture, method, publisher)), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
                assertThat(upstream.observed.get()).isEqualTo(Observed.body(method, "/private-stock", limit));
            }
            assertThat(upstream.calls.get()).isEqualTo(2);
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
            for (String suffix : List.of("?sku=%ZZ", "?sku=%", "?sku=%C3%28", "/sku/%ZZ", "/sku/%", "/sku/%C3%28")) {
                try (var socket = new Socket()) {
                    socket.connect(new InetSocketAddress("127.0.0.1", port), 15000);
                    socket.setSoTimeout(15000);
                    String wire = "GET " + invocation(fixture) + suffix + " HTTP/1.0\r\nHost: localhost\r\n"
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
                assertThat(json(response).at("/errors/0").propertyNames()).containsExactlyInAnyOrder("field", "code", "message");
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
    @CsvSource({"GET,true", "GET,false", "POST,true", "POST,false", "PUT,true", "PUT,false", "PATCH,true", "PATCH,false",
            "DELETE,true", "DELETE,false"})
    void invocationWaitsForPublicationCommitOrRollback(String method, boolean commit) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            var admin = fixture.admin();
            String draft = createDraft(admin, upstream.origin(), "/pending-stock/{sku}", method, namedSkuFields(method), 5);
            var request = pausedPublication(admin, DRAFTS + "/" + draft, 0, commit);
            var gate = new AccountStatusTestFaults.Gate();
            InvocationTestFaults.publication = gate;
            try {
                var publishing = admin.client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
                gate.awaitReached();
                String apiId = gate.publicationApiId.toString();
                var invoking = caller.sendAsync(skuRequest(fixture, apiId + "/sku/B", method).build(),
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
                    assertUpstream(response, 200, "{}".getBytes(StandardCharsets.UTF_8), apiId, 1);
                    assertThat(upstream.observed.get()).isEqualTo(observedSku(method, "/pending-stock/B"));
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

    // 只标记指定的真实发布请求，在版本插入后选择提交或回滚。
    private HttpRequest pausedPublication(Browser admin, String source, int revision, boolean commit) throws Exception {
        return request(source + "/publication").header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", admin.csrf()).header(InvocationTestFaults.HEADER,
                        commit ? "pause-publication-commit" : "pause-publication-rollback")
                .POST(HttpRequest.BodyPublishers.ofString("{\"revision\":" + revision + "}")).build();
    }

    // 正确格式的未知、禁用或已撤销 Key 都不能探测版本方法。
    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH"})
    void bodyChecksEligibilityAndAvailabilityBeforeMethodDisclosure(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            assertProblem(send(request(invocation(fixture)).header("Cookie", fixture.owner().cookie())
                    .method(method, HttpRequest.BodyPublishers.noBody())), 401, "API_KEY_INVALID", false);
            assertProblem(send(bodyRequest(fixture, method, "[]").header("Authorization", "Bearer invalid")),
                    401, "API_KEY_INVALID", false);
            assertProblem(send(bodyRequest(fixture, method, "[]").header("Accept", "text/plain")),
                    406, "INVOCATION_NOT_ACCEPTABLE", false);
            String draft = createDraft(fixture.admin(), upstream.origin(), "/draft", method, BODY_FIELD, 5);
            for (String absent : List.of(UUID.randomUUID().toString(), draft)) {
                assertProblem(send(skuRequest(fixture, absent, method)), 404, "INVOCATION_API_NOT_FOUND", false);
            }
            assertProblem(send(bodyRequest(fixture, method, SKU_BODY).setHeader("Authorization", "Bearer apk_" + "A".repeat(43))),
                    401, "API_KEY_INVALID", false);
            String enabled = "/api/admin/users/" + fixture.userId() + "/enabled";
            assertJson(fixture.admin().write(enabled, "PUT", "{\"enabled\":false}"), 200);
            assertProblem(send(bodyRequest(fixture, method, SKU_BODY)), 401, "API_KEY_INVALID", false);
            assertJson(fixture.admin().write(enabled, "PUT", "{\"enabled\":true}"), 200);
            assertJson(fixture.owner().login(fixture.username(), PASSWORD), 200);
            assertJson(fixture.owner().post("/api/keys/" + fixture.keyId() + "/revoke", ""), 200);
            assertProblem(send(bodyRequest(fixture, method, SKU_BODY)), 401, "API_KEY_INVALID", false);
            assertProblem(send(bodyRequest(fixture, method, "[]")), 400, "INVALID_INVOCATION_REQUEST", false);
            assertThat(upstream.calls.get()).isZero();
        }
    }

    // 坏快照优先于方法拒绝，事务结束故障覆盖预备的 405、422 和成功。
    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH"})
    void bodySnapshotAndTransactionFailuresPreventAdmission(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, BODY_FIELD, 5)) {
            UUID id = UUID.fromString(fixture.apiId());
            String version = " WHERE api_id = ? AND version_number = 1";
            String original = jdbc.queryForObject("SELECT input_fields_json FROM api_config_version" + version, String.class, id);
            String update = "UPDATE api_config_version SET method = ?, input_fields_json = ?" + version;
            try {
                for (String fields : List.of(STRING_FIELD, "[", BODY_FIELD.replace("STRING", "UNKNOWN"))) {
                    assertThat(jdbc.update(update, method, fields, id)).isOne();
                    assertProblem(send(bodyRequest(fixture, method, SKU_BODY)), 503, "INVOCATION_READ_FAILED", false);
                    assertProblem(invoke(fixture, ""), 503, "INVOCATION_READ_FAILED", false);
                }
                assertThat(jdbc.update(update, "GET", original, id)).isOne();
                assertProblem(send(bodyRequest(fixture, method, SKU_BODY)), 503, "INVOCATION_READ_FAILED", false);
            } finally {
                assertThat(jdbc.update(update, method, original, id)).isOne();
            }
            String get = publish(fixture.admin(), upstream.origin(), "/get", STRING_FIELD, 5);
            for (var request : List.of(skuRequest(fixture, get, method), bodyRequest(fixture, method, "{}"), bodyRequest(fixture, method, SKU_BODY))) {
                assertProblem(send(request.header(InvocationTestFaults.HEADER, "end")), 503, "INVOCATION_READ_FAILED", false);
            }
            assertThat(upstream.calls.get()).isZero();
            assertUpstream(send(bodyRequest(fixture, method, SKU_BODY)), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.calls.get()).isOne();
        }
    }

    // 正文方法可以暂存 QUERY 字段，修正为 BODY 后才能发布。
    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH"})
    void initialBodyDraftRequiresBodyLocationOnlyAtPublication(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            var admin = fixture.admin();
            String draft = createDraft(admin, upstream.origin(), "/orders", method, STRING_FIELD, 5);
            String path = DRAFTS + "/" + draft;
            var read = admin.get(path + "/edit");
            assertJson(read, 200);
            var content = (ObjectNode) json(read).path("draft");
            assertThat(content.path("method").asText()).isEqualTo(method);
            assertThat(content.path("inputFields")).isEqualTo(mapper.readTree(STRING_FIELD));
            assertInvalidLocation(admin.post(path + "/publication", "{\"revision\":0}"), "inputFields[0].location");
            assertThat(upstream.calls.get()).isZero();
            content.remove("id");
            content.remove("status");
            content.set("inputFields", mapper.readTree(BODY_FIELD));
            assertJson(admin.write(path, "PUT", content.put("revision", 0).toString()), 200);
            var published = admin.post(path + "/publication", "{\"revision\":1}");
            assertJson(published, 200);
            assertThat(json(published).path("versionNumber").asInt()).isOne();
            assertThat(json(published).path("sourceRevision").asInt()).isOne();
            String apiId = json(published).path("apiId").asText();
            assertUpstream(send(skuRequest(fixture, apiId, method)), 200, "{}".getBytes(StandardCharsets.UTF_8), apiId, 1);
            assertThat(upstream.observed.get()).isEqualTo(Observed.body(method, "/orders", SKU_BODY));
            assertThat(upstream.calls.get()).isOne();
        }
    }

    // 初始与工作来源只在发布时定位错误行，保留各自的字段路径。
    private void assertInvalidLocation(HttpResponse<byte[]> response, String field) {
        assertJson(response, 422);
        assertThat(json(response).path("code").asText()).isEqualTo("DRAFT_NOT_PUBLISHABLE");
        assertThat(json(response).at("/errors/0/field").asText()).isEqualTo(field);
        assertThat(json(response).at("/errors/0/code").asText()).isEqualTo("UNSUPPORTED_LOCATION");
        assertThat(json(response).at("/errors/0/message").asText()).isEqualTo("此方法不支持该字段位置。");
    }

    // 从当前版本创建共享来源，暂存位置错误的字段再修正为可发布的第二次修订。
    private String prepareBodyRevision(Fixture fixture, Upstream orders, String method) throws Exception {
        var admin = fixture.admin();
        String collection = "/api/admin/apis/" + fixture.apiId() + "/working-drafts";
        String id = UUID.randomUUID().toString();
        String path = collection + "/" + id;
        var created = admin.post(collection, mapper.createObjectNode().put("id", id).put("baseVersionNumber", 1).toString());
        assertJson(created, 201);
        var content = (ObjectNode) json(created).path("configuration");
        content.put("method", method).put("upstreamBaseUrl", orders.origin()).put("upstreamPath", "/orders/{sku}");
        content.set("inputFields", mapper.readTree(STRING_FIELD));
        var save = mapper.createObjectNode().put("revision", 0);
        save.set("configuration", content);
        assertJson(admin.write(path, "PUT", save.toString()), 200);
        var saved = admin.get(path);
        assertJson(saved, 200);
        assertThat(json(saved).path("configuration")).isEqualTo(content);
        assertThat(content.path("inputFields")).isEqualTo(mapper.readTree(STRING_FIELD));
        var failure = admin.post(path + "/publication", "{\"revision\":1}");
        assertInvalidLocation(failure, "configuration.inputFields[0].location");
        assertThat(json(failure).at("/errors/1/field").asText()).isEqualTo("configuration.upstreamPath");
        content.set("inputFields", mapper.readTree(namedSkuFields(method)));
        assertJson(admin.write(path, "PUT", save.put("revision", 1).toString()), 200);
        return path;
    }

    // V2 回滚后仍受理旧方法，提交后新请求使用新方法，已受理请求保留 V1。
    @ParameterizedTest
    @CsvSource({"GET,POST", "GET,PUT", "GET,PATCH", "POST,PUT", "PUT,PATCH", "PATCH,PUT", "DELETE,PUT"})
    void admittedCallKeepsV1WhileWorkingSourceChangesMethod(String previousMethod, String method) throws Exception {
        try (var stock = new Upstream(); var orders = new Upstream();
             var fixture = fixture(stock, previousMethod, namedSkuFields(previousMethod), 15, "/private-stock/{sku}")) {
            String path = prepareBodyRevision(fixture, orders, method);
            var admin = fixture.admin();
            var gate = new AccountStatusTestFaults.Gate();
            InvocationTestFaults.publication = gate;
            try {
                var rollback = admin.client.sendAsync(pausedPublication(admin, path, 2, false), HttpResponse.BodyHandlers.ofByteArray());
                gate.awaitReached();
                assertThat(gate.publicationApiId.toString()).isEqualTo(fixture.apiId());
                gate.resume.countDown();
                var failed = rollback.get(15, TimeUnit.SECONDS);
                assertJson(failed, 503);
                assertThat(json(failed).path("code").asText()).isEqualTo("DRAFT_PUBLISH_FAILED");
            } finally {
                gate.resume.countDown();
                InvocationTestFaults.publication = null;
            }
            var rejected = send(bodyRequest(fixture, method, SKU_BODY));
            assertProblem(rejected, 405, "INVOCATION_METHOD_NOT_ALLOWED", false);
            assertThat(rejected.headers().allValues("Allow")).containsExactly(previousMethod);
            assertThat(stock.calls.get()).isZero();
            assertThat(orders.calls.get()).isZero();

            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            byte[] previous = " {\"stock\":1} \n".getBytes(StandardCharsets.UTF_8);
            byte[] current = " {\"order\":2} \n".getBytes(StandardCharsets.UTF_8);
            stock.reply = exchange -> {
                entered.countDown();
                await(release);
                respond(exchange, 200, "application/json", previous);
            };
            orders.reply = exchange -> respond(exchange, 201, "application/json", current);
            try {
                var original = caller.sendAsync(skuRequest(fixture, fixture.apiId() + "/sku/B", previousMethod).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                await(entered);
                assertThat(stock.observed.get()).isEqualTo(observedSku(previousMethod, "/private-stock/B"));
                var published = admin.post(path + "/publication", "{\"revision\":2}");
                assertJson(published, 200);
                assertThat(json(published).path("apiId").asText()).isEqualTo(fixture.apiId());
                assertThat(json(published).path("versionNumber").asInt()).isEqualTo(2);
                assertThat(json(published).at("/configuration/upstreamPath").asText()).isEqualTo("/orders/{sku}");
                assertThat(json(published).at("/configuration/method").asText()).isEqualTo(method);
                var frozen = admin.get(path);
                assertJson(frozen, 200);
                assertThat(json(frozen).path("state").asText()).isEqualTo("FROZEN");
                assertThat(json(frozen).at("/configuration/method").asText()).isEqualTo(method);
                var receipt = admin.get("/api/admin/apis/" + fixture.apiId() + "/publications/" + json(frozen).path("id").asText());
                assertJson(receipt, 200);
                assertThat(json(receipt)).isEqualTo(json(published));
                var catalog = fixture.owner().get("/api/catalog/" + fixture.apiId());
                assertJson(catalog, 200);
                assertThat(json(catalog).path("versionNumber").asInt()).isEqualTo(2);
                assertThat(json(catalog).path("method").asText()).isEqualTo(method);
                assertThat(json(catalog).path("inputFields")).isEqualTo(mapper.readTree(namedSkuFields(method)));
                assertThat(json(catalog).path("invocationPath").asText()).isEqualTo(invocation(fixture));
                assertUpstream(send(skuRequest(fixture, fixture.apiId() + "/sku/C", method)), 201, current, fixture.apiId(), 2);
                assertThat(orders.observed.get()).isEqualTo(Observed.body(method, "/orders/C", SKU_BODY));
                var oldMethod = send(skuRequest(fixture, fixture.apiId(), previousMethod));
                assertProblem(oldMethod, 405, "INVOCATION_METHOD_NOT_ALLOWED", false);
                assertThat(oldMethod.headers().allValues("Allow")).containsExactly(method);
                assertThat(original.isDone()).isFalse();
                release.countDown();
                assertUpstream(original.get(15, TimeUnit.SECONDS), 200, previous, fixture);
                assertThat(stock.calls.get()).isOne();
                assertThat(orders.calls.get()).isOne();
            } finally {
                release.countDown();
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
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH", "DELETE"})
    void storageAndTransactionEndFailuresAreReadFailures(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, skuFields(method), 5)) {
            for (String marker : List.of("key-read", "version-read", "end")) {
                assertProblem(send(skuRequest(fixture, fixture.apiId(), method)
                        .header(InvocationTestFaults.HEADER, marker)), 503, "INVOCATION_READ_FAILED", false);
            }
            assertProblem(send(authorized(invocation(fixture), fixture).header(InvocationTestFaults.HEADER, "end")),
                    503, "INVOCATION_READ_FAILED", false);
            assertThat(upstream.calls.get()).isZero();
            assertUpstream(send(skuRequest(fixture, fixture.apiId(), method)), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(upstream.calls.get()).isEqualTo(1);
        }
    }

    // 无效或无法读取的 Cookie 不影响 Key 调用，调用既不读取也不续发网页会话。
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH", "DELETE"})
    void keyInvocationIgnoresInvalidAndUnreadableSessions(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, skuFields(method), 5)) {
            var calibration = fixture.owner().client.send(SessionFault.READ.mark(request("/api/keys")),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertJson(calibration, 503);
            assertThat(json(calibration).path("code").asText().equals("SESSION_READ_FAILED")).isTrue();
            for (String cookie : List.of("SESSION=not-a-session", fixture.owner().cookie())) {
                var response = caller.send(SessionFault.READ.mark(skuRequest(fixture, fixture.apiId(), method)
                        .header("Cookie", cookie)), HttpResponse.BodyHandlers.ofByteArray());
                assertUpstream(response, 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            }
            assertThat(fixture.owner().get("/api/keys").statusCode()).isEqualTo(200);
            assertThat(upstream.calls.get()).isEqualTo(2);
        }
    }

    // 重置、待改密和完成改密只撤销网页会话，原有 Key 在全过程仍可调用。
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH"})
    void passwordResetAndChangePreserveKeyWhileManagementSessionsRemainRestricted(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, skuFields(method), 5);
             var restricted = new Browser(); var fresh = new Browser()) {
            String oldCookie = fixture.owner().cookie();
            assertJson(fixture.admin().post("/api/admin/users/" + fixture.userId() + "/reset-password",
                    mapper.createObjectNode().put("temporaryPassword", TEMPORARY).toString()), 204);
            assertUpstream(send(skuRequest(fixture, fixture.apiId(), method).header("Cookie", oldCookie)),
                    200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertThat(fixture.owner().get("/api/keys").statusCode()).isEqualTo(401);
            var login = restricted.login(fixture.username(), TEMPORARY);
            assertJson(login, 200);
            assertThat(json(login).path("mustChangePassword").asBoolean()).isTrue();
            assertThat(restricted.get("/api/keys").statusCode()).isEqualTo(403);
            assertUpstream(send(skuRequest(fixture, fixture.apiId(), method).header("Cookie", restricted.cookie())),
                    200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertJson(restricted.post("/api/auth/change-password", mapper.createObjectNode().put("newPassword", CHANGED).toString()), 204);
            assertThat(restricted.get("/api/keys").statusCode()).isEqualTo(401);
            assertUpstream(send(skuRequest(fixture, fixture.apiId(), method)), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertJson(fresh.login(fixture.username(), CHANGED), 200);
            assertJson(fresh.get("/api/keys"), 200);
            assertThat(upstream.calls.get()).isEqualTo(3);
        }
    }

    // 晋升、降级、退出和期限不撤销 Key，但管理员身份仍不能管理个人 Key。
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH"})
    void rolesLogoutAndSessionExpiryPreserveKeyWithoutRelaxingManagementRules(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, skuFields(method), 5);
             var promoted = new Browser(); var demoted = new Browser()) {
            String account = "/api/admin/users/" + fixture.userId();
            assertJson(fixture.admin().write(account + "/role", "PUT", "{\"role\":\"ADMIN\"}"), 200);
            assertThat(fixture.owner().get("/api/keys").statusCode()).isEqualTo(401);
            assertUpstream(send(skuRequest(fixture, fixture.apiId(), method)), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertJson(promoted.login(fixture.username(), PASSWORD), 200);
            assertThat(promoted.get("/api/keys").statusCode()).isEqualTo(403);
            assertThat(promoted.post("/api/keys", mapper.createObjectNode().put("id", UUID.randomUUID().toString()).toString()).statusCode())
                    .isEqualTo(403);
            assertJson(fixture.admin().write(account + "/role", "PUT", "{\"role\":\"USER\"}"), 200);
            assertThat(promoted.get("/api/keys").statusCode()).isEqualTo(401);
            assertUpstream(send(skuRequest(fixture, fixture.apiId(), method)), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertJson(demoted.login(fixture.username(), PASSWORD), 200);
            assertJson(demoted.post("/api/auth/logout", "{}"), 204);
            assertUpstream(send(skuRequest(fixture, fixture.apiId(), method)), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            var login = demoted.login(fixture.username(), PASSWORD);
            assertJson(login, 200);
            String expiredCookie = demoted.cookie();
            clock.setInstant(java.time.Instant.parse(json(login).path("expiresAt").asText()));
            assertUpstream(send(skuRequest(fixture, fixture.apiId(), method).header("Cookie", expiredCookie)),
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

    // 缺少网关支持的状态协议不能按原状态透传，也不能泄露上游头或重试。
    @ParameterizedTest
    @MethodSource("unsupportedUpstreamStatuses")
    void unsupportedUpstreamStatusBecomesPlatformFailure(String method, int status) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, skuFields(method), 5)) {
            upstream.reply = exchange -> {
                byte[] payload = "{\"private\":\"upstream-secret\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"private-upstream\"");
                exchange.getResponseHeaders().set("Allow", "GET");
                exchange.getResponseHeaders().set("Content-Range", "bytes 0-" + (payload.length - 1) + "/" + payload.length);
                exchange.getResponseHeaders().set("Set-Cookie", "SESSION=upstream-secret");
                respond(exchange, status, "application/json", payload);
            };
            var response = invokeSkuOnce(fixture, method, upstream);
            assertProblem(response, 502, "UPSTREAM_RESPONSE_INVALID", true);
            assertThat(response.headers().allValues("X-API-ID")).containsExactly(fixture.apiId());
            assertThat(response.headers().allValues("X-API-Version")).containsExactly("1");
            for (String header : List.of("WWW-Authenticate", "Allow", "Content-Range"))
                assertThat(response.headers().allValues(header)).isEmpty();
            assertThat(new String(response.body(), StandardCharsets.UTF_8)).doesNotContain("upstream-secret", "private-upstream");
            assertThat(upstream.calls.get()).isOne();
            if (method.equals("GET")) InvocationDocumentation.document("invoke-unsupported-status-" + status,
                    response, fixture.secret());
        }
    }

    // 三种特殊状态在五种已支持的方法上使用同一响应边界。
    private static Stream<Arguments> unsupportedUpstreamStatuses() {
        return Stream.of("GET", "POST", "PUT", "PATCH", "DELETE")
                .flatMap(method -> Stream.of(401, 405, 206).map(status -> Arguments.of(method, status)));
    }

    // 上游业务失败保留原始 JSON 和状态，响应头不能冒充平台可信元数据。
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH", "DELETE"})
    void upstreamStatusesAndJsonScalarsRemainRawAndHeadersStayTrusted(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, skuFields(method), 5)) {
            for (int status : List.of(200, 404, 422, 500)) {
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
                var response = invokeSkuOnce(fixture, method, upstream);
                assertUpstream(response, status, payload, fixture);
                assertThat(response.headers().allValues("WWW-Authenticate")).isEmpty();
                assertThat(response.headers().allValues("Location")).isEmpty();
                assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotEqualTo("forged");
            }
            for (String scalar : List.of("null", "true", "9007199254740993", "\"上海\"", "[1,2]")) {
                byte[] payload = scalar.getBytes(StandardCharsets.UTF_8);
                upstream.reply = exchange -> respond(exchange, 200, "application/json", payload);
                assertUpstream(invokeSkuOnce(fixture, method, upstream), 200, payload, fixture);
            }
            assertThat(upstream.calls.get()).isEqualTo(9);
        }
    }

    // 204 保持无正文且无 JSON 类型，重定向不跟随且不泄露 Location。
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH", "DELETE"})
    void noContentAndRedirectResponsesRespectInvocationContract(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, skuFields(method), 5)) {
            upstream.reply = exchange -> respond(exchange, 204, null, new byte[0]);
            var empty = invokeSkuOnce(fixture, method, upstream);
            assertUpstream(empty, 204, new byte[0], fixture);
            assertThat(empty.headers().allValues("Content-Type")).isEmpty();
            upstream.reply = exchange -> {
                exchange.getResponseHeaders().set("Location", upstream.origin() + "/redirect-target");
                respond(exchange, 302, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            };
            var redirected = invokeSkuOnce(fixture, method, upstream);
            assertProblem(redirected, 502, "UPSTREAM_REDIRECT_REJECTED", true);
            assertThat(redirected.headers().allValues("Location")).isEmpty();
            assertThat(upstream.calls.get()).isEqualTo(2);
        }
    }

    // 上游媒体、UTF-8 和单个严格 JSON 校验失败时不能交付预备成功。
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH", "DELETE"})
    void invalidUpstreamBodiesAndMediaArePlatformFailuresWithoutRetry(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, skuFields(method), 5)) {
            for (String media : new String[] {null, "text/html", "application/json;charset=ISO-8859-1"}) {
                upstream.reply = exchange -> respond(exchange, 200, media, "{}".getBytes(StandardCharsets.UTF_8));
                assertProblem(invokeSkuOnce(fixture, method, upstream), 502, "UPSTREAM_RESPONSE_INVALID", true);
            }
            for (byte[] payload : List.of(new byte[] {(byte) 0xc3, 0x28},
                    "{\"a\":1,\"a\":2}".getBytes(StandardCharsets.UTF_8),
                    "{} true".getBytes(StandardCharsets.UTF_8), "not-json".getBytes(StandardCharsets.UTF_8), new byte[0])) {
                upstream.reply = exchange -> respond(exchange, 200, "application/json", payload);
                assertProblem(invokeSkuOnce(fixture, method, upstream), 502, "UPSTREAM_RESPONSE_INVALID", true);
            }
            upstream.reply = exchange -> {
                exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                respond(exchange, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            };
            assertProblem(invokeSkuOnce(fixture, method, upstream), 502, "UPSTREAM_RESPONSE_INVALID", true);
            assertThat(upstream.calls.get()).isEqualTo(9);
        }
    }

    // 总截止时间同时限制首字节等待和持续滴流，不能退化为空闲读取超时。
    @ParameterizedTest
    @CsvSource({"GET,false", "GET,true", "POST,false", "POST,true", "PUT,false", "PUT,true", "PATCH,false", "PATCH,true",
            "DELETE,false", "DELETE,true"})
    void oneSecondDeadlineBoundsFirstByteAndSlowDripWithoutRetry(String method, boolean drip) throws Exception {
        var release = new CountDownLatch(1);
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, skuFields(method), 1)) {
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
            var response = invokeSkuOnce(fixture, method, upstream);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertProblem(response, 504, "UPSTREAM_TIMEOUT", true);
            assertThat(elapsedMillis).as("Published one-second total deadline including body reading").isBetween(700L, 3000L);
            assertThat(upstream.calls.get()).isEqualTo(1);
            if (!drip && method.equals("GET")) InvocationDocumentation.document("invoke-timeout", response, fixture.secret());
            release.countDown();
        } finally {
            release.countDown();
        }
    }

    // 完整响应前断开不能自动重发，缺少响应和截断正文都属于连接故障。
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH", "DELETE"})
    void droppedAndTruncatedResponsesAreConnectionFailuresWithoutRetry(String method) throws Exception {
        try (var raw = new ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"));
             var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            raw.setSoTimeout(15000);
            var calls = new AtomicInteger();
            String api = publish(fixture.admin(), "http://127.0.0.1:" + raw.getLocalPort(), "/broken", method, skuFields(method), 5);
            for (boolean truncated : List.of(false, true)) {
                var served = executor.submit(() -> {
                    try (var socket = raw.accept()) {
                        calls.incrementAndGet();
                        socket.setSoTimeout(15000);
                        consumeHeaders(socket);
                        if (!noBody(method)) {
                            byte[] expected = SKU_BODY.getBytes(StandardCharsets.UTF_8);
                            assertThat(socket.getInputStream().readNBytes(expected.length)).containsExactly(expected);
                        }
                        if (truncated) {
                            socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                    + "Content-Length: 100\r\nConnection: close\r\n\r\n{\"partial\":")
                                    .getBytes(StandardCharsets.US_ASCII));
                            socket.getOutputStream().flush();
                        }
                    }
                    return true;
                });
                assertProblem(send(skuRequest(fixture, api, method)),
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
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH", "DELETE"})
    void refusedConnectionReturnsStablePlatformFailure(String method) throws Exception {
        int closedPort;
        try (var closed = new ServerSocket(0)) { closedPort = closed.getLocalPort(); }
        try (var upstream = new Upstream(); var fixture = fixture(upstream, STRING_FIELD, 5)) {
            String api = publish(fixture.admin(), "http://127.0.0.1:" + closedPort, "/absent", method, skuFields(method), 5);
            var response = send(skuRequest(fixture, api, method));
            assertProblem(response, 502, "UPSTREAM_CONNECTION_FAILED", true);
            assertThat(new String(response.body(), StandardCharsets.UTF_8).contains("127.0.0.1")).isFalse();
        }
    }

    // 上游响应暂停时撤销或禁用必须可提交，在途调用完成后新调用被拒绝。
    @ParameterizedTest
    @CsvSource({"GET,revoke", "GET,disable", "POST,revoke", "POST,disable", "POST,archive",
            "PUT,revoke", "PUT,disable", "PUT,archive", "PATCH,revoke", "PATCH,disable", "PATCH,archive",
            "GET,archive", "DELETE,revoke", "DELETE,disable", "DELETE,archive"})
    void admissionReleasesManagementLockBeforePausedUpstreamResponse(String method, String change) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, namedSkuFields(method), 10, "/private-stock/{sku}");
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            upstream.reply = exchange -> {
                entered.countDown();
                await(release);
                respond(exchange, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            };
            try {
                String target = fixture.apiId() + "/sku/B";
                var inFlight = executor.submit(() -> send(skuRequest(fixture, target, method)));
                await(entered);
                assertThat(upstream.observed.get()).isEqualTo(observedSku(method, "/private-stock/B"));
                if (change.equals("archive")) {
                    String root = "/api/admin/apis/" + fixture.apiId();
                    for (String operation : List.of("/unpublish", "/archive")) {
                        var management = executor.submit(() -> fixture.admin().post(root + operation, ""));
                        assertJson(management.get(3, TimeUnit.SECONDS), 200);
                        assertProblem(send(skuRequest(fixture, target, method)), 404, "INVOCATION_API_NOT_FOUND", false);
                    }
                } else {
                    var management = executor.submit(() -> change.equals("revoke")
                            ? fixture.owner().post("/api/keys/" + fixture.keyId() + "/revoke", "")
                            : fixture.admin().write("/api/admin/users/" + fixture.userId() + "/enabled", "PUT", "{\"enabled\":false}"));
                    assertJson(management.get(3, TimeUnit.SECONDS), 200);
                    assertProblem(send(skuRequest(fixture, target, method)), 401, "API_KEY_INVALID", false);
                }
                assertThat(inFlight.isDone()).isFalse();
                assertThat(upstream.calls.get()).isEqualTo(1);
                release.countDown();
                assertUpstream(inFlight.get(15, TimeUnit.SECONDS), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
                assertThat(upstream.calls.get()).isOne();
            } finally {
                release.countDown();
            }
        } finally {
            release.countDown();
        }
    }

    // 禁用先提交时拒绝调用，重新启用恢复原 Key；撤销仍保持永久。
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH"})
    void disableFirstRejectsAndEnableRestoresOnlyUnrevokedKeys(String method) throws Exception {
        try (var upstream = new Upstream(); var fixture = fixture(upstream, method, skuFields(method), 5)) {
            String account = "/api/admin/users/" + fixture.userId() + "/enabled";
            assertJson(fixture.admin().write(account, "PUT", "{\"enabled\":false}"), 200);
            assertProblem(send(skuRequest(fixture, fixture.apiId(), method)), 401, "API_KEY_INVALID", false);
            assertThat(upstream.calls.get()).isZero();
            assertJson(fixture.admin().write(account, "PUT", "{\"enabled\":true}"), 200);
            assertUpstream(send(skuRequest(fixture, fixture.apiId(), method)), 200, "{}".getBytes(StandardCharsets.UTF_8), fixture);
            assertJson(fixture.owner().login(fixture.username(), PASSWORD), 200);
            assertJson(fixture.owner().post("/api/keys/" + fixture.keyId() + "/revoke", ""), 200);
            assertProblem(send(skuRequest(fixture, fixture.apiId(), method)), 401, "API_KEY_INVALID", false);
            assertThat(upstream.calls.get()).isEqualTo(1);
        }
    }

    // 通过管理员发布完整配置并通过普通用户创建 Key，不直接写入数据库。
    private Fixture fixture(Upstream upstream, String fields, int timeout) throws Exception {
        return fixture(upstream, "GET", fields, timeout);
    }

    // 两种方法共用真实账号、发布及 Key 创建流程。
    private Fixture fixture(Upstream upstream, String method, String fields, int timeout) throws Exception {
        return fixture(upstream, method, fields, timeout, "/private-stock");
    }

    // 按测试提供的真实上游路径或模板发布首版。
    private Fixture fixture(Upstream upstream, String method, String fields, int timeout, String path) throws Exception {
        var admin = new Browser();
        var owner = new Browser();
        try {
            assertJson(admin.login("admin", PASSWORD), 200);
            String username = "invocation-boundary-" + UUID.randomUUID();
            var user = admin.post("/api/admin/users", mapper.createObjectNode().put("username", username).put("password", PASSWORD).toString());
            assertJson(user, 201);
            String userId = json(user).path("id").asText();
            String draftId = createDraft(admin, upstream.origin(), path, method, fields, timeout);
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
        return createDraft(admin, origin, path, "GET", fields, timeout);
    }

    // 显式保存方法和字段位置，允许构造尚不能发布的草稿。
    private String createDraft(Browser admin, String origin, String path, String method, String fields, int timeout) throws Exception {
        String id = UUID.randomUUID().toString();
        var draft = mapper.createObjectNode().put("id", id).put("name", "库存查询")
                .put("description", "独立 HTTP 边界验证").put("method", method)
                .put("upstreamBaseUrl", origin).put("upstreamPath", path).put("upstreamAuth", "NONE")
                .put("timeoutSeconds", timeout).put("requestExample", "{}").put("responseExample", "{}");
        draft.set("inputFields", mapper.readTree(fields));
        assertJson(admin.post(DRAFTS, draft.toString()), 201);
        return id;
    }

    // 返回公开发布编号，不把草稿编号误用为调用标识。
    private String publish(Browser admin, String origin, String path, String fields, int timeout) throws Exception {
        return publish(admin, origin, path, "GET", fields, timeout);
    }

    // 额外上游可独立指定方法，沿用相同的管理会话和调用 Key。
    private String publish(Browser admin, String origin, String path, String method, String fields, int timeout) throws Exception {
        String draft = createDraft(admin, origin, path, method, fields, timeout);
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

    // 使用原始字符串发送 JSON，保留转义、空白和数字原文。
    private HttpRequest.Builder bodyRequest(Fixture fixture, String method, String body) {
        return bodyRequest(fixture, method, HttpRequest.BodyPublishers.ofString(body));
    }

    // 定长、分块和无效字节共用相同的 JSON 请求头。
    private HttpRequest.Builder bodyRequest(Fixture fixture, String method, HttpRequest.BodyPublisher body) {
        return authorized(invocation(fixture), fixture).header("Content-Type", "application/json").method(method, body);
    }

    // 查询方法均不附带正文。
    private static boolean noBody(String method) { return method.equals("GET") || method.equals("DELETE"); }

    // 同一商品字段只随发布方法改变输入位置。
    private static String skuFields(String method) {
        return noBody(method) ? STRING_FIELD : BODY_FIELD;
    }

    // 复用原商品定义，追加同名但独立的 PATH 字段。
    private String namedSkuFields(String method) {
        return mapper.createArrayNode().add(mapper.readTree(skuFields(method)).get(0))
                .add(mapper.readTree(PATH_FIELD).get(0)).toString();
    }

    // 同一商品按版本方法放入查询或正文，供各方法共用上游故障场景。
    private HttpRequest.Builder skuRequest(Fixture fixture, String resource, String method) {
        String path = "/api/invoke/" + resource;
        return noBody(method) ? authorized(path + "?sku=A", fixture).method(method, HttpRequest.BodyPublishers.noBody())
                : authorized(path, fixture).header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(SKU_BODY));
    }

    // 每次调用分别核对增量和受理版本，避免一次漏发抵消另一次重发。
    private HttpResponse<byte[]> invokeSkuOnce(Fixture fixture, String method, Upstream upstream) throws Exception {
        int before = upstream.calls.get();
        var response = send(skuRequest(fixture, fixture.apiId(), method));
        assertThat(upstream.calls.get()).isEqualTo(before + 1);
        assertThat(upstream.observed.get()).isEqualTo(observedSku(method, "/private-stock"));
        assertThat(response.headers().allValues("X-API-ID")).containsExactly(fixture.apiId());
        assertThat(response.headers().allValues("X-API-Version")).containsExactly("1");
        return response;
    }

    // 同时核实真实方法、正文和凭证隔离。
    private static Observed observedSku(String method, String path) {
        return noBody(method) ? new Observed(path, "sku=A", false, false, method, null, ByteBuffer.allocate(0))
                : Observed.body(method, path, SKU_BODY);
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
        if (status != 405) assertThat(response.headers().allValues("Allow")).isEmpty();
        if (status == 401) assertThat(response.headers().allValues("WWW-Authenticate")).containsExactly("Bearer");
    }

    // 已受理结果保留原始状态与字节，绑定本次读取的配置版本。
    private void assertUpstream(HttpResponse<byte[]> response, int status, byte[] bytes, Fixture fixture) {
        assertUpstream(response, status, bytes, fixture.apiId(), 1);
    }

    // 同一编号可以从旧版本和新版本并发返回，按受理版本核对响应。
    private void assertUpstream(HttpResponse<byte[]> response, int status, byte[] bytes, String apiId, int version) {
        assertCommon(response, status, "upstream");
        assertThat(response.body()).containsExactly(bytes);
        if (status != 204) assertThat(response.headers().firstValue("Content-Type").orElseThrow()).isEqualTo("application/json");
        assertThat(response.headers().allValues("X-API-ID")).containsExactly(apiId);
        assertThat(response.headers().allValues("X-API-Version")).containsExactly(Integer.toString(version));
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
                        headers.containsKey("X-CSRF-TOKEN") || headers.containsKey("X-XSRF-TOKEN"),
                        exchange.getRequestMethod(), headers.getFirst("Content-Type"),
                        ByteBuffer.wrap(exchange.getRequestBody().readAllBytes())));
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
