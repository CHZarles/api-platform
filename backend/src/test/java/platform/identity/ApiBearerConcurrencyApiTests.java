package platform.identity;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
@Isolated
@DirtiesContext
@Import(InvocationTestFaults.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"identity.session.secure-cookie=false", "api.publication.republish-enabled=true"})
class ApiBearerConcurrencyApiTests extends WorkingDraftHttpTestSupport {
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @AutoClose static HttpsUpstream stock;
    @AutoClose final Browser admin = new Browser();
    @AutoClose final HttpClient caller = HttpClient.newHttpClient();
    private static volatile AccountStatusTestFaults.Gate pausedV1;
    private static final Version V1 = new Version(1, "/private-stock", 409, " {\"stock\":1.00} \n");
    private static final Version V2 = new Version(2, "/private-orders", 201, "\n{\"order\":2.0} ");
    private final String tokenA = UUID.randomUUID().toString();
    private final String tokenB = UUID.randomUUID().toString();
    private int baseline;
    private Fixture fixture;

    private record Version(int number, String path, int status, String json) { }
    private record Fixture(String apiId, String firstSource, JsonNode firstVersion,
                           String workingId, String workingPath, JsonNode saved, HttpRequest call) { }

    // 私有路径决定上游响应，暂停旧请求不占用新请求的处理线程。
    @BeforeAll
    static void startStock(@TempDir Path directory) throws Exception {
        stock = new HttpsUpstream(directory, exchange -> {
            String path = exchange.getRequestURI().toString();
            var gate = pausedV1;
            if (path.equals(V1.path()) && gate != null) gate.pause();
            var version = path.equals(V1.path()) ? V1 : V2;
            if (!path.equals(version.path())) throw new AssertionError("Unexpected upstream path");
            byte[] bytes = version.json().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(version.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
        });
    }

    // 隔离测试库及临时密钥，正式环境的再次发布开关不变。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        database(registry, postgres);
        registry.add("api.upstream-token.key-file", stock::keyFile);
    }

