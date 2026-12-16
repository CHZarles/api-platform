package platform.identity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Testcontainers
class ApiPathDeletePackagedIT extends PackagedInvocationTestSupport {
    private static final String BASELINE = "8d5059d3a403a9c2931fcfa0f76d5d8613257e03";

    // 将旧包、启动日志及摘要与前序升级夹具分开保存。
    ApiPathDeletePackagedIT() { super("path-delete-package-fixture"); }

    // 旧 JAR 只走 HTTP 写入，停机后中断两项约束之间的迁移，再用同一库升级和重启。
    @Test
    @Timeout(value = 12, unit = TimeUnit.MINUTES)
    void upgradeFromV15RetainsHistoryAndInvokesNamedPathsAfterRestart() throws Exception {
        var oldJar = buildBaseline(BASELINE, "v15");
        verifyHistoricalMigrationBytes(oldJar, 15);
        var calls = new CopyOnWriteArrayList<String>();
        var orders = new CopyOnWriteArrayList<OrderRequest>();
        var upstream = startUpstream(calls);
        try (var admin = browser(); var user = browser(); var raw = HttpClient.newHttpClient()) {
            observeOrders(upstream, calls, orders);
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            var bodies = new ArrayList<Publication>();
            Legacy legacy;
            JsonNode partial;
            String secret;
            try (var old = launch(oldJar, "v15", false)) {
                int port = old.port();
                secret = createIdentity(admin, user, port);
                legacy = createLegacy(admin, user, port, origin);
                var draft = completeContent(origin, "/fixed");
                draft.set("inputFields", mapper.readTree("""
                        [{"location":"PATH","name":"sku"},{"location":"PATH","name":"other","type":"NUMBER","required":false}]
                        """));
                partial = saveInitial(admin, port, draft);
                assertInvocation(raw, port, legacy.online().catalog(), secret, 1, "/online", calls);
                for (String method : List.of("POST", "PUT", "PATCH")) {
                    var published = publish(admin, user, port, orderContent(origin, method));
                    bodies.add(published);
                    verifyBody(admin, user, raw, port, published, secret, calls, orders);
                }
                verifyMigration(15);
                assertThat(number("SELECT max(version::int) FROM flyway_schema_history WHERE success")).isEqualTo(15);
            }
            String adminCookie = cookie(admin);
            String userCookie = cookie(user);
            var original = legacyBusinessRows(15);
            var sessions = sessionRows();
            verifyRollback(16);
            verifyDeleteStillRejected();
            assertThat(legacyBusinessRows(15)).isEqualTo(original);
            assertThat(sessionRows()).isEqualTo(sessions);

            var named = new ArrayList<Publication>();
            Map<String, String> published = null;
            for (String run : List.of("v16-upgrade", "v16-restart")) {
                try (var app = launch(CURRENT_JAR, run, false)) {
                    int port = app.port();
                    verifyMigration(16);
                    assertNoUpstreamTokens();
                    verifyInvocationDocs(raw, port, secret);
                    assertThat(sessionRows()).isEqualTo(sessions);
                    if (published == null) {
                        assertThat(legacyBusinessRows(15)).isEqualTo(original);
                        verifyMethodConstraints();
                        for (String method : List.of("GET", "DELETE")) {
                            var content = completeContent(origin, "/orders/{sku}").put("method", method);
                            content.set("inputFields", mapper.readTree("""
                                    [{"location":"PATH","name":"sku","type":"STRING","required":true}]
                                    """));
                            named.add(publish(admin, user, port, content));
                        }
                        published = businessRows(16);
                    }
                    assertThat(businessRows(16)).isEqualTo(published);
                    verifyLegacy(admin, user, raw, port, legacy, adminCookie, userCookie, secret, calls);
                    String source = "/api/admin/api-drafts/" + partial.at("/draft/id").asText();
                    assertThat(json(get(admin, port, source + "/edit", null), 200)).isEqualTo(partial);
                    var rejection = json(write(admin, port, source + "/publication", "POST", "{\"revision\":1}"), 422);
                    assertThat(rejection.get("code").asText()).isEqualTo("DRAFT_NOT_PUBLISHABLE");
                    assertThat(rejection.get("errors").valueStream().map(error -> error.get("field").asText()
                            + ":" + error.get("code").asText()).toList()).containsExactly("inputFields[0].type:REQUIRED",
                            "inputFields[0].required:REQUIRED", "inputFields[1].required:INVALID_FORMAT", "upstreamPath:INVALID_FORMAT");
                    for (var body : bodies) verifyBody(admin, user, raw, port, body, secret, calls, orders);
                    for (var resource : named) {
                        verifyPublication(admin, port, resource);
                        var catalog = json(get(user, port, "/api/catalog/" + resource.receipt().get("apiId").asText(), null), 200);
                        assertThat(catalog).isEqualTo(resource.catalog());
                        String method = catalog.get("method").asText();
                        int before = calls.size();
                        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port
                                        + catalog.get("invocationPath").asText() + "/sku/A+B"))
                                .timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + secret)
                                .method(method, HttpRequest.BodyPublishers.noBody()).build();
                        var result = raw.send(request, HttpResponse.BodyHandlers.discarding());
                        assertThat(result.statusCode()).isEqualTo(201);
                        assertThat(result.headers().firstValue("X-API-Response-Source")).contains("upstream");
                        assertThat(result.headers().firstValue("X-API-Version")).contains("1");
                        assertThat(calls.subList(before, calls.size())).containsExactly("/orders/A+B");
                        var order = orders.getLast();
                        assertThat(order.target().toASCIIString()).isEqualTo("/orders/A%2BB");
                        assertThat(order.method()).isEqualTo(method);
                        assertThat(order.credentials()).isFalse();
                        assertThat(order.contentType()).isNull();
                        assertThat(order.body()).isEmpty();
                    }
                    assertThat(businessRows(16)).isEqualTo(published);
                }
                sessions = sessionRows();
            }
            recordArtifactEvidence(BASELINE, "PATH_DELETE", "V1-V15 bytes and rows retained, V16 failed between checks, "
                    + "rollback and retry, sessions and Key, incomplete PATH draft, archived source, four old methods, "
                    + "named GET and DELETE before and after restart, redacted packaged docs");
        } finally {
            upstream.stop(0);
        }
    }

    // 从运行中的 JAR 读取脱敏示例，核对具名请求、缺参错误和空响应。
    private void verifyInvocationDocs(HttpClient raw, int port, String secret) throws Exception {
        var response = get(raw, port, "/docs/", null);
        assertThat(response.statusCode()).isEqualTo(200);
        String html = response.body();
        assertThat(html.contains(secret) || java.util.regex.Pattern.compile("apk_[A-Za-z0-9_-]{43}").matcher(html).find())
                .as("Packaged documentation omits API credentials").isFalse();
        assertThat(html).doesNotContain("Unresolved directive", "include::", "{snippets}", "private%2fstock")
                .containsSubsequence("GET /api/invoke/", "/sku/A+B%20C/warehouse/%E4%B8%AD?sku=A+B%2B%252F HTTP/1.1",
                        "Authorization: Bearer REDACTED_API_KEY", "HTTP/1.1 200 OK", "X-API-Response-Source: upstream",
                        "GET /api/invoke/", "Authorization: Bearer REDACTED_API_KEY", "HTTP/1.1 422",
                        "X-API-Response-Source: platform", "INVOCATION_INPUT_INVALID", "path.sku", "REQUIRED", "PATH",
                        "DELETE /api/invoke/", "/sku/A-100 HTTP/1.1", "Authorization: Bearer REDACTED_API_KEY",
                        "HTTP/1.1 204 No Content", "X-API-Response-Source: upstream");
    }

    // 失败后逐表验证 DELETE 仍被 V15 约束拒绝，每次验证单独回滚。
    private void verifyDeleteStillRejected() throws Exception {
        try (var connection = database(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            for (String table : List.of("api_draft", "api_config_version")) {
                SQLException failure = assertThrows(SQLException.class, () ->
                        statement.executeUpdate("UPDATE " + table + " SET method='DELETE'"));
                assertThat(failure.getSQLState()).isEqualTo("23514");
                connection.rollback();
            }
        }
    }
}
