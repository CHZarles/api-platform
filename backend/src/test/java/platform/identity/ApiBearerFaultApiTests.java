package platform.identity;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

@Testcontainers
@Isolated
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"identity.session.secure-cookie=false", "api.publication.republish-enabled=true"})
class ApiBearerFaultApiTests extends WorkingDraftHttpTestSupport {
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @AutoClose static HttpsUpstream stock;
    @AutoClose final Browser admin = new Browser();
    @AutoClose final HttpClient caller = HttpClient.newHttpClient();
    private static final String PUBLISH = "{\"revision\":0}";
    private static final String KEY_FILE = "api.upstream-token.key-file";
    private final String token = UUID.randomUUID() + ".~+/==";
    private final List<String> upstreamPlaintexts = new ArrayList<>();
    private final List<String> secrets = new ArrayList<>();
    private final List<String> responses = new ArrayList<>();
    private final List<String> expectedLogs = new ArrayList<>();
    private String key;
    private int expectedCalls;

    private enum Fault { TAG, TRUNCATED, FORMAT, DRAFT, OTHER_API }
    private enum KeyFault { MISSING, WRONG }

    private record Editable(String initialId, String workingId, String workingPath) {
        // 初始草稿和工作来源使用不同的保存地址。
        String initialPath() {
            return DRAFTS + "/" + initialId;
        }
    }

    // 在应用加载客户端之前安装临时信任库。
    @BeforeAll
    static void startStock(@TempDir Path directory) throws Exception {
        stock = new HttpsUpstream(directory, "{}".getBytes(StandardCharsets.UTF_8));
    }

