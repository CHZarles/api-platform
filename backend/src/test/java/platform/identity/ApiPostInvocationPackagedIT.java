package platform.identity;

import com.sun.net.httpserver.HttpServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Testcontainers
class ApiPostInvocationPackagedIT extends PackagedInvocationTestSupport {
    private static final String BASELINE = "c8400acb744839e82d021f5867358b5bbc7394ff";

    // 隔离 V13 构建、升级和重启的进程日志及产物证据。
    ApiPostInvocationPackagedIT() {
        super("post-invocation-package-fixture");
    }

    // 同一数据库先中断 V14，再由正式 JAR 升级并在重启前后使用旧 Key 调用 POST。
    @Test
    @Timeout(value = 12, unit = TimeUnit.MINUTES)
    void postSurvivesFailedMigrationUpgradeAndRestartFromV13() throws Exception {
        var oldJar = buildBaseline(BASELINE, "v13");
        verifyHistoricalMigrationBytes(oldJar, 13);
        var calls = new CopyOnWriteArrayList<String>();
        var orders = new CopyOnWriteArrayList<OrderRequest>();
        var upstream = startUpstream(calls);
        try (var admin = browser(); var user = browser(); var raw = HttpClient.newHttpClient()) {
            observeOrders(upstream, calls, orders);
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            Legacy legacy;
            String secret;
            try (var old = launch(oldJar, "v13", false)) {
                int port = old.port();
                secret = createIdentity(admin, user, port);
                legacy = createLegacy(admin, user, port, origin);
                assertInvocation(raw, port, legacy.online().catalog(), secret, 1, "/online", calls);
                assertThat(number("SELECT max(version::int) FROM flyway_schema_history WHERE success")).isEqualTo(13);
            }
            String adminCookie = cookie(admin);
            String userCookie = cookie(user);
            var original = legacyBusinessRows(13);
            var sessions = sessionRows();
            verifyRollback(14);
            assertThat(legacyBusinessRows(13)).isEqualTo(original);
            assertThat(sessionRows()).isEqualTo(sessions);

            Publication post;
            Map<String, String> published;
            try (var app = launch(CURRENT_JAR, "v14-upgrade", false)) {
                verifyMigration(14);
                assertNoUpstreamTokens();
                assertThat(legacyBusinessRows(13)).isEqualTo(original);
                assertThat(sessionRows()).isEqualTo(sessions);
                verifyMethodConstraints();
                int port = app.port();
                verifyLegacy(admin, user, raw, port, legacy, adminCookie, userCookie, secret, calls);
                post = publish(admin, user, port, orderContent(origin, "POST"));
                published = businessRows(13);
                verifyBody(admin, user, raw, port, post, secret, calls, orders);
                assertThat(orders).hasSize(1);
            }
            try (var restarted = launch(CURRENT_JAR, "v14-restart", false)) {
                verifyMigration(14);
                assertNoUpstreamTokens();
                var retained = businessRows(13);
                assertThat(retained).isEqualTo(published);
                UUID source = UUID.fromString(post.receipt().get("sourceDraftId").asText());
                UUID api = UUID.fromString(post.receipt().get("apiId").asText());
                retained.put("api_draft", legacyFingerprint("api_draft", 13, " WHERE id <> '" + source + "'"));
                for (String table : List.of("platform_api", "api_config_version")) {
                    retained.put(table, legacyFingerprint(table, 13, " WHERE api_id <> '" + api + "'"));
                }
                assertThat(retained).isEqualTo(original);
                int port = restarted.port();
                verifyLegacy(admin, user, raw, port, legacy, adminCookie, userCookie, secret, calls);
                verifyBody(admin, user, raw, port, post, secret, calls, orders);
                assertThat(orders).hasSize(2);
                assertThat(businessRows(13)).isEqualTo(published);
                var docs = get(raw, port, "/docs/", null);
                assertThat(docs.statusCode()).isEqualTo(200);
                assertThat(docs.body()).containsSubsequence("POST /api/invoke/", "Bearer REDACTED_API_KEY",
                        "上海-A100", "HTTP/1.1 201 Created", "X-API-Response-Source: upstream", "订单-2026");
            }
            recordArtifactEvidence(BASELINE, "POST_INVOCATION", "V1-V13 bytes and rows retained, V14 rollback and retry, "
                    + "original sessions and Key, archived source, GET and POST before and after restart, packaged docs");
        } finally {
            upstream.stop(0);
        }
    }
}

