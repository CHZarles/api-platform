package platform.identity;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import com.sun.net.httpserver.HttpServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@Import(ApiUnpublicationTestFaults.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class ApiUnpublicationApiTests {
    private static final String PASSWORD = "unpublication-test-password";
    private static final String DRAFTS = "/api/admin/api-drafts/";
    private static final String APIS = "/api/admin/apis/";
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;

    // 每例保留引导管理员，只清除本类建立的 API 与 Key。
    @BeforeEach
    void clearApiFixtures() {
        jdbc.update("DELETE FROM api_key");
        jdbc.update("DELETE FROM api_unpublication");
        jdbc.update("DELETE FROM api_config_version");
        jdbc.update("DELETE FROM api_draft");
    }

    // 仅使用隔离库和该库的初始化管理员。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("bootstrap.admin.username", () -> "admin");
        registry.add("bootstrap.admin.password", () -> PASSWORD);
    }

    // D-A1：下架后另一位管理员可读到相同状态，来源快照完整保留。
    @Test
    void anotherAdministratorReadsUnpublishedStateAndOriginalVersion() throws Exception {
        try (var admin = new Browser(); var observer = new Browser()) {
            admin.login("admin");
            createAccount(admin, observer, true);
            var version = publish(admin, "http://127.0.0.1:18082", "/stock-a", true);
            String api = version.path("apiId").asText();
            String source = version.path("sourceDraftId").asText();
            var expected = mapper.createObjectNode().put("apiId", api).put("invocationPath", "/api/invoke/" + api)
                    .put("sourceDraftId", source).put("sourceRevision", 1).put("versionNumber", 1).put("status", "PUBLISHED");
            var before = admin.get(APIS + api);
            assertThat(json(before, 200)).isEqualTo(expected);
            var result = admin.write(APIS + api + "/unpublish", "POST", "");
            expected.put("status", "UNPUBLISHED");
            assertThat(json(result, 200)).isEqualTo(expected);
            var reread = observer.get(APIS + api);
            assertThat(json(reread, 200)).isEqualTo(expected);
            assertThat(json(observer.get(DRAFTS + source + "/publication"), 200)).isEqualTo(version);
            AuthDocumentation.documentDraft("api-unpublish", result, admin.session(), "", mapper);
            AuthDocumentation.documentDraft("admin-api-state", reread, observer.session(), "", mapper);
        }
    }

    // D-A2、D-A3、D-A6、D-A7、D-A9：隐藏只影响编号目标，重复命令和发布不恢复。
    @Test
    void unpublishingHidesCatalogAndInvocationWithoutChangingOtherApisOrHistory() throws Exception {
        var calls = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            calls.add(exchange.getRequestURI().getPath());
            byte[] bytes = "{\"ok\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        upstream.start();
        String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
        try (var admin = new Browser(); var observer = new Browser(); var owner = new Browser();
             var caller = HttpClient.newHttpClient()) {
            admin.login("admin");
            createAccount(admin, observer, true);
            String user = "owner-" + UUID.randomUUID();
            json(admin.write("/api/admin/users", "POST", mapper.createObjectNode().put("username", user)
                    .put("password", PASSWORD).toString()), 201);
            owner.login(user);
            var key = json(owner.write("/api/keys", "POST", mapper.createObjectNode()
                    .put("id", UUID.randomUUID().toString()).toString()), 201);
            String secret = key.path("secret").asText();
            var first = publish(admin, origin, "/stock-a", true);
            var other = publish(admin, origin, "/stock-b", false);
            String api = first.path("apiId").asText();
            String otherApi = other.path("apiId").asText();
            assertThat(json(owner.get("/api/catalog/" + api), 200).path("apiId").asText()).isEqualTo(api);
            assertThat(invoke(caller, api, secret).statusCode()).isEqualTo(200);
            assertThat(invoke(caller, otherApi, secret).statusCode()).isEqualTo(200);
            assertThat(calls).containsExactly("/stock-a", "/stock-b");
            assertProblem(admin.faultWrite(APIS + api + "/unpublish", "POST", "", "insert"), 503, "API_UNPUBLISH_FAILED");
            assertThat(json(admin.get(APIS + api), 200).get("status").asText()).isEqualTo("PUBLISHED");
            assertThat(json(owner.get("/api/catalog/" + api), 200).get("apiId").asText()).isEqualTo(api);
            assertThat(invoke(caller, api, secret).statusCode()).isEqualTo(200);
            assertThat(calls).containsExactly("/stock-a", "/stock-b", "/stock-a");

            var removed = admin.write(APIS + api + "/unpublish", "POST", "");
            assertThat(json(removed, 200).path("status").asText()).isEqualTo("UNPUBLISHED");
            var hiddenCatalog = owner.get("/api/catalog/" + api);
            assertProblem(hiddenCatalog, 404, "CATALOG_API_NOT_FOUND");
            var absentCatalog = owner.get("/api/catalog/" + UUID.randomUUID());
            assertProblem(absentCatalog, 404, "CATALOG_API_NOT_FOUND");
            assertThat(withoutRequestId(hiddenCatalog)).isEqualTo(withoutRequestId(absentCatalog));
            AuthDocumentation.documentCatalog("catalog-unpublished", hiddenCatalog, owner.session(), mapper);
            assertThat(json(owner.get("/api/catalog/" + otherApi), 200).path("apiId").asText()).isEqualTo(otherApi);
            var absentInvocation = invoke(caller, api, secret);
            assertProblem(absentInvocation, 404, "INVOCATION_API_NOT_FOUND");
            assertThat(absentInvocation.headers().firstValue("X-API-ID")).isEmpty();
            assertThat(absentInvocation.headers().firstValue("X-API-Version")).isEmpty();
            assertThat(absentInvocation.headers().firstValue("X-API-Response-Source").orElseThrow()).isEqualTo("platform");
            var unknownInvocation = invoke(caller, UUID.randomUUID().toString(), secret);
            assertProblem(unknownInvocation, 404, "INVOCATION_API_NOT_FOUND");
            assertThat(withoutRequestId(absentInvocation)).isEqualTo(withoutRequestId(unknownInvocation));
            InvocationDocumentation.documentText("invoke-unpublished", absentInvocation, secret);
            var available = invoke(caller, otherApi, secret);
            assertThat(available.statusCode()).isEqualTo(200);
            assertThat(available.headers().firstValue("X-API-ID").orElseThrow()).isEqualTo(otherApi);
            assertThat(available.headers().firstValue("X-API-Version").orElseThrow()).isEqualTo("1");
            assertThat(calls).containsExactly("/stock-a", "/stock-b", "/stock-a", "/stock-b");

            assertThat(json(admin.write(APIS + api + "/unpublish", "POST", ""), 200)).isEqualTo(json(removed, 200));
            assertThat(json(admin.write(DRAFTS + first.path("sourceDraftId").asText() + "/publication",
                    "POST", "{\"revision\":1}"), 200)).isEqualTo(first);
            assertThat(json(admin.write(DRAFTS + first.path("sourceDraftId").asText() + "/publication",
                    "POST", "{\"revision\":0}"), 200)).isEqualTo(first);
            assertThat(json(admin.get(APIS + api), 200).path("status").asText()).isEqualTo("UNPUBLISHED");
            assertThat(json(owner.get("/api/catalog"), 200).toString()).doesNotContain(api);
            String source = first.get("sourceDraftId").asText();
            assertProblem(admin.write(DRAFTS + source, "PUT", "{\"revision\":1,\"name\":\"修改\"}"), 409, "DRAFT_ALREADY_PUBLISHED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version WHERE source_draft_id=?", Integer.class,
                    UUID.fromString(source))).isEqualTo(1);
            assertProblem(owner.get("/api/catalog/" + api), 404, "CATALOG_API_NOT_FOUND");
            assertProblem(invoke(caller, api, secret), 404, "INVOCATION_API_NOT_FOUND");
            assertProblem(owner.faultGet("/api/catalog/" + api, "visibility-read"), 503, "CATALOG_READ_FAILED");
            assertProblem(caller.send(invocationRequest(api, secret, "visibility-read"), HttpResponse.BodyHandlers.ofString()),
                    503, "INVOCATION_READ_FAILED");
            assertThat(calls).containsExactly("/stock-a", "/stock-b", "/stock-a", "/stock-b");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_unpublication WHERE api_id=?", Integer.class,
                    UUID.fromString(api))).isEqualTo(1);
            HttpResponse<String> malformed = admin.get(APIS + api + "?extra=1");
            assertProblem(malformed, 400, "INVALID_REQUEST");
            assertProblem(admin.write(APIS + api + "/unpublish", "POST", "x"), 400, "INVALID_REQUEST");
            assertProblem(owner.get(APIS + api), 403, "ADMIN_REQUIRED");
        } finally {
            upstream.stop(0);
        }
    }

    // D-A8：确认回滚保留可见性，提交确认丢失只允许读取核对。
    @Test
    void rollbackAndUnknownCommitRequireReadingCurrentState() throws Exception {
        try (var admin = new Browser(); var observer = new Browser(); var ordinary = new Browser(); var anonymous = new Browser()) {
            admin.login("admin");
            createAccount(admin, observer, true);
            createAccount(admin, ordinary, false);
            String api = publish(admin, "http://127.0.0.1:18082", "/fault-stock", false).path("apiId").asText();
            assertProblem(anonymous.write(APIS + api + "/unpublish", "POST", ""), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(admin.writeWithoutCsrf(APIS + api + "/unpublish", "POST", ""), 403, "CSRF_TOKEN_INVALID");
            assertProblem(ordinary.write(APIS + api + "/unpublish", "POST", ""), 403, "ADMIN_REQUIRED");
            assertProblem(ordinary.get(APIS + api), 403, "ADMIN_REQUIRED");
            assertProblem(admin.write(APIS + "not-an-id/unpublish", "POST", ""), 400, "INVALID_REQUEST");
            var rolledBack = admin.faultWrite(APIS + api + "/unpublish", "POST", "", "insert");
            assertProblem(rolledBack, 503, "API_UNPUBLISH_FAILED");
            assertThat(json(admin.get(APIS + api), 200).path("status").asText()).isEqualTo("PUBLISHED");
            assertThat(json(observer.get("/api/catalog/" + api), 200).path("apiId").asText()).isEqualTo(api);

            var unknown = admin.faultWrite(APIS + api + "/unpublish", "POST", "", "commit");
            assertProblem(unknown, 503, "API_UNPUBLISH_OUTCOME_UNKNOWN");
            var readFailure = admin.faultGet(APIS + api, "read");
            assertProblem(readFailure, 503, "ADMIN_API_READ_FAILED");
            AuthDocumentation.documentDraft("admin-api-read-failed", readFailure, admin.session(), "", mapper);
            assertThat(json(admin.get(APIS + api), 200).path("status").asText()).isEqualTo("UNPUBLISHED");
            assertProblem(admin.get(APIS + api + "?extra=1"), 400, "INVALID_REQUEST");
            String missing = APIS + UUID.randomUUID();
            assertProblem(admin.get(missing), 404, "ADMIN_API_NOT_FOUND");
            assertProblem(admin.write(missing + "/unpublish", "POST", ""), 404, "ADMIN_API_NOT_FOUND");
            String draft = UUID.randomUUID().toString();
            var unpublished = mapper.createObjectNode().put("id", draft).put("name", "仅草稿");
            unpublished.set("inputFields", mapper.createArrayNode());
            json(admin.write("/api/admin/api-drafts", "POST", unpublished.toString()), 201);
            assertProblem(admin.get(APIS + draft), 404, "ADMIN_API_NOT_FOUND");
            assertProblem(admin.write(APIS + draft + "/unpublish", "POST", ""), 404, "ADMIN_API_NOT_FOUND");
            assertThat(json(admin.get("/api/admin/api-drafts/" + draft + "/publication"), 404)
                    .path("code").asText()).isEqualTo("DRAFT_NOT_PUBLISHED");
        }
    }

    // D-A8：提交后真实断开套接字，只通过 GET 核对状态。
    @Test
    void readsCommittedStateAfterLosingTheHttpReceipt() throws Exception {
        try (var admin = new Browser(); var socket = new java.net.Socket("localhost", port)) {
            admin.login("admin");
            String api = publish(admin, "http://127.0.0.1:18082", "/lost-receipt", false).get("apiId").asText();
            var gate = ApiUnpublicationTestFaults.pause();
            String command = "POST " + APIS + api + "/unpublish HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n"
                    + "Cookie: SESSION=" + admin.session() + "\r\nX-CSRF-TOKEN: " + admin.csrf()
                    + "\r\n" + ApiUnpublicationTestFaults.HEADER + ": lost-response\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(command.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            try {
                gate.waitUntilEntered();
                socket.close();
            } finally {
                gate.release();
            }
            assertThat(json(admin.get(APIS + api), 200).get("status").asText()).isEqualTo("UNPUBLISHED");
        }
    }

    // D-A4：在真实事务持锁点暂停，逐项验证下架与受理的两种先后。
    @Test
    void admissionAndUnpublishSerializeAtTheManagementLock() throws Exception {
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            calls.incrementAndGet();
            byte[] bytes = "{\"accepted\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        upstream.start();
        String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
        try (var admin = new Browser(); var owner = new Browser(); var caller = HttpClient.newHttpClient()) {
            admin.login("admin");
            String user = "admission-" + UUID.randomUUID();
            json(admin.write("/api/admin/users", "POST", mapper.createObjectNode().put("username", user)
                    .put("password", PASSWORD).toString()), 201);
            owner.login(user);
            var key = json(owner.write("/api/keys", "POST", mapper.createObjectNode()
                    .put("id", UUID.randomUUID().toString()).toString()), 201);
            String secret = key.path("secret").asText();

            String firstApi = publish(admin, origin, "/stock-first", false).path("apiId").asText();
            var downGate = ApiUnpublicationTestFaults.pause();
            var down = admin.client.sendAsync(admin.command(APIS + firstApi + "/unpublish", "POST", "")
                    .header(ApiUnpublicationTestFaults.HEADER, "pause-unpublish").build(), HttpResponse.BodyHandlers.ofString());
            downGate.waitUntilEntered();
            var waitingCall = caller.sendAsync(invocationRequest(firstApi, secret, null), HttpResponse.BodyHandlers.ofString());
            awaitLockWait(downGate);
            assertThat(calls.get()).isZero();
            downGate.release();
            assertThat(json(down.get(10, TimeUnit.SECONDS), 200).path("status").asText()).isEqualTo("UNPUBLISHED");
            assertProblem(waitingCall.get(10, TimeUnit.SECONDS), 404, "INVOCATION_API_NOT_FOUND");
            assertThat(calls.get()).isZero();

            String secondApi = publish(admin, origin, "/stock-second", false).path("apiId").asText();
            var admissionGate = ApiUnpublicationTestFaults.pause();
            var admitted = caller.sendAsync(invocationRequest(secondApi, secret, "pause-admission"), HttpResponse.BodyHandlers.ofString());
            admissionGate.waitUntilEntered();
            var waitingDown = admin.client.sendAsync(admin.command(APIS + secondApi + "/unpublish", "POST", "").build(),
                    HttpResponse.BodyHandlers.ofString());
            awaitLockWait(admissionGate);
            admissionGate.release();
            var accepted = admitted.get(10, TimeUnit.SECONDS);
            assertThat(accepted.statusCode()).isEqualTo(200);
            assertThat(accepted.body()).isEqualTo("{\"accepted\":true}");
            assertThat(accepted.headers().firstValue("X-API-ID").orElseThrow()).isEqualTo(secondApi);
            assertThat(accepted.headers().firstValue("X-API-Version").orElseThrow()).isEqualTo("1");
            assertThat(accepted.headers().firstValue("X-API-Response-Source").orElseThrow()).isEqualTo("upstream");
            assertThat(json(waitingDown.get(10, TimeUnit.SECONDS), 200).path("status").asText()).isEqualTo("UNPUBLISHED");
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            upstream.stop(0);
        }
    }

    // D-A5：上游已收到受理请求后暂停，管理下架不等待网络响应。
    @Test
    void unpublishCompletesWhileAnAdmittedUpstreamResponseIsPaused() throws Exception {
        var calls = new AtomicInteger();
        var upstreamEntered = new CountDownLatch(1);
        var releaseUpstream = new CountDownLatch(1);
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            calls.incrementAndGet();
            upstreamEntered.countDown();
            try {
                if (!releaseUpstream.await(10, TimeUnit.SECONDS)) throw new AssertionError("upstream response was not released");
                byte[] bytes = "{\"result\":\"completed\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(409, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException("upstream pause interrupted", failure);
            } finally {
                exchange.close();
            }
        });
        upstream.start();
        try (var admin = new Browser(); var owner = new Browser(); var caller = HttpClient.newHttpClient()) {
            admin.login("admin");
            String username = "paused-upstream-" + UUID.randomUUID();
            json(admin.write("/api/admin/users", "POST", mapper.createObjectNode().put("username", username)
                    .put("password", PASSWORD).toString()), 201);
            owner.login(username);
            String secret = json(owner.write("/api/keys", "POST", mapper.createObjectNode()
                    .put("id", UUID.randomUUID().toString()).toString()), 201).path("secret").asText();
            String api = publish(admin, "http://127.0.0.1:" + upstream.getAddress().getPort(), "/paused", false)
                    .path("apiId").asText();
            var pending = caller.sendAsync(invocationRequest(api, secret, null), HttpResponse.BodyHandlers.ofString());
            assertThat(upstreamEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(json(admin.write(APIS + api + "/unpublish", "POST", ""), 200).path("status").asText())
                    .isEqualTo("UNPUBLISHED");
            assertThat(json(admin.get(APIS + api), 200).path("status").asText()).isEqualTo("UNPUBLISHED");
            assertProblem(invoke(caller, api, secret), 404, "INVOCATION_API_NOT_FOUND");
            assertThat(calls.get()).isEqualTo(1);
            releaseUpstream.countDown();
            var completed = pending.get(10, TimeUnit.SECONDS);
            assertThat(completed.statusCode()).isEqualTo(409);
            assertThat(completed.body()).isEqualTo("{\"result\":\"completed\"}");
            assertThat(completed.headers().firstValue("X-API-ID").orElseThrow()).isEqualTo(api);
            assertThat(completed.headers().firstValue("X-API-Version").orElseThrow()).isEqualTo("1");
            assertThat(completed.headers().firstValue("X-API-Response-Source").orElseThrow()).isEqualTo("upstream");
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            releaseUpstream.countDown();
            upstream.stop(0);
        }
    }

    // D-A6：重复并发收敛到一行，锁前排队的旧管理员会话仍须失权拒绝。
    @Test
    void concurrentUnpublishIsIdempotentAndRechecksTheWaitingAdministrator() throws Exception {
        try (var admin = new Browser(); var secondAdmin = new Browser()) {
            admin.login("admin");
            String secondId = createAccount(admin, secondAdmin, true);
            String api = publish(admin, "http://127.0.0.1:18082", "/concurrent-stock", false).path("apiId").asText();
            var gate = ApiUnpublicationTestFaults.pause();
            var first = admin.client.sendAsync(admin.command(APIS + api + "/unpublish", "POST", "")
                    .header(ApiUnpublicationTestFaults.HEADER, "pause-unpublish").build(),
                    HttpResponse.BodyHandlers.ofString());
            gate.waitUntilEntered();
            var second = secondAdmin.client.sendAsync(secondAdmin.command(APIS + api + "/unpublish", "POST", "").build(),
                    HttpResponse.BodyHandlers.ofString());
            awaitLockWait(gate);
            assertThat(second.isDone()).isFalse();
            gate.release();
            var firstState = json(first.get(10, TimeUnit.SECONDS), 200);
            assertThat(firstState.path("status").asText()).isEqualTo("UNPUBLISHED");
            assertThat(json(second.get(10, TimeUnit.SECONDS), 200)).isEqualTo(firstState);
            assertThat(json(secondAdmin.get(APIS + api), 200)).isEqualTo(firstState);
            assertThat(json(secondAdmin.write(APIS + api + "/unpublish", "POST", ""), 200)).isEqualTo(firstState);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_unpublication WHERE api_id=?", Integer.class,
                    UUID.fromString(api))).isEqualTo(1);

            gate = ApiUnpublicationTestFaults.pause();
            var stale = secondAdmin.client.sendAsync(secondAdmin.command(APIS + api + "/unpublish", "POST", "")
                    .header(ApiUnpublicationTestFaults.HEADER, "pause-lock").build(), HttpResponse.BodyHandlers.ofString());
            gate.waitUntilEntered();
            json(admin.write("/api/admin/users/" + secondId + "/role", "PUT", "{\"role\":\"USER\"}"), 200);
            gate.release();
            assertProblem(stale.get(10, TimeUnit.SECONDS), 401, "AUTHENTICATION_REQUIRED");
            assertThat(json(admin.get(APIS + api), 200).path("status").asText()).isEqualTo("UNPUBLISHED");
        }
    }

    // D-A2：下架在分页筛选前生效，游标仍从可见结果末项继续。
    @Test
    void catalogPaginationCountsOnlyVisibleApisAfterUnpublish() throws Exception {
        try (var admin = new Browser(); var ordinary = new Browser()) {
            admin.login("admin");
            String username = "page-reader-" + UUID.randomUUID();
            json(admin.write("/api/admin/users", "POST", mapper.createObjectNode().put("username", username)
                    .put("password", PASSWORD).toString()), 201);
            ordinary.login(username);
            var apiIds = new java.util.ArrayList<String>();
            for (int index = 0; index < 52; index++) {
                apiIds.add(publish(admin, "http://127.0.0.1:18082", "/page-" + index, false).path("apiId").asText());
            }
            apiIds.sort(String::compareTo);
            var firstPage = json(ordinary.get("/api/catalog"), 200);
            assertThat(firstPage.path("items").size()).isEqualTo(50);
            assertThat(firstPage.path("nextAfter").asText()).isEqualTo(apiIds.get(49));
            String removedApi = apiIds.get(0);
            json(admin.write(APIS + removedApi + "/unpublish", "POST", ""), 200);
            var visibleFirst = json(ordinary.get("/api/catalog"), 200);
            assertThat(visibleFirst.path("items").size()).isEqualTo(50);
            assertThat(visibleFirst.path("nextAfter").asText()).isEqualTo(visibleFirst.path("items").get(49).path("apiId").asText());
            assertThat(visibleFirst.toString()).doesNotContain(removedApi);
            var secondPage = json(ordinary.get("/api/catalog?after=" + visibleFirst.path("nextAfter").asText()), 200);
            assertThat(secondPage.path("items").size()).isEqualTo(1);
            assertThat(secondPage.path("items").get(0).path("apiId").asText()).isEqualTo(apiIds.get(51));
            assertThat(secondPage.path("nextAfter").isNull()).isTrue();
        }
    }

    // D-A7：角色撤销、禁用和强制改密后，旧资格均不能提交下架。
    @Test
    void oldOrRestrictedAdministratorIdentitiesCannotUnpublish() throws Exception {
        try (var admin = new Browser(); var demoted = new Browser(); var disabled = new Browser(); var restricted = new Browser()) {
            admin.login("admin");
            String demotedId = createAccount(admin, demoted, true);
            String disabledId = createAccount(admin, disabled, true);
            String username = "pending-change-" + UUID.randomUUID();
            var account = json(admin.write("/api/admin/users", "POST", mapper.createObjectNode().put("username", username)
                    .put("password", PASSWORD).toString()), 201);
            String restrictedId = account.path("id").asText();
            json(admin.write("/api/admin/users/" + restrictedId + "/role", "PUT", "{\"role\":\"ADMIN\"}"), 200);
            assertThat(admin.write("/api/admin/users/" + restrictedId + "/reset-password", "POST",
                    "{\"temporaryPassword\":\"unpublish-temporary-password\"}").statusCode()).isEqualTo(204);
            restricted.login(username, "unpublish-temporary-password");
            String api = publish(admin, "http://127.0.0.1:18082", "/restricted-stock", false).path("apiId").asText();
            String path = APIS + api + "/unpublish";
            var form = request(path).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("_csrf=" + admin.csrf())).build();
            assertProblem(admin.client.send(form, HttpResponse.BodyHandlers.ofString()), 403, "CSRF_TOKEN_INVALID");
            var invalidBody = request(path).header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", admin.csrf()).POST(HttpRequest.BodyPublishers.ofString("x=1")).build();
            assertProblem(admin.client.send(invalidBody, HttpResponse.BodyHandlers.ofString()), 400, "INVALID_REQUEST");
            var oldDemotedCommand = demoted.command(path, "POST", "").build();
            var oldDisabledCommand = disabled.command(path, "POST", "").build();
            json(admin.write("/api/admin/users/" + demotedId + "/role", "PUT", "{\"role\":\"USER\"}"), 200);
            json(admin.write("/api/admin/users/" + disabledId + "/enabled", "PUT", "{\"enabled\":false}"), 200);
            assertProblem(demoted.client.send(oldDemotedCommand, HttpResponse.BodyHandlers.ofString()), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(disabled.client.send(oldDisabledCommand, HttpResponse.BodyHandlers.ofString()), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(restricted.write(path, "POST", ""), 403, "PASSWORD_CHANGE_REQUIRED");
            assertThat(json(admin.get(APIS + api), 200).path("status").asText()).isEqualTo("PUBLISHED");
        }
    }

    // 只观测 PostgreSQL 报告的真实锁等待，不以线程延迟推断交错。
    private void awaitLockWait(ApiUnpublicationTestFaults.Gate gate) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbc.queryForObject("SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a ON a.pid=l.pid "
                    + "WHERE l.locktype='advisory' AND l.classid=348345::oid AND l.objid=1::oid AND NOT l.granted "
                    + "AND ? = ANY(pg_blocking_pids(a.pid)) AND a.query LIKE '%pg_advisory_xact_lock%'", Integer.class, gate.holderPid);
            if (waiting != null && waiting > 0) return;
            Thread.sleep(20);
        }
        throw new AssertionError("no PostgreSQL transaction lock wait was observed");
    }

    // 可选标记只控制当前受理事务。
    private HttpRequest invocationRequest(String api, String secret, String fault) {
        var builder = request("/api/invoke/" + api + "?sku=A1").header("Authorization", "Bearer " + secret)
                .header("Accept", "application/json");
        if (fault != null) builder.header(ApiUnpublicationTestFaults.HEADER, fault);
        return builder.GET().build();
    }

    // 持有效 Key 请求真实受理边界，固定查询字段按接口契约编码。
    private HttpResponse<String> invoke(HttpClient client, String api, String secret) throws Exception {
        return client.send(request("/api/invoke/" + api + "?sku=A1").header("Authorization", "Bearer " + secret)
                .header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    // 错误结构断言固定公开码，不依赖服务端错误文案。
    private void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(mapper.readTree(response.body()).path("code").asText()).isEqualTo(code);
    }

    // 比较用户可见错误的所有稳定字段，仅移除每次独立生成的请求号。
    private JsonNode withoutRequestId(HttpResponse<String> response) {
        var body = (tools.jackson.databind.node.ObjectNode) mapper.readTree(response.body());
        assertThat(body.get("request_id").asText()).isEqualTo(response.headers().firstValue("X-Request-ID").orElseThrow());
        body.remove("request_id");
        return body;
    }

    // 通过管理接口创建账号，按用例要求赋予角色并建立独立会话。
    private String createAccount(Browser admin, Browser browser, boolean administrator) throws Exception {
        String name = "stock-" + UUID.randomUUID();
        var account = json(admin.write("/api/admin/users", "POST", mapper.createObjectNode().put("username", name)
                .put("password", PASSWORD).toString()), 201);
        String id = account.path("id").asText();
        if (administrator) json(admin.write("/api/admin/users/" + id + "/role", "PUT", "{\"role\":\"ADMIN\"}"), 200);
        browser.login(name);
        return id;
    }

    // 保存同名配置，可在首次发布前保存一次以取得修订 1。
    private JsonNode publish(Browser admin, String origin, String path, boolean revise) throws Exception {
        String id = UUID.randomUUID().toString();
        var draft = mapper.createObjectNode().put("id", id).put("name", "库存查询").put("method", "GET")
                .put("upstreamBaseUrl", origin).put("upstreamPath", path).put("upstreamAuth", "NONE").put("timeoutSeconds", 30);
        draft.set("inputFields", mapper.readTree("[{\"name\":\"sku\",\"location\":\"QUERY\",\"type\":\"STRING\",\"required\":true}]"));
        json(admin.write("/api/admin/api-drafts", "POST", draft.toString()), 201);
        if (revise) {
            draft.remove("id");
            draft.put("revision", 0).put("description", "按商品查询库存");
            json(admin.write(DRAFTS + id, "PUT", draft.toString()), 200);
        }
        return json(admin.write(DRAFTS + id + "/publication", "POST", "{\"revision\":" + (revise ? 1 : 0) + "}"), 200);
    }

    // 状态码及公共头通过后才解析 JSON，故障诊断不记录凭证正文。
    private JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as("%s %s", response.request().method(), response.uri().getPath()).isEqualTo(status);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotBlank();
        return mapper.readTree(response.body());
    }

    // 所有 HTTP 请求仅发往本例的随机端口。
    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(20));
    }

    private class Browser implements AutoCloseable {
        final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        // 独立 Cookie 核对当前服务端状态。
        HttpResponse<String> get(String path) throws Exception {
            return client.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        // 每次写入配对当前会话的 CSRF。
        String csrf() throws Exception { return json(get("/api/auth/csrf"), 200).path("token").asText(); }

        // 仅供文档生成器检查 Cookie 已脱敏。
        String session() { return cookies.getCookieStore().getCookies().getFirst().getValue(); }

        // 使用本例账号密码建立管理或普通用户会话。
        void login(String name) throws Exception {
            login(name, PASSWORD);
        }

        // 临时密码登录后，用同一受限会话验证管理路由。
        void login(String name, String password) throws Exception {
            json(client.send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString("username=" + name
                            + "&password=" + password)).build(), HttpResponse.BodyHandlers.ofString()), 200);
        }

        // 配置写入使用 JSON，空命令可省略媒体类型。
        HttpRequest.Builder command(String path, String method, String body) throws Exception {
            var builder = request(path).header("X-CSRF-TOKEN", csrf());
            if (!body.isEmpty()) builder.header("Content-Type", "application/json");
            return builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        }

        // 返回同一次交互，供断言及文档共用。
        HttpResponse<String> write(String path, String method, String body) throws Exception {
            return client.send(command(path, method, body).build(), HttpResponse.BodyHandlers.ofString());
        }

        // 在当前匿名或已登录会话下发送未带 CSRF 的写命令。
        HttpResponse<String> writeWithoutCsrf(String path, String method, String body) throws Exception {
            return client.send(request(path).method(method, HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        // 故障标记只用于当前真实 HTTP 请求，不修改数据库准备数据。
        HttpResponse<String> faultWrite(String path, String method, String body, String fault) throws Exception {
            return client.send(command(path, method, body).header(ApiUnpublicationTestFaults.HEADER, fault).build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        // 故障标记只影响当前状态读取。
        HttpResponse<String> faultGet(String path, String fault) throws Exception {
            return client.send(request(path).header(ApiUnpublicationTestFaults.HEADER, fault).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        // 释放会话客户端资源。
        @Override public void close() { client.close(); }
    }
}
