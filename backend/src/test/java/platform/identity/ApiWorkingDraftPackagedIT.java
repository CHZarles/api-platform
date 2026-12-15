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
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

// Failsafe 在 package 后用实际旧、新 JAR 验证升级，测试 JVM 不启动应用上下文。
@Testcontainers
class ApiWorkingDraftPackagedIT extends PackagedApiTestSupport {
    private static final String BASELINE = "72381bc0706d4b38cfd13ec38f5bc030475b0418";
    record LegacyData(JsonNode adminIdentity, JsonNode userIdentity, String adminCookie, String userCookie,
                      List<JsonNode> drafts, List<JsonNode> versions, List<JsonNode> states,
                      List<JsonNode> catalog, List<String> secrets, JsonNode keyList) { }

    // 旧版工作草稿验收保留独立的日志和构建目录。
    ApiWorkingDraftPackagedIT() {
        super("working-draft-package-fixture");
    }

    // 同库从真实 V11 升级，核对默认开关、环境变量、V2、关闭开关与下架重启。
    @Test
    @Timeout(value = 12, unit = TimeUnit.MINUTES)
    void v11DataAndWorkingDraftLifecycleSurvivePackagedApplicationRestarts() throws Exception {
        Path oldJar = buildBaseline(BASELINE, "v11");
        verifyHistoricalMigrationBytes(oldJar, 11);
        var calls = new CopyOnWriteArrayList<String>();
        HttpServer upstream = startUpstream(calls);
        try (var admin = browser(); var user = browser(); var raw = HttpClient.newHttpClient()) {
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            LegacyData legacy;
            try (var old = launch(oldJar, "v11", false)) {
                legacy = createLegacyData(admin, user, raw, old.port(), origin, calls);
            }
            Map<String, String> originalRows = dataFingerprint();
            String originalHistory = tableFingerprint("flyway_schema_history");
            verifyV12FailureRollsBack(originalRows, originalHistory);
            JsonNode saved;
            JsonNode downWork;
            JsonNode upgradedInitial;
            String api = legacy.versions().getFirst().get("apiId").asText();
            String management = "/api/admin/apis/" + api;
            String workId = UUID.randomUUID().toString();
            String workPath = management + "/working-drafts/" + workId;
            try (var app = launch(CURRENT_JAR, "default-off", false)) {
                assertNoUpstreamTokens();
                assertThat(dataFingerprint()).as("V12 preserves every old persisted field before HTTP access")
                        .isEqualTo(originalRows);
                assertThat(number("SELECT count(*) FROM api_draft WHERE owner_api_id IS NOT NULL "
                        + "OR base_version_number IS NOT NULL")).isZero();
                assertThat(number("SELECT count(*) FROM api_working_draft")).isZero();
                assertThat(number("SELECT count(*) FROM flyway_schema_history WHERE version='12' AND success")).isOne();
                verifyLegacyHttp(admin, user, raw, app.port(), legacy, calls);
                upgradedInitial = finishInitialDraft(admin, app.port(), legacy.drafts().get(2), origin);
                JsonNode work = createWork(admin, app.port(), api, workId, 1);
                assertThat(work.get("configuration")).isEqualTo(rawConfiguration(legacy.drafts().getFirst()));
                assertThat(work.get("configuration").has("timeoutSeconds")).isFalse();
                String downApi = legacy.versions().get(1).get("apiId").asText();
                downWork = createWork(admin, app.port(), downApi, UUID.randomUUID().toString(), 1);
                assertThat(downWork.get("configuration")).isEqualTo(rawConfiguration(legacy.drafts().get(1)));
                assertThat(downWork.get("configuration").get("timeoutSeconds").asInt()).isEqualTo(30);
                ObjectNode replacement = ((ObjectNode) work.get("configuration")).deepCopy();
                replacement.put("upstreamPath", "/stock-v2");
                saved = saveWork(admin, app.port(), workPath, 0, replacement);
                assertThat(saved.get("revision").asLong()).isEqualTo(1);
                problem(write(admin, app.port(), workPath + "/publication", "POST", "{\"revision\":1}"),
                        409, "API_REPUBLICATION_DISABLED");
                assertThat(json(get(user, app.port(), "/api/catalog/" + api, null), 200))
                        .isEqualTo(legacy.catalog().getFirst());
                assertInvocation(raw, app.port(), legacy.catalog().getFirst(), legacy.secrets().getFirst(),
                        1, "/stock-0", calls);
                assertThat(json(get(admin, app.port(), workPath, null), 200)).isEqualTo(saved);
            }
            JsonNode v2;
            JsonNode v2Catalog;
            try (var app = launch(CURRENT_JAR, "environment-on", true)) {
                assertNoUpstreamTokens();
                assertThat(json(get(admin, app.port(), workPath, null), 200)).isEqualTo(saved);
                v2 = json(write(admin, app.port(), workPath + "/publication", "POST", "{\"revision\":1}"), 200);
                assertThat(v2.get("apiId").asText()).isEqualTo(api);
                assertThat(v2.get("versionNumber").asInt()).isEqualTo(2);
                assertThat(v2.get("sourceDraftId").asText()).isEqualTo(workId);
                assertThat(v2.get("sourceRevision").asLong()).isEqualTo(1);
                assertThat(v2.get("configuration").get("timeoutSeconds").asInt()).isEqualTo(30);
                assertThat(v2.get("configuration").get("timeoutDefaulted").asBoolean()).isTrue();
                v2Catalog = json(get(user, app.port(), "/api/catalog/" + api, null), 200);
                assertThat(v2Catalog.get("invocationPath")).isEqualTo(legacy.catalog().getFirst().get("invocationPath"));
                assertThat(v2Catalog.get("versionNumber").asInt()).isEqualTo(2);
                assertInvocation(raw, app.port(), v2Catalog, legacy.secrets().getFirst(), 2, "/stock-v2", calls);
                verifyReceipts(admin, app.port(), legacy, workPath, v2);
                verifyWorkingDraftConstraints(legacy, v2, downWork);
            }
            JsonNode nextSaved;
            String nextId = UUID.randomUUID().toString();
            String nextPath = management + "/working-drafts/" + nextId;
            try (var app = launch(CURRENT_JAR, "off-with-v2", false)) {
                assertNoUpstreamTokens();
                assertThat(json(get(user, app.port(), "/api/catalog/" + api, null), 200)).isEqualTo(v2Catalog);
                for (String secret : legacy.secrets()) {
                    assertInvocation(raw, app.port(), v2Catalog, secret, 2, "/stock-v2", calls);
                }
                verifyReceipts(admin, app.port(), legacy, workPath, v2);
                JsonNode next = createWork(admin, app.port(), api, nextId, 2);
                assertThat(next.get("configuration")).isEqualTo(saved.get("configuration"));
                assertThat(next.get("configuration").has("timeoutSeconds")).isFalse();
                nextSaved = saveWork(admin, app.port(), nextPath, 0, next.get("configuration"));
                problem(write(admin, app.port(), nextPath + "/publication", "POST", "{\"revision\":1}"),
                        409, "API_REPUBLICATION_DISABLED");
                JsonNode down = json(write(admin, app.port(), management + "/unpublish", "POST", ""), 200);
                assertThat(down.get("status").asText()).isEqualTo("UNPUBLISHED");
                assertThat(down.get("versionNumber").asInt()).isEqualTo(2);
                assertThat(down.get("sourceDraftId").asText()).isEqualTo(workId);
                nextSaved = saveWork(admin, app.port(), nextPath, 1,
                        mapper.createObjectNode().put("name", "下架后仍可保存"));
                assertThat(nextSaved.get("revision").asLong()).isEqualTo(2);
                problem(write(admin, app.port(), nextPath + "/publication", "POST", "{\"revision\":2}"),
                        409, "API_NOT_PUBLISHED");
                verifyHidden(user, raw, app.port(), v2Catalog, legacy.secrets().getFirst(), calls);
                verifyPackagedDocumentation(raw, app.port());
            }
            try (var app = launch(CURRENT_JAR, "down-restart", false)) {
                assertNoUpstreamTokens();
                assertThat(json(get(admin, app.port(), nextPath, null), 200)).isEqualTo(nextSaved);
                assertThat(json(get(admin, app.port(), management + "/working-draft", null), 200)).isEqualTo(nextSaved);
                assertThat(json(get(admin, app.port(), management, null), 200).get("status").asText()).isEqualTo("UNPUBLISHED");
                assertThat(json(get(admin, app.port(), "/api/admin/apis/" + downWork.get("apiId").asText()
                        + "/working-drafts/" + downWork.get("id").asText(), null), 200)).isEqualTo(downWork);
                verifyReceipts(admin, app.port(), legacy, workPath, v2);
                assertThat(json(get(admin, app.port(), "/api/admin/api-drafts/"
                        + upgradedInitial.get("sourceDraftId").asText() + "/publication", null), 200)).isEqualTo(upgradedInitial);
                verifyHidden(user, raw, app.port(), v2Catalog, legacy.secrets().getFirst(), calls);
                verifyHidden(user, raw, app.port(), legacy.catalog().get(1), legacy.secrets().getFirst(), calls);
            }
            recordArtifactEvidence(BASELINE, "WORKING_DRAFT", "V11 upgrade, final V12 DDL rollback, default off, environment on, V2 off restart, down restart, packaged docs");
        } finally {
            upstream.stop(0);
        }
    }

