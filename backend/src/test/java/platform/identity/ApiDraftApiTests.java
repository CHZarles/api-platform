package platform.identity;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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

// 通过真实 HTTP、会话和 PostgreSQL 验证草稿契约。
@Testcontainers
@Import({AccountStatusTestFaults.class, ApiDraftTestFaults.class})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class ApiDraftApiTests {
    static final String PASSWORD = "api-draft-test-password";
    static final String PATH = "/api/admin/api-drafts";
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired AuthApiTests.MutableClock clock;

    // 测试数据库独立于本地验收服务。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("bootstrap.admin.username", () -> "admin");
        registry.add("bootstrap.admin.password", () -> PASSWORD);
    }

    // 每个测试开始前重置应用时钟，测试内可按需推进时间。
    @BeforeEach
    void resetClock() {
        clock.setInstant(AuthApiTests.TEST_NOW);
    }

    // 仅名称即可创建，独立读取返回同一编号和草稿状态。
    @Test
    void savesNameOnlyAndReadsPersistedDetail() throws Exception {
        try (var admin = new Browser()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String id = UUID.randomUUID().toString();
            String body = "{\"id\":\"" + id + "\",\"name\":\"库存查询\"}";
            var created = admin.write(PATH, "POST", body);
            assertThat(created.statusCode()).isEqualTo(201);
            assertThat(created.headers().firstValue("Location").orElseThrow()).isEqualTo(PATH + "/" + id);
            JsonNode expected = mapper.readTree(body.replace("}", ",\"status\":\"DRAFT\"}"));
            assertThat(mapper.readTree(created.body())).isEqualTo(expected);
            var detail = admin.get(PATH + "/" + id);
            assertThat(detail.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(detail.body())).isEqualTo(expected);
            assertThat(detail.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
            AuthDocumentation.documentDraft("create-draft", created, admin.cookie(), body, mapper);
            AuthDocumentation.documentDraft("draft-detail", detail, admin.cookie(), "", mapper);
            var list = admin.get(PATH);
            assertThat(list.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(list.body()).path("items").toString()).contains(id);
            AuthDocumentation.documentDraft("list-drafts", list, admin.cookie(), "", mapper);
        }
    }

    // 完整配置、同名记录及示例原文分别保存；列表不携带详情配置。
    @Test
    void preservesFullConfigurationAndDistinctSameNameDrafts() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String first = UUID.randomUUID().toString();
            var body = mapper.createObjectNode();
            body.put("id", first).put("name", "库存查询").put("description", "第一份\n说明")
                    .put("method", "GET").put("upstreamBaseUrl", "HTTP://[::1]:18082/").put("upstreamPath", "/stock%20count")
                    .put("upstreamAuth", "NONE").put("timeoutSeconds", 120)
                    .put("requestExample", " { \"count\":9007199254740993, \"scale\":1e9999 } ")
                    .put("responseExample", "null");
            body.set("inputFields", mapper.readTree("[{\"required\":false},{},{\"name\":\"库存\",\"location\":\"BODY\",\"type\":\"ARRAY\"}]"));
            var created = admin.write(PATH, "POST", body.toString());
            assertThat(created.statusCode()).isEqualTo(201);
            var expected = body.deepCopy().put("status", "DRAFT");
            assertThat(mapper.readTree(admin.get(PATH + "/" + first).body())).isEqualTo(expected);
            String second = UUID.randomUUID().toString();
            String other = "{\"id\":\"" + second + "\",\"name\":\"库存查询\",\"description\":\"第二份\"}";
            assertThat(admin.write(PATH, "POST", other).statusCode()).isEqualTo(201);
            assertThat(mapper.readTree(admin.get(PATH + "/" + second).body()).path("description").asText()).isEqualTo("第二份");
            assertThat(mapper.readTree(admin.get(PATH + "/" + first).body())).isEqualTo(expected);
            assertProblem(admin.write(PATH, "POST", other.replace(second, first)), 409, "DRAFT_ID_EXISTS");
            assertThat(mapper.readTree(admin.get(PATH + "/" + first).body())).isEqualTo(expected);
            for (JsonNode item : mapper.readTree(admin.get(PATH).body()).path("items")) {
                assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "name", "status");
            }
        }
    }

    // 缺项、显式空集合、空行和 JSON 空值示例保持各自语义。
    @Test
    void distinguishesMissingEmptyAndPartialValues() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            for (String extra : java.util.List.of("", ",\"inputFields\":null,\"description\":\"\"",
                    ",\"inputFields\":[]", ",\"inputFields\":[{}]", ",\"inputFields\":[{\"required\":false,\"name\":null}]",
                    ",\"upstreamPath\":\"/alone\",\"requestExample\":\"null\"")) {
                String id = UUID.randomUUID().toString();
                var created = admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"仅名称\"" + extra + "}");
                assertThat(created.statusCode()).as(extra).isEqualTo(201);
                var stored = mapper.readTree(admin.get(PATH + "/" + id).body());
                assertThat(stored).isEqualTo(mapper.readTree(created.body()));
                if (extra.contains("[]")) assertThat(stored.path("inputFields").size()).isZero();
                if (extra.contains("[{}]")) assertThat(stored.path("inputFields").get(0).isEmpty()).isTrue();
                if (extra.contains("false")) assertThat(stored.path("inputFields").get(0).path("required").booleanValue()).isFalse();
                if (extra.contains("null,\"description")) assertThat(stored.has("inputFields") || stored.has("description")).isFalse();
            }
        }
    }

    // 多个错误一并定位，错误响应不回显任意未知字段或提交值。
    @Test
    void rejectsIndependentFieldErrorsWithoutInserting() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            String body = "{\"id\":\"" + id + "\",\"name\":\"库存查询\",\"upstreamBaseUrl\":\"secret-invalid-origin\","
                    + "\"inputFields\":[{\"required\":\"false\",\"secret-member\":true}],\"requestExample\":\"{bad}\",\"secret-root\":true}";
            var invalid = admin.write(PATH, "POST", body);
            assertProblem(invalid, 400, "VALIDATION_FAILED");
            assertThat(invalid.body()).doesNotContain("secret-");
            assertThat(mapper.readTree(invalid.body()).path("errors").valueStream().map(item -> item.path("field").asText()).toList())
                    .contains("$", "upstreamBaseUrl", "inputFields[0]", "inputFields[0].required", "requestExample");
            assertProblem(admin.get(PATH + "/" + id), 404, "DRAFT_NOT_FOUND");
            AuthDocumentation.documentDraft("draft-invalid", invalid, admin.cookie(), body, mapper);
        }
    }

    // 按字段表验证格式、类型、码点长度、Unicode 空白、数组数量与枚举边界。
    @Test
    void validatesAllProvidedValuesWithoutImplicitConversions() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String[][] cases = {
                    {"\"name\":null", "name", "REQUIRED"}, {"\"name\":\"\\u0085\\u00a0\"", "name", "REQUIRED"},
                    {"\"name\":1", "name", "INVALID_TYPE"}, {"\"name\":\"" + "名".repeat(129) + "\"", "name", "OUT_OF_RANGE"},
                    {"\"description\":false", "description", "INVALID_TYPE"}, {"\"description\":\"" + "x".repeat(4097) + "\"", "description", "OUT_OF_RANGE"},
                    {"\"description\":\"\\u0000\"", "description", "INVALID_FORMAT"}, {"\"description\":\"\\ud800\"", "description", "INVALID_FORMAT"},
                    {"\"method\":\"POST\"", "method", "INVALID_FORMAT"}, {"\"upstreamAuth\":\"BEARER\"", "upstreamAuth", "INVALID_FORMAT"},
                    {"\"timeoutSeconds\":\"30\"", "timeoutSeconds", "INVALID_TYPE"}, {"\"timeoutSeconds\":1e1", "timeoutSeconds", "INVALID_TYPE"},
                    {"\"timeoutSeconds\":1.0", "timeoutSeconds", "INVALID_TYPE"}, {"\"timeoutSeconds\":0", "timeoutSeconds", "OUT_OF_RANGE"},
                    {"\"timeoutSeconds\":121", "timeoutSeconds", "OUT_OF_RANGE"}, {"\"timeoutSeconds\":999999999999", "timeoutSeconds", "OUT_OF_RANGE"},
                    {"\"inputFields\":[null]", "inputFields[0]", "INVALID_TYPE"}, {"\"inputFields\":{}", "inputFields", "INVALID_TYPE"},
                    {"\"inputFields\":[" + "{},".repeat(100) + "{}]", "inputFields", "OUT_OF_RANGE"},
                    {"\"inputFields\":[{\"location\":\"HEADER\",\"type\":\"INT\",\"name\":\"\"}]", "inputFields[0].location", "INVALID_FORMAT"},
                    {"\"requestExample\":\"\"", "requestExample", "INVALID_FORMAT"}, {"\"requestExample\":\"{\\\"x\\\":1,\\\"x\\\":2}\"", "requestExample", "INVALID_FORMAT"},
                    {"\"responseExample\":\"true false\"", "responseExample", "INVALID_FORMAT"},
                    {"\"id\":\"00000000-0000-1000-8000-000000000000\"", "id", "INVALID_FORMAT"}
            };
            for (String[] entry : cases) {
                String id = UUID.randomUUID().toString();
                String base = "{\"id\":\"" + id + "\",\"name\":\"有效名称\"";
                if (entry[0].startsWith("\"name\"")) base = "{\"id\":\"" + id + "\"";
                if (entry[0].startsWith("\"id\"")) base = "{\"name\":\"有效名称\"";
                var invalid = admin.write(PATH, "POST", base + "," + entry[0] + "}");
                assertProblem(invalid, 400, "VALIDATION_FAILED");
                assertThat(mapper.readTree(invalid.body()).path("errors").toString()).as(entry[0]).contains("\"field\":\"" + entry[1] + "\"", "\"code\":\"" + entry[2] + "\"");
                assertProblem(admin.get(PATH + "/" + id), 404, "DRAFT_NOT_FOUND");
            }
            assertProblem(admin.write(PATH, "POST", "{}"), 400, "VALIDATION_FAILED");
            String unicode = "😀".repeat(128);
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + UUID.randomUUID() + "\",\"name\":\"" + unicode + "\"}").statusCode()).isEqualTo(201);
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + UUID.randomUUID() + "\",\"name\":\"\\ufeff\"}").statusCode()).isEqualTo(201);
        }
    }

    // 原点与固定路径只做 URI 校验，包括本机、内网和元数据地址。
    @Test
    void validatesUriSyntaxWithoutResolvingOrCallingUpstream() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var upstream = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            exchange.close();
        });
        upstream.start();
        try (var admin = new Browser(); var probe = HttpClient.newHttpClient()) {
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            assertThat(probe.send(HttpRequest.newBuilder(URI.create(origin)).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            assertThat(calls.get()).isEqualTo(1);
            calls.set(0);
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"上游不调用\",\"upstreamBaseUrl\":\"" + origin + "\",\"upstreamPath\":\"/stock\"}").statusCode()).isEqualTo(201);
            assertThat(admin.get(PATH + "/" + id).statusCode()).isEqualTo(200);
            for (String base : java.util.List.of("https://example.invalid/", "http://10.0.0.1:1", "http://169.254.169.254", "http://[::1]:65535")) {
                assertThat(admin.write(PATH, "POST", "{\"id\":\"" + UUID.randomUUID() + "\",\"name\":\"原点\",\"upstreamBaseUrl\":\"" + base + "\"}").statusCode()).as(base).isEqualTo(201);
            }
            for (String base : java.util.List.of("", "http://user:pass@example.com", "http://host/path", "http://host?x=1", "http://host#x", "ftp://host", "http://host:0", "http://host:65536", "http://host:", "http://host:abc", "http:///")) {
                assertProblem(admin.write(PATH, "POST", "{\"id\":\"" + UUID.randomUUID() + "\",\"name\":\"原点\",\"upstreamBaseUrl\":\"" + base + "\"}"), 400, "VALIDATION_FAILED");
            }
            for (String path : java.util.List.of("", "relative", "//host/path", "/a b", "/a?b", "/a#b", "/{id}", "/bad%2", "/bad%GG")) {
                assertProblem(admin.write(PATH, "POST", "{\"id\":\"" + UUID.randomUUID() + "\",\"name\":\"路径\",\"upstreamPath\":\"" + path + "\"}"), 400, "VALIDATION_FAILED");
            }
            assertThat(admin.get("/api/invoke/" + id).statusCode()).isGreaterThanOrEqualTo(400);
            assertThat(admin.get("/api/apis/" + id + "/invoke").statusCode()).isGreaterThanOrEqualTo(400);
            assertThat(calls.get()).isZero();
        } finally {
            upstream.stop(0);
        }
    }

    // 实际 UTF-8 字节数、严格 JSON 和容器深度均在字段校验前检查。
    @Test
    void enforcesStrictJsonBytesDepthAndMediaTypes() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String token = admin.csrf();
            for (String body : java.util.List.of("", "[]", "null", "{} {}", "{\"x\":{\"a\":1,\"a\":2}}", "{\"name\":\"a\",\"name\":\"b\"}", "{\"x\":NaN}", "{\"x\":01}", "/*x*/{}", "[".repeat(65) + "0" + "]".repeat(65))) {
                assertProblem(admin.send(admin.json(PATH, "POST", body, token)), 400, "INVALID_REQUEST");
            }
            for (String media : java.util.List.of("text/plain", "application/json;charset=ISO-8859-1", "application/json;charset=UTF-16", "application/invalid")) {
                assertProblem(admin.send(admin.request(PATH).header("Content-Type", media).header("X-CSRF-TOKEN", token).POST(HttpRequest.BodyPublishers.ofString("{}"))), 415, "UNSUPPORTED_MEDIA_TYPE");
            }
            assertProblem(admin.send(admin.request(PATH).header("Content-Type", "application/json").header("X-CSRF-TOKEN", token)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[]{(byte) 0xff}))), 400, "INVALID_REQUEST");
            String id = UUID.randomUUID().toString();
            String base = "{\"id\":\"" + id + "\",\"name\":\"字节边界\"}";
            int remaining = 256 * 1024 - base.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            String exact = base + " ".repeat(remaining);
            assertThat(admin.write(PATH, "POST", exact).statusCode()).isEqualTo(201);
            assertProblem(admin.write(PATH, "POST", exact + " "), 413, "DRAFT_BODY_TOO_LARGE");
            String example = "[".repeat(64) + "0" + "]".repeat(64);
            var accepted = mapper.createObjectNode().put("id", UUID.randomUUID().toString()).put("name", "深度").put("requestExample", example);
            assertThat(admin.write(PATH, "POST", accepted.toString()).statusCode()).isEqualTo(201);
            accepted.put("id", UUID.randomUUID().toString()).put("requestExample", "[" + example + "]");
            assertProblem(admin.write(PATH, "POST", accepted.toString()), 400, "VALIDATION_FAILED");
            for (String path : java.util.List.of(PATH + "?x=1", PATH + "?after=", PATH + "?after=bad", PATH + "?after=" + id + "&after=" + id,
                    PATH + "/BAD", PATH + "/" + id + "?after=" + id)) assertProblem(admin.get(path), 400, "INVALID_REQUEST");
            assertProblem(admin.write(PATH + "?after=" + id, "POST", base), 400, "INVALID_REQUEST");
        }
    }

    // 51 条记录的游标分页不重不漏，详情不依赖是否出现在首页。
    @Test
    void paginatesByUuidWithoutReadingConfigurations() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            jdbc.update("DELETE FROM api_draft");
            assertThat(mapper.readTree(admin.get(PATH).body())).isEqualTo(mapper.readTree("{\"items\":[],\"nextAfter\":null}"));
            var ids = new java.util.TreeSet<String>();
            for (int index = 0; index < 51; index++) {
                String id = UUID.randomUUID().toString();
                ids.add(id);
                assertThat(admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"同名\"}").statusCode()).isEqualTo(201);
            }
            JsonNode page = mapper.readTree(admin.get(PATH).body());
            assertThat(page.path("items").size()).isEqualTo(50);
            var seen = new java.util.ArrayList<>(page.path("items").valueStream().map(item -> item.path("id").asText()).toList());
            assertThat(page.path("nextAfter").asText()).isEqualTo(seen.getLast());
            JsonNode last = mapper.readTree(admin.get(PATH + "?after=" + page.path("nextAfter").asText()).body());
            assertThat(last.path("items").size()).isEqualTo(1);
            assertThat(last.path("nextAfter").isNull()).isTrue();
            seen.addAll(last.path("items").valueStream().map(item -> item.path("id").asText()).toList());
            assertThat(seen).containsExactlyElementsOf(ids);
            assertThat(admin.get(PATH + "/" + ids.last()).statusCode()).isEqualTo(200);
        }
    }

    // 会话与角色拒绝优先于草稿字段解析，普通用户不能探测编号。
    @Test
    void enforcesAnonymousOrdinaryRestrictedAndRevokedIdentities() throws Exception {
        try (var admin = new Browser(); var anonymous = new Browser(); var ordinary = new Browser(); var restricted = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            assertProblem(anonymous.get(PATH), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(anonymous.get(PATH + "/" + id), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(anonymous.write(PATH, "POST", "{}"), 401, "AUTHENTICATION_REQUIRED");
            String username = "draft-" + UUID.randomUUID();
            long user = createUser(admin, username);
            ordinary.login(username);
            assertProblem(ordinary.get(PATH), 403, "ADMIN_REQUIRED");
            assertProblem(ordinary.get(PATH + "/" + id), 403, "ADMIN_REQUIRED");
            assertProblem(ordinary.write(PATH, "POST", "{}"), 403, "ADMIN_REQUIRED");
            assertProblem(ordinary.send(ordinary.json(PATH, "POST", "{}", "invalid")), 403, "CSRF_TOKEN_INVALID");
            jdbc.update("UPDATE platform_user SET role = 'ADMIN', must_change_password = true WHERE id = ?", user);
            restricted.login(username);
            assertProblem(restricted.get(PATH), 403, "PASSWORD_CHANGE_REQUIRED");
            assertProblem(restricted.get(PATH + "/" + id), 403, "PASSWORD_CHANGE_REQUIRED");
            assertProblem(restricted.write(PATH, "POST", "{}"), 403, "PASSWORD_CHANGE_REQUIRED");
            for (String change : java.util.List.of("enabled = false", "role = 'USER'", "must_change_password = true", "auth_version = auth_version + 1")) {
                jdbc.update("UPDATE platform_user SET enabled = true, role = 'ADMIN', must_change_password = false WHERE id = ?", user);
                try (var stale = new Browser()) {
                    stale.login(username);
                    String token = stale.csrf();
                    jdbc.update("UPDATE platform_user SET " + change
                            + (change.startsWith("auth_version") ? "" : ", auth_version = auth_version + 1") + " WHERE id = ?", user);
                    assertProblem(stale.get(PATH), 401, "AUTHENTICATION_REQUIRED");
                    assertProblem(stale.get(PATH + "/" + id), 401, "AUTHENTICATION_REQUIRED");
                    assertProblem(stale.send(stale.json(PATH, "POST", "{}", token)), 401, "AUTHENTICATION_REQUIRED");
                }
            }
        }
    }

    // 两名正常管理员共享已保存草稿，过期会话拒绝全部入口。
    @Test
    void sharesDraftsAmongAdministratorsAndRejectsExpiredSession() throws Exception {
        try (var admin = new Browser(); var second = new Browser()) {
            JsonNode identity = mapper.readTree(admin.login("admin").body());
            long user = createUser(admin, "draft-admin-" + UUID.randomUUID());
            jdbc.update("UPDATE platform_user SET role = 'ADMIN' WHERE id = ?", user);
            second.login(jdbc.queryForObject("SELECT username FROM platform_user WHERE id = ?", String.class, user));
            String id = UUID.randomUUID().toString();
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"共享\"}").statusCode()).isEqualTo(201);
            assertThat(second.get(PATH + "/" + id).statusCode()).isEqualTo(200);
            assertThat(second.get(PATH).body()).contains(id);
            String token = admin.csrf();
            clock.setInstant(java.time.Instant.parse(identity.path("expiresAt").asText()));
            assertProblem(admin.get(PATH), 401, "SESSION_EXPIRED");
            assertProblem(admin.get(PATH + "/" + id), 401, "SESSION_EXPIRED");
            assertProblem(admin.send(admin.json(PATH, "POST", "{}", token)), 401, "SESSION_EXPIRED");
        }
    }

    // 开启、锁内读取及插入故障确认未保存，提交确认丢失只可按编号核对。
    @ParameterizedTest
    @ValueSource(strings = {"begin", "locked-read", "draft-write", "commit"})
    void distinguishesConfirmedRollbackAndUnknownCommit(String fault) throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            String body = "{\"id\":\"" + id + "\",\"name\":\"事务结果\"}";
            var response = admin.send(admin.json(PATH, "POST", body, admin.csrf()).header(AccountStatusTestFaults.HEADER, fault));
            assertProblem(response, 503, fault.equals("commit") ? "DRAFT_CREATE_OUTCOME_UNKNOWN" : "DRAFT_CREATE_FAILED");
            assertThat(admin.get(PATH + "/" + id).statusCode()).isEqualTo(fault.equals("commit") ? 200 : 404);
            if (fault.equals("commit")) AuthDocumentation.documentDraft("draft-outcome-unknown", response, admin.cookie(), body, mapper);
        }
    }

    // 查询失败与不存在不同，解除单次故障后仍读到同一条记录。
    @Test
    void reportsListAndDetailReadFailuresWithoutLosingData() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"读取恢复\"}").statusCode()).isEqualTo(201);
            assertProblem(admin.send(admin.request(PATH).header(AccountStatusTestFaults.HEADER, "draft-list-read").GET()), 503, "DRAFT_READ_FAILED");
            assertProblem(admin.send(admin.request(PATH + "/" + id).header(AccountStatusTestFaults.HEADER, "draft-detail-read").GET()), 503, "DRAFT_READ_FAILED");
            assertThat(admin.get(PATH).body()).contains(id);
            assertThat(admin.get(PATH + "/" + id).statusCode()).isEqualTo(200);
        }
    }

    // 过滤器通过后先失权或到期，锁内复核仍禁止插入。
    @ParameterizedTest
    @ValueSource(strings = {"role", "enabled", "reset-password", "expiry"})
    void rechecksAuthorityInsideTheCreatingTransaction(String change) throws Exception {
        try (var control = new Browser(); var actor = new Browser(); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            control.login("admin");
            String name = "draft-actor-" + UUID.randomUUID();
            long user = createUser(control, name);
            jdbc.update("UPDATE platform_user SET role = 'ADMIN' WHERE id = ?", user);
            JsonNode identity = mapper.readTree(actor.login(name).body());
            String id = UUID.randomUUID().toString();
            var request = actor.json(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"过时权限\"}", actor.csrf())
                    .header(AccountStatusTestFaults.HEADER, "before-management");
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var pending = executor.submit(() -> actor.send(request));
            try {
                gate.awaitReached();
                if (change.equals("expiry")) clock.setInstant(java.time.Instant.parse(identity.path("expiresAt").asText()));
                else {
                    String body = switch (change) {
                        case "role" -> "{\"role\":\"USER\"}";
                        case "enabled" -> "{\"enabled\":false}";
                        default -> "{\"temporaryPassword\":\"draft-temporary-password\"}";
                    };
                    assertThat(control.write("/api/admin/users/" + user + "/" + change, change.equals("reset-password") ? "POST" : "PUT", body).statusCode())
                            .isEqualTo(change.equals("reset-password") ? 204 : 200);
                }
            } finally {
                gate.resume.countDown();
            }
            assertProblem(pending.get(15, java.util.concurrent.TimeUnit.SECONDS), 401, change.equals("expiry") ? "SESSION_EXPIRED" : "AUTHENTICATION_REQUIRED");
            clock.setInstant(AuthApiTests.TEST_NOW);
            assertProblem(control.get(PATH + "/" + id), 404, "DRAFT_NOT_FOUND");
        }
    }

    // 未提交时读取可为 404，提交后按同一编号重读可见。
    @Test
    void readBeforeCommitMayMissThenFindsCommittedDraft() throws Exception {
        try (var admin = new Browser(); var reader = new Browser(); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            admin.login("admin");
            reader.login("admin");
            String id = UUID.randomUUID().toString();
            var request = admin.json(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"提交交错\"}", admin.csrf())
                    .header(AccountStatusTestFaults.HEADER, "draft-before-commit");
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var pending = executor.submit(() -> admin.send(request));
            try {
                gate.awaitReached();
                assertProblem(reader.get(PATH + "/" + id), 404, "DRAFT_NOT_FOUND");
            } finally {
                gate.resume.countDown();
            }
            assertThat(pending.get(15, java.util.concurrent.TimeUnit.SECONDS).statusCode()).isEqualTo(201);
            assertThat(reader.get(PATH + "/" + id).statusCode()).isEqualTo(200);
        }
    }

    // 同编号并发只插入一份，失败请求不得覆盖获胜内容。
    @Test
    void concurrentSameIdCreatesExactlyOneRecord() throws Exception {
        try (var first = new Browser(); var second = new Browser(); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            first.login("admin");
            second.login("admin");
            String id = UUID.randomUUID().toString();
            var firstRequest = first.json(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"first\"}", first.csrf());
            var secondRequest = second.json(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"second\"}", second.csrf());
            var one = executor.submit(() -> first.send(firstRequest));
            var two = executor.submit(() -> second.send(secondRequest));
            var firstResult = one.get(15, java.util.concurrent.TimeUnit.SECONDS);
            var secondResult = two.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(java.util.List.of(firstResult.statusCode(), secondResult.statusCode())).containsExactlyInAnyOrder(201, 409);
            assertThat(mapper.readTree(first.get(PATH + "/" + id).body()).path("name").asText())
                    .isEqualTo(firstResult.statusCode() == 201 ? "first" : "second");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft WHERE id = ?", Long.class, UUID.fromString(id))).isEqualTo(1L);
        }
    }

    // 客户端在实际提交后断开，按原编号仍只读到一份记录。
    @Test
    void lostResponseCanBeReconciledByTheOriginalId() throws Exception {
        try (var admin = new Browser(); var socket = new java.net.Socket("localhost", port)) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            String body = "{\"id\":\"" + id + "\",\"name\":\"response lost\"}";
            String token = admin.csrf();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            String request = "POST " + PATH + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + body.length() + "\r\nCookie: SESSION=" + admin.cookie()
                    + "\r\nX-CSRF-TOKEN: " + token + "\r\n" + AccountStatusTestFaults.HEADER + ": response-lost\r\nConnection: close\r\n\r\n" + body;
            socket.getOutputStream().write(request.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            try {
                gate.awaitReached();
                socket.close();
            } finally {
                gate.resume.countDown();
            }
            assertThat(admin.get(PATH + "/" + id).statusCode()).isEqualTo(200);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft WHERE id = ?", Long.class, UUID.fromString(id))).isEqualTo(1L);
        }
    }

    // 用真实开户接口准备权限测试的账号。
    long createUser(Browser admin, String username) throws Exception {
        var created = admin.write("/api/admin/users", "POST", "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        return Long.parseLong(mapper.readTree(created.body()).path("id").asText());
    }

    // 错误码与请求编号保持公共错误结构。
    void assertProblem(HttpResponse<String> response, int status, String code) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(mapper.readTree(response.body()).path("code").asText()).isEqualTo(code);
        assertThat(mapper.readTree(response.body()).path("request_id").asText())
                .isEqualTo(response.headers().firstValue("X-Request-ID").orElseThrow());
    }

    class Browser implements AutoCloseable {
        final HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();

        // 使用随机端口构造本次测试的请求。
        HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        }

        // 读请求不依赖 CSRF。
        HttpResponse<String> get(String path) throws Exception {
            return send(request(path).GET());
        }

        // 获取当前会话的写令牌。
        String csrf() throws Exception {
            var response = get("/api/auth/csrf");
            assertThat(response.statusCode()).isEqualTo(200);
            return mapper.readTree(response.body()).path("token").asText();
        }

        // 登录经过真实安全过滤器。
        HttpResponse<String> login(String username) throws Exception {
            return send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(
                            "username=" + username + "&password=" + PASSWORD)));
        }

        // 为管理写入准备正确的令牌。
        HttpResponse<String> write(String path, String method, String body) throws Exception {
            return send(json(path, method, body, csrf()));
        }

        // 显式令牌便于固定并发交错。
        HttpRequest.Builder json(String path, String method, String body, String token) {
            return request(path).header("Content-Type", "application/json").header("X-CSRF-TOKEN", token)
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        }

        // 返回原始 HTTP 回执用于契约与文档断言。
        HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        // 读取会话 Cookie，供断连请求和文档生成使用；文档输出前会脱敏。
        String cookie() {
            return ((CookieManager) client.cookieHandler().orElseThrow()).getCookieStore().getCookies().stream()
                    .filter(cookie -> cookie.getName().equals("SESSION")).findFirst().orElseThrow().getValue();
        }

        // 释放每个独立客户端。
        @Override
        public void close() {
            client.close();
        }
    }
}
