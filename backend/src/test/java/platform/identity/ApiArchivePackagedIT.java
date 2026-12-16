package platform.identity;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class ApiArchivePackagedIT extends PackagedApiTestSupport {
    private static final String BASELINE = "2a46ced091690ba6b41f480cc41c5762038fe54e";
    private static final String LEGACY_HISTORY = "(SELECT * FROM flyway_schema_history WHERE version::int <= 12)";

    record ArchiveTarget(String root, JsonNode down, JsonNode catalog, List<JsonNode> receipts) {
        // 归档只改变旧管理响应的状态，保留其余五个字段。
        JsonNode archived() {
            return ((ObjectNode) down).deepCopy().put("status", "ARCHIVED");
        }
    }

    record LegacyApis(ArchiveTarget v1, ArchiveTarget v2, JsonNode control, JsonNode saved, JsonNode frozen) { }

    // 单独留存归档验收的旧 JAR 构建与各次进程日志。
    ApiArchivePackagedIT() {
        super("archive-package-fixture");
    }

    // 用 V12 的账号、Key、下架样本和在线对照经历同库迁移、归档及重启。
    @Test
    @Timeout(value = 12, unit = TimeUnit.MINUTES)
    void archiveAfterV12UpgradeSurvivesRestart() throws Exception {
        Path oldJar = buildBaseline(BASELINE, "v12");
        verifyHistoricalMigrationBytes(oldJar, 12);
        var calls = new CopyOnWriteArrayList<String>();
        var upstream = startUpstream(calls);
        try (var admin = browser(); var user = browser(); var raw = HttpClient.newHttpClient()) {
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            LegacyApis legacy;
            String secret;
            try (var old = launch(oldJar, "v12", true)) {
                int port = old.port();
                json(login(admin, port, "admin"), 200);
                json(write(admin, port, "/api/admin/users", "POST",
                        "{\"username\":\"archive-user\",\"password\":\"" + PASSWORD + "\"}"), 201);
                json(login(user, port, "archive-user"), 200);
                var key = write(user, port, "/api/keys", "POST", "{\"id\":\"" + UUID.randomUUID() + "\"}");
                assertThat(key.statusCode()).isEqualTo(201);
                secret = secretResponse(key).get("secret").asText();
                legacy = createV12Apis(admin, user, port, origin);
                assertInvocation(raw, port, legacy.control(), secret, 1, "/online", calls);
                assertThat(number("SELECT count(*) FROM flyway_schema_history WHERE success")).isEqualTo(12);
            }

            var original = v12Rows();
            try (var app = launch(CURRENT_JAR, "v13-upgrade", false)) {
                assertNoUpstreamTokens();
                assertThat(v12Rows()).as("V12 rows before the first V13 HTTP request").isEqualTo(original);
                assertThat(number("SELECT count(*) FROM flyway_schema_history WHERE version='13' AND success")).isOne();
                int port = app.port();
                for (var target : List.of(legacy.v1(), legacy.v2())) {
                    assertThat(json(get(admin, port, target.root(), null), 200)).isEqualTo(target.down());
                }
                assertThat(json(get(admin, port, legacy.v2().root() + "/working-draft", null), 200))
                        .isEqualTo(legacy.saved());
                for (var target : List.of(legacy.v1(), legacy.v2())) {
                    assertThat(json(write(admin, port, target.root() + "/archive", "POST", ""), 200))
                            .isEqualTo(target.archived());
                }
                verifyArchived(admin, user, raw, port, legacy, secret, calls);
            }
            try (var restarted = launch(CURRENT_JAR, "v13-restart", false)) {
                assertNoUpstreamTokens();
                verifyArchived(admin, user, raw, restarted.port(), legacy, secret, calls);
                var docs = get(raw, restarted.port(), "/docs/", null);
                assertThat(docs.statusCode()).isEqualTo(200);
                assertThat(docs.body()).contains("/archive", "READ_ONLY", "API_ARCHIVED");
            }
            recordArtifactEvidence(BASELINE, "ARCHIVE",
                    "V12 rows and migration bytes retained, V13 migration succeeded, V1/V2 archive and restart verified");
        } finally {
            upstream.stop(0);
        }
    }

    // 建立三个同名 API，第二个发布 V2，随后保留下架后保存的未发布修订。
    private LegacyApis createV12Apis(HttpClient admin, HttpClient user, int port, String origin) throws Exception {
        JsonNode first = publishV1(admin, port, origin, "/first");
        ArchiveTarget v1 = unpublish(admin, user, port, List.of(first));
        JsonNode second = publishV1(admin, port, origin, "/second");
        String api = second.get("apiId").asText();
        String root = "/api/admin/apis/" + api;
        String sourceId = UUID.randomUUID().toString();
        String path = root + "/working-drafts/" + sourceId;
        createWork(admin, port, api, sourceId, 1);
        saveWork(admin, port, path, 0, completeContent(origin, "/second-v2"));
        JsonNode published = json(write(admin, port, path + "/publication", "POST", "{\"revision\":1}"), 200);
        assertThat(published.get("sourceDraftId").asText()).isEqualTo(sourceId);
        assertThat(published.get("sourceRevision").asInt()).isEqualTo(1);
        assertThat(published.get("versionNumber").asInt()).isEqualTo(2);
        JsonNode frozen = json(get(admin, port, path, null), 200);
        assertThat(frozen.get("state").asText()).isEqualTo("FROZEN");
        ArchiveTarget v2 = unpublish(admin, user, port, List.of(second, published));
        String nextId = UUID.randomUUID().toString();
        createWork(admin, port, api, nextId, 2);
        JsonNode saved = saveWork(admin, port, root + "/working-drafts/" + nextId, 0,
                completeContent(origin, "/next-unpublished"));
        assertThat(saved.get("state").asText()).isEqualTo("EDITABLE");
        JsonNode online = publishV1(admin, port, origin, "/online");
        JsonNode control = json(get(user, port, "/api/catalog/" + online.get("apiId").asText(), null), 200);
        return new LegacyApis(v1, v2, control, saved, frozen);
    }

    // 通过首次发布接口创建 V1，保存包含实际来源配置的完整回执。
    private JsonNode publishV1(HttpClient admin, int port, String origin, String upstreamPath) throws Exception {
        String id = UUID.randomUUID().toString();
        var content = completeContent(origin, upstreamPath).put("id", id);
        json(write(admin, port, "/api/admin/api-drafts", "POST", content.toString()), 201);
        JsonNode version = json(write(admin, port, "/api/admin/api-drafts/" + id + "/publication",
                "POST", "{\"revision\":0}"), 200);
        assertThat(version.get("versionNumber").asInt()).isEqualTo(1);
        assertThat(version.get("sourceDraftId").asText()).isEqualTo(id);
        return version;
    }

    // 先保留用户看到的路径，再比对下架回执与当前发布来源。
    private ArchiveTarget unpublish(HttpClient admin, HttpClient user, int port, List<JsonNode> receipts) throws Exception {
        JsonNode latest = receipts.getLast();
        String api = latest.get("apiId").asText();
        String root = "/api/admin/apis/" + api;
        JsonNode catalog = json(get(user, port, "/api/catalog/" + api, null), 200);
        JsonNode down = json(write(admin, port, root + "/unpublish", "POST", ""), 200);
        var expected = mapper.createObjectNode().put("apiId", api).put("invocationPath", "/api/invoke/" + api)
                .put("sourceDraftId", latest.get("sourceDraftId").asText()).put("sourceRevision", latest.get("sourceRevision").asInt())
                .put("versionNumber", receipts.size()).put("status", "UNPUBLISHED");
        assertThat(down).isEqualTo(expected);
        return new ArchiveTarget(root, down, catalog, receipts);
    }

    // 逐表比较完整 V12 行及原 Flyway 记录，摘要不包含可还原的会话或 Key。
    private Map<String, String> v12Rows() throws Exception {
        Map<String, String> result = new LinkedHashMap<>();
        for (String table : List.of("platform_user", "account_role_change", "api_key", "api_draft",
                "api_config_version", "api_working_draft", "platform_api", "bootstrap_state",
                "spring_session", "spring_session_attributes")) {
            result.put(table, legacyFingerprint(table, 12, ""));
        }
        result.put("flyway_schema_history V1-V12", tableFingerprint(LEGACY_HISTORY));
        return result;
    }

    // 从运行进程复读完整状态、两种工作来源和回执，原 Key 只有在线对照能到达上游。
    private void verifyArchived(HttpClient admin, HttpClient user, HttpClient raw, int port, LegacyApis legacy,
                                String secret, List<String> calls) throws Exception {
        for (var target : List.of(legacy.v1(), legacy.v2())) {
            assertThat(json(get(admin, port, target.root(), null), 200)).isEqualTo(target.archived());
            for (var receipt : target.receipts()) {
                String id = receipt.get("sourceDraftId").asText();
                String source = receipt.get("versionNumber").asInt() == 1 ? "/api/admin/api-drafts/" + id
                        : target.root() + "/working-drafts/" + id;
                assertThat(json(get(admin, port, target.root() + "/publications/" + id, null), 200)).isEqualTo(receipt);
                assertThat(json(write(admin, port, source + "/publication", "POST", "{\"revision\":0}"), 200)).isEqualTo(receipt);
            }
            verifyHidden(user, raw, port, target.catalog(), secret, calls);
        }
        problem(get(admin, port, legacy.v1().root() + "/working-draft", null), 404, "WORKING_DRAFT_NOT_FOUND");
        String root = legacy.v2().root();
        assertThat(json(get(admin, port, root + "/working-drafts/" + legacy.frozen().get("id").asText(), null), 200))
                .isEqualTo(legacy.frozen());
        var readOnly = ((ObjectNode) legacy.saved()).deepCopy().put("state", "READ_ONLY");
        String path = root + "/working-drafts/" + readOnly.get("id").asText();
        assertThat(json(get(admin, port, root + "/working-draft", null), 200)).isEqualTo(readOnly);
        assertThat(json(get(admin, port, path, null), 200)).isEqualTo(readOnly);
        problem(write(admin, port, path, "PUT", "{\"revision\":1,\"configuration\":{\"name\":\"拒绝修改\"}}"),
                409, "API_ARCHIVED");
        problem(write(admin, port, path + "/publication", "POST", "{\"revision\":1}"), 409, "API_ARCHIVED");
        assertThat(json(get(admin, port, path, null), 200)).isEqualTo(readOnly);
        assertThat(number("SELECT count(*) FROM api_config_version")).isEqualTo(4);
        JsonNode page = json(get(user, port, "/api/catalog", null), 200);
        assertThat(page.get("items").size()).isOne();
        assertThat(page.get("items").get(0).get("apiId")).isEqualTo(legacy.control().get("apiId"));
        assertThat(json(get(user, port, "/api/catalog/" + legacy.control().get("apiId").asText(), null), 200))
                .isEqualTo(legacy.control());
        assertInvocation(raw, port, legacy.control(), secret, 1, "/online", calls);
    }
}