abstract class PackagedInvocationTestSupport extends PackagedApiTestSupport {
    // 每个基线使用独立的进程日志和产物目录。
    PackagedInvocationTestSupport(String fixtureName) {
        super(fixtureName);
    }

    private static final String DRAFTS = "/api/admin/api-drafts";
    private static final String APIS = "/api/admin/apis/";
    private static final String CATALOG = "/api/catalog/";
    private static final byte[] ORDER = " {\n  \"sku\": \"上海-A100\", \"quantity\": 9007199254740993\n} \n"
            .getBytes(StandardCharsets.UTF_8);
    private static final byte[] CREATED = " { \"orderId\": \"订单-2026\" } \n".getBytes(StandardCharsets.UTF_8);

    record Publication(JsonNode saved, JsonNode receipt, JsonNode management, JsonNode catalog) { }
    record Legacy(JsonNode partial, Publication online, Publication archived, JsonNode readOnly) { }
    record OrderRequest(String method, URI target, String contentType, boolean credentials, byte[] body) { }

    // 由旧进程创建账号及两个会话，仅在内存中保留个人 Key。
    String createIdentity(HttpClient admin, HttpClient user, int port) throws Exception {
        json(login(admin, port, "admin"), 200);
        JsonNode account = json(write(admin, port, "/api/admin/users", "POST",
                "{\"username\":\"post-user\",\"password\":\"" + PASSWORD + "\"}"), 201);
        assertThat(account.get("role").asText()).isEqualTo("USER");
        json(login(user, port, "post-user"), 200);
        var key = write(user, port, "/api/keys", "POST", "{\"id\":\"" + UUID.randomUUID() + "\"}");
        assertThat(key.statusCode()).isEqualTo(201);
        return secretResponse(key).get("secret").asText();
    }

    // 在旧应用保存未填方法的草稿、在线版本和带只读工作来源的归档版本。
    Legacy createLegacy(HttpClient admin, HttpClient user, int port, String origin) throws Exception {
        JsonNode partial = saveInitial(admin, port, mapper.createObjectNode().put("name", "待补全"));
        assertThat(partial.get("draft").has("method")).isFalse();
        Publication online = publish(admin, user, port, completeContent(origin, "/online"));
        Publication previous = publish(admin, user, port, completeContent(origin, "/archived"));
        String api = previous.receipt().get("apiId").asText();
        String root = APIS + api;
        String id = UUID.randomUUID().toString();
        createWork(admin, port, api, id, 1);
        String source = root + "/working-drafts/" + id;
        JsonNode saved = saveWork(admin, port, source, 0, completeContent(origin, "/unpublished"));
        json(write(admin, port, root + "/unpublish", "POST", ""), 200);
        JsonNode archived = json(write(admin, port, root + "/archive", "POST", ""), 200);
        assertThat(archived).isEqualTo(((ObjectNode) previous.management()).deepCopy().put("status", "ARCHIVED"));
        JsonNode readOnly = json(get(admin, port, source, null), 200);
        assertThat(readOnly).isEqualTo(((ObjectNode) saved).deepCopy().put("state", "READ_ONLY"));
        return new Legacy(partial, online,
                new Publication(previous.saved(), previous.receipt(), archived, previous.catalog()), readOnly);
    }

    // 先创建再整体保存，按独立读回的非零修订核对原始内容。
    JsonNode saveInitial(HttpClient admin, int port, ObjectNode content) throws Exception {
        String id = UUID.randomUUID().toString();
        String source = DRAFTS + "/" + id;
        json(write(admin, port, DRAFTS, "POST", "{\"id\":\"" + id + "\",\"name\":\"初稿\"}"), 201);
        JsonNode saved = json(write(admin, port, source, "PUT", content.deepCopy().put("revision", 0).toString()), 200);
        assertThat(saved.get("revision").asLong()).isOne();
        assertThat(saved.get("draft").equals(metadata(content).put("id", id).put("status", "DRAFT")))
                .as("Saved draft metadata").isTrue();
        assertThat(json(get(admin, port, source + "/edit", null), 200)).isEqualTo(saved);
        return saved;
    }

    // 写入的 Token 只能在保存和发布回执中留下设置标志。
    private ObjectNode metadata(ObjectNode content) {
        var expected = content.deepCopy();
        if (expected.remove("upstreamToken") != null) expected.put("upstreamTokenConfigured", true);
        return expected;
    }