    // 旧进程经 HTTP 写入账号、两个 Key、原始草稿及同名且不同状态的 V1 API。
    private LegacyData createLegacyData(HttpClient admin, HttpClient user, HttpClient raw, int port,
                                        String origin, List<String> calls) throws Exception {
        JsonNode adminIdentity = json(login(admin, port, "admin"), 200);
        json(write(admin, port, "/api/admin/users", "POST",
                "{\"username\":\"legacy-user\",\"password\":\"" + PASSWORD + "\"}"), 201);
        JsonNode userIdentity = json(login(user, port, "legacy-user"), 200);
        List<String> secrets = new ArrayList<>();
        for (int index = 0; index < 2; index++) {
            var response = write(user, port, "/api/keys", "POST", "{\"id\":\"" + UUID.randomUUID() + "\"}");
            assertThat(response.statusCode()).isEqualTo(201);
            secrets.add(secretResponse(response).get("secret").asText());
        }
        List<JsonNode> drafts = new ArrayList<>(), versions = new ArrayList<>(), states = new ArrayList<>(), catalog = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            String id = UUID.randomUUID().toString();
            String source = "/api/admin/api-drafts/" + id;
            ObjectNode content = index == 2 ? mapper.createObjectNode().put("name", "仅名称") : completeContent(origin, "/stock-" + index);
            content.put("id", id);
            if (index == 1) content.put("timeoutSeconds", 30);
            json(write(admin, port, "/api/admin/api-drafts", "POST", content.toString()), 201);
            int revision = 0;
            if (index == 0 || index == 3) {
                content.remove("id");
                content.put("revision", 0).put("description", "修订后的配置");
                assertThat(json(write(admin, port, source, "PUT", content.toString()), 200).get("revision").asLong()).isEqualTo(1);
                revision = 1;
            }
            drafts.add(json(get(admin, port, source + "/edit", null), 200));
            if (index >= 2) continue;
            JsonNode version = json(write(admin, port, source + "/publication", "POST", "{\"revision\":" + revision + "}"), 200);
            assertThat(version.get("versionNumber").asInt()).isEqualTo(1);
            assertThat(version.get("configuration").get("timeoutDefaulted").asBoolean()).isEqualTo(index == 0);
            versions.add(version);
            String api = version.get("apiId").asText();
            catalog.add(json(get(user, port, "/api/catalog/" + api, null), 200));
            if (index == 1) json(write(admin, port, "/api/admin/apis/" + api + "/unpublish", "POST", ""), 200);
            states.add(json(get(admin, port, "/api/admin/apis/" + api, null), 200));
        }
        assertInvocation(raw, port, catalog.getFirst(), secrets.getFirst(), 1, "/stock-0", calls);
        verifyHidden(user, raw, port, catalog.get(1), secrets.getFirst(), calls);
        return new LegacyData(adminIdentity, userIdentity, cookie(admin), cookie(user), List.copyOf(drafts),
                List.copyOf(versions), List.copyOf(states), List.copyOf(catalog), List.copyOf(secrets),
                json(get(user, port, "/api/keys", null), 200));
    }

    // 新进程使用原 Cookie、原 Key、原编号与路径，逐项复验旧保存和发布数据。
    private void verifyLegacyHttp(HttpClient admin, HttpClient user, HttpClient raw, int port,
                                  LegacyData legacy, List<String> calls) throws Exception {
        assertThat(json(get(raw, port, "/api/auth/me", legacy.adminCookie()), 200)).isEqualTo(legacy.adminIdentity());
        assertThat(json(get(raw, port, "/api/auth/me", legacy.userCookie()), 200)).isEqualTo(legacy.userIdentity());
        assertThat(json(get(user, port, "/api/keys", null), 200)).isEqualTo(legacy.keyList());
        for (JsonNode draft : legacy.drafts()) {
            assertThat(json(get(admin, port, "/api/admin/api-drafts/" + draft.get("draft").get("id").asText() + "/edit", null), 200))
                    .isEqualTo(draft);
        }
        for (int index = 0; index < 2; index++) {
            JsonNode version = legacy.versions().get(index);
            String api = version.get("apiId").asText();
            assertThat(json(get(admin, port, "/api/admin/apis/" + api, null), 200)).isEqualTo(legacy.states().get(index));
            String receipt = "/api/admin/api-drafts/" + version.get("sourceDraftId").asText() + "/publication";
            assertThat(json(get(admin, port, receipt, null), 200)).isEqualTo(version);
            assertThat(json(write(admin, port, receipt, "POST", "{\"revision\":0}"), 200)).isEqualTo(version);
        }
        assertThat(json(get(user, port, "/api/catalog/" + legacy.versions().getFirst().get("apiId").asText(), null), 200))
                .isEqualTo(legacy.catalog().getFirst());
        for (String secret : legacy.secrets()) assertInvocation(raw, port, legacy.catalog().getFirst(), secret, 1, "/stock-0", calls);
        verifyHidden(user, raw, port, legacy.catalog().get(1), legacy.secrets().getFirst(), calls);
    }

    // 旧仅名称草稿在开关关闭时仍可补齐并首次发布，重复请求永久返回同一 V1。
    private JsonNode finishInitialDraft(HttpClient admin, int port, JsonNode draft, String origin) throws Exception {
        String source = "/api/admin/api-drafts/" + draft.get("draft").get("id").asText();
        ObjectNode content = completeContent(origin, "/upgraded-initial").put("revision", 0);
        assertThat(json(write(admin, port, source, "PUT", content.toString()), 200).get("revision").asLong()).isEqualTo(1);
        JsonNode version = json(write(admin, port, source + "/publication", "POST", "{\"revision\":1}"), 200);
        assertThat(version.get("versionNumber").asInt()).isEqualTo(1);
        assertThat(json(write(admin, port, source + "/publication", "POST", "{\"revision\":0}"), 200)).isEqualTo(version);
        return version;
    }

    // 去掉旧详情身份字段后比较原始保存配置，不使用生效超时快照逆向拼装。
    private ObjectNode rawConfiguration(JsonNode editable) {
        ObjectNode content = ((ObjectNode) editable.get("draft")).deepCopy();
        content.remove("id");
        content.remove("status");
        return content;
    }

    // 原来源永久读回 V1，工作来源永久读回 V2，重放不受当前开关或下架阻止。
    private void verifyReceipts(HttpClient admin, int port, LegacyData legacy, String workPath, JsonNode v2) throws Exception {
        for (JsonNode v1 : legacy.versions()) {
            String initial = "/api/admin/api-drafts/" + v1.get("sourceDraftId").asText() + "/publication";
            assertThat(json(get(admin, port, initial, null), 200)).isEqualTo(v1);
            assertThat(json(write(admin, port, initial, "POST", "{\"revision\":0}"), 200)).isEqualTo(v1);
            assertThat(json(get(admin, port, "/api/admin/apis/" + v1.get("apiId").asText()
                    + "/publications/" + v1.get("sourceDraftId").asText(), null), 200)).isEqualTo(v1);
        }
        assertThat(json(get(admin, port, "/api/admin/apis/" + v2.get("apiId").asText()
                + "/publications/" + v2.get("sourceDraftId").asText(), null), 200)).isEqualTo(v2);
        assertThat(json(write(admin, port, workPath + "/publication", "POST", "{\"revision\":0}"), 200)).isEqualTo(v2);
        assertThat(json(get(admin, port, workPath, null), 200).get("state").asText()).isEqualTo("FROZEN");
        problem(write(admin, port, workPath, "PUT", "{\"revision\":0,\"configuration\":{\"name\":\"冻结修改\"}}"),
                409, "DRAFT_ALREADY_PUBLISHED");
    }

    // 对真实 V12 最末 ALTER TABLE 注入故障，确认 DDL、旧数据和历史一同回滚。
    private void verifyV12FailureRollsBack(Map<String, String> oldData, String oldHistory) throws Exception {
        try (var connection = database(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE FUNCTION test_reject_working_draft_check() RETURNS event_trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF EXISTS (SELECT 1 FROM pg_constraint
                                   WHERE conrelid='api_config_version'::regclass
                                     AND conname='ck_api_config_version_positive') THEN
                            RAISE EXCEPTION 'test reject final V12 positive version check';
                        END IF;
                    END;
                    $$
                    """);
            statement.execute("CREATE EVENT TRIGGER test_reject_working_draft_check ON ddl_command_end "
                    + "WHEN TAG IN ('ALTER TABLE') EXECUTE FUNCTION test_reject_working_draft_check()");
        }
        try {
            FlywayException failure = assertThrows(FlywayException.class, () -> Flyway.configure()
                    .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                    .locations("classpath:db/migration").load().migrate());
            boolean reachedFinalDdl = false;
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause.getMessage() != null && cause.getMessage().contains("test reject final V12 positive version check")) {
                    reachedFinalDdl = true;
                    break;
                }
            }
            assertThat(reachedFinalDdl).as("injected failure reached V12 final DDL").isTrue();
            assertThat(dataFingerprint()).isEqualTo(oldData);
            assertThat(tableFingerprint("flyway_schema_history")).isEqualTo(oldHistory);
            assertThat(number("SELECT count(*) FROM pg_attribute WHERE attrelid='api_draft'::regclass "
                    + "AND attname IN ('owner_api_id','base_version_number') AND NOT attisdropped")).isZero();
            assertThat(number("SELECT count(*) FROM pg_class WHERE oid=to_regclass('public.api_working_draft')")).isZero();
            assertThat(number("SELECT count(*) FROM pg_constraint WHERE conrelid='api_config_version'::regclass "
                    + "AND pg_get_constraintdef(oid)='CHECK ((version_number = 1))'")).isOne();
        } finally {
            try (var connection = database(); var statement = connection.createStatement()) {
                statement.execute("DROP EVENT TRIGGER test_reject_working_draft_check");
                statement.execute("DROP FUNCTION test_reject_working_draft_check()");
            }
        }
    }

    // 合法 V2 经 HTTP 落库后，在回滚事务中验证新归属、基准和唯一活动槽约束。
    private void verifyWorkingDraftConstraints(LegacyData legacy, JsonNode v2, JsonNode downWork) throws Exception {
        UUID api = UUID.fromString(v2.get("apiId").asText());
        UUID frozen = UUID.fromString(v2.get("sourceDraftId").asText());
        UUID initial = UUID.fromString(legacy.drafts().get(3).get("draft").get("id").asText());
        UUID downApi = UUID.fromString(downWork.get("apiId").asText());
        UUID downId = UUID.fromString(downWork.get("id").asText());
        rejectsConstraint("23514", "UPDATE api_draft SET owner_api_id=? WHERE id=?", api, initial);
        rejectsConstraint("23514", "UPDATE api_draft SET base_version_number=1 WHERE id=?", initial);
        rejectsConstraint("23514", "UPDATE api_draft SET owner_api_id=?,base_version_number=0 WHERE id=?", api, initial);
        rejectsConstraint("23503", "UPDATE api_draft SET owner_api_id=?,base_version_number=3 WHERE id=?", api, initial);
        rejectsConstraint("23503", "UPDATE api_working_draft SET draft_id=? WHERE api_id=?", frozen, downApi);
        rejectsConstraint("23503", "UPDATE api_working_draft SET draft_id=? WHERE api_id=?", initial, downApi);
        rejectsConstraint("23505", "INSERT INTO api_working_draft(api_id,draft_id) VALUES (?,?)", downApi, downId);
        rejectsConstraint("23505", "INSERT INTO api_working_draft(api_id,draft_id) VALUES (?,?)", api, downId);
        rejectsConstraint("23503", "DELETE FROM api_draft WHERE id=?", downId);
        assertThat(number("SELECT count(*) FROM api_config_version WHERE version_number=2")).isOne();
        assertThat(number("SELECT count(*) FROM api_working_draft")).isOne();
    }

    // 每个非法结构写入单独回滚，约束失败不污染后续正式 HTTP 验证。
    private void rejectsConstraint(String state, String sql, Object... values) throws Exception {
        try (var connection = database()) {
            connection.setAutoCommit(false);
            try {
                SQLException failure = assertThrows(SQLException.class, () -> {
                    try (var statement = connection.prepareStatement(sql)) {
                        for (int index = 0; index < values.length; index++) statement.setObject(index + 1, values[index]);
                        assertThat(statement.executeUpdate()).isOne();
                    }
                    connection.commit();
                });
                assertThat(failure.getSQLState()).isEqualTo(state);
            } finally {
                connection.rollback();
            }
        }
    }

    // 包括会话原行与所有旧配置列的摘要在迁移前后比较，不输出秘密或配置原文。
    private Map<String, String> dataFingerprint() throws Exception {
        Map<String, String> result = new LinkedHashMap<>();
        for (String table : List.of("api_draft", "api_config_version", "platform_api", "platform_user", "api_key",
                "spring_session", "spring_session_attributes")) {
            result.put(table, legacyFingerprint(table, 11, ""));
        }
        return result;
    }

}

// 两套同库升级验收共用进程与 HTTP 工具，各自持有独立数据库和进程日志。
abstract class PackagedApiTestSupport {
    private static final String V11_DRAFT_COLUMNS = "id,name,description,method,upstream_base_url,upstream_path,"
            + "input_fields_json,upstream_auth,timeout_seconds,request_example,response_example,revision";
    private static final String V12_DRAFT_COLUMNS = V11_DRAFT_COLUMNS + ",owner_api_id,base_version_number";
    private static final String V8_VERSION_COLUMNS = "api_id,version_number,source_draft_id,source_revision,name,"
            + "description,method,upstream_base_url,upstream_path,input_fields_json,upstream_auth,"
            + "timeout_seconds,timeout_defaulted,request_example,response_example";
    static final String PASSWORD = "packaged-working-draft-test-password";
    static final Path CURRENT_JAR = Path.of("target", "identity-0.1.0.jar").toAbsolutePath();
    final ObjectMapper mapper = new ObjectMapper();
    final Path fixture;

    @Container
    final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    // 将不同旧版本的构建和运行记录放在独立目录。
    PackagedApiTestSupport(String fixtureName) {
        fixture = Path.of("target", fixtureName).toAbsolutePath();
    }

    record RunningApplication(Process process, int port, Path log) implements AutoCloseable {
        // 先停止旧实例并确认退出，避免旧后端连接迁移后的库。
        @Override
        public void close() throws Exception {
            process.destroy();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                assertThat(process.waitFor(10, TimeUnit.SECONDS)).as("application stopped: %s", log).isTrue();
            }
        }
    }

    // 上游按实际收到的请求路径计数，响应回显该路径。
    HttpServer startUpstream(List<String> calls) throws Exception {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            calls.add(exchange.getRequestURI().getPath());
            try (exchange) {
                byte[] body = ("{\"path\":\"" + exchange.getRequestURI().getPath() + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        return upstream;
    }

    // 原始配置含有有序字段、显式 false 和不可重写的示例数字文本。
    ObjectNode completeContent(String origin, String path) {
        ObjectNode result = mapper.createObjectNode().put("name", "同名库存查询").put("method", "GET")
                .put("upstreamBaseUrl", origin).put("upstreamPath", path).put("upstreamAuth", "NONE")
                .put("requestExample", " { \"count\":9007199254740993, \"scale\":1e9999 } ")
                .put("responseExample", "null");
        result.set("inputFields", mapper.readTree("[{\"name\":\"sku\",\"location\":\"QUERY\",\"type\":\"STRING\",\"required\":true},"
                + "{\"name\":\"hint\",\"location\":\"QUERY\",\"type\":\"STRING\",\"required\":false}]"));
        return result;
    }

    // 建立回执必须对应请求编号、基准与 Location，才能用于后续保存。
    JsonNode createWork(HttpClient admin, int port, String api, String id, int base) throws Exception {
        String path = "/api/admin/apis/" + api + "/working-drafts";
        var response = write(admin, port, path, "POST", "{\"id\":\"" + id + "\",\"baseVersionNumber\":" + base + "}");
        JsonNode result = json(response, 201);
        assertThat(result.propertyNames()).containsExactlyInAnyOrder("id", "apiId", "baseVersionNumber", "revision", "state", "configuration");
        assertThat(result.get("id").asText()).isEqualTo(id);
        assertThat(result.get("apiId").asText()).isEqualTo(api);
        assertThat(result.get("baseVersionNumber").asInt()).isEqualTo(base);
        assertThat(result.get("revision").asLong()).isZero();
        assertThat(result.get("state").asText()).isEqualTo("EDITABLE");
        assertThat(response.headers().firstValue("Location")).contains(path + "/" + id);
        return result;
    }

    // 通过完整替换验证保存修订，不绕过正式 HTTP 写入来源内容。
    JsonNode saveWork(HttpClient admin, int port, String path, long revision, JsonNode configuration) throws Exception {
        ObjectNode body = mapper.createObjectNode().put("revision", revision);
        body.set("configuration", configuration);
        JsonNode saved = json(write(admin, port, path, "PUT", body.toString()), 200);
        assertThat(saved.get("configuration")).isEqualTo(configuration);
        assertThat(saved.get("revision").asLong()).isEqualTo(revision + 1);
        return saved;
    }

    // 真实调用同时核对稳定地址、实际版本头和上游收到的路径。
    void assertInvocation(HttpClient raw, int port, JsonNode catalog, String secret, int version,
                          String expectedPath, List<String> calls) throws Exception {
        int before = calls.size();
        var response = invoke(raw, port, catalog, secret);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-API-Version")).contains(Integer.toString(version));
        assertThat(response.headers().firstValue("X-API-ID")).contains(catalog.get("apiId").asText());
        assertThat(mapper.readTree(response.body()).get("path").asText()).isEqualTo(expectedPath);
        assertThat(calls.subList(before, calls.size())).containsExactly(expectedPath);
    }

    // 目录和调用均隐藏时，拒绝不能接触上游或报告已受理版本。
    void verifyHidden(HttpClient user, HttpClient raw, int port, JsonNode catalog, String secret,
                      List<String> calls) throws Exception {
        problem(get(user, port, "/api/catalog/" + catalog.get("apiId").asText(), null), 404, "CATALOG_API_NOT_FOUND");
        int before = calls.size();
        var response = invoke(raw, port, catalog, secret);
        problem(response, 404, "INVOCATION_API_NOT_FOUND");
        assertThat(response.headers().firstValue("X-API-Response-Source")).contains("platform");
        assertThat(response.headers().firstValue("X-API-Version")).isEmpty();
        assertThat(response.headers().firstValue("X-API-ID")).isEmpty();
        assertThat(calls).hasSize(before);
    }

    // 使用旧应用保存的相对调用路径与 Key，不让 Cookie 替代调用凭证。
    HttpResponse<String> invoke(HttpClient client, int port, JsonNode catalog, String secret) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                + catalog.get("invocationPath").asText() + "?sku=A1")).timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + secret).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    // 跨版本只比较基线已有的全部字段，按需排除升级后发布的新行。
    String legacyFingerprint(String table, int baseline, String where) throws Exception {
        String columns = switch (table) {
            case "api_draft" -> baseline == 11 ? V11_DRAFT_COLUMNS : V12_DRAFT_COLUMNS;
            case "api_config_version" -> V8_VERSION_COLUMNS;
            default -> "*";
        };
        return tableFingerprint("(SELECT " + columns + " FROM " + table + where + ")");
    }

    // 升级和重启都不能为无上游凭证的草稿或版本生成密文。
    void assertNoUpstreamTokens() throws SQLException {
        for (String table : List.of("api_draft", "api_config_version")) {
            assertThat(number("SELECT count(upstream_token_ciphertext) FROM " + table)).as(table).isZero();
        }
    }

    // 表名和投影均为测试内固定常量，聚合完整原行并只返回摘要。
    String tableFingerprint(String source) throws Exception {
        try (var connection = database(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT md5(COALESCE(string_agg(row_to_json(t)::text, E'\\n' "
                     + "ORDER BY row_to_json(t)::text),'')) FROM " + source + " t")) {
            assertThat(rows.next()).isTrue();
            return rows.getString(1);
        }
    }

    // 独立连接只读隔离容器中的结构计数，不参与应用事务。
    long number(String sql) throws SQLException {
        try (var connection = database(); var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            return rows.getLong(1);
        }
    }

    // 所有进程与迁移探针共用本测试专属 PostgreSQL。
    Connection database() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    // 从固定提交构建真实旧 JAR，不递归构建或清理当前 package 产物。
    Path buildBaseline(String commit, String version) throws Exception {
        Path directory = fixture.resolve(version);
        Files.createDirectories(directory);
        Path archive = directory.resolve("baseline.tar");
        Path repository = Path.of("").toAbsolutePath().getParent();
        run(repository, directory.resolve("archive.log"), List.of("git", "archive", "--format=tar", "--output=" + archive, commit, "backend"));
        run(repository, directory.resolve("extract.log"), List.of("tar", "-xf", archive.toString(), "-C", directory.toString()));
        run(directory.resolve("backend"), directory.resolve("build.log"), List.of("./mvnw", "--batch-mode", "-q", "-DskipTests", "-Dasciidoctor.skip=true", "package"));
        assertThat(CURRENT_JAR).isRegularFile();
        return directory.resolve("backend/target/identity-0.1.0.jar");
    }

    // 比对旧 JAR 的完整迁移集合与新 JAR 中每份旧迁移的原字节。
    void verifyHistoricalMigrationBytes(Path oldJar, int migrationCount) throws Exception {
        try (var old = new JarFile(oldJar.toFile()); var current = new JarFile(CURRENT_JAR.toFile())) {
            var entries = old.stream().filter(entry -> entry.getName().matches("BOOT-INF/classes/db/migration/V\\d+__.*\\.sql")).toList();
            assertThat(entries).hasSize(migrationCount);
            for (var entry : entries) {
                var retained = current.getJarEntry(entry.getName());
                assertThat(retained).as("retained migration %s", entry.getName()).isNotNull();
                try (var previousBytes = old.getInputStream(entry); var currentBytes = current.getInputStream(retained)) {
                    assertThat(currentBytes.readAllBytes()).as(entry.getName()).isEqualTo(previousBytes.readAllBytes());
                }
            }
        }
    }

    // 普通启动沿用打包应用的默认环境。
    RunningApplication launch(Path jar, String name, boolean enabled) throws Exception {
        return launch(application(jar, name, enabled));
    }

    // 只继承运行 JVM 必需的环境，不让本机 Spring 配置、密钥和开关进入子进程。
    ProcessBuilder application(Path jar, String name, boolean enabled) {
        Path log = fixture.resolve(name + ".log");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar", jar.toString(),
                "--server.port=0", "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(), "--spring.datasource.password=" + postgres.getPassword(),
                "--bootstrap.admin.username=admin", "--bootstrap.admin.password=" + PASSWORD, "--identity.session.secure-cookie=false");
        builder.environment().keySet().retainAll(List.of("PATH", "HOME", "LANG", "LC_ALL", "TMPDIR", "SystemRoot", "TEMP", "TMP"));
        if (enabled) builder.environment().put("API_REPUBLICATION_ENABLED", "true");
        return builder.redirectErrorStream(true).redirectOutput(log.toFile());
    }

    // 等待真实监听端口，启动失败或超时都回收子进程。
    RunningApplication launch(ProcessBuilder builder) throws Exception {
        Path log = builder.redirectOutput().file().toPath();
        Process process = builder.start();
        try {
            Instant deadline = Instant.now().plusSeconds(60);
            Pattern started = Pattern.compile("Tomcat started on port (\\d+)");
            while (process.isAlive() && Instant.now().isBefore(deadline)) {
                var match = started.matcher(Files.readString(log));
                if (match.find()) return new RunningApplication(process, Integer.parseInt(match.group(1)), log);
                Thread.sleep(100);
            }
            throw new AssertionError("packaged application did not start; see " + log);
        } catch (Exception | AssertionError failure) {
            new RunningApplication(process, 0, log).close();
            throw failure;
        }
    }

    // 构建旧基线命令有界执行，失败只指向日志而不输出带秘密的服务参数。
    private void run(Path directory, Path log, List<String> command) throws Exception {
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(process.waitFor(180, TimeUnit.SECONDS)).as("fixture command timed out; see %s", log).isTrue();
            assertThat(process.exitValue()).as("fixture command; see %s", log).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }

    // 运行中的最终 JAR 必须实际提供本次 HTTP 断言生成的新端点和拒绝示例。
    String verifyPackagedDocumentation(HttpClient raw, int port) throws Exception {
        var response = get(raw, port, "/docs/", null);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("text/html");
        assertThat(List.of("working-drafts", "baseVersionNumber", "FROZEN", "API_REPUBLICATION_DISABLED", "DRAFT_ALREADY_PUBLISHED")
                .stream().allMatch(response.body()::contains)).as("Packaged working draft examples").isTrue();
        try (var jar = new JarFile(CURRENT_JAR.toFile())) {
            assertThat(jar.getJarEntry("BOOT-INF/classes/static/docs/index.html")).isNotNull();
            assertThat(jar.getJarEntry("BOOT-INF/classes/db/migration/V12__add_api_working_drafts.sql")).isNotNull();
            assertThat(jar.stream().map(java.util.jar.JarEntry::getName).filter(name -> name.startsWith("BOOT-INF/classes/")).toList())
                    .noneMatch(name -> name.contains("TestFaults") || name.contains("TestSupport")
                            || name.contains("PackagedIT") || name.contains("HttpsUpstream") || name.endsWith("Tests.class")
                            || name.endsWith(".p12") || name.endsWith(".key") || name.endsWith("trust.args"));
        }
        return response.body();
    }

    // 成功后记录被测实际 JAR 摘要和提交，证据不包含 Cookie、Key 或数据库凭证。
    void recordArtifactEvidence(String baseline, String scenario, String verified) throws Exception {
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(CURRENT_JAR)));
        Path head = fixture.resolve("commit.txt");
        run(Path.of("").toAbsolutePath(), head, List.of("git", "rev-parse", "HEAD"));
        String commit = Files.readString(head).strip();
        assertThat(commit).matches("[0-9a-f]{40}");
        assertThat(digest).matches("[0-9a-f]{64}");
        Files.writeString(fixture.resolve("verification.txt"), "commit=" + commit
                + "\njar=target/identity-0.1.0.jar\nsha256=" + digest + "\nbaseline=" + baseline
                + "\nverified=" + verified + "\n");
        System.out.println(scenario + "_PACKAGED_VERIFIED checkoutHead=" + commit + " jar=identity-0.1.0.jar sha256=" + digest
                + " baseline=" + baseline + " verified=" + verified);
    }

    // 独立 Cookie 容器模拟两个真实浏览器，进程重启时不重新登录。
    HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(15)).build();
    }

    // 保留旧会话值用于无 Cookie 容器客户端的升级读取断言。
    String cookie(HttpClient browser) {
        return ((CookieManager) browser.cookieHandler().orElseThrow()).getCookieStore().getCookies().stream()
                .filter(cookie -> cookie.getName().equals("SESSION")).findFirst().orElseThrow().getValue();
    }

    // 只通过正式登录接口取得旧应用会话。
    HttpResponse<String> login(HttpClient browser, int port, String username) throws Exception {
        return write(browser, port, "/api/auth/login", "POST", "application/x-www-form-urlencoded",
                "username=" + username + "&password=" + PASSWORD);
    }

    // 请求可以沿用浏览器 Cookie，也可明确核对旧进程签发的原 Cookie。
    HttpResponse<String> get(HttpClient browser, int port, String path, String cookie) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(15));
        if (cookie != null) request.header("Cookie", "SESSION=" + cookie);
        return browser.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    // 普通管理命令默认发送 JSON，正文与 CSRF 令牌保持分离。
    HttpResponse<String> write(HttpClient browser, int port, String path, String method, String body) throws Exception {
        return write(browser, port, path, method, "application/json", body);
    }

    // 每次写入都获取当前 CSRF 并放入指定请求头，不使用查询令牌。
    private HttpResponse<String> write(HttpClient browser, int port, String path, String method, String media, String body) throws Exception {
        JsonNode csrf = json(get(browser, port, "/api/auth/csrf", null), 200);
        return browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", media).header(csrf.get("headerName").asText(), csrf.get("token").asText())
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    // 解析前验证真实 HTTP 状态和公共响应头，失败不输出完整正文。
    JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        assertThat(response.headers().firstValue("X-Request-ID")).isPresent();
        return mapper.readTree(response.body());
    }

    // 错误回执必须包含稳定错误码和同一个请求编号。
    void problem(HttpResponse<String> response, int status, String code) {
        JsonNode body = json(response, status);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "request_id");
        assertThat(body.get("code").asText()).isEqualTo(code);
        assertThat(body.get("request_id").asText()).isEqualTo(response.headers().firstValue("X-Request-ID").orElseThrow());
    }

    // Key 正文的解析失败不保留含完整秘密的异常消息。
    JsonNode secretResponse(HttpResponse<String> response) {
        try { return mapper.readTree(response.body()); }
        catch (tools.jackson.core.JacksonException failure) { throw new AssertionError("Key response is invalid JSON; body omitted"); }
    }
}
