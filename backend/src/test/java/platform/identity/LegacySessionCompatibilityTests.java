package platform.identity;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

// 用已交付基线的真实旧程序写入会话，再用当前程序迁移、恢复和撤销。
@Testcontainers
class LegacySessionCompatibilityTests {

    private static final String PASSWORD = "legacy-session-test-password";
    private final ObjectMapper mapper = new ObjectMapper();

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @ParameterizedTest
    @ValueSource(strings = {"98b1144a3e97f5a6cbcbee4b9699858bf3c8d361", "43220fee5f796af1d31db22bcca5e53ecd63682d",
            "6d8f589d699291ef44119beabdbbc7163892a798", "52c6e8664284e260b5e857c8eb9827acb8de5353", "4642b50", "7b83d5f", "5b1ac3d"})
    // 旧 Cookie、草稿和发布版本迁移后，安全状态变化仍撤销旧会话。
    void oldCookiesSurviveMigrationUntilSecurityStateChanges(String baseline) throws Exception {
        Path directory = buildBaseline(baseline);
        Path oldLog = directory.resolve("application.log");
        Process old = launchBaseline(directory, oldLog);
        verifyOldSessions(baseline, old, oldLog);
    }

    // 清空当前临时库，从固定提交构建其旧应用。
    private Path buildBaseline(String baseline) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        Path directory = Path.of("target", "legacy-session-fixture", baseline.substring(0, 7)).toAbsolutePath();
        Files.createDirectories(directory);
        Path archive = directory.resolve("baseline.tar");
        Path repository = Path.of("").toAbsolutePath().getParent();
        run(repository, directory.resolve("archive.log"), List.of("git", "archive", "--format=tar",
                "--output=" + archive, baseline, "backend"));
        run(repository, directory.resolve("extract.log"), List.of("tar", "-xf", archive.toString(), "-C", directory.toString()));
        run(directory.resolve("backend"), directory.resolve("build.log"), List.of("./mvnw", "-q", "-DskipTests",
                "-Dasciidoctor.skip=true", "package"));