    // 比较真实发布回执、当前指针和普通用户目录中的方法、字段及平台路径。
    Publication publish(HttpClient admin, HttpClient user, int port, ObjectNode content) throws Exception {
        JsonNode saved = saveInitial(admin, port, content);
        String source = saved.get("draft").get("id").asText();
        JsonNode receipt = json(write(admin, port, DRAFTS + "/" + source + "/publication", "POST", "{\"revision\":1}"), 200);
        String api = receipt.get("apiId").asText();
        assertThat(receipt.get("sourceDraftId").asText()).isEqualTo(source);
        assertThat(receipt.get("sourceRevision").asLong()).isOne();
        assertThat(receipt.get("versionNumber").asInt()).isOne();
        assertThat(receipt.get("configuration").equals(metadata(content).put("timeoutSeconds", 30).put("timeoutDefaulted", true)))
                .as("Published configuration metadata").isTrue();
        JsonNode management = json(get(admin, port, APIS + api, null), 200);
        assertThat(management).isEqualTo(mapper.createObjectNode().put("apiId", api).put("invocationPath", "/api/invoke/" + api)
                .put("sourceDraftId", source).put("sourceRevision", 1).put("versionNumber", 1).put("status", "PUBLISHED"));
        JsonNode catalog = json(get(user, port, CATALOG + api, null), 200);
        assertThat(catalog.get("apiId").asText()).isEqualTo(api);
        assertThat(catalog.get("method")).isEqualTo(content.get("method"));
        assertThat(catalog.get("inputFields")).isEqualTo(content.get("inputFields"));
        assertThat(catalog.get("invocationPath").asText()).isEqualTo("/api/invoke/" + api);
        assertThat(catalog.get("versionNumber").asInt()).isOne();
        return new Publication(saved, receipt, management, catalog);
    }

    // 比较冻结来源原文、来源回执、历史回执和管理状态。
    void verifyPublication(HttpClient admin, int port, Publication publication) throws Exception {
        String root = APIS + publication.receipt().get("apiId").asText();
        String id = publication.receipt().get("sourceDraftId").asText();
        String source = DRAFTS + "/" + id;
        assertThat(json(get(admin, port, source + "/edit", null), 200)).isEqualTo(publication.saved());
        assertThat(json(get(admin, port, source + "/publication", null), 200)).isEqualTo(publication.receipt());
        assertThat(json(get(admin, port, root + "/publications/" + id, null), 200)).isEqualTo(publication.receipt());
        assertThat(json(get(admin, port, root, null), 200)).isEqualTo(publication.management());
    }

    // 使用旧进程签发的 Cookie 和 Key 复验旧草稿、归档、目录和在线 GET。
    void verifyLegacy(HttpClient admin, HttpClient user, HttpClient raw, int port, Legacy legacy,
                              String adminCookie, String userCookie, String secret, List<String> calls) throws Exception {
        String partial = DRAFTS + "/" + legacy.partial().get("draft").get("id").asText() + "/edit";
        assertThat(json(get(raw, port, partial, adminCookie), 200)).isEqualTo(legacy.partial());
        verifyPublication(admin, port, legacy.online());
        verifyPublication(admin, port, legacy.archived());
        String root = APIS + legacy.archived().receipt().get("apiId").asText();
        String source = root + "/working-drafts/" + legacy.readOnly().get("id").asText();
        assertThat(json(get(admin, port, root + "/working-draft", null), 200)).isEqualTo(legacy.readOnly());
        assertThat(json(get(admin, port, source, null), 200)).isEqualTo(legacy.readOnly());
        verifyHidden(user, raw, port, legacy.archived().catalog(), secret, calls);
        JsonNode online = legacy.online().catalog();
        assertThat(json(get(raw, port, CATALOG + online.get("apiId").asText(), userCookie), 200)).isEqualTo(online);
        assertInvocation(raw, port, online, secret, 1, "/online", calls);
    }

    // 在共享 GET 上游增加固定的订单路径，只记录凭证头是否存在。
    void observeOrders(HttpServer upstream, List<String> calls, List<OrderRequest> orders) {
        upstream.createContext("/orders", exchange -> {
            try (exchange) {
                calls.add(exchange.getRequestURI().getPath());
                var headers = exchange.getRequestHeaders();
                boolean credentials = List.of("Authorization", "Proxy-Authorization", "Cookie", "Cookie2",
                        "X-CSRF-TOKEN", "X-XSRF-TOKEN").stream().anyMatch(headers::containsKey);
                orders.add(new OrderRequest(exchange.getRequestMethod(), exchange.getRequestURI(),
                        headers.getFirst("Content-Type"), credentials, exchange.getRequestBody().readAllBytes()));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(201, CREATED.length);
                exchange.getResponseBody().write(CREATED);
            }
        });
    }