    // 正常写入和恢复对照都使用同一个有效部署密钥。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        database(registry, postgres);
        registry.add(KEY_FILE, stock::keyFile);
    }

    // 独立用户只领取一次平台 Key，领取回执不属于管理或调用输出。
    @BeforeEach
    void login() throws Exception {
        expectedCalls = stock.requests().size();
        admin.login("admin");
        try (var owner = new Browser()) {
            String username = "fault-" + UUID.randomUUID();
            json(admin.write("/api/admin/users", "POST", mapper.createObjectNode()
                    .put("username", username).put("password", PASSWORD).toString()), 201);
            owner.login(username);
            key = super.json(owner.write("/api/keys", "POST", "{\"id\":\"" + UUID.randomUUID() + "\"}"), 201)
                    .path("secret").asText();
        }
        protect(key.getBytes(StandardCharsets.US_ASCII));
        upstreamPlaintexts.add(token);
        protect(Base64.getDecoder().decode(Files.readString(Path.of(stock.keyFile()))));
    }

    // 覆盖文本、编码及字节数组形式，断言只输出布尔值。
    private List<String> representations(byte[] bytes) {
        return List.of(new String(bytes, StandardCharsets.UTF_8), new String(bytes, StandardCharsets.ISO_8859_1),
                Base64.getEncoder().encodeToString(bytes), HexFormat.of().formatHex(bytes), Arrays.toString(bytes));
    }

    // 密文和密钥允许出现在各自的存储中，但不得进入平台输出。
    private void protect(byte[] bytes) {
        secrets.addAll(representations(bytes));
    }

    // 收集管理、历史、目录及平台错误，不扫描上游正常返回的 JSON。
    @Override
    JsonNode json(HttpResponse<String> response, int status) throws Exception {
        responses.add(response.headers().map() + response.body());
        if (status == 201 && response.request().uri().getPath().equals(DRAFTS))
            expectedLogs.add("request_id=" + response.headers().firstValue("X-Request-ID").orElseThrow());
        return super.json(response, status);
    }

    // 等待管理与调用日志落地，避免把空捕获误判为脱敏。
    @AfterEach
    void assertOutputBoundary(CapturedOutput output) {
        assertThat(stock.requests().size()).isEqualTo(expectedCalls);
        await().until(() -> expectedLogs.stream().allMatch(output.getAll()::contains));
        ciphertexts().forEach(this::protect);
        String storage = String.join("\n", rows());
        for (String plaintext : upstreamPlaintexts) {
            var forms = representations(plaintext.getBytes(StandardCharsets.US_ASCII));
            assertThat(forms.stream().noneMatch(storage::contains)).as("No plaintext token in API storage").isTrue();
            secrets.addAll(forms);
        }
        String diagnostics = output.getAll() + String.join("\n", responses);
        assertThat(secrets.stream().noneMatch(diagnostics::contains)).as("No credential in platform output").isTrue();
    }

    // 真实存储损坏后不降级、不复制；还原后原 Key 仍能调用原版本。
    @ParameterizedTest
    @EnumSource(Fault.class)
    void rejectsCorruptVersion(Fault fault) throws Exception {
        var api = initialApi(admin, bearer().put("upstreamToken", token));
        accepted(api.apiId(), 1, token);
        catalog(api);
        byte[] original = jdbc.queryForObject("SELECT upstream_token_ciphertext FROM api_config_version", byte[].class);
        byte[] damaged = switch (fault) {
            case TAG -> {
                byte[] copy = original.clone();
                copy[copy.length - 1] ^= 1;
                yield copy;
            }
            case TRUNCATED -> Arrays.copyOf(original, original.length - 1);
            case FORMAT -> {
                byte[] copy = original.clone();
                copy[0] = 2;
                yield copy;
            }
            case DRAFT -> jdbc.queryForObject("SELECT upstream_token_ciphertext FROM api_draft", byte[].class);
            case OTHER_API -> {
                var other = initialApi(admin, bearer().put("upstreamToken", token));
                yield jdbc.queryForObject("SELECT upstream_token_ciphertext FROM api_config_version WHERE api_id=?::uuid",
                        byte[].class, other.apiId());
            }
        };
        protect(damaged);
        String update = "UPDATE api_config_version SET upstream_token_ciphertext=? WHERE api_id=?::uuid";
        assertThat(jdbc.update(update, damaged, api.apiId())).isOne();
        rejected(invocation(api.apiId()).GET());
        if (fault == Fault.TAG) {
            rejected(invocation(api.apiId()).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")));
            rejected(invocation(api.apiId() + "?unknown=1").GET());
        }
        if (fault == Fault.FORMAT) {
            problem(admin.get(receiptPath(api.apiId(), api.sourceId())), 503, "DRAFT_PUBLICATION_READ_FAILED",
                    "暂时无法读取配置版本，请重试。");
            catalog(api);
        } else {
            metadata(api);
        }
        rejectCopy(api);
        assertThat(jdbc.update(update, original, api.apiId())).isOne();
        accepted(api.apiId(), 1, token);
    }

    // 同 API 旧版本的合法密文不能借给新版本，也不能回退到仍然有效的旧版本。
    @Test
    void rejectsPreviousVersionCiphertext() throws Exception {
        var api = initialApi(admin, bearer().put("upstreamToken", token));
        String id = createWorking(api);
        String path = sourcePath(api.apiId(), id);
        var published = json(admin.write(path + "/publication", "POST", PUBLISH), 200);
        accepted(api.apiId(), 2, token);
        var versions = jdbc.queryForList("""
                SELECT upstream_token_ciphertext FROM api_config_version ORDER BY version_number
                """, byte[].class);
        assertThat(versions.size()).isEqualTo(2);
        assertThat(Arrays.equals(versions.getFirst(), versions.getLast())).isFalse();
        String update = "UPDATE api_config_version SET upstream_token_ciphertext=? WHERE version_number=2";
        assertThat(jdbc.update(update, versions.getFirst())).isOne();
        rejected(invocation(api.apiId()).GET());
        assertThat(published.equals(json(admin.get(receiptPath(api.apiId(), id)), 200))).isTrue();
        assertThat(published.equals(json(admin.write(path + "/publication", "POST", PUBLISH), 200))).isTrue();
        assertThat(jdbc.update(update, versions.getLast())).isOne();
        accepted(api.apiId(), 2, token);
    }

    // 数据库约束拒绝非法认证和密文组合，绕过发布门槛的 HTTP 版本仍须受理前拒绝。
    @Test
    void rejectsInconsistentStorageAndInsecureOrigin() throws Exception {
        var api = initialApi(admin, bearer().put("upstreamToken", token));
        for (String change : List.of("upstream_auth='NONE'", "upstream_auth='OTHER'",
                "upstream_token_ciphertext=NULL", "upstream_token_ciphertext=substring(upstream_token_ciphertext,1,29)")) {
            assertThatExceptionOfType(DataIntegrityViolationException.class)
                    .isThrownBy(() -> jdbc.update("UPDATE api_config_version SET " + change));
        }
        accepted(api.apiId(), 1, token);
        var calls = new AtomicInteger();
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        http.start();
        try {
            String origin = "http://127.0.0.1:" + http.getAddress().getPort();
            assertThat(jdbc.update("UPDATE api_config_version SET upstream_base_url=?", origin)).isOne();
            rejected(invocation(api.apiId()).GET());
            assertThat(calls.get()).isZero();
            problem(admin.get(receiptPath(api.apiId(), api.sourceId())), 503, "DRAFT_PUBLICATION_READ_FAILED",
                    "暂时无法读取配置版本，请重试。");
            catalog(api);
        } finally {
            http.stop(0);
        }
    }

    // 两类来源互换密文后元数据仍可读，但保持与发布都不能跨草稿使用凭据。
    @Test
    void rejectsSwappedDraftCredentialsAndAllowsExplicitRecovery() throws Exception {
        var drafts = editable();
        assertThat(jdbc.update("""
                UPDATE api_draft target SET upstream_token_ciphertext=other.upstream_token_ciphertext
                FROM api_draft other WHERE target.id<>other.id
                AND target.id IN (?::uuid,?::uuid) AND other.id IN (?::uuid,?::uuid)
                """, drafts.initialId(), drafts.workingId(), drafts.initialId(), drafts.workingId())).isEqualTo(2);
        rejectEdits(drafts);
        recover(drafts, true);
    }

    // 封装格式损坏不是未配置，初始和工作来源的读取都应失败。
    @Test
    void rejectsMalformedDraftMetadata() throws Exception {
        var drafts = editable();
        assertThat(jdbc.update("""
                UPDATE api_draft SET upstream_token_ciphertext=set_byte(upstream_token_ciphertext,0,2)
                WHERE id IN (?::uuid,?::uuid)
                """, drafts.initialId(), drafts.workingId())).isEqualTo(2);
        problem(admin.get(drafts.initialPath() + "/edit"), 503, "DRAFT_READ_FAILED", "暂时无法读取草稿，请重试。");
        problem(admin.get(drafts.workingPath()), 503, "DRAFT_READ_FAILED", "暂时无法读取草稿，请重试。");
        json(admin.get(DRAFTS), 200);
    }

    // 同库新应用按真实启动配置加载错钥或缺钥，原实例保持可用于恢复对照。
    @ParameterizedTest
    @EnumSource(KeyFault.class)
    void rejectsUnavailableKeysButKeepsNoneCallable(KeyFault fault, @TempDir Path directory) throws Exception {
        var api = initialApi(admin, bearer().put("upstreamToken", token));
        var none = initialApi(admin, completeContent().put("upstreamBaseUrl", stock.origin()));
        var drafts = editable();
        accepted(api.apiId(), 1, token);
        int originalPort = port;
        Path wrongKey = directory.resolve("wrong.key");
        try (var app = startApplication(fault, wrongKey)) {
            assertThat(app.getEnvironment().getProperty(KEY_FILE))
                    .isEqualTo(fault == KeyFault.MISSING ? null : wrongKey.toString());
            port = app.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
            rejected(invocation(api.apiId()).GET());
            accepted(none.apiId(), 1, null);
            metadata(api);
            rejectCopy(api);
            rejectEdits(drafts);
            if (fault == KeyFault.MISSING) {
                rollback(DRAFTS, "POST", bearer().put("id", UUID.randomUUID().toString()).put("upstreamToken", token)
                        .toString(), "DRAFT_CREATE_FAILED");
            }
            recover(drafts, fault == KeyFault.WRONG);
        } finally {
            port = originalPort;
        }
        accepted(api.apiId(), 1, token);
    }

    // 仅从独立环境的副本中去除宿主密钥配置，错钥仍走真实启动参数。
    private ConfigurableApplicationContext startApplication(KeyFault fault, Path wrongKey) throws Exception {
        var environment = new StandardEnvironment();
        var properties = new HashMap<>(environment.getSystemProperties());
        var variables = new HashMap<>(environment.getSystemEnvironment());
        for (var source : List.of(properties, variables)) {
            source.keySet().removeIf(name -> name.replaceAll("[._-]", "").equalsIgnoreCase("apiupstreamtokenkeyfile"));
        }
        String systemProperties = StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME;
        String systemEnvironment = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        environment.getPropertySources().replace(systemProperties, new MapPropertySource(systemProperties, properties));
        environment.getPropertySources().replace(systemEnvironment,
                new SystemEnvironmentPropertySource(systemEnvironment, variables));
        var args = new ArrayList<>(List.of("--server.port=0", "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(), "--spring.datasource.password=" + postgres.getPassword(),
                "--identity.session.secure-cookie=false", "--api.publication.republish-enabled=true"));
        if (fault == KeyFault.WRONG) {
            byte[] wrong = new SecureRandom().generateSeed(32);
            protect(wrong);
            Files.write(wrongKey, Base64.getEncoder().encode(wrong));
            args.add("--" + KEY_FILE + "=" + wrongKey);
        }
        return new SpringApplicationBuilder(IdentityApplication.class).environment(environment).registerShutdownHook(false)
                .run(args.toArray(String[]::new));
    }

    // 同值写入初始草稿、发布版本和复制来源时，每一行都有独立密文。
    private Editable editable() throws Exception {
        String id = UUID.randomUUID().toString();
        json(admin.write(DRAFTS, "POST", bearer().put("id", id).put("upstreamToken", token).toString()), 201);
        var api = initialApi(admin, bearer().put("upstreamToken", token));
        String working = createWorking(api);
        var ciphertexts = ciphertexts();
        ciphertexts.forEach(this::protect);
        assertThat(ciphertexts.stream().map(HexFormat.of()::formatHex).distinct().count()).isEqualTo(ciphertexts.size());
        return new Editable(id, working, sourcePath(api.apiId(), working));
    }

    // 经 HTTP 由首版继承凭据，不在测试中自行拼接版本绑定。
    private String createWorking(InitialApi api) throws Exception {
        String id = UUID.randomUUID().toString();
        json(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(id, 1)), 201);
        return id;
    }

    // 读取结构合法的凭据不触发解密，真正保持和发布必须失败且逐次回滚。
    private void rejectEdits(Editable drafts) throws Exception {
        var initial = json(admin.get(drafts.initialPath() + "/edit"), 200);
        var working = json(admin.get(drafts.workingPath()), 200);
        assertThat(initial.path("draft").path("upstreamTokenConfigured").asBoolean()).isTrue();
        assertThat(working.path("configuration").path("upstreamTokenConfigured").asBoolean()).isTrue();
        rollback(drafts.initialPath(), "PUT", bearer().put("revision", 0).toString(), "DRAFT_UPDATE_FAILED");
        rollback(drafts.workingPath(), "PUT", saveCommand(0, bearer()), "DRAFT_UPDATE_FAILED");
        rollback(drafts.initialPath() + "/publication", "POST", PUBLISH, "DRAFT_PUBLISH_FAILED");
        rollback(drafts.workingPath() + "/publication", "POST", PUBLISH, "DRAFT_PUBLISH_FAILED");
        assertThat(initial.equals(json(admin.get(drafts.initialPath() + "/edit"), 200))).isTrue();
        assertThat(working.equals(json(admin.get(drafts.workingPath()), 200))).isTrue();
    }

    // 清除不需要密钥；可用的新密钥可直接替换旧值并发布调用。
    private void recover(Editable drafts, boolean canSeal) throws Exception {
        var none = completeContent().put("upstreamBaseUrl", stock.origin());
        var cleared = json(admin.write(drafts.workingPath(), "PUT", saveCommand(0, none)), 200);
        assertThat(cleared.path("configuration").has("upstreamTokenConfigured")).isFalse();
        assertThat(cleared.path("revision").asLong()).isEqualTo(1);
        String replacement = UUID.randomUUID().toString();
        upstreamPlaintexts.add(replacement);
        String body = bearer().put("revision", 0).put("upstreamToken", replacement).toString();
        if (!canSeal) {
            rollback(drafts.initialPath(), "PUT", body, "DRAFT_UPDATE_FAILED");
            return;
        }
        json(admin.write(drafts.initialPath(), "PUT", body), 200);
        var published = json(admin.write(drafts.initialPath() + "/publication", "POST", "{\"revision\":1}"), 200);
        accepted(published.path("apiId").asText(), 1, replacement);
    }

    // 不含替换值的完整配置可直接用作保持命令。
    private ObjectNode bearer() {
        return completeContent().put("upstreamBaseUrl", stock.origin()).put("upstreamAuth", "BEARER");
    }

    // 版本读取和历史发布重放只要求结构合法。
    private void metadata(InitialApi api) throws Exception {
        var read = json(admin.get(receiptPath(api.apiId(), api.sourceId())), 200);
        var replay = json(admin.write(DRAFTS + "/" + api.sourceId() + "/publication", "POST", PUBLISH), 200);
        assertThat(read.path("configuration").path("upstreamTokenConfigured").asBoolean()).isTrue();
        assertThat(read.equals(api.version()) && replay.equals(api.version())).as("Stable publication metadata").isTrue();
        catalog(api);
    }

    // 凭据正常或损坏时目录都只返回公开字段，不暴露认证配置或掩码。
    private void catalog(InitialApi api) throws Exception {
        var expected = mapper.createObjectNode().put("apiId", api.apiId()).put("versionNumber", 1)
                .put("invocationPath", "/api/invoke/" + api.apiId()).put("name", "库存查询").put("method", "GET");
        expected.putArray("inputFields");
        var detail = json(admin.get("/api/catalog/" + api.apiId()), 200);
        assertThat(detail.equals(expected)).as("Public catalog projection").isTrue();
    }

    // 建立新来源必须解密版本，故障不能留下草稿或占用活动槽。
    private void rejectCopy(InitialApi api) throws Exception {
        rollback(APIS + api.apiId() + "/working-drafts", "POST", createCommand(UUID.randomUUID().toString(), 1),
                "WORKING_DRAFT_CREATE_FAILED");
    }

    // 按操作核对确认失败，四张业务表逐行保持原值。
    private void rollback(String path, String method, String body, String code) throws Exception {
        var before = rows();
        var response = admin.write(path, method, body);
        expectedLogs.add("request_id=" + response.headers().firstValue("X-Request-ID").orElseThrow());
        problem(response, 503, code, switch (code) {
            case "DRAFT_CREATE_FAILED" -> "本次草稿未保存，请稍后重试。";
            case "DRAFT_UPDATE_FAILED" -> "本次修改未保存，请稍后重试。";
            case "DRAFT_PUBLISH_FAILED" -> "本次未发布，请稍后重试。";
            case "WORKING_DRAFT_CREATE_FAILED" -> "本次工作草稿未建立，请稍后重试。";
            default -> throw new IllegalArgumentException(code);
        });
        assertThat(before.equals(rows())).as("Unchanged API rows after %s", code).isTrue();
    }

    // 收集原始密文，覆盖已清除和替换前的值。
    private List<byte[]> ciphertexts() {
        return jdbc.queryForList("""
                SELECT upstream_token_ciphertext FROM api_draft WHERE upstream_token_ciphertext IS NOT NULL
                UNION ALL
                SELECT upstream_token_ciphertext FROM api_config_version WHERE upstream_token_ciphertext IS NOT NULL
                """, byte[].class);
    }

    // 使用稳定排序的整行表示，包含修订、密文、历史、当前版本和活动来源。
    private List<String> rows() {
        return jdbc.queryForList("""
                SELECT to_jsonb(d)::text FROM api_draft d
                UNION ALL SELECT to_jsonb(v)::text FROM api_config_version v
                UNION ALL SELECT to_jsonb(a)::text FROM platform_api a
                UNION ALL SELECT to_jsonb(w)::text FROM api_working_draft w
                ORDER BY 1
                """, String.class);
    }

    // 调用路径可附带查询参数，认证只使用真实个人 Key。
    private HttpRequest.Builder invocation(String path) {
        return admin.request("/api/invoke/" + path).header("Authorization", "Bearer " + key);
    }

    // 无 Cookie 客户端发送请求并记录调用日志编号。
    private HttpResponse<String> invoke(HttpRequest.Builder request) throws Exception {
        var response = caller.send(request.build(), HttpResponse.BodyHandlers.ofString());
        expectedLogs.add("API_INVOCATION request_id=" + response.headers().firstValue("X-Request-ID").orElseThrow());
        return response;
    }

    // 读取失败发生在受理前，不得请求任何版本或发出版本头。
    private void rejected(HttpRequest.Builder request) throws Exception {
        var response = invoke(request);
        problem(response, 503, "INVOCATION_READ_FAILED", "API 调用未完成。");
        assertThat(response.headers().allValues("X-API-Response-Source")).containsExactly("platform");
        assertThat(response.headers().allValues("X-API-ID")).isEmpty();
        assertThat(response.headers().allValues("X-API-Version")).isEmpty();
        assertThat(stock.requests().size()).isEqualTo(expectedCalls);
    }

    // 成功对照同时验证真实上游计数和唯一认证头。
    private void accepted(String apiId, int version, String expectedToken) throws Exception {
        var response = invoke(invocation(apiId).GET());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().allValues("X-API-Response-Source")).containsExactly("upstream");
        assertThat(response.headers().allValues("X-API-ID")).containsExactly(apiId);
        assertThat(response.headers().allValues("X-API-Version")).containsExactly(Integer.toString(version));
        var requests = stock.requests();
        assertThat(requests.size()).isEqualTo(++expectedCalls);
        var expected = expectedToken == null ? List.of() : List.of("Bearer " + expectedToken);
        assertThat(requests.getLast().headers().allValues("Authorization").equals(expected)).isTrue();
    }
}
