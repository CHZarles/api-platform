package platform.identity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class ApiBearerPackagedIT extends PackagedInvocationTestSupport {
    private static final String BASELINE = "2bdb8f659de81c824616e78e94f23a96ea484599";
    private static final String KEY_FILE = "API_UPSTREAM_TOKEN_KEY_FILE";
    private static final String RESULT = " { \"stock\": 42 }\n";
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final List<OrderRequest> orders = new CopyOnWriteArrayList<>();

    private record V16Sample(Legacy legacy, JsonNode active, List<Publication> bodies, Publication delete,
                             String adminCookie, String userCookie, String secret) {
        // 失败诊断不能展开原会话和平台 Key。
        @Override
        public String toString() { return "V16Sample[redacted]"; }
    }

    private record UpgradeEvidence(Map<String, String> rows, Map<String, String> sessions) { }

    // 旧包、启动日志和验收摘要使用独立目录。
    ApiBearerPackagedIT() { super("bearer-package-fixture"); }

    // 同库依次验证 V16 停机、V17 回滚重试、无钥兼容、正确密钥重启和错钥读取。
    @Test
    @Timeout(value = 12, unit = TimeUnit.MINUTES)
    void upgradeAndRestartWithBearer(@TempDir Path directory) throws Exception {
        var oldJar = buildBaseline(BASELINE, "v16");
        verifyHistoricalMigrationBytes(oldJar, 16);
        var upstream = startUpstream(calls);
        try (var admin = browser(); var user = browser(); var raw = HttpClient.newHttpClient()) {
            observeOrders(upstream, calls, orders);
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            V16Sample sample;
            try (var old = launch(oldJar, "v16", false)) {
                verifyMigration(16);
                assertThat(number("SELECT max(version::int) FROM flyway_schema_history")).isEqualTo(16);
                sample = createV16(admin, user, old.port(), origin);
                verifyV16(admin, user, raw, old.port(), sample);
            }
            var original = legacyBusinessRows(16);
            var before = evidence(16);
            verifyRollback(17);
            assertThat(evidence(16)).isEqualTo(before);
            try (var upgraded = launch(CURRENT_JAR, "v17-no-key", false)) {
                verifyMigration(17);
                assertNoUpstreamTokens();
                assertThat(legacyBusinessRows(16)).isEqualTo(original);
                assertThat(sessionRows()).isEqualTo(before.sessions());
                verifyV16(admin, user, raw, upgraded.port(), sample);
            }
            verifyInvalidKeys(directory);
            try (var stock = new HttpsUpstream(directory, RESULT.getBytes(StandardCharsets.UTF_8))) {
                var trust = trustArguments(directory);
                String token = UUID.randomUUID().toString();
                Publication bearer;
                try (var app = launchWithKey("v17-bearer", stock.keyFile(), trust)) {
                    bearer = publish(admin, user, app.port(), completeContent(stock.origin(), "/stock")
                            .put("upstreamAuth", "BEARER").put("upstreamToken", token));
                    assertThat(stock.requests()).isEmpty();
                    verifyBearer(admin, user, raw, app.port(), bearer, sample.secret(), stock, token);
                }
                var published = evidence(17);
                String docs;
                try (var restarted = launchWithKey("v17-restart", stock.keyFile(), trust)) {
                    verifyMigration(17);
                    assertThat(evidence(17)).isEqualTo(published);
                    assertRetained(original, bearer);
                    verifyV16(admin, user, raw, restarted.port(), sample);
                    verifyBearer(admin, user, raw, restarted.port(), bearer, sample.secret(), stock, token);
                    docs = verifyPackagedDocumentation(raw, restarted.port());
                }
                var wrongKey = Files.write(directory.resolve("wrong.key"),
                        Base64.getEncoder().encode(new SecureRandom().generateSeed(32)));
                try (var wrong = launchWithKey("v17-wrong-key", wrongKey.toString(), trust)) {
                    verifyPublication(admin, wrong.port(), bearer);
                    var failure = invoke(raw, wrong.port(), bearer.catalog(), sample.secret());
                    problem(failure, 503, "INVOCATION_READ_FAILED");
                    assertThat(failure.headers().firstValue("X-API-Response-Source")).contains("platform");
                    assertThat(failure.headers().firstValue("X-API-Version")).isEmpty();
                    assertThat(failure.headers().firstValue("X-API-ID")).isEmpty();
                    assertThat(stock.requests()).hasSize(2);
                    assertThat(businessRows(17)).isEqualTo(published.rows());
                }
                verifyRedaction(docs, sample.secret(), token, Path.of(stock.keyFile()), wrongKey);
            }
            recordArtifactEvidence(BASELINE, "BEARER", "V1-V16 migration bytes, V17 column and constraint rollback, "
                    + "same-database retry without key, five NONE methods, sessions, Key, working drafts and history, "
                    + "invalid key configuration rejected, HTTPS Bearer before and after restart, wrong key read failure, "
                    + "redacted packaged docs and application logs, no test fixtures");
        } finally {
            upstream.stop(0);
        }
    }

    // 所有样本均由真实 V16 进程经 HTTP 建立，包括未选认证、活动来源及归档来源。
    private V16Sample createV16(HttpClient admin, HttpClient user, int port, String origin) throws Exception {
        String secret = createIdentity(admin, user, port);
        Legacy legacy = createLegacy(admin, user, port, origin);
        assertThat(legacy.partial().get("draft").has("upstreamAuth")).isFalse();
        var active = createWork(admin, port, legacy.online().catalog().get("apiId").asText(), UUID.randomUUID().toString(), 1);
        var bodies = new ArrayList<Publication>();
        for (String method : List.of("POST", "PUT", "PATCH"))
            bodies.add(publish(admin, user, port, orderContent(origin, method)));
        var delete = publish(admin, user, port, completeContent(origin, "/orders").put("method", "DELETE"));
        return new V16Sample(legacy, active, bodies, delete, cookie(admin), cookie(user), secret);
    }

    // 用原会话读回旧来源、目录和历史，再用原 Key 调用全部五个 NONE 方法。
    private void verifyV16(HttpClient admin, HttpClient user, HttpClient raw, int port, V16Sample sample) throws Exception {
        verifyLegacy(admin, user, raw, port, sample.legacy(), sample.adminCookie(), sample.userCookie(), sample.secret(), calls);
        String active = "/api/admin/apis/" + sample.active().get("apiId").asText() + "/working-draft";
        assertThat(json(get(admin, port, active, null), 200)).isEqualTo(sample.active());
        for (var body : sample.bodies()) verifyBody(admin, user, raw, port, body, sample.secret(), calls, orders);
        verifyPublication(admin, port, sample.delete());
        var catalog = sample.delete().catalog();
        assertThat(json(get(user, port, "/api/catalog/" + catalog.get("apiId").asText(), null), 200)).isEqualTo(catalog);
        int before = orders.size();
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + catalog.get("invocationPath").asText() + "?sku=A1"))
                .timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + sample.secret()).DELETE().build();
        var response = raw.send(request, HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.headers().firstValue("X-API-Version")).contains("1");
        assertThat(orders).hasSize(before + 1);
        assertThat(orders.getLast().method()).isEqualTo("DELETE");
        assertThat(orders.getLast().target()).isEqualTo(URI.create("/orders?sku=A1"));
        assertThat(orders.getLast().credentials()).isFalse();
    }

    // 会话访问时间可能随首个请求更新，启动后先比较全部业务行与会话原行。
    private UpgradeEvidence evidence(int version) throws Exception {
        return new UpgradeEvidence(businessRows(version), sessionRows());
    }

    // 只排除新发布的 Bearer 主体、来源和版本，所有旧列和旧历史必须保持原值。
    private void assertRetained(Map<String, String> original, Publication bearer) throws Exception {
        var retained = legacyBusinessRows(16);
        UUID draft = UUID.fromString(bearer.receipt().get("sourceDraftId").asText());
        UUID api = UUID.fromString(bearer.receipt().get("apiId").asText());
        retained.put("api_draft", legacyFingerprint("api_draft", 16, " WHERE id <> '" + draft + "'"));
        for (String table : List.of("platform_api", "api_config_version"))
            retained.put(table, legacyFingerprint(table, 16, " WHERE api_id <> '" + api + "'"));
        assertThat(retained).isEqualTo(original);
    }

    // 子进程仅从临时参数文件取得测试信任库设置，口令不出现在命令行。
    private Path trustArguments(Path directory) throws Exception {
        var arguments = new ArrayList<String>();
        for (String property : List.of("javax.net.ssl.trustStore", "javax.net.ssl.trustStoreType", "javax.net.ssl.trustStorePassword"))
            arguments.add("\"-D" + property + "=" + System.getProperty(property).replace("\\", "\\\\") + "\"");
        return Files.write(directory.resolve("trust.args"), arguments);
    }

    // 仅通过部署环境变量指定密钥文件，不向 JVM 参数传递上游凭据。
    private RunningApplication launchWithKey(String name, String key, Path trust) throws Exception {
        var builder = application(CURRENT_JAR, name, false);
        builder.command().add(1, "@" + trust);
        builder.environment().put(KEY_FILE, key);
        return launch(builder);
    }

    // 同一发布版本重启前后均只向 HTTPS 上游发送一次原 Token，失败诊断不展开认证头。
    private void verifyBearer(HttpClient admin, HttpClient user, HttpClient raw, int port, Publication bearer,
                              String secret, HttpsUpstream stock, String token) throws Exception {
        verifyPublication(admin, port, bearer);
        String api = bearer.catalog().get("apiId").asText();
        assertThat(json(get(user, port, "/api/catalog/" + api, null), 200)).isEqualTo(bearer.catalog());
        int before = stock.requests().size();
        var response = invoke(raw, port, bearer.catalog(), secret);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(RESULT);
        assertThat(response.headers().firstValue("X-API-Response-Source")).contains("upstream");
        assertThat(response.headers().firstValue("X-API-ID")).contains(api);
        assertThat(response.headers().firstValue("X-API-Version")).contains("1");
        assertThat(stock.requests()).hasSize(before + 1);
        var request = stock.requests().getLast();
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.target()).isEqualTo("/stock?sku=A1");
        assertThat(request.headers().allValues("Authorization").equals(List.of("Bearer " + token))).isTrue();
    }

    // 只扫描打包文档和已退出进程的日志，不检查上游合法回包，也不在失败信息中输出样本。
    private void verifyRedaction(String docs, String secret, String token, Path key, Path wrongKey) throws Exception {
        String compact = docs.replaceAll("\\s+", "");
        assertThat(compact.contains("\"upstreamAuth\":\"BEARER\"") && compact.contains("\"upstreamTokenConfigured\":true"))
                .as("Packaged Bearer response metadata").isTrue();
        var fields = Pattern.compile("\"upstreamToken\"\\s*:\\s*\"([^\"]*)\"").matcher(docs).results().toList();
        assertThat(!fields.isEmpty() && fields.stream().allMatch(field -> field.group(1).equals("REDACTED_UPSTREAM_TOKEN")))
                .as("Redacted upstream token in packaged request examples").isTrue();
        assertThat(docs.contains("Authorization: Bearer REDACTED_API_KEY")
                && !Pattern.compile("apk_[A-Za-z0-9_-]{43}").matcher(docs).find()).as("Redacted platform Key").isTrue();

        var protectedValues = new ArrayList<>(List.of(secret, token));
        for (Path file : List.of(key, wrongKey)) protect(protectedValues, Base64.getDecoder().decode(Files.readString(file)));
        try (var connection = database(); var statement = connection.createStatement(); var rows = statement.executeQuery("""
                SELECT upstream_token_ciphertext FROM api_draft WHERE upstream_token_ciphertext IS NOT NULL
                UNION ALL
                SELECT upstream_token_ciphertext FROM api_config_version WHERE upstream_token_ciphertext IS NOT NULL
                """)) {
            for (int index = 0; index < 2; index++) {
                assertThat(rows.next()).isTrue();
                protect(protectedValues, rows.getBytes(1));
            }
            assertThat(rows.next()).isFalse();
        }
        assertThat(protectedValues.stream().noneMatch(docs::contains)).as("No credential in packaged docs").isTrue();
        for (String name : List.of("v16", "v17-no-key", "v17-bearer", "v17-restart", "v17-wrong-key")) {
            String output = Files.readString(fixture.resolve(name + ".log"));
            assertThat(output.contains("API_INVOCATION request_id=")).as("Invocation logged in %s", name).isTrue();
            assertThat(protectedValues.stream().noneMatch(output::contains)).as("No credential in %s", name).isTrue();
        }
    }

    // 同时检查密钥文件、数据库和 Java 常用的字节表示。
    private void protect(List<String> protectedValues, byte[] bytes) {
        protectedValues.add(Base64.getEncoder().encodeToString(bytes));
        protectedValues.add(HexFormat.of().formatHex(bytes));
        protectedValues.add(Arrays.toString(bytes));
    }

    // 省略路径与显式错误配置不同。非规范样本可解码至 32 字节，短样本编码本身合法。
    private void verifyInvalidKeys(Path directory) throws Exception {
        var random = new SecureRandom();
        String unpadded = Base64.getEncoder().withoutPadding().encodeToString(random.generateSeed(32));
        String shortKey = Base64.getEncoder().encodeToString(random.generateSeed(31));
        var cases = Map.of("empty", "", "missing", directory.resolve("missing.key").toString(),
                "unpadded", Files.writeString(directory.resolve("unpadded.key"), unpadded).toString(),
                "length", Files.writeString(directory.resolve("short.key"), shortKey).toString());
        for (var entry : cases.entrySet()) {
            var builder = application(CURRENT_JAR, "v17-invalid-" + entry.getKey(), false);
            builder.environment().put(KEY_FILE, entry.getValue());
            Path log = builder.redirectOutput().file().toPath();
            try (var app = new RunningApplication(builder.start(), 0, log)) {
                assertThat(app.process().waitFor(60, TimeUnit.SECONDS)).as("Startup should fail: %s", log).isTrue();
                assertThat(app.process().exitValue()).isNotZero();
                String output = Files.readString(log);
                var causes = output.lines().filter(line -> line.startsWith("Caused by:")).toList();
                assertThat(causes.getLast().equals("Caused by: java.lang.IllegalStateException: Invalid upstream token key configuration"))
                        .as("Fixed configuration error: %s", log).isTrue();
                assertThat(List.of("Tomcat started on port", directory.toString(), unpadded, shortKey, "NoSuchFileException",
                        "IllegalArgumentException", "java.util.Base64").stream().anyMatch(output::contains))
                        .as("No startup or key details: %s", log).isFalse();
            }
        }
    }
}