    // 各正文方法使用相同字段和路径，只有真实请求方法区分上游操作。
    ObjectNode orderContent(String origin, String method) {
        ObjectNode content = mapper.createObjectNode().put("name", "创建订单").put("method", method)
                .put("upstreamBaseUrl", origin).put("upstreamPath", "/orders").put("upstreamAuth", "NONE");
        content.set("inputFields", mapper.readTree("""
                [{"location":"BODY","name":"sku","type":"STRING","required":true},
                 {"location":"BODY","name":"quantity","type":"NUMBER","required":true}]
                """));
        return content;
    }

    // 复读正文版本和冻结来源，再以旧 Key 独立调用并逐字节核对单次上游交互。
    void verifyBody(HttpClient admin, HttpClient user, HttpClient raw, int port, Publication publication,
                    String secret, List<String> calls, List<OrderRequest> orders) throws Exception {
        verifyPublication(admin, port, publication);
        String source = DRAFTS + "/" + publication.receipt().get("sourceDraftId").asText();
        problem(write(admin, port, source, "PUT", "{\"revision\":1,\"name\":\"冻结后修改\"}"), 409, "DRAFT_ALREADY_PUBLISHED");
        String api = publication.receipt().get("apiId").asText();
        JsonNode catalog = json(get(user, port, CATALOG + api, null), 200);
        assertThat(catalog).isEqualTo(publication.catalog());
        String method = catalog.get("method").asText();
        int before = calls.size();
        assertThat(raw.cookieHandler()).isEmpty();
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + catalog.get("invocationPath").asText()))
                .timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + secret)
                .header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofByteArray(ORDER)).build();
        var response = raw.send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.body()).containsExactly(CREATED);
        assertThat(response.headers().firstValue("X-API-Response-Source")).contains("upstream");
        assertThat(response.headers().firstValue("X-API-ID")).contains(api);
        assertThat(response.headers().firstValue("X-API-Version")).contains("1");
        assertThat(calls.subList(before, calls.size())).containsExactly("/orders");
        OrderRequest order = orders.getLast();
        assertThat(order.method()).isEqualTo(method);
        assertThat(order.target()).isEqualTo(URI.create("/orders"));
        assertThat(order.contentType()).isEqualTo("application/json");
        assertThat(order.credentials()).isFalse();
        assertThat(order.body()).containsExactly(ORDER);
    }

    // 跨版本核对旧业务行及原迁移历史。
    Map<String, String> legacyBusinessRows(int baseline) throws Exception {
        return businessRows(baseline, true);
    }

    // 当前版本调用和重启前后比较完整行，包括新列。
    Map<String, String> businessRows(int baseline) throws Exception {
        return businessRows(baseline, false);
    }

    // 迁移历史始终按指定版本截取，业务表只在跨版本比较时投影。
    private Map<String, String> businessRows(int baseline, boolean legacy) throws Exception {
        Map<String, String> result = new LinkedHashMap<>();
        for (String table : List.of("platform_user", "account_role_change", "api_key", "api_draft",
                "api_config_version", "api_working_draft", "platform_api", "bootstrap_state")) {
            result.put(table, legacy ? legacyFingerprint(table, baseline, "") : tableFingerprint(table));
        }
        result.put("V1-V" + baseline, tableFingerprint("(SELECT * FROM flyway_schema_history WHERE version::int <= " + baseline + ")"));
        return result;
    }

    // 仅在发起可能刷新访问时间的 HTTP 请求前比较原始会话。
    Map<String, String> sessionRows() throws Exception {
        return Map.of("sessions", tableFingerprint("spring_session"), "attributes", tableFingerprint("spring_session_attributes"));
    }

    // 第一项新约束刚建立时让真实 Flyway 迁移失败，确认列、旧约束和整份历史原样回滚。
    void verifyRollback(int version) throws Exception {
        String columns = """
                (SELECT * FROM information_schema.columns WHERE table_schema='public'
                 AND table_name IN ('api_draft', 'api_config_version'))
                """;
        String originalColumns = tableFingerprint(columns);
        String constraints = """
                (SELECT conrelid, conname, pg_get_constraintdef(oid) FROM pg_constraint
                 WHERE conrelid IN ('api_draft'::regclass, 'api_config_version'::regclass))
                """;
        String schema = tableFingerprint(constraints);
        String history = tableFingerprint("flyway_schema_history");
        String betweenChecks = switch (version) {
            case 14 -> """
                    EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='api_draft'::regclass
                            AND conname='ck_api_draft_method' AND contype='c')
                    AND NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='api_config_version'::regclass
                                    AND conname='ck_api_config_version_method')
                    """;
            case 15 -> """
                    EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='api_draft'::regclass
                            AND conname='ck_api_draft_method' AND pg_get_constraintdef(oid) LIKE '%PUT%PATCH%')
                    AND EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='api_config_version'::regclass
                                AND conname='ck_api_config_version_method' AND pg_get_constraintdef(oid) LIKE '%GET%POST%'
                                AND pg_get_constraintdef(oid) NOT SIMILAR TO '%(PUT|PATCH)%')
                    """;
            case 16 -> """
                    EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='api_draft'::regclass
                            AND conname='ck_api_draft_method' AND pg_get_constraintdef(oid) LIKE '%DELETE%')
                    AND EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='api_config_version'::regclass
                                AND conname='ck_api_config_version_method' AND pg_get_constraintdef(oid) LIKE '%PUT%PATCH%'
                                AND pg_get_constraintdef(oid) NOT LIKE '%DELETE%')
                    """;
            case 17 -> """
                    EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='api_draft'::regclass
                            AND conname='ck_api_draft_upstream_auth' AND contype='c')
                    AND NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='api_config_version'::regclass
                                    AND conname='ck_api_config_version_upstream_auth')
                    """;
            default -> throw new IllegalArgumentException("Unexpected migration");
        };
        String message = "injected failure between V" + version + " checks";
        try (var connection = database(); var statement = connection.createStatement()) {
            try {
                statement.execute("""
                        CREATE FUNCTION reject_partial_methods() RETURNS event_trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            IF %s THEN
                                RAISE EXCEPTION '%s';
                            END IF;
                        END;
                        $$
                        """.formatted(betweenChecks, message));
                statement.execute("CREATE EVENT TRIGGER reject_partial_methods ON ddl_command_end "
                        + "WHEN TAG IN ('ALTER TABLE') EXECUTE FUNCTION reject_partial_methods()");
                FlywayException failure = assertThrows(FlywayException.class, () -> Flyway.configure()
                        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                        .locations("classpath:db/migration").load().migrate());
                assertThat(failure).hasStackTraceContaining(message);
            } finally {
                statement.execute("DROP EVENT TRIGGER IF EXISTS reject_partial_methods");
                statement.execute("DROP FUNCTION IF EXISTS reject_partial_methods()");
            }
        }
        assertThat(tableFingerprint(columns)).isEqualTo(originalColumns);
        assertThat(tableFingerprint(constraints)).isEqualTo(schema);
        assertThat(tableFingerprint("flyway_schema_history")).isEqualTo(history);
        assertThat(number("SELECT count(*) FROM flyway_schema_history WHERE version::int=" + version)).isZero();
    }

    // 每次启动后都只能看到一次成功的指定迁移。
    void verifyMigration(int version) throws SQLException {
        assertThat(number("SELECT count(*) FROM flyway_schema_history WHERE version::int=" + version)).isOne();
        assertThat(number("SELECT count(*) FROM flyway_schema_history WHERE version::int=" + version + " AND success")).isOne();
    }

    // 在独立回滚事务中验证两表允许五种方法、拒绝 TRACE，仅草稿允许未填方法。
    void verifyMethodConstraints() throws Exception {
        for (String table : List.of("api_draft", "api_config_version")) {
            try (var connection = database(); var statement = connection.createStatement()) {
                connection.setAutoCommit(false);
                String update = "UPDATE " + table + " SET method=";
                try {
                    assertThat(statement.executeUpdate(update + "'GET'")).isPositive();
                    assertThat(statement.executeUpdate(update + "'POST'")).isPositive();
                    assertThat(statement.executeUpdate(update + "'PUT'")).isPositive();
                    assertThat(statement.executeUpdate(update + "'PATCH'")).isPositive();
                    assertThat(statement.executeUpdate(update + "'DELETE'")).isPositive();
                    if (table.equals("api_draft")) {
                        assertThat(statement.executeUpdate(update + "NULL")).isPositive();
                    } else {
                        SQLException missing = assertThrows(SQLException.class, () -> statement.executeUpdate(update + "NULL"));
                        assertThat(missing.getSQLState()).isEqualTo("23502");
                        connection.rollback();
                    }
                    SQLException invalid = assertThrows(SQLException.class, () -> statement.executeUpdate(update + "'TRACE'"));
                    assertThat(invalid.getSQLState()).isEqualTo("23514");
                } finally {
                    connection.rollback();
                }
            }
        }
    }
}