        return directory;
    }

    // 启动旧应用进程供测试在同一数据库上写入真实数据。
    private Process launchBaseline(Path directory, Path oldLog) throws Exception {
        var command = new java.util.ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", directory.resolve("backend/target/identity-0.1.0.jar").toString(), "--server.port=0"));
        command.addAll(List.of(arguments()));
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(oldLog.toFile()).start();
    }

    // 各历史基线通过 HTTP 建立会话，核对新应用延续的身份与配置。
    private void verifyOldSessions(String baseline, Process old, Path oldLog) throws Exception {
        try (var admin = browser(); var target = browser()) {
            JsonNode adminIdentity;
            JsonNode targetIdentity;
            String adminCookie;
            String targetCookie;
            String targetId;
            var draftDetails = new java.util.ArrayList<JsonNode>();
            JsonNode oldVersion = null;
            JsonNode oldCatalog = null;
            JsonNode publishedDraft = null;
            try {
                int port = waitForPort(old, oldLog);
                var login = login(admin, port, "admin");
                assertThat(login.statusCode()).isEqualTo(200);
                adminIdentity = mapper.readTree(login.body());
                ((tools.jackson.databind.node.ObjectNode) adminIdentity).put("mustChangePassword", false);
                adminCookie = cookie(admin);
                var create = post(admin, port, "/api/admin/users", "POST", "application/json",
                        "{\"username\":\"legacy-user\",\"password\":\"" + PASSWORD + "\"}");
                assertThat(create.statusCode()).isEqualTo(201);
                targetId = mapper.readTree(create.body()).path("id").asText();
                if (!baseline.startsWith("98b1144")) {
                    assertThat(post(admin, port, "/api/admin/users/" + targetId + "/enabled", "PUT", "application/json",
                            "{\"enabled\":false}").statusCode()).isEqualTo(200);
                    assertThat(post(admin, port, "/api/admin/users/" + targetId + "/enabled", "PUT", "application/json",
                            "{\"enabled\":true}").statusCode()).isEqualTo(200);
                }
                var signedIn = login(target, port, "legacy-user");
                assertThat(signedIn.statusCode()).isEqualTo(200);
                targetIdentity = mapper.readTree(signedIn.body());
                ((tools.jackson.databind.node.ObjectNode) targetIdentity).put("mustChangePassword", false);
                targetCookie = cookie(target);
                if (baseline.equals("4642b50") || baseline.equals("7b83d5f") || baseline.equals("5b1ac3d")) {
                    for (String content : List.of("\"name\":\"仅名称\"", "\"name\":\"仅名称\",\"inputFields\":[]",
                            "\"name\":\"空行\",\"inputFields\":[{}, {\"required\":false}]",
                            "\"name\":\"全部配置\",\"description\":\"旧说明\",\"method\":\"GET\",\"upstreamBaseUrl\":\"http://127.0.0.1:1\","
                                    + "\"upstreamPath\":\"/stock\",\"upstreamAuth\":\"NONE\",\"timeoutSeconds\":120,"
                                    + "\"inputFields\":[{\"name\":\"first\",\"required\":false},{}],"
                                    + "\"requestExample\":\" { \\\"count\\\":9007199254740993, \\\"scale\\\":1e9999 } \",\"responseExample\":\"null\"")) {
                        var createdDraft = post(admin, port, "/api/admin/api-drafts", "POST", "application/json",
                                "{\"id\":\"" + java.util.UUID.randomUUID() + "\"," + content + "}");
                        assertThat(createdDraft.statusCode()).isEqualTo(201);
                        JsonNode detail = mapper.readTree(createdDraft.body());
                        if (baseline.equals("7b83d5f") || baseline.equals("5b1ac3d")) {
                            var updated = (tools.jackson.databind.node.ObjectNode) detail.deepCopy();
                            updated.remove("id");
                            updated.remove("status");
                            updated.put("revision", 0);
                            var saved = post(admin, port, "/api/admin/api-drafts/" + detail.path("id").asText(), "PUT", "application/json", updated.toString());
                            assertThat(saved.statusCode()).isEqualTo(200);
                            assertThat(mapper.readTree(saved.body()).path("revision").longValue()).isEqualTo(1);
                        }
                        draftDetails.add(detail);
                    }
                }
                if (baseline.equals("5b1ac3d")) {
                    var created = post(admin, port, "/api/admin/api-drafts", "POST", "application/json",
                            "{\"id\":\"" + java.util.UUID.randomUUID() + "\",\"name\":\"V8 published API\",\"method\":\"GET\","
                                    + "\"upstreamBaseUrl\":\"http://127.0.0.1:1\",\"upstreamPath\":\"/legacy\",\"upstreamAuth\":\"NONE\",\"inputFields\":[]}");
                    assertThat(created.statusCode()).isEqualTo(201);
                    publishedDraft = mapper.readTree(created.body());
                    var published = post(admin, port, "/api/admin/api-drafts/" + publishedDraft.path("id").asText() + "/publication",
                            "POST", "application/json", "{\"revision\":0}");
                    assertThat(published.statusCode()).isEqualTo(200);
                    oldVersion = mapper.readTree(published.body());
                    var catalog = get(target, port, "/api/catalog/" + oldVersion.path("apiId").asText(), null);
                    assertThat(catalog.statusCode()).isEqualTo(200);
                    oldCatalog = mapper.readTree(catalog.body());
                }
            } finally {
                old.destroy();
                if (!old.waitFor(10, TimeUnit.SECONDS)) {
                    old.destroyForcibly().waitFor();
                }
            }

            try (var app = new SpringApplicationBuilder(IdentityApplication.class).registerShutdownHook(false)
                    .properties("server.port=0").run(arguments()); var raw = HttpClient.newHttpClient()) {
                int port = app.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
                assertThat(mapper.readTree(get(raw, port, "/api/auth/me", adminCookie).body())).isEqualTo(adminIdentity);
                assertThat(mapper.readTree(get(raw, port, "/api/auth/me", targetCookie).body())).isEqualTo(targetIdentity);
                assertThat(app.getBean(org.springframework.jdbc.core.JdbcTemplate.class)
                        .queryForObject("SELECT count(*) FROM account_role_change", Long.class)).isZero();
                assertThat(app.getBean(org.springframework.jdbc.core.JdbcTemplate.class)
                        .queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(oldVersion == null ? 0 : 1);
                assertThat(app.getBean(org.springframework.jdbc.core.JdbcTemplate.class)
                        .queryForObject("SELECT count(*) FROM api_key", Long.class)).isZero();
                if (oldVersion != null) {
                    assertThat(mapper.readTree(get(raw, port, "/api/admin/api-drafts/" + publishedDraft.path("id").asText()
                            + "/publication", adminCookie).body())).isEqualTo(oldVersion);
                    assertThat(mapper.readTree(get(raw, port, "/api/admin/api-drafts/" + publishedDraft.path("id").asText(), adminCookie).body()))
                            .isEqualTo(publishedDraft);
                    var expectedCatalog = oldCatalog.deepCopy();
                    ((tools.jackson.databind.node.ObjectNode) expectedCatalog).put("invocationPath",
                            "/api/invoke/" + oldVersion.path("apiId").asText());
                    assertThat(mapper.readTree(get(raw, port, "/api/catalog/" + oldVersion.path("apiId").asText(), targetCookie).body()))
                            .isEqualTo(expectedCatalog);
                    var emptyKeys = get(raw, port, "/api/keys", targetCookie);
                    assertThat(emptyKeys.statusCode()).isEqualTo(200);
                    assertThat(keyJson(emptyKeys).equals(mapper.readTree("{\"items\":[],\"nextAfter\":null}"))).isTrue();
                    String keyId = java.util.UUID.randomUUID().toString();
                    var key = post(target, port, "/api/keys", "POST", "application/json", "{\"id\":\"" + keyId + "\"}");
                    assertThat(key.statusCode()).as("V8 ordinary-user Cookie can create a Key after V9; body omitted").isEqualTo(201);
                    JsonNode keyBody = keyJson(key);
                    assertThat(keyBody.size() == 2 && keyBody.has("key") && keyBody.has("secret")).isTrue();
                    var metadata = get(raw, port, "/api/keys/" + keyId, targetCookie);
                    assertThat(metadata.statusCode()).isEqualTo(200);
                    assertThat(keyJson(metadata).equals(keyBody.path("key"))).isTrue();
                }
                var drafts = get(raw, port, "/api/admin/api-drafts", adminCookie);
                assertThat(drafts.statusCode()).isEqualTo(200);
                if (draftDetails.isEmpty()) {
                    assertThat(mapper.readTree(drafts.body())).isEqualTo(mapper.readTree("{\"items\":[],\"nextAfter\":null}"));
                } else {
                    assertThat(mapper.readTree(drafts.body()).path("items").size()).isEqualTo(oldVersion == null ? 4 : 5);
                    for (JsonNode original : draftDetails) {
                        String draftPath = "/api/admin/api-drafts/" + original.path("id").asText();
                        assertThat(mapper.readTree(get(raw, port, draftPath, adminCookie).body())).isEqualTo(original);
                        JsonNode editable = mapper.readTree(get(raw, port, draftPath + "/edit", adminCookie).body());
                        assertThat(editable.path("draft")).isEqualTo(original);
                        long revision = baseline.equals("7b83d5f") || baseline.equals("5b1ac3d") ? 1 : 0;
                        assertThat(editable.path("revision").longValue()).isEqualTo(revision);
                        var absent = get(raw, port, draftPath + "/publication", adminCookie);
                        assertThat(absent.statusCode()).isEqualTo(404);
                        assertThat(mapper.readTree(absent.body()).path("code").asText()).isEqualTo("DRAFT_NOT_PUBLISHED");
                        var changed = (tools.jackson.databind.node.ObjectNode) original.deepCopy();
                        changed.remove("id");
                        changed.remove("status");
                        changed.put("revision", revision).put("name", "升级后修改");
                        var update = post(admin, port, draftPath, "PUT", "application/json", changed.toString());
                        assertThat(update.statusCode()).isEqualTo(200);
                        assertThat(mapper.readTree(update.body()).path("revision").longValue()).isEqualTo(revision + 1);
                        assertThat(mapper.readTree(get(raw, port, draftPath + "/edit", adminCookie).body())).isEqualTo(mapper.readTree(update.body()));
                        if (baseline.equals("7b83d5f")) {
                            String complete = "{\"revision\":" + (revision + 1) + ",\"name\":\"升级后修改\",\"method\":\"GET\","
                                    + "\"upstreamBaseUrl\":\"http://127.0.0.1:1\",\"upstreamPath\":\"/stock\",\"upstreamAuth\":\"NONE\",\"inputFields\":[]}";
                            var repaired = post(admin, port, draftPath, "PUT", "application/json", complete);
                            assertThat(repaired.statusCode()).isEqualTo(200);
                            String publishBody = "{\"revision\":" + (revision + 2) + "}";
                            var published = post(admin, port, draftPath + "/publication", "POST", "application/json", publishBody);
                            assertThat(published.statusCode()).isEqualTo(200);
                            assertThat(mapper.readTree(published.body()).path("sourceRevision").longValue()).isEqualTo(revision + 2);
                            assertThat(mapper.readTree(get(raw, port, draftPath + "/publication", adminCookie).body())).isEqualTo(mapper.readTree(published.body()));
                            assertThat(mapper.readTree(get(raw, port, draftPath + "/edit", adminCookie).body())).isEqualTo(mapper.readTree(repaired.body()));
                            assertThat(mapper.readTree(get(raw, port, draftPath, adminCookie).body())).isEqualTo(mapper.readTree(repaired.body()).path("draft"));
                            var frozen = post(admin, port, draftPath, "PUT", "application/json", complete);
                            assertThat(frozen.statusCode()).isEqualTo(409);
                            assertThat(mapper.readTree(frozen.body()).path("code").asText()).isEqualTo("DRAFT_ALREADY_PUBLISHED");
                        }
                    }
                }
                assertThat(post(admin, port, "/api/admin/users/" + targetId + "/enabled", "PUT", "application/json",
                        "{\"enabled\":false}").statusCode()).isEqualTo(200);
                var rejected = get(raw, port, "/api/auth/me", targetCookie);
                assertThat(rejected.statusCode()).isEqualTo(401);
                assertThat(mapper.readTree(rejected.body()).path("code").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
                assertThat(mapper.readTree(get(raw, port, "/api/auth/me", adminCookie).body())).isEqualTo(adminIdentity);
                assertThat(post(admin, port, "/api/admin/users/" + targetId + "/enabled", "PUT", "application/json",
                        "{\"enabled\":true}").statusCode()).isEqualTo(200);
                assertThat(login(target, port, "legacy-user").statusCode()).isEqualTo(200);
                String newCookie = cookie(target);
                assertThat(post(admin, port, "/api/admin/users/" + targetId + "/role", "PUT", "application/json",
                        "{\"role\":\"ADMIN\"}").statusCode()).isEqualTo(200);
                assertThat(get(raw, port, "/api/auth/me", newCookie).statusCode()).isEqualTo(401);
                assertThat(login(target, port, "legacy-user").statusCode()).isEqualTo(200);
                newCookie = cookie(target);
                assertThat(post(admin, port, "/api/admin/users/" + targetId + "/reset-password", "POST", "application/json",
                        "{\"temporaryPassword\":\"legacy-temporary-password\"}").statusCode()).isEqualTo(204);
                assertThat(get(raw, port, "/api/auth/me", newCookie).statusCode()).isEqualTo(401);
            }
        }
    }

    // V9 的 A/B、未发布草稿、Cookie 和 Key 在 V10 迁移及重启后按原编号工作。
    @Test
    void v9ApiAndKeySurviveUnpublicationMigrationAndRestart() throws Exception {
        var directory = buildBaseline("f458abff943c718d59ea2bb20a358a74aec0340f");
        var log = directory.resolve("application.log");
        var upstream = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var paths = new java.util.concurrent.CopyOnWriteArrayList<String>();
        upstream.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write(new byte[]{'{', '}'});
            }
        });
        upstream.start();
        try (var admin = browser(); var alice = browser(); var raw = HttpClient.newHttpClient()) {
            var versions = new java.util.ArrayList<JsonNode>();
            var details = new java.util.ArrayList<JsonNode>();
            var drafts = new java.util.ArrayList<JsonNode>();
            String oldAdminCookie, oldAliceCookie, secret;
            Process old = launchBaseline(directory, log);
            try {
                int port = waitForPort(old, log);
                assertThat(login(admin, port, "admin").statusCode()).isEqualTo(200);
                assertThat(post(admin, port, "/api/admin/users", "POST", "application/json",
                        "{\"username\":\"alice\",\"password\":\"" + PASSWORD + "\"}").statusCode()).isEqualTo(201);
                assertThat(login(alice, port, "alice").statusCode()).isEqualTo(200);
                oldAdminCookie = cookie(admin);
                oldAliceCookie = cookie(alice);
                var key = post(alice, port, "/api/keys", "POST", "application/json",
                        "{\"id\":\"" + java.util.UUID.randomUUID() + "\"}");
                assertThat(key.statusCode()).isEqualTo(201);
                secret = keyJson(key).get("secret").asText();
                for (String path : List.of("/stock-a", "/stock-b", "/draft-c")) {
                    String id = java.util.UUID.randomUUID().toString();
                    var config = mapper.createObjectNode().put("id", id).put("name", "库存查询").put("method", "GET")
                            .put("upstreamBaseUrl", "http://127.0.0.1:" + upstream.getAddress().getPort())
                            .put("upstreamPath", path).put("upstreamAuth", "NONE");
                    config.set("inputFields", mapper.readTree("[{\"name\":\"sku\",\"location\":\"QUERY\",\"type\":\"STRING\",\"required\":true}]"));
                    var draft = post(admin, port, "/api/admin/api-drafts", "POST", "application/json", config.toString());
                    assertThat(draft.statusCode()).isEqualTo(201);
                    drafts.add(mapper.readTree(draft.body()));
                    if (path.equals("/draft-c")) continue;
                    var version = post(admin, port, "/api/admin/api-drafts/" + id + "/publication", "POST", "application/json", "{\"revision\":0}");
                    assertThat(version.statusCode()).isEqualTo(200);
                    var published = mapper.readTree(version.body());
                    versions.add(published);
                    var detail = get(alice, port, "/api/catalog/" + published.get("apiId").asText(), null);
                    assertThat(detail.statusCode()).isEqualTo(200);
                    details.add(mapper.readTree(detail.body()));
                }
                assertThat(invokeStock(raw, port, details.getFirst(), secret).statusCode()).isEqualTo(200);
                assertThat(paths).containsExactly("/stock-a");
            } finally {
                old.destroy();
                if (!old.waitFor(10, TimeUnit.SECONDS)) old.destroyForcibly().waitFor();
            }
            String api = versions.getFirst().get("apiId").asText();
            String management = "/api/admin/apis/" + api;
            for (boolean restarted : List.of(false, true)) {
                try (var app = new SpringApplicationBuilder(IdentityApplication.class).registerShutdownHook(false)
                        .properties("server.port=0").run(arguments())) {
                    int port = app.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
                    for (var draft : drafts) {
                        String path = "/api/admin/api-drafts/" + draft.get("id").asText();
                        assertThat(mapper.readTree(get(raw, port, path, oldAdminCookie).body())).isEqualTo(draft);
                    }
                    for (int index = 0; index < versions.size(); index++) {
                        var version = versions.get(index);
                        String history = "/api/admin/api-drafts/" + version.get("sourceDraftId").asText() + "/publication";
                        assertThat(mapper.readTree(get(raw, port, history, oldAdminCookie).body())).isEqualTo(version);
                        String id = version.get("apiId").asText();
                        var state = mapper.readTree(get(raw, port, "/api/admin/apis/" + id, oldAdminCookie).body());
                        boolean hidden = restarted && index == 0;
                        assertThat(state.get("status").asText()).isEqualTo(hidden ? "UNPUBLISHED" : "PUBLISHED");
                        var catalog = get(raw, port, "/api/catalog/" + id, oldAliceCookie);
                        assertThat(catalog.statusCode()).isEqualTo(hidden ? 404 : 200);
                        if (hidden) assertThat(mapper.readTree(catalog.body()).get("code").asText()).isEqualTo("CATALOG_API_NOT_FOUND");
                        else assertThat(mapper.readTree(catalog.body())).isEqualTo(details.get(index));
                    }
                    var draftOnly = get(raw, port, "/api/admin/api-drafts/" + drafts.get(2).get("id").asText() + "/publication", oldAdminCookie);
                    assertThat(draftOnly.statusCode()).isEqualTo(404);
                    assertThat(mapper.readTree(draftOnly.body()).get("code").asText()).isEqualTo("DRAFT_NOT_PUBLISHED");
                    var call = invokeStock(raw, port, details.getFirst(), secret);
                    if (restarted) {
                        assertThat(call.statusCode()).isEqualTo(404);
                        assertThat(mapper.readTree(call.body()).get("code").asText()).isEqualTo("INVOCATION_API_NOT_FOUND");
                        assertThat(invokeStock(raw, port, details.get(1), secret).statusCode()).isEqualTo(200);
                        assertThat(paths).containsExactly("/stock-a", "/stock-a", "/stock-b");
                    } else {
                        assertThat(call.statusCode()).isEqualTo(200);
                        assertThat(paths).containsExactly("/stock-a", "/stock-a");
                        var removed = post(admin, port, management + "/unpublish", "POST", "application/json", "");
                        assertThat(removed.statusCode()).isEqualTo(200);
                        assertThat(mapper.readTree(removed.body()).get("status").asText()).isEqualTo("UNPUBLISHED");
                    }
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    // 真实 V10 应用产生下架历史；升级与重启后先复验原 HTTP 行为，再核对主体结构。
    @Test
    void v10ApiIdentitySurvivesMigrationAndRestart() throws Exception {
        var directory = buildBaseline("54cbed146ed114b9935c9e78d3937742c994b6b0");
        var log = directory.resolve("application.log");
        var upstream = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.CopyOnWriteArrayList<String>();
        upstream.createContext("/", exchange -> {
            calls.add(exchange.getRequestURI().getPath());
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write(new byte[]{'{', '}'});
            }
        });
        upstream.start();
        try (var admin = browser(); var alice = browser(); var raw = HttpClient.newHttpClient()) {
            var drafts = new java.util.ArrayList<JsonNode>();
            var versions = new java.util.ArrayList<JsonNode>();
            var states = new java.util.ArrayList<JsonNode>();
            var details = new java.util.ArrayList<JsonNode>();
            var secrets = new java.util.ArrayList<String>();
            String adminCookie, aliceCookie;
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            Process old = launchBaseline(directory, log);
            try {
                int port = waitForPort(old, log);
                assertThat(login(admin, port, "admin").statusCode()).isEqualTo(200);
                assertThat(post(admin, port, "/api/admin/users", "POST", "application/json",
                        "{\"username\":\"alice\",\"password\":\"" + PASSWORD + "\"}").statusCode()).isEqualTo(201);
                assertThat(login(alice, port, "alice").statusCode()).isEqualTo(200);
                adminCookie = cookie(admin);
                aliceCookie = cookie(alice);
                for (int index = 0; index < 2; index++) {
                    var key = post(alice, port, "/api/keys", "POST", "application/json",
                            "{\"id\":\"" + java.util.UUID.randomUUID() + "\"}");
                    assertThat(key.statusCode()).isEqualTo(201);
                    secrets.add(keyJson(key).get("secret").asText());
                }
                for (int index = 0; index < 4; index++) {
                    String id = java.util.UUID.randomUUID().toString();
                    String source = "/api/admin/api-drafts/" + id;
                    var config = mapper.createObjectNode().put("id", id).put("name", "库存查询");
                    if (index != 2) {
                        config.put("method", "GET").put("upstreamBaseUrl", origin)
                                .put("upstreamPath", "/stock-" + index).put("upstreamAuth", "NONE")
                                .put("requestExample", "null")
                                .put("responseExample", " { \"count\":9007199254740993 } ");
                        config.set("inputFields", mapper.readTree(
                                "[{\"name\":\"sku\",\"location\":\"QUERY\",\"type\":\"STRING\",\"required\":true},"
                                + "{\"name\":\"hint\",\"location\":\"QUERY\",\"type\":\"STRING\",\"required\":false}]"));
                        if (index == 1) config.put("timeoutSeconds", 30);
                    }
                    assertThat(post(admin, port, "/api/admin/api-drafts", "POST", "application/json",
                            config.toString()).statusCode()).isEqualTo(201);
                    int revision = 0;
                    if (index == 0 || index == 3) {
                        config.remove("id");
                        config.put("revision", 0).put("description", "修订后的配置");
                        var updated = post(admin, port, source, "PUT", "application/json", config.toString());
                        assertThat(checkedJson(updated, 200).get("revision").asLong()).isEqualTo(1);
                        revision = 1;
                    }
                    drafts.add(checkedJson(get(admin, port, source + "/edit", null), 200));
                    assertThat(drafts.get(index).get("revision").asLong()).isEqualTo(revision);
                    if (index >= 2) continue;
                    var version = checkedJson(post(admin, port, source + "/publication", "POST", "application/json",
                            "{\"revision\":" + revision + "}"), 200);
                    assertThat(version.get("versionNumber").asInt()).isEqualTo(1);
                    assertThat(version.get("sourceRevision").asLong()).isEqualTo(revision);
                    assertThat(version.get("configuration").get("timeoutDefaulted").asBoolean()).isEqualTo(index == 0);
                    versions.add(version);
                    String api = version.get("apiId").asText();
                    details.add(checkedJson(get(alice, port, "/api/catalog/" + api, null), 200));
                    String management = "/api/admin/apis/" + api;
                    if (index == 1) {
                        assertThat(checkedJson(post(admin, port, management + "/unpublish", "POST", "application/json", ""),
                                200).get("status").asText()).isEqualTo("UNPUBLISHED");
                    }
                    states.add(checkedJson(get(admin, port, management, null), 200));
                    assertThat(states.get(index).get("status").asText())
                            .isEqualTo(index == 0 ? "PUBLISHED" : "UNPUBLISHED");
                }
                assertThat(invokeStock(raw, port, details.getFirst(), secrets.getFirst()).statusCode()).isEqualTo(200);
                assertThat(invokeStock(raw, port, details.get(1), secrets.getFirst()).statusCode()).isEqualTo(404);
                assertThat(calls).containsExactly("/stock-0");
            } finally {
                old.destroy();
                if (!old.waitFor(10, TimeUnit.SECONDS)) old.destroyForcibly().waitFor();
            }
            var oldData = persistentDataFingerprint();
            verifyFailedMigrationRollsBack(oldData);
            String newApi = null;
            for (boolean restarted : List.of(false, true)) {
                try (var app = new SpringApplicationBuilder(IdentityApplication.class).registerShutdownHook(false)
                        .properties("server.port=0").run(arguments())) {
                    int port = app.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
                    var jdbc = app.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
                    assertThat(jdbc.queryForObject("SELECT count(upstream_token_ciphertext) FROM api_draft", Long.class))
                            .as("legacy drafts have no upstream token").isZero();
                    assertThat(jdbc.queryForObject("SELECT count(upstream_token_ciphertext) FROM api_config_version", Long.class))
                            .as("legacy versions have no upstream token").isZero();
                    if (!restarted) {
                        assertThat(persistentDataFingerprint()).as("V11 preserves all old configuration, user and Key rows")
                                .isEqualTo(oldData);
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_api", Long.class)).isEqualTo(2L);
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_api WHERE status='UNPUBLISHED'", Long.class))
                                .isEqualTo(1L);
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(2L);
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft", Long.class)).isEqualTo(4L);
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft WHERE owner_api_id IS NOT NULL "
                                + "OR base_version_number IS NOT NULL", Long.class)).isZero();
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_working_draft", Long.class)).isZero();
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version='11' AND success", Long.class))
                                .isEqualTo(1L);
                        assertThat(jdbc.queryForObject("SELECT to_regclass('public.api_unpublication') IS NULL", Boolean.class))
                                .isTrue();
                    }
                    assertThat(get(raw, port, "/api/auth/me", adminCookie).statusCode()).isEqualTo(200);
                    assertThat(get(raw, port, "/api/auth/me", aliceCookie).statusCode()).isEqualTo(200);
                    for (var draft : drafts) {
                        String source = "/api/admin/api-drafts/" + draft.get("draft").get("id").asText();
                        assertThat(checkedJson(get(raw, port, source + "/edit", adminCookie), 200)).isEqualTo(draft);
                    }
                    for (int index = 0; index < versions.size(); index++) {
                        var version = versions.get(index);
                        String source = "/api/admin/api-drafts/" + version.get("sourceDraftId").asText();
                        String api = version.get("apiId").asText();
                        assertThat(checkedJson(get(raw, port, source + "/publication", adminCookie), 200)).isEqualTo(version);
                        assertThat(checkedJson(post(admin, port, source + "/publication", "POST", "application/json",
                                "{\"revision\":0}"), 200)).isEqualTo(version);
                        assertThat(checkedJson(post(admin, port, source, "PUT", "application/json",
                                "{\"revision\":0,\"name\":\"不能修改冻结来源\"}"), 409).get("code").asText())
                                .isEqualTo("DRAFT_ALREADY_PUBLISHED");
                        var expectedState = states.get(index).deepCopy();
                        if (restarted && index == 0) ((tools.jackson.databind.node.ObjectNode) expectedState).put("status", "UNPUBLISHED");
                        assertThat(checkedJson(get(raw, port, "/api/admin/apis/" + api, adminCookie), 200))
                                .isEqualTo(expectedState);
                        boolean hidden = restarted || index == 1;
                        var catalog = get(raw, port, "/api/catalog/" + api, aliceCookie);
                        if (hidden) {
                            assertThat(checkedJson(catalog, 404).get("code").asText()).isEqualTo("CATALOG_API_NOT_FOUND");
                        } else {
                            assertThat(checkedJson(catalog, 200)).isEqualTo(details.get(index));
                        }
                        int before = calls.size();
                        for (String secret : secrets) {
                            var call = invokeStock(raw, port, details.get(index), secret);
                            if (hidden) {
                                assertThat(checkedJson(call, 404).get("code").asText()).isEqualTo("INVOCATION_API_NOT_FOUND");
                                assertThat(call.headers().firstValue("X-API-Version")).isEmpty();
                            } else {
                                assertThat(call.statusCode()).isEqualTo(200);
                                assertThat(call.headers().firstValue("X-API-ID")).contains(api);
                                assertThat(call.headers().firstValue("X-API-Version")).contains("1");
                            }
                        }
                        assertThat(calls.size() - before).isEqualTo(hidden ? 0 : 2);
                    }
                    String onlySource = "/api/admin/api-drafts/" + drafts.get(2).get("draft").get("id").asText();
                    assertThat(checkedJson(get(raw, port, onlySource + "/publication", adminCookie), 404)
                            .get("code").asText()).isEqualTo("DRAFT_NOT_PUBLISHED");
                    assertThat(checkedJson(post(admin, port, onlySource + "/publication", "POST", "application/json",
                            "{\"revision\":0}"), 422).get("code").asText()).isEqualTo("DRAFT_NOT_PUBLISHABLE");
                    String editedSource = "/api/admin/api-drafts/" + drafts.get(3).get("draft").get("id").asText();
                    if (!restarted) {
                        assertThat(checkedJson(post(admin, port, editedSource + "/publication", "POST", "application/json",
                                "{\"revision\":0}"), 409).get("code").asText()).isEqualTo("DRAFT_REVISION_CONFLICT");
                        var published = checkedJson(post(admin, port, editedSource + "/publication", "POST",
                                "application/json", "{\"revision\":1}"), 200);
                        newApi = published.get("apiId").asText();
                        assertThat(published.get("versionNumber").asInt()).isEqualTo(1);
                        assertThat(published.get("sourceRevision").asLong()).isEqualTo(1);
                        assertThat(checkedJson(post(admin, port, "/api/admin/apis/" + versions.getFirst().get("apiId").asText()
                                + "/unpublish", "POST", "application/json", ""), 200).get("status").asText())
                                .isEqualTo("UNPUBLISHED");
                    } else {
                        var published = checkedJson(get(raw, port, editedSource + "/publication", adminCookie), 200);
                        assertThat(published.get("apiId").asText()).isEqualTo(newApi);
                        assertThat(published.get("versionNumber").asInt()).isEqualTo(1);
                        var detail = checkedJson(get(raw, port, "/api/catalog/" + newApi, aliceCookie), 200);
                        assertThat(invokeStock(raw, port, detail, secrets.getFirst()).statusCode()).isEqualTo(200);
                        // 仅在 HTTP 回归全部完成后检查新结构；V10 基线应在此断言失败。
                        assertThat(jdbc.queryForObject("SELECT to_regclass('public.platform_api') IS NOT NULL", Boolean.class))
                                .as("foundation schema contains platform_api").isTrue();
                        assertThat(jdbc.queryForObject("SELECT to_regclass('public.api_unpublication') IS NULL", Boolean.class))
                                .as("legacy sparse state is no longer authoritative").isTrue();
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_api", Long.class)).isEqualTo(3L);
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_api WHERE status='UNPUBLISHED'", Long.class))
                                .isEqualTo(2L);
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(3L);
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_api a LEFT JOIN api_config_version v "
                                + "ON v.api_id=a.api_id AND v.version_number=a.current_version_number WHERE v.api_id IS NULL", Long.class))
                                .isZero();
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version v LEFT JOIN platform_api a "
                                + "ON a.api_id=v.api_id WHERE a.api_id IS NULL", Long.class)).isZero();
                        verifyIdentityConstraints(
                                java.util.UUID.fromString(versions.getFirst().get("apiId").asText()),
                                java.util.UUID.fromString(versions.getFirst().get("sourceDraftId").asText()),
                                java.util.UUID.fromString(drafts.get(2).get("draft").get("id").asText()));
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_api", Long.class)).isEqualTo(3L);
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(3L);
                    }
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    // 按旧表的全部持久字段计算摘要，不让新增列改变旧数据指纹。
    private java.util.Map<String, String> persistentDataFingerprint() throws Exception {
        var result = new java.util.LinkedHashMap<String, String>();
        try (var connection = legacyDatabase(); var statement = connection.createStatement()) {
            for (String table : List.of("api_draft", "api_config_version", "platform_user", "api_key")) {
                String source = switch (table) {
                    case "api_draft" -> "(SELECT id,name,description,method,upstream_base_url,upstream_path,input_fields_json,"
                            + "upstream_auth,timeout_seconds,request_example,response_example,revision FROM api_draft)";
                    case "api_config_version" -> "(SELECT api_id,version_number,source_draft_id,source_revision,name,"
                            + "description,method,upstream_base_url,upstream_path,input_fields_json,upstream_auth,"
                            + "timeout_seconds,timeout_defaulted,request_example,response_example FROM api_config_version)";
                    default -> table;
                };
                try (var rows = statement.executeQuery("SELECT md5(COALESCE(string_agg(row_to_json(t)::text, E'\\n' "
                        + "ORDER BY row_to_json(t)::text),'')) FROM " + source + " t")) {
                    assertThat(rows.next()).isTrue();
                    result.put(table, rows.getString(1));
                }
            }
        }
        return result;
    }

    // 在真实旧库上让实际 V11 的最后一步失败，证明 DDL、回填和迁移历史整体回滚。
    private void verifyFailedMigrationRollsBack(java.util.Map<String, String> oldData) throws Exception {
        var oldState = migrationStateFingerprint();
        try (var connection = legacyDatabase(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE FUNCTION test_reject_legacy_drop() RETURNS event_trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF EXISTS (SELECT 1 FROM pg_event_trigger_dropped_objects()
                                   WHERE object_type='table' AND schema_name='public'
                                     AND object_name='api_unpublication') THEN
                            RAISE EXCEPTION 'test reject legacy unpublication drop';
                        END IF;
                    END;
                    $$
                    """);
            statement.execute("CREATE EVENT TRIGGER test_reject_legacy_drop ON sql_drop "
                    + "EXECUTE FUNCTION test_reject_legacy_drop()");
        }
        try {
            var failure = org.junit.jupiter.api.Assertions.assertThrows(org.flywaydb.core.api.FlywayException.class,
                    () -> org.flywaydb.core.Flyway.configure()
                            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                            .locations("classpath:db/migration").load().migrate());
            boolean injected = false;
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause.getMessage() != null && cause.getMessage().contains("test reject legacy unpublication drop")) {
                    injected = true;
                    break;
                }
            }
            assertThat(injected).as("migration failure reached the final legacy DROP TABLE").isTrue();
            assertThat(migrationStateFingerprint()).as("failed V11 preserves the V10 schema history and legacy state")
                    .isEqualTo(oldState);
            assertThat(persistentDataFingerprint()).isEqualTo(oldData);
            try (var connection = legacyDatabase(); var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT to_regclass('public.platform_api') IS NULL, "
                         + "to_regclass('public.api_unpublication') IS NOT NULL, "
                         + "NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname='fk_api_config_version_api')")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getBoolean(1)).isTrue();
                assertThat(rows.getBoolean(2)).isTrue();
                assertThat(rows.getBoolean(3)).isTrue();
            }
        } finally {
            try (var connection = legacyDatabase(); var statement = connection.createStatement()) {
                statement.execute("DROP EVENT TRIGGER test_reject_legacy_drop");
                statement.execute("DROP FUNCTION test_reject_legacy_drop()");
            }
        }
    }

    // 失败迁移前后旧状态、Flyway 记录及会话原行均保持不变。
    private String migrationStateFingerprint() throws Exception {
        try (var connection = legacyDatabase(); var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT md5(
                         COALESCE((SELECT string_agg(row_to_json(u)::text, ',' ORDER BY api_id) FROM api_unpublication u),'')
                         || COALESCE((SELECT string_agg(row_to_json(h)::text, ',' ORDER BY installed_rank) FROM flyway_schema_history h),'')
                         || COALESCE((SELECT string_agg(row_to_json(s)::text, ',' ORDER BY primary_id) FROM spring_session s),'')
                         || COALESCE((SELECT string_agg(row_to_json(a)::text, ',' ORDER BY session_primary_id, attribute_name) FROM spring_session_attributes a),'')
                     )
                     """)) {
            assertThat(rows.next()).isTrue();
            return rows.getString(1);
        }
    }

    // 在隔离库用实际约束拒绝孤儿、跨 API 引用、非法状态、重复来源和非正版本。
    private void verifyIdentityConstraints(java.util.UUID apiId, java.util.UUID publishedSource,
                                           java.util.UUID unusedSource) throws Exception {
        var orphan = java.util.UUID.randomUUID();
        String insertSubject = "INSERT INTO platform_api(api_id,current_version_number,status) VALUES (?,?,?)";
        String copyVersion = """
                INSERT INTO api_config_version
                    (api_id,version_number,source_draft_id,source_revision,name,description,method,
                     upstream_base_url,upstream_path,input_fields_json,upstream_auth,timeout_seconds,
                     timeout_defaulted,request_example,response_example)
                SELECT ?,?,?,0,name,description,method,upstream_base_url,upstream_path,input_fields_json,
                       upstream_auth,timeout_seconds,timeout_defaulted,request_example,response_example
                FROM api_config_version WHERE api_id=? AND version_number=1
                """;
        rejectsConstraint("23503", "fk_platform_api_current_version", connection ->
                executeIdentitySql(connection, insertSubject, orphan, 1, "PUBLISHED"));
        rejectsConstraint("23502", null, connection ->
                executeIdentitySql(connection, insertSubject, orphan, null, "PUBLISHED"));
        rejectsConstraint("23514", null, connection ->
                executeIdentitySql(connection, insertSubject, orphan, 1, "DRAFT"));
        rejectsConstraint("23503", "fk_api_config_version_api", connection ->
                executeIdentitySql(connection, copyVersion, orphan, 1, unusedSource, apiId));
        for (int invalidVersion : List.of(0, -1)) {
            rejectsConstraint("23514", "ck_api_config_version_positive", connection ->
                    executeIdentitySql(connection, copyVersion, apiId, invalidVersion, unusedSource, apiId));
        }
        rejectsConstraint("23505", "uq_api_config_version_source_draft", connection -> {
            executeIdentitySql(connection, insertSubject, orphan, 1, "PUBLISHED");
            executeIdentitySql(connection, copyVersion, orphan, 1, publishedSource, apiId);
        });
        rejectsConstraint("23503", "fk_invocation_record_version", connection ->
                executeIdentitySql(connection, "DELETE FROM api_config_version WHERE api_id=? AND version_number=1", apiId));
        rejectsConstraint("23503", "fk_platform_api_current_version", connection -> {
            try (var statement = connection.prepareStatement(
                    "DELETE FROM api_invocation_record WHERE api_id=? AND version_number=1")) {
                statement.setObject(1, apiId);
                assertThat(statement.executeUpdate()).isEqualTo(2);
            }
            executeIdentitySql(connection, "DELETE FROM api_config_version WHERE api_id=? AND version_number=1", apiId);
        });
        rejectsConstraint("23503", "fk_api_config_version_api", connection ->
                executeIdentitySql(connection, "DELETE FROM platform_api WHERE api_id=?", apiId));
    }

    @FunctionalInterface
    private interface IdentitySql {
        void execute(java.sql.Connection connection) throws Exception;
    }

    // 验证 SQLSTATE 及具名外键，并在失败后显式回滚本次测试事务。
    private void rejectsConstraint(String sqlState, String constraint, IdentitySql action) throws Exception {
        try (var connection = legacyDatabase()) {
            connection.setAutoCommit(false);
            try {
                var failure = org.junit.jupiter.api.Assertions.assertThrows(java.sql.SQLException.class, () -> {
                    action.execute(connection);
                    connection.commit();
                });
                assertThat(failure.getSQLState()).isEqualTo(sqlState);
                if (constraint != null) {
                    org.junit.jupiter.api.Assertions.assertInstanceOf(org.postgresql.util.PSQLException.class, failure);
                    assertThat(((org.postgresql.util.PSQLException) failure).getServerErrorMessage().getConstraint())
                            .isEqualTo(constraint);
                }
            } finally {
                connection.rollback();
            }
        }
    }

    // 只在本类的隔离 PostgreSQL 连接中执行用于约束断言的参数化语句。
    private void executeIdentitySql(java.sql.Connection connection, String sql, Object... values) throws Exception {
        try (var statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < values.length; index++) statement.setObject(index + 1, values[index]);
            assertThat(statement.executeUpdate()).isOne();
        }
    }

    // 使用真实旧应用所用的同一个隔离数据库。
    private java.sql.Connection legacyDatabase() throws java.sql.SQLException {
        return java.sql.DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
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

    // 从固定的已交付提交构建，不依赖机器上预先存在的 JAR 或临时目录。
    private void run(Path directory, Path log, List<String> command) throws Exception {
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor();
            throw new AssertionError("legacy fixture command timed out: " + log);
        }
        assertThat(process.exitValue()).as("legacy fixture command; see %s", log).isZero();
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
