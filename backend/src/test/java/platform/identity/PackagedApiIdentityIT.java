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
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.assertj.core.api.Assertions.assertThat;

// 仅在独立验证分支的 verify 阶段运行；两个真实 JAR 进程共用新建的隔离库。
@Testcontainers
class PackagedApiIdentityIT {
    private static final String PASSWORD = "packaged-identity-fixture-password";
    private static final String BODY = " { \"count\":9007199254740993, \"ok\":true } ";
    private static final String API_DRAFTS = "/api/admin/api-drafts";
    private static final String API_ADMIN = "/api/admin/apis/";
    private final ObjectMapper mapper = new ObjectMapper();

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    // 用真实 V10 JAR 建立历史，再运行本次 clean verify 刚打包的 JAR 并重启。
    @Test
    void finalJarPreservesV10IdentityAndRunsAfterRestart() throws Exception {
        Path jar = Path.of("target/identity-0.1.0.jar").toAbsolutePath();
        Path legacyJar = Path.of("target/legacy-session-fixture/54cbed1/backend/target/identity-0.1.0.jar").toAbsolutePath();
        assertThat(jar).isRegularFile();
        assertThat(legacyJar).isRegularFile();
        String jarHash = sha256(jar);
        byte[] docs = inspectArchive(jar);
        Path logs = Files.createDirectories(Path.of("target/packaged-api-identity-logs").toAbsolutePath());
        var calls = new CopyOnWriteArrayList<String>();
        var leaked = new CopyOnWriteArrayList<Boolean>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            try (exchange) {
                calls.add(exchange.getRequestURI().toString());
                leaked.add(exchange.getRequestHeaders().containsKey("Authorization")
                        || exchange.getRequestHeaders().containsKey("Cookie")
                        || exchange.getRequestHeaders().containsKey("X-CSRF-TOKEN"));
                byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        Process process = null;
        try (var admin = browser(); var alice = browser(); var raw = HttpClient.newHttpClient()) {
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            process = launch(legacyJar, logs.resolve("v10.log"));
            int port = waitForPort(process, logs.resolve("v10.log"));
            assertThat(login(admin, port, "admin").statusCode()).isEqualTo(200);
            assertThat(post(admin, port, "/api/admin/users", "POST", "application/json",
                    "{\"username\":\"alice\",\"password\":\"" + PASSWORD + "\"}").statusCode()).isEqualTo(201);
            assertThat(login(alice, port, "alice").statusCode()).isEqualTo(200);
            String adminCookie = cookie(admin);
            String aliceCookie = cookie(alice);
            var key = post(alice, port, "/api/keys", "POST", "application/json",
                    "{\"id\":\"" + UUID.randomUUID() + "\"}");
            assertThat(key.statusCode()).isEqualTo(201);
            String secret = keyJson(key).path("secret").asText();
            assertThat(secret.isBlank()).isFalse();
            var versions = new ArrayList<JsonNode>();
            var states = new ArrayList<JsonNode>();
            var details = new ArrayList<JsonNode>();
            var saved = new ArrayList<JsonNode>();
            for (int index = 0; index < 3; index++) {
                String id = UUID.randomUUID().toString();
                String source = API_DRAFTS + "/" + id;
                var config = mapper.createObjectNode().put("id", id).put("name", "same-name");
                if (index < 2) {
                    config.put("method", "GET").put("upstreamBaseUrl", origin).put("upstreamPath", "/stock-" + index)
                            .put("upstreamAuth", "NONE").put("requestExample", "null").put("responseExample", BODY);
                    config.set("inputFields", mapper.readTree(
                            "[{\"name\":\"sku\",\"location\":\"QUERY\",\"type\":\"STRING\",\"required\":true},"
                            + "{\"name\":\"hint\",\"location\":\"QUERY\",\"type\":\"STRING\",\"required\":false}]"));
                    if (index == 1) config.put("timeoutSeconds", 30);
                }
                assertThat(post(admin, port, API_DRAFTS, "POST", "application/json", config.toString()).statusCode()).isEqualTo(201);
                if (index == 0) {
                    config.remove("id");
                    config.put("revision", 0).put("description", "saved revision");
                    assertThat(checkedJson(post(admin, port, source, "PUT", "application/json", config.toString()), 200)
                            .path("revision").asLong()).isEqualTo(1);
                }
                var edit = checkedJson(get(admin, port, source + "/edit", null), 200);
                saved.add(edit);
                if (index == 2) continue;
                var version = checkedJson(post(admin, port, source + "/publication", "POST", "application/json",
                        "{\"revision\":" + edit.path("revision").asLong() + "}"), 200);
                assertThat(version.path("versionNumber").asInt()).isEqualTo(1);
                assertThat(version.path("sourceRevision").asLong()).isEqualTo(edit.path("revision").asLong());
                assertThat(version.path("configuration").path("timeoutDefaulted").asBoolean()).isEqualTo(index == 0);
                versions.add(version);
                String api = version.path("apiId").asText();
                var detail = checkedJson(get(alice, port, "/api/catalog/" + api, null), 200);
                assertThat(detail.path("invocationPath").asText()).isEqualTo("/api/invoke/" + api);
                assertThat(detail.path("responseExample").asText()).isEqualTo(BODY);
                assertThat(detail.has("upstreamBaseUrl") || detail.has("sourceDraftId")).isFalse();
                details.add(detail);
                if (index == 1) {
                    assertThat(checkedJson(post(admin, port, API_ADMIN + api + "/unpublish", "POST", "application/json", ""), 200)
                            .path("status").asText()).isEqualTo("UNPUBLISHED");
                }
                var state = checkedJson(get(admin, port, API_ADMIN + api, null), 200);
                assertThat(state.path("status").asText()).isEqualTo(index == 0 ? "PUBLISHED" : "UNPUBLISHED");
                states.add(state);
            }
            assertInvocation(raw, port, details.getFirst(), secret, true);
            assertInvocation(raw, port, details.get(1), secret, false);
            assertThat(calls).containsExactly("/stock-0?sku=A1");
            assertSchema("SELECT max(version::integer)::text FROM flyway_schema_history WHERE success", "10");
            stop(process);
            process = null;

            JsonNode newVersion = null;
            JsonNode newDetail = null;
            for (boolean restarted : List.of(false, true)) {
                Path log = logs.resolve(restarted ? "v11-restart.log" : "v11.log");
                process = launch(jar, log);
                port = waitForPort(process, log);
                assertThat(get(raw, port, "/api/auth/me", adminCookie).statusCode()).isEqualTo(200);
                assertThat(get(raw, port, "/api/auth/me", aliceCookie).statusCode()).isEqualTo(200);
                for (var draft : saved) {
                    assertThat(checkedJson(get(raw, port, API_DRAFTS + "/" + draft.path("draft").path("id").asText()
                            + "/edit", adminCookie), 200)).isEqualTo(draft);
                }
                for (int index = 0; index < versions.size(); index++) {
                    var version = versions.get(index);
                    String api = version.path("apiId").asText();
                    String source = API_DRAFTS + "/" + version.path("sourceDraftId").asText();
                    assertThat(checkedJson(get(raw, port, source + "/publication", adminCookie), 200)).isEqualTo(version);
                    assertThat(checkedJson(post(admin, port, source + "/publication", "POST", "application/json",
                            "{\"revision\":0}"), 200)).isEqualTo(version);
                    assertThat(checkedJson(post(admin, port, source, "PUT", "application/json",
                            "{\"revision\":0,\"name\":\"frozen\"}"), 409).path("code").asText()).isEqualTo("DRAFT_ALREADY_PUBLISHED");
                    var expectedState = (ObjectNode) states.get(index).deepCopy();
                    if (restarted) expectedState.put("status", "UNPUBLISHED");
                    assertThat(checkedJson(get(raw, port, API_ADMIN + api, adminCookie), 200)).isEqualTo(expectedState);
                    boolean available = index == 0 && !restarted;
                    var detail = get(raw, port, "/api/catalog/" + api, aliceCookie);
                    if (available) assertThat(checkedJson(detail, 200)).isEqualTo(details.get(index));
                    else assertThat(checkedJson(detail, 404).path("code").asText()).isEqualTo("CATALOG_API_NOT_FOUND");
                    assertInvocation(raw, port, details.get(index), secret, available);
                }
                String nameOnly = API_DRAFTS + "/" + saved.get(2).path("draft").path("id").asText() + "/publication";
                assertThat(checkedJson(get(raw, port, nameOnly, adminCookie), 404).path("code").asText())
                        .isEqualTo("DRAFT_NOT_PUBLISHED");
                if (!restarted) {
                    assertSchema("SELECT count(*)::text FROM platform_api", "2");
                    assertSchema("SELECT count(*)::text FROM platform_api WHERE status='UNPUBLISHED'", "1");
                    String a = versions.getFirst().path("apiId").asText();
                    var unpublished = checkedJson(post(admin, port, API_ADMIN + a + "/unpublish", "POST", "application/json", ""), 200);
                    var expected = (ObjectNode) states.getFirst().deepCopy();
                    expected.put("status", "UNPUBLISHED");
                    assertThat(unpublished).isEqualTo(expected);
                    assertThat(checkedJson(post(admin, port, API_ADMIN + a + "/unpublish", "POST", "application/json", ""), 200))
                            .isEqualTo(unpublished);
                    String id = UUID.randomUUID().toString();
                    var config = mapper.createObjectNode().put("id", id).put("name", "new V1").put("method", "GET")
                            .put("upstreamBaseUrl", origin).put("upstreamPath", "/stock-new").put("upstreamAuth", "NONE");
                    config.set("inputFields", mapper.readTree(
                            "[{\"name\":\"sku\",\"location\":\"QUERY\",\"type\":\"STRING\",\"required\":true}]"));
                    assertThat(post(admin, port, API_DRAFTS, "POST", "application/json", config.toString()).statusCode()).isEqualTo(201);
                    newVersion = checkedJson(post(admin, port, API_DRAFTS + "/" + id + "/publication", "POST",
                            "application/json", "{\"revision\":0}"), 200);
                    assertThat(newVersion.path("versionNumber").asInt()).isEqualTo(1);
                    assertThat(newVersion.path("apiId").asText()).isNotIn(versions.get(0).path("apiId").asText(),
                            versions.get(1).path("apiId").asText());
                    newDetail = checkedJson(get(alice, port, "/api/catalog/" + newVersion.path("apiId").asText(), null), 200);
                } else {
                    assertThat(checkedJson(get(raw, port, API_DRAFTS + "/" + newVersion.path("sourceDraftId").asText()
                            + "/publication", adminCookie), 200)).isEqualTo(newVersion);
                    assertThat(checkedJson(get(raw, port, "/api/catalog/" + newVersion.path("apiId").asText(),
                            aliceCookie), 200)).isEqualTo(newDetail);
                }
                assertInvocation(raw, port, newDetail, secret, true);
                var served = admin.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/docs/"))
                        .timeout(java.time.Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                assertThat(served.statusCode()).isEqualTo(200);
                assertThat(MessageDigest.isEqual(served.body(), docs)).as("served REST Docs equal packaged bytes").isTrue();
                assertSchema("SELECT count(*)::text FROM platform_api", "3");
                assertSchema("SELECT count(*)::text FROM platform_api WHERE status='UNPUBLISHED'", "2");
                assertSchema("SELECT count(*)::text FROM api_config_version", "3");
                assertSchema("SELECT count(*)::text FROM platform_api a JOIN api_config_version v "
                        + "ON v.api_id=a.api_id AND v.version_number=a.current_version_number", "3");
                assertSchema("SELECT count(*)::text FROM flyway_schema_history WHERE version='11' AND success", "1");
                assertSchema("SELECT (to_regclass('public.api_unpublication') IS NULL)::text", "true");
                stop(process);
                process = null;
            }
            assertThat(calls).containsExactly("/stock-0?sku=A1", "/stock-0?sku=A1", "/stock-new?sku=A1", "/stock-new?sku=A1");
            assertThat(leaked).containsOnly(false);
            assertThat(sha256(jar)).isEqualTo(jarHash);
            System.out.println("PACKAGED API IDENTITY VERIFIED: real V10 JAR -> final V11 JAR -> restart");
            System.out.println("4 upstream requests; no forwarded credentials; old Cookie, Key, receipts, states and catalog verified.");
            System.out.println("V1-V11 packaged; served generated REST Docs equal archive bytes; no test fixtures.");
            System.out.println("Final JAR SHA-256: " + jarHash);
            System.out.println("Legacy V10 JAR SHA-256: " + sha256(legacyJar));
        } finally {
            stop(process);
            upstream.stop(0);
        }
    }

    // 检查最终产物中的迁移、脱敏文档及生产类路径，不使用测试上下文。
    private byte[] inspectArchive(Path jar) throws Exception {
        try (var zip = new ZipFile(jar.toFile()); var paths = Files.list(Path.of("src/main/resources/db/migration"))) {
            var migrations = paths.filter(p -> p.getFileName().toString().matches("V\\d+__.*\\.sql")).toList();
            assertThat(migrations).hasSize(11);
            for (Path path : migrations) {
                var entry = zip.getEntry("BOOT-INF/classes/db/migration/" + path.getFileName());
                assertThat(entry).isNotNull();
                try (var stream = zip.getInputStream(entry)) {
                    assertThat(MessageDigest.isEqual(stream.readAllBytes(), Files.readAllBytes(path))).isTrue();
                }
            }
            assertThat(zip.stream().filter(e -> e.getName().matches("BOOT-INF/classes/db/migration/V\\d+__.*\\.sql")).count())
                    .isEqualTo(11);
            assertThat(zip.stream().anyMatch(e -> e.getName().startsWith("BOOT-INF/classes/")
                    && (e.getName().contains("TestFaults") || e.getName().contains("LegacySessionCompatibilityTests")
                    || e.getName().contains("PackagedApiIdentityIT")))).isFalse();
            var docs = zip.getEntry("BOOT-INF/classes/static/docs/index.html");
            assertThat(docs).isNotNull();
            try (var stream = zip.getInputStream(docs)) {
                byte[] bytes = stream.readAllBytes();
                assertThat(bytes.length).isGreaterThan(1000);
                return bytes;
            }
        }
    }

    // 校验真实响应字节、实际版本头、下架拒绝及上游计数。
    private void assertInvocation(HttpClient raw, int port, JsonNode detail, String secret, boolean available) throws Exception {
        var response = invokeStock(raw, port, detail, secret);
        if (available) {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(BODY);
            assertThat(response.headers().firstValue("X-API-ID")).contains(detail.path("apiId").asText());
            assertThat(response.headers().firstValue("X-API-Version")).contains("1");
            assertThat(response.headers().firstValue("X-API-Response-Source")).contains("upstream");
        } else {
            assertThat(checkedJson(response, 404).path("code").asText()).isEqualTo("INVOCATION_API_NOT_FOUND");
            assertThat(response.headers().firstValue("X-API-ID")).isEmpty();
            assertThat(response.headers().firstValue("X-API-Version")).isEmpty();
            assertThat(response.headers().firstValue("X-API-Response-Source")).contains("platform");
        }
    }

    // 仅对独立容器的实际持久状态进行结构断言。
    private void assertSchema(String sql, String expected) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString(1)).isEqualTo(expected);
        }
    }

    // 直接启动可执行 JAR，不从测试类路径装配当前应用。
    private Process launch(Path jar, Path log) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", jar.toString(), "--server.port=0"));
        command.addAll(List.of(arguments()));
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    // 确认旧实例完全停止再升级或重启。
    private void stop(Process process) throws Exception {
        if (process == null || !process.isAlive()) return;
        process.destroy();
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly().waitFor();
    }

    // 记录确切验收产物的摘要。
    private String sha256(Path jar) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)));
    }

    // 先核对 HTTP 状态，再解析契约对象；不把错误正文当成功回执。
    private JsonNode checkedJson(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        return mapper.readTree(response.body());
    }

    // 只使用 V9 保存的相对调用地址与原始 Key，普通用户 Cookie 不参与受理。
    private HttpResponse<String> invokeStock(HttpClient client, int port, JsonNode oldDetail, String secret) throws Exception {
        var path = oldDetail.get("invocationPath").asText() + "?sku=A1";
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(java.time.Duration.ofSeconds(15)).header("Authorization", "Bearer " + secret).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    // Key 解析错误不附带正文或解析器原因，避免失败报告泄露完整值。
    private JsonNode keyJson(HttpResponse<String> response) {
        try { return mapper.readTree(response.body()); }
        catch (tools.jackson.core.JacksonException failure) { throw new AssertionError("Key response is invalid JSON; body omitted"); }
    }

    // 旧程序使用随机端口，从就绪日志读取实际监听端口。
    private int waitForPort(Process process, Path log) throws Exception {
        Instant deadline = Instant.now().plusSeconds(45);
        Pattern started = Pattern.compile("Tomcat started on port (\\d+)");
        while (process.isAlive() && Instant.now().isBefore(deadline)) {
            var match = started.matcher(Files.readString(log));
            if (match.find()) {
                return Integer.parseInt(match.group(1));
            }
            Thread.sleep(100);
        }
        throw new AssertionError("legacy application did not start; see " + log);
    }

    // 两个版本使用同库与相同初始化账号，避免误测不同环境。
    private String[] arguments() {
        return new String[]{"--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(), "--bootstrap.admin.username=admin",
                "--bootstrap.admin.password=" + PASSWORD, "--identity.session.secure-cookie=false"};
    }

    // 创建各自保存 Cookie 的独立浏览器客户端。
    private HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(java.time.Duration.ofSeconds(15)).build();
    }

    // 保留旧程序签发的原始 Cookie，用于升级后的重放。
    private String cookie(HttpClient browser) {
        return ((CookieManager) browser.cookieHandler().orElseThrow()).getCookieStore().getCookies().stream()
                .filter(cookie -> cookie.getName().equals("SESSION")).findFirst().orElseThrow().getValue();
    }

    // 可显式重放旧 Cookie，也可沿用客户端 Cookie 容器。
    private HttpResponse<String> get(HttpClient browser, int port, String path, String cookie) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(java.time.Duration.ofSeconds(15));
        if (cookie != null) {
            request.header("Cookie", "SESSION=" + cookie);
        }
        return browser.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    // 用固定测试凭证在选定版本的真实登录接口建立会话。
    private HttpResponse<String> login(HttpClient browser, int port, String username) throws Exception {
        return post(browser, port, "/api/auth/login", "POST", "application/x-www-form-urlencoded",
                "username=" + username + "&password=" + PASSWORD);
    }

    // 每个写请求先取得同一浏览器的 CSRF，再提交指定正文。
    private HttpResponse<String> post(HttpClient browser, int port, String path, String method, String mediaType,
                                      String body) throws Exception {
        var csrf = get(browser, port, "/api/auth/csrf", null);
        assertThat(csrf.statusCode()).isEqualTo(200);
        var token = mapper.readTree(csrf.body());
        return browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(java.time.Duration.ofSeconds(15))
                .header("Content-Type", mediaType).header(token.path("headerName").asText(), token.path("token").asText())
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
