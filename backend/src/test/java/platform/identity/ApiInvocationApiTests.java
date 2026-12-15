package platform.identity;

import com.sun.net.httpserver.HttpServer;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

// 通过真实管理 HTTP、独立临时库和模拟上游验证普通用户的首次 Key 调用。
@Testcontainers
@Isolated
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class ApiInvocationApiTests {
    private static final String PASSWORD = "api-invocation-test-password";
    private static final String DRAFTS_PATH = "/api/admin/api-drafts";
    private static final String STOCK = " {\n  \"warehouse\": \"上海\", \"count\": 9007199254740993\n} \n";
    @AutoClose static HttpsUpstream stock;
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;

    private record ObservedRequest(String method, String path, String rawQuery,
                                   boolean authorizationPresent, boolean cookiePresent, boolean csrfPresent) { }

    private record ObservedBody(ObservedRequest request, String contentType, byte[] body) { }

    // 启动应用前建立本类专用的 HTTPS 上游和信任库。
    @BeforeAll
    static void startStock(@TempDir Path directory) throws Exception {
        stock = new HttpsUpstream(directory, STOCK.getBytes(StandardCharsets.UTF_8));
    }

    // 只连接本类的临时 PostgreSQL，并由正式初始化流程创建管理员。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("bootstrap.admin.username", () -> "admin");
        registry.add("bootstrap.admin.password", () -> PASSWORD);
        registry.add("api.upstream-token.key-file", stock::keyFile);
    }

    // 普通用户从目录取得调用路径，平台仅向 HTTPS 上游发送已发布版本的凭据。
    @Test
    void ordinaryUserInvokesHttpsStockGetWithPublishedBearer() throws Exception {
        assertThat(stock.healthStatus()).isEqualTo(204);
        try (var admin = new Browser(); var ordinary = new Browser(); var caller = HttpClient.newHttpClient()) {
            assertJsonResponse(admin.login("admin"), 200);
            String draftId = UUID.randomUUID().toString();
            String draftPath = DRAFTS_PATH + "/" + draftId;
            String token = "stock-A." + UUID.randomUUID() + "~+/==";
            var fields = mapper.readTree("""
                    [{"location":"PATH","name":"sku","type":"STRING","required":true},
                     {"location":"QUERY","name":"q","type":"STRING","required":false}]
                    """);
            var configuration = mapper.createObjectNode().put("name", "库存查询").put("method", "GET")
                    .put("upstreamBaseUrl", stock.origin()).put("upstreamPath", "/stock/{sku}")
                    .put("upstreamAuth", "BEARER").put("timeoutSeconds", 5);
            configuration.set("inputFields", fields);
            var draft = configuration.deepCopy().put("id", draftId).put("upstreamToken", token);
            var created = admin.post(DRAFTS_PATH, draft.toString());
            assertJsonResponse(created, 201);
            configuration.put("upstreamTokenConfigured", true);
            var expected = configuration.deepCopy().put("id", draftId).put("status", "DRAFT");
            assertThat(expected.equals(mapper.readTree(created.body()))).as("Created draft metadata").isTrue();
            var saved = admin.get(draftPath);
            assertJsonResponse(saved, 200);
            assertThat(expected.equals(mapper.readTree(saved.body()))).as("Persisted draft metadata").isTrue();

            var published = admin.post(draftPath + "/publication", "{\"revision\":0}");
            assertJsonResponse(published, 200);
            var version = mapper.readTree(published.body());
            String apiId = version.path("apiId").asText();
            assertThat(apiId).isNotBlank().isNotEqualTo(draftId);
            var receipt = mapper.createObjectNode().put("apiId", apiId).put("sourceDraftId", draftId)
                    .put("sourceRevision", 0).put("versionNumber", 1);
            receipt.set("configuration", configuration.put("timeoutDefaulted", false));
            assertThat(receipt.equals(version)).as("Published version metadata").isTrue();

            String username = "stock-owner-" + UUID.randomUUID();
            var account = admin.post("/api/admin/users", mapper.createObjectNode()
                    .put("username", username).put("password", PASSWORD).toString());
            assertJsonResponse(account, 201);
            var user = mapper.readTree(account.body());
            assertThat(user.path("role").asText()).isEqualTo("USER");
            var login = ordinary.login(username);
            assertJsonResponse(login, 200);
            assertThat(mapper.readTree(login.body()).path("user")).isEqualTo(user);
            String catalogPath = "/api/catalog/" + apiId;
            var detail = ordinary.get(catalogPath);
            assertJsonResponse(detail, 200);
            var catalog = mapper.readTree(detail.body());
            var publicFields = mapper.createObjectNode().put("apiId", apiId).put("versionNumber", 1)
                    .put("name", "库存查询").put("method", "GET").put("invocationPath", "/api/invoke/" + apiId);
            publicFields.set("inputFields", fields);
            assertThat(publicFields.equals(catalog)).as("Catalog contains only public fields").isTrue();
            var reread = ordinary.get(catalogPath);
            assertJsonResponse(reread, 200);
            assertThat(publicFields.equals(mapper.readTree(reread.body()))).as("Catalog reread").isTrue();

            var key = ordinary.post("/api/keys", mapper.createObjectNode().put("id", UUID.randomUUID().toString()).toString());
            assertJsonResponse(key, 201);
            String secret = mapper.readTree(key.body()).path("secret").asText();
            assertThat(secret.matches("apk_[A-Za-z0-9_-]{43}")).isTrue();
            assertThat(caller.cookieHandler()).isEmpty();
            String path = catalog.path("invocationPath").asText() + "/sku/42?q=a%20b";
            var invocation = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + secret)
                    .header("X-CSRF-TOKEN", "caller-csrf").header("X-Custom", "caller-only").GET().build();
            assertThat(stock.requests().size()).isZero();
            var response = caller.send(invocation, HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).containsExactly(STOCK.getBytes(StandardCharsets.UTF_8));
            assertThat(response.headers().allValues("Content-Type")).containsExactly("application/json");
            assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
            assertThat(response.headers().allValues("X-API-Response-Source")).containsExactly("upstream");
            assertThat(response.headers().allValues("X-API-ID")).containsExactly(apiId);
            assertThat(response.headers().allValues("X-API-Version")).containsExactly("1");
            assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotBlank();
            assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
            assertThat(stock.requests().size()).isOne();
            var request = stock.requests().getFirst();
            assertThat(request.method()).isEqualTo("GET");
            assertThat(request.target()).isEqualTo("/stock/42?q=a%20b");
            var headers = request.headers();
            assertThat(headers.allValues("Authorization").equals(List.of("Bearer " + token)))
                    .as("Exactly one Authorization with the published Token").isTrue();
            for (String name : List.of("Proxy-Authorization", "Cookie", "Cookie2", "X-CSRF-TOKEN", "X-XSRF-TOKEN", "X-Custom"))
                assertThat(headers.allValues(name).isEmpty()).as("No forwarded %s", name).isTrue();
            assertThat(headers.map().values().stream().flatMap(List::stream).noneMatch(value -> value.contains(secret)))
                    .as("No platform Key in upstream headers").isTrue();
        }
    }

    // 普通用户仅凭自己的 Key 调用发布版本，收到原始 JSON 且上游只执行一次。
    @Test
    void ordinaryUserInvokesPublishedGetWithOnlyApiKeyAndReceivesOriginalUpstreamBytes() throws Exception {
        byte[] payload = " {\n  \"warehouse\": \"上海\",\n  \"count\": 9007199254740993\n} \n"
                .getBytes(StandardCharsets.UTF_8);
        String upstreamPath = "/private-invocation-stock";
        var requests = new AtomicInteger();
        var observed = new AtomicReference<ObservedRequest>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            upstream.createContext("/health", exchange -> {
                try {
                    exchange.sendResponseHeaders(204, -1);
                } finally {
                    exchange.close();
                }
            });
            upstream.createContext("/", exchange -> {
                requests.incrementAndGet();
                var headers = exchange.getRequestHeaders();
                observed.set(new ObservedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                        exchange.getRequestURI().getRawQuery(),
                        headers.containsKey("Authorization") || headers.containsKey("Proxy-Authorization"),
                        headers.containsKey("Cookie") || headers.containsKey("Cookie2"),
                        headers.containsKey("X-CSRF-TOKEN") || headers.containsKey("X-XSRF-TOKEN")));
                try {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, payload.length);
                    exchange.getResponseBody().write(payload);
                } finally {
                    exchange.close();
                }
            });
            upstream.start();
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            try (var admin = new Browser(); var ordinary = new Browser(); var caller = HttpClient.newHttpClient()) {
                assertThat(caller.cookieHandler()).isEmpty();
                var health = caller.send(HttpRequest.newBuilder(URI.create(origin + "/health"))
                        .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.discarding());
                assertThat(health.statusCode()).isEqualTo(204);
                assertThat(requests.get()).isZero();

                var adminLogin = admin.login("admin");
                assertJsonResponse(adminLogin, 200);
                String adminId = mapper.readTree(adminLogin.body()).path("user").path("id").asText();
                String username = "invocation-owner-" + UUID.randomUUID();
                var createdUser = admin.post("/api/admin/users", mapper.createObjectNode()
                        .put("username", username).put("password", PASSWORD).toString());
                assertJsonResponse(createdUser, 201);
                JsonNode user = mapper.readTree(createdUser.body());
                assertThat(user.path("id").asText()).isNotBlank().isNotEqualTo(adminId);
                assertThat(user.path("role").asText()).isEqualTo("USER");

                String draftId = UUID.randomUUID().toString();
                var draft = mapper.createObjectNode().put("id", draftId).put("name", "库存查询")
                        .put("description", "按商品查询真实上游库存").put("method", "GET")
                        .put("upstreamBaseUrl", origin).put("upstreamPath", upstreamPath).put("upstreamAuth", "NONE")
                        .put("timeoutSeconds", 5).put("requestExample", "{\"sku\":\"A-100\",\"includeEmpty\":false}")
                        .put("responseExample", "{\"warehouse\":\"保存的示例\",\"count\":1}");
                draft.set("inputFields", mapper.readTree("""
                        [{"location":"QUERY","name":"sku","type":"STRING","required":true},
                         {"location":"QUERY","name":"includeEmpty","type":"BOOLEAN","required":false}]
                        """));
                assertJsonResponse(admin.post(DRAFTS_PATH, draft.toString()), 201);
                var published = admin.post(DRAFTS_PATH + "/" + draftId + "/publication", "{\"revision\":0}");
                assertJsonResponse(published, 200);
                JsonNode version = mapper.readTree(published.body());
                String apiId = version.path("apiId").asText();
                assertThat(apiId).matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
                        .isNotEqualTo(draftId);
                assertThat(version.path("versionNumber").asInt()).isEqualTo(1);

                var userLogin = ordinary.login(username);
                assertJsonResponse(userLogin, 200);
                assertThat(mapper.readTree(userLogin.body()).path("user")).isEqualTo(user);
                var identity = ordinary.get("/api/auth/me");
                assertJsonResponse(identity, 200);
                JsonNode current = mapper.readTree(identity.body());
                assertThat(current.path("user")).isEqualTo(user);
                assertThat(current.path("mustChangePassword").isBoolean()
                        && !current.path("mustChangePassword").booleanValue()).isTrue();

                String keyId = UUID.randomUUID().toString();
                var createdKey = ordinary.post("/api/keys", mapper.createObjectNode().put("id", keyId).toString());
                assertJsonResponse(createdKey, 201);
                JsonNode keyDocument = mapper.readTree(createdKey.body());
                assertThat(keyDocument.path("key").path("id").asText().equals(keyId)).isTrue();
                assertThat(keyDocument.path("secret").isString()).isTrue();
                String secret = keyDocument.path("secret").asText();
                assertThat(secret.matches("apk_[A-Za-z0-9_-]{43}")).as("Generated Key has the public format").isTrue();
                byte[] material = Base64.getUrlDecoder().decode(secret.substring(4));
                assertThat(material.length).isEqualTo(32);
                assertThat(Base64.getUrlEncoder().withoutPadding().encodeToString(material).equals(secret.substring(4)))
                        .as("Generated Key uses canonical Base64url").isTrue();

                var response = caller.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                                + "/api/invoke/" + apiId + "?sku=A-100&includeEmpty=false"))
                        .timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + secret)
                        .header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.body()).containsExactly(payload);
                assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).isEqualTo("no-store");
                assertThat(response.headers().firstValue("Content-Type").orElseThrow()).isEqualTo("application/json");
                assertThat(response.headers().firstValue("X-API-Response-Source").orElseThrow()).isEqualTo("upstream");
                assertThat(response.headers().firstValue("X-API-ID").orElseThrow()).isEqualTo(apiId);
                assertThat(response.headers().firstValue("X-API-Version").orElseThrow()).isEqualTo("1");
                assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotBlank();
                assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
                assertThat(requests.get()).isEqualTo(1);
                assertThat(observed.get()).isEqualTo(new ObservedRequest("GET", upstreamPath,
                        "sku=A-100&includeEmpty=false", false, false, false));
            }
        } finally {
            upstream.stop(0);
        }
    }

    // 普通用户从目录取得调用路径，仅凭个人 Key 提交 JSON，双向透传原字节且上游只执行一次。
    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH"})
    void ordinaryUserInvokesPublishedJsonWithOnlyApiKeyAndReceivesOriginalUpstreamBytes(String method) throws Exception {
        byte[] order = " {\n  \"sku\": \"上海-A100\", \"quantity\": 2, \"gift\": true\n} \n".getBytes(StandardCharsets.UTF_8);
        byte[] receipt = " {\n  \"orderId\": \"订单-2026\", \"created\": true\n} \n".getBytes(StandardCharsets.UTF_8);
        String upstreamPath = "/orders";
        var requests = new AtomicInteger();
        var observed = new AtomicReference<ObservedBody>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            upstream.createContext("/", exchange -> {
                requests.incrementAndGet();
                try {
                    var headers = exchange.getRequestHeaders();
                    var request = new ObservedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                            exchange.getRequestURI().getRawQuery(),
                            headers.containsKey("Authorization") || headers.containsKey("Proxy-Authorization"),
                            headers.containsKey("Cookie") || headers.containsKey("Cookie2"),
                            headers.containsKey("X-CSRF-TOKEN") || headers.containsKey("X-XSRF-TOKEN"));
                    observed.set(new ObservedBody(request, headers.getFirst("Content-Type"),
                            exchange.getRequestBody().readAllBytes()));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(201, receipt.length);
                    exchange.getResponseBody().write(receipt);
                } finally {
                    exchange.close();
                }
            });
            upstream.start();
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            try (var admin = new Browser(); var ordinary = new Browser(); var caller = HttpClient.newHttpClient()) {
                assertJsonResponse(admin.login("admin"), 200);
                String username = "order-owner-" + UUID.randomUUID();
                var createdUser = admin.post("/api/admin/users", mapper.createObjectNode()
                        .put("username", username).put("password", PASSWORD).toString());
                assertJsonResponse(createdUser, 201);
                JsonNode user = mapper.readTree(createdUser.body());
                assertThat(user.path("role").asText()).isEqualTo("USER");

                String draftId = UUID.randomUUID().toString();
                JsonNode fields = mapper.readTree("""
                        [{"location":"BODY","name":"sku","type":"STRING","required":true},
                         {"location":"BODY","name":"quantity","type":"NUMBER","required":true},
                         {"location":"BODY","name":"gift","type":"BOOLEAN","required":false}]
                        """);
                var draft = mapper.createObjectNode().put("id", draftId).put("name", "创建订单")
                        .put("description", "按商品和数量创建订单").put("method", method)
                        .put("upstreamBaseUrl", origin).put("upstreamPath", upstreamPath).put("upstreamAuth", "NONE")
                        .put("timeoutSeconds", 5).put("requestExample", "{\"sku\":\"A-100\",\"quantity\":1}")
                        .put("responseExample", "{\"orderId\":\"保存的示例\"}");
                draft.set("inputFields", fields);
                assertJsonResponse(admin.post(DRAFTS_PATH, draft.toString()), 201);
                var published = admin.post(DRAFTS_PATH + "/" + draftId + "/publication", "{\"revision\":0}");
                assertJsonResponse(published, 200);
                JsonNode version = mapper.readTree(published.body());
                String apiId = version.path("apiId").asText();
                assertThat(apiId).isNotBlank().isNotEqualTo(draftId);
                assertThat(version.path("versionNumber").asInt()).isEqualTo(1);
                assertThat(version.path("configuration").path("method").asText()).isEqualTo(method);
                assertThat(version.path("configuration").path("inputFields")).isEqualTo(fields);

                var login = ordinary.login(username);
                assertJsonResponse(login, 200);
                assertThat(mapper.readTree(login.body()).path("user")).isEqualTo(user);
                String catalogPath = "/api/catalog/" + apiId;
                var detail = ordinary.get(catalogPath);
                assertJsonResponse(detail, 200);
                JsonNode catalog = mapper.readTree(detail.body());
                assertThat(catalog.path("apiId").asText()).isEqualTo(apiId);
                assertThat(catalog.path("versionNumber").asInt()).isEqualTo(1);
                assertThat(catalog.path("method").asText()).isEqualTo(method);
                assertThat(catalog.path("inputFields")).isEqualTo(fields);
                String invocationPath = catalog.path("invocationPath").asText();
                assertThat(invocationPath).isEqualTo("/api/invoke/" + apiId);
                var reread = ordinary.get(catalogPath);
                assertJsonResponse(reread, 200);
                assertThat(mapper.readTree(reread.body())).isEqualTo(catalog);

                String keyId = UUID.randomUUID().toString();
                var createdKey = ordinary.post("/api/keys", mapper.createObjectNode().put("id", keyId).toString());
                assertJsonResponse(createdKey, 201);
                JsonNode keyDocument = mapper.readTree(createdKey.body());
                assertThat(keyDocument.path("key").path("id").asText().equals(keyId)).isTrue();
                String secret = keyDocument.path("secret").asText();
                assertThat(secret.matches("apk_[A-Za-z0-9_-]{43}")).isTrue();
                var invocation = HttpRequest.newBuilder(URI.create("http://localhost:" + port + invocationPath))
                        .timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + secret)
                        .header("Accept", "application/json").header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofByteArray(order)).build();
                assertThat(caller.cookieHandler()).isEmpty();
                assertThat(requests.get()).isZero();

                var response = caller.send(invocation, HttpResponse.BodyHandlers.ofByteArray());
                assertThat(response.statusCode()).isEqualTo(201);
                assertThat(response.body()).containsExactly(receipt);
                assertThat(response.headers().firstValue("Content-Type").orElseThrow()).isEqualTo("application/json");
                assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).isEqualTo("no-store");
                assertThat(response.headers().firstValue("X-API-Response-Source").orElseThrow()).isEqualTo("upstream");
                assertThat(response.headers().firstValue("X-API-ID").orElseThrow()).isEqualTo(apiId);
                assertThat(response.headers().firstValue("X-API-Version").orElseThrow()).isEqualTo("1");
                assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotBlank();
                assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
                assertThat(requests.get()).isEqualTo(1);
                assertThat(observed.get().request()).isEqualTo(new ObservedRequest(method, upstreamPath,
                        null, false, false, false));
                assertThat(observed.get().contentType()).isEqualTo("application/json");
                assertThat(observed.get().body()).containsExactly(order);
                InvocationDocumentation.documentBody("invoke-" + method.toLowerCase(Locale.ROOT) + "-success",
                        response, order, secret);
            }
        } finally {
            upstream.stop(0);
        }
    }

    // 状态失败只报告状态码，避免 Key 创建回执中的秘密进入断言诊断。
    private void assertJsonResponse(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotBlank();
    }

    private class Browser implements AutoCloseable {
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        // 每个管理客户端仅访问本次应用随机端口，并独立管理会话 Cookie。
        private HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(15));
        }

        // 读取公开 HTTP 响应，不增加写操作令牌。
        private HttpResponse<String> get(String path) throws Exception {
            return send(request(path).GET());
        }

        // 登录和管理写请求使用本客户端当前会话对应的 CSRF 令牌。
        private String csrf() throws Exception {
            var response = get("/api/auth/csrf");
            assertJsonResponse(response, 200);
            String token = mapper.readTree(response.body()).path("token").asText();
            assertThat(token).isNotBlank();
            return token;
        }

        // 通过正式登录端点建立管理员或普通用户的独立会话。
        private HttpResponse<String> login(String username) throws Exception {
            return send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(
                            "username=" + username + "&password=" + PASSWORD)));
        }

        // 只通过真实 HTTP 准备账号、完整草稿、发布版本和个人 Key。
        private HttpResponse<String> post(String path, String body) throws Exception {
            return send(request(path).header("Content-Type", "application/json").header("X-CSRF-TOKEN", csrf())
                    .POST(HttpRequest.BodyPublishers.ofString(body)));
        }

        // 保留原始回执供测试断言，不把正文写入日志或示例。
        private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        // 释放独立 Cookie 客户端持有的网络资源。
        @Override
        public void close() {
            client.close();
        }
    }
}