    // 通过管理 HTTP 发布 V1，工作来源先保持 A 再将路径和凭据一同改为 V2 的值。
    @BeforeEach
    void prepare() throws Exception {
        baseline = stock.requests().size();
        admin.login("admin");
        var configuration = completeContent().put("upstreamBaseUrl", stock.origin()).put("upstreamPath", V1.path())
                .put("upstreamAuth", "BEARER").put("timeoutSeconds", 15);
        var api = initialApi(admin, configuration.deepCopy().put("upstreamToken", tokenA));
        String id = UUID.randomUUID().toString();
        String path = sourcePath(api.apiId(), id);
        json(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(id, 1)), 201);
        var kept = json(admin.write(path, "PUT", saveCommand(0, configuration)), 200);
        assertThat(kept.at("/configuration/upstreamTokenConfigured").asBoolean()).isTrue();
        var replacement = configuration.put("upstreamPath", V2.path()).put("upstreamToken", tokenB);
        var saved = json(admin.write(path, "PUT", saveCommand(1, replacement)), 200);
        assertThat(saved.path("revision").asInt()).isEqualTo(2);
        assertThat(saved.path("state").asText()).isEqualTo("EDITABLE");
        assertThat(saved.at("/configuration/upstreamTokenConfigured").asBoolean()).isTrue();
        fixture = new Fixture(api.apiId(), api.sourceId(), api.version(), id, path, saved, invocation(api.apiId()));
        assertThat(stock.requests().size()).isEqualTo(baseline);
    }

    // 普通用户领取 Key，实际调用请求由不带 Cookie 的独立客户端发送。
    private HttpRequest invocation(String apiId) throws Exception {
        assertThat(caller.cookieHandler()).isEmpty();
        try (var owner = new Browser()) {
            String username = "stock-owner-" + UUID.randomUUID();
            json(admin.write("/api/admin/users", "POST", mapper.createObjectNode()
                    .put("username", username).put("password", PASSWORD).toString()), 201);
            owner.login(username);
            var key = json(owner.write("/api/keys", "POST", "{\"id\":\"" + UUID.randomUUID() + "\"}"), 201);
            return admin.request("/api/invoke/" + apiId).timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + key.path("secret").asText()).GET().build();
        }
    }

    // 在真实 V2 插入后等待同一发布者的管理锁，提交才允许 B，回滚只能用 A。
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void waitingCallUsesOnlyCommittedVersion(boolean commit) throws Exception {
        var before = rows();
        var publication = publication().header(InvocationTestFaults.HEADER,
                commit ? "pause-publication-commit" : "pause-publication-rollback").build();
        var gate = new AccountStatusTestFaults.Gate();
        InvocationTestFaults.publication = gate;
        try {
            var publishing = admin.client.sendAsync(publication, HttpResponse.BodyHandlers.ofString());
            gate.awaitReached();
            assertThat(gate.publicationApiId.toString()).isEqualTo(fixture.apiId());
            int publisher = jdbc.queryForObject("""
                    SELECT holder.pid FROM pg_locks holder JOIN pg_stat_activity activity USING (pid)
                    WHERE holder.locktype = 'advisory' AND holder.classid = 348345 AND holder.objid = 1
                      AND holder.granted AND activity.datname = current_database()
                      AND activity.state = 'idle in transaction' AND activity.query LIKE 'INSERT INTO api_config_version%'
                    """, Integer.class);
            var invoking = caller.sendAsync(fixture.call(), HttpResponse.BodyHandlers.ofByteArray());
            await().atMost(Duration.ofSeconds(4)).until(() -> jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_locks waiting
                      WHERE waiting.locktype = 'advisory' AND waiting.classid = 348345 AND waiting.objid = 1
                        AND NOT waiting.granted AND ? = ANY(pg_blocking_pids(waiting.pid)))
                    """, Boolean.class, publisher));
            assertThat(invoking.isDone()).isFalse();
            assertThat(stock.requests().size()).isEqualTo(baseline);
            gate.resume.countDown();
            var result = publishing.get(15, TimeUnit.SECONDS);
            var response = invoking.get(15, TimeUnit.SECONDS);
            if (commit) {
                assertPublished(result);
                assertResponse(response, V2);
                assertRequest(0, V2, tokenB);
            } else {
                problem(result, 503, "DRAFT_PUBLISH_FAILED", "本次未发布，请稍后重试。");
                assertThat(rows().equals(before)).as("No partial publication").isTrue();
                assertThat(json(admin.get(fixture.workingPath()), 200).equals(fixture.saved())).isTrue();
                problem(admin.get(receiptPath(fixture.apiId(), fixture.workingId())), 404, "DRAFT_NOT_PUBLISHED");
                assertResponse(response, V1);
                assertRequest(0, V1, tokenA);
            }
            assertHistory(commit ? V2 : V1);
            assertThat(stock.requests().size()).isEqualTo(baseline + 1);
        } finally {
            gate.resume.countDown();
            InvocationTestFaults.publication = null;
        }
    }

    // V1 已到达上游时暂停回包，发布及新调用必须都能先完成，旧响应仍属于 V1。
    @Test
    void admittedV1KeepsItsCredentialWhileV2FinishesFirst() throws Exception {
        var publication = publication();
        var gate = new AccountStatusTestFaults.Gate();
        pausedV1 = gate;
        try {
            var original = caller.sendAsync(fixture.call(), HttpResponse.BodyHandlers.ofByteArray());
            gate.awaitReached();
            assertRequest(0, V1, tokenA);
            assertPublished(admin.send(publication));
            assertThat(stock.requests().size()).isEqualTo(baseline + 1);
            var current = caller.send(fixture.call(), HttpResponse.BodyHandlers.ofByteArray());
            assertResponse(current, V2);
            assertRequest(1, V2, tokenB);
            assertThat(original.isDone()).isFalse();
            gate.resume.countDown();
            assertResponse(original.get(15, TimeUnit.SECONDS), V1);
            assertHistory(V2);
            assertThat(stock.requests().size()).isEqualTo(baseline + 2);
        } finally {
            gate.resume.countDown();
            pausedV1 = null;
        }
    }

    // 先取得 CSRF 令牌，再构造已保存修订的发布命令。
    private HttpRequest.Builder publication() throws Exception {
        return admin.jsonRequest(fixture.workingPath() + "/publication", "POST",
                "{\"revision\":" + fixture.saved().path("revision").asLong() + "}", admin.csrf());
    }

    // 提交结果必须属于指定工作来源，且与独立读取的历史记录一致。
    private void assertPublished(HttpResponse<String> response) throws Exception {
        var version = json(response, 200);
        assertThat(version.path("apiId").asText()).isEqualTo(fixture.apiId());
        assertThat(version.path("versionNumber").asInt()).isEqualTo(2);
        assertThat(version.path("sourceDraftId").asText()).isEqualTo(fixture.workingId());
        assertThat(version.path("sourceRevision").asLong()).isEqualTo(2);
        assertThat(version.at("/configuration/upstreamPath").asText()).isEqualTo(V2.path());
        assertThat(version.at("/configuration/upstreamTokenConfigured").asBoolean()).isTrue();
        assertThat(json(admin.get(fixture.workingPath()), 200).path("state").asText()).isEqualTo("FROZEN");
        assertThat(json(admin.get(receiptPath(fixture.apiId(), fixture.workingId())), 200).equals(version)).isTrue();
    }

    // 无论提交还是回滚，目录显示当前版本，初始来源仍返回原 V1 回执。
    private void assertHistory(Version current) throws Exception {
        var catalog = json(admin.get("/api/catalog/" + fixture.apiId()), 200);
        assertThat(catalog.path("versionNumber").asInt()).isEqualTo(current.number());
        var first = json(admin.get(receiptPath(fixture.apiId(), fixture.firstSource())), 200);
        assertThat(first.equals(fixture.firstVersion())).isTrue();
    }

    // 连同密文、当前指针和来源修订逐行比对，故障诊断不输出行内容。
    private List<String> rows() {
        return jdbc.queryForList("""
                SELECT to_jsonb(d)::text FROM api_draft d
                UNION ALL SELECT to_jsonb(v)::text FROM api_config_version v
                UNION ALL SELECT to_jsonb(a)::text FROM platform_api a
                UNION ALL SELECT to_jsonb(w)::text FROM api_working_draft w
                ORDER BY 1
                """, String.class);
    }

    // 精确比对唯一认证头，不让测试失败信息包含真实凭据或完整请求。
    private void assertRequest(int offset, Version expected, String token) {
        var requests = stock.requests();
        assertThat(requests.size()).isEqualTo(baseline + offset + 1);
        var request = requests.get(baseline + offset);
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.target()).isEqualTo(expected.path());
        assertThat(request.headers().allValues("Authorization").equals(List.of("Bearer " + token)))
                .as("Only the credential for V%d", expected.number()).isTrue();
        assertThat(request.headers().allValues("Cookie").isEmpty()).isTrue();
        assertThat(request.headers().allValues("X-CSRF-TOKEN").isEmpty()).isTrue();
    }

    // 按版本核对原始状态、JSON 字节及唯一的版本和来源头。
    private void assertResponse(HttpResponse<byte[]> response, Version expected) {
        assertThat(response.statusCode()).isEqualTo(expected.status());
        assertThat(response.headers().allValues("X-API-ID")).containsExactly(fixture.apiId());
        assertThat(response.headers().allValues("X-API-Version")).containsExactly(Integer.toString(expected.number()));
        assertThat(response.headers().allValues("X-API-Response-Source")).containsExactly("upstream");
        assertThat(response.headers().allValues("Authorization").isEmpty()).isTrue();
        assertThat(Arrays.equals(response.body(), expected.json().getBytes(StandardCharsets.UTF_8)))
                .as("Unmodified V%d upstream body", expected.number()).isTrue();
    }
}
