package platform.identity;

import java.net.http.HttpClient;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Testcontainers
class ApiPutPatchInvocationPackagedIT extends PackagedInvocationTestSupport {
    private static final String BASELINE = "709bce9da01c3c1d72372143499749f12684cbfc";

    // 将 V14 构建、故障恢复及重启证据与其他升级测试隔离。
    ApiPutPatchInvocationPackagedIT() {
        super("put-patch-invocation-package-fixture");
    }

    // 旧进程写入和调用 GET、POST，停机后中断 V15，再用同一数据库升级和重启。
    @Test
    @Timeout(value = 12, unit = TimeUnit.MINUTES)
    void putAndPatchSurviveFailedMigrationUpgradeAndRestartFromV14() throws Exception {
        var oldJar = buildBaseline(BASELINE, "v14");
        verifyHistoricalMigrationBytes(oldJar, 14);
        var calls = new CopyOnWriteArrayList<String>();
        var orders = new CopyOnWriteArrayList<OrderRequest>();
        var upstream = startUpstream(calls);
        try (var admin = browser(); var user = browser(); var raw = HttpClient.newHttpClient()) {
            observeOrders(upstream, calls, orders);
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            Legacy legacy;
            Publication post;
            String secret;
            try (var old = launch(oldJar, "v14", false)) {
                int port = old.port();
                secret = createIdentity(admin, user, port);
                legacy = createLegacy(admin, user, port, origin);
                post = publish(admin, user, port, orderContent(origin, "POST"));
                assertInvocation(raw, port, legacy.online().catalog(), secret, 1, "/online", calls);
                verifyBody(admin, user, raw, port, post, secret, calls, orders);
                verifyMigration(14);
                assertThat(number("SELECT max(version::int) FROM flyway_schema_history WHERE success")).isEqualTo(14);
            }
            String adminCookie = cookie(admin);
            String userCookie = cookie(user);
            var original = legacyBusinessRows(14);
            var sessions = sessionRows();
            verifyRollback(15);
            verifyOldConstraints();
            assertThat(legacyBusinessRows(14)).isEqualTo(original);
            assertThat(sessionRows()).isEqualTo(sessions);

            Publication put;
            Publication patch;
            Map<String, String> published;
            try (var app = launch(CURRENT_JAR, "v15-upgrade", false)) {
                verifyMigration(15);
                assertNoUpstreamTokens();
                assertThat(legacyBusinessRows(14)).isEqualTo(original);
                assertThat(sessionRows()).isEqualTo(sessions);
                verifyMethodConstraints();
                int port = app.port();
                verifyLegacy(admin, user, raw, port, legacy, adminCookie, userCookie, secret, calls);
                verifyBody(admin, user, raw, port, post, secret, calls, orders);
                put = publish(admin, user, port, orderContent(origin, "PUT"));
                patch = publish(admin, user, port, orderContent(origin, "PATCH"));
                published = businessRows(15);
                verifyBody(admin, user, raw, port, put, secret, calls, orders);
                verifyBody(admin, user, raw, port, patch, secret, calls, orders);
                assertThat(businessRows(15)).isEqualTo(published);
            }
            var upgradedSessions = sessionRows();
            try (var restarted = launch(CURRENT_JAR, "v15-restart", false)) {
                verifyMigration(15);
                assertNoUpstreamTokens();
                assertThat(businessRows(15)).isEqualTo(published);
                assertThat(sessionRows()).isEqualTo(upgradedSessions);
                assertThat(legacyRows(put, patch)).isEqualTo(original);
                int port = restarted.port();
                verifyLegacy(admin, user, raw, port, legacy, adminCookie, userCookie, secret, calls);
                for (var publication : List.of(post, put, patch))
                    verifyBody(admin, user, raw, port, publication, secret, calls, orders);
                assertThat(orders).extracting(OrderRequest::method)
                        .containsExactly("POST", "POST", "PUT", "PATCH", "POST", "PUT", "PATCH");
                assertThat(businessRows(15)).isEqualTo(published);
                var docs = get(raw, port, "/docs/", null);
                assertThat(docs.statusCode()).isEqualTo(200);
                for (String method : List.of("POST", "PUT", "PATCH"))
                    assertThat(docs.body()).containsSubsequence(method + " /api/invoke/", "Bearer REDACTED_API_KEY",
                            "上海-A100", "HTTP/1.1 201 Created", "X-API-Response-Source: upstream", "订单-2026");
                assertThat(docs.body().contains(secret)).isFalse();
            }
            recordArtifactEvidence(BASELINE, "PUT_PATCH_INVOCATION", "V1-V14 migration bytes and business rows retained, "
                    + "V15 rollback between constraints and retry, original sessions and Key, archived source, "
                    + "GET POST PUT PATCH before and after restart, packaged docs");
        } finally {
            upstream.stop(0);
        }
    }

    // 回滚后两张表都必须继续拒绝新方法，分别回滚每次探测。
    private void verifyOldConstraints() throws Exception {
        try (var connection = database(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            for (String table : List.of("api_draft", "api_config_version")) {
                for (String method : List.of("PUT", "PATCH")) {
                    SQLException rejected = assertThrows(SQLException.class, () ->
                            statement.executeUpdate("UPDATE " + table + " SET method='" + method + "'"));
                    assertThat(rejected.getSQLState()).isEqualTo("23514");
                    connection.rollback();
                }
            }
        }
    }

    // 仅排除升级后两个新来源和对应 API，旧行及旧迁移历史逐表核对。
    private Map<String, String> legacyRows(Publication put, Publication patch) throws Exception {
        var retained = legacyBusinessRows(14);
        for (String table : List.of("api_draft", "platform_api", "api_config_version")) {
            boolean draft = table.equals("api_draft");
            String field = draft ? "sourceDraftId" : "apiId";
            String column = draft ? "id" : "api_id";
            UUID first = UUID.fromString(put.receipt().get(field).asText());
            UUID second = UUID.fromString(patch.receipt().get(field).asText());
            retained.put(table, legacyFingerprint(table, 14, " WHERE " + column
                    + " NOT IN ('" + first + "','" + second + "')"));
        }
        return retained;
    }
}
