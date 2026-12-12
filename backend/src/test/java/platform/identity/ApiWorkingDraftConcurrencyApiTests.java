package platform.identity;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@Import(AccountStatusTestFaults.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"identity.session.secure-cookie=false", "api.publication.republish-enabled=true"})
class ApiWorkingDraftConcurrencyApiTests extends WorkingDraftHttpTestSupport {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @Autowired AuthApiTests.MutableClock clock;

    // 每组并发请求使用本测试类独立的 PostgreSQL。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) { database(registry, postgres); }

    // 期限与同步点在各用例之间完全独立。
    @BeforeEach
    void resetConcurrency() { clock.setInstant(AuthApiTests.TEST_NOW); ApiWorkingDraftTestFaults.reset(); }

    // 无论断言在哪一步失败，都释放数据库事务与应用时钟。
    @AfterEach
    void releaseGate() {
        if (ApiWorkingDraftTestFaults.gate != null) ApiWorkingDraftTestFaults.gate.release();
        clock.setInstant(AuthApiTests.TEST_NOW);
    }

    // L-A3：不同管理员真实争用管理锁，两个编号也只能形成一个共享来源。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void overlappingCreatesCoalesceAndReturnTheActualSource(boolean sameId) throws Exception {
        try (var first = new Browser(); var second = new Browser()) {
            first.login("admin"); createAccount(first, second, true);
            var api = initialApi(first, completeContent());
            String id = UUID.randomUUID().toString();
            String competing = sameId ? id : UUID.randomUUID().toString();
            String collection = APIS + api.apiId() + "/working-drafts";
            var firstRequest = command(first, collection, "POST", createCommand(id, 1));
            var secondRequest = command(second, collection, "POST", createCommand(competing, 1));
            var pair = ordered(first, firstRequest, second, secondRequest, "hold-lock");
            JsonNode inserted = json(pair.first(), 201);
            assertThat(json(pair.second(), 200)).isEqualTo(inserted);
            assertThat(pair.first().headers().firstValue("Location").orElseThrow()).isEqualTo(sourcePath(api.apiId(), id));
            assertThat(pair.second().headers().firstValue("Location").orElseThrow()).isEqualTo(sourcePath(api.apiId(), id));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_working_draft", Long.class)).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft", Long.class)).isEqualTo(2L);
            if (!sameId) problem(second.get(sourcePath(api.apiId(), competing)), 404, "WORKING_DRAFT_NOT_FOUND");
        }
    }

    // L-A4：同修订的两个整体保存只接受先取得锁的一份，字段不会混合。
    @Test
    void overlappingSavesAcceptExactlyOneWholeConfiguration() throws Exception {
        try (var first = new Browser(); var second = new Browser()) {
            first.login("admin"); createAccount(first, second, true);
            var api = initialApi(first, completeContent());
            String id = create(first, api.apiId());
            String path = sourcePath(api.apiId(), id);
            var winning = completeContent().put("name", "先保存").put("description", "第一份").put("upstreamPath", "/first");
            var losing = mapper.createObjectNode().put("name", "后保存").put("timeoutSeconds", 7);
            var pair = ordered(first, command(first, path, "PUT", saveCommand(0, winning)), second,
                    command(second, path, "PUT", saveCommand(0, losing)), "hold-lock");
            assertSource(json(pair.first(), 200), api.apiId(), id, 1, 1, "EDITABLE", winning);
            problem(pair.second(), 409, "DRAFT_REVISION_CONFLICT");
            assertSource(json(second.get(path), 200), api.apiId(), id, 1, 1, "EDITABLE", winning);
            assertThat(json(first.get(APIS + api.apiId()), 200).path("versionNumber").intValue()).isEqualTo(1);
        }
    }

    // L-A4、L-A8：保存先发生则旧修订发布冲突，发布先发生则来源冻结优先于修订。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void saveAndPublicationHonorActualLockOrder(boolean publishFirst) throws Exception {
        try (var first = new Browser(); var second = new Browser()) {
            first.login("admin"); second.login("admin");
            var api = initialApi(first, completeContent());
            String id = create(first, api.apiId());
            String path = sourcePath(api.apiId(), id);
            var save = command(publishFirst ? second : first, path, "PUT", saveCommand(0, completeContent().put("name", "更新内容")));
            var publish = command(publishFirst ? first : second, path + "/publication", "POST", "{\"revision\":0}");
            var pair = ordered(first, publishFirst ? publish : save, second, publishFirst ? save : publish, "hold-lock");
            json(pair.first(), 200);
            problem(pair.second(), 409, publishFirst ? "DRAFT_ALREADY_PUBLISHED" : "DRAFT_REVISION_CONFLICT");
            JsonNode source = json(first.get(path), 200);
            assertThat(source.path("state").asText()).isEqualTo(publishFirst ? "FROZEN" : "EDITABLE");
            assertThat(source.path("revision").intValue()).isEqualTo(publishFirst ? 0 : 1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(publishFirst ? 2L : 1L);
        }
    }

    // L-A8：同一来源的两个发布均返回同一历史版本，只释放一次活动槽。
    @Test
    void overlappingPublicationsCreateOnlyOneImmutableVersion() throws Exception {
        try (var first = new Browser(); var second = new Browser()) {
            first.login("admin"); createAccount(first, second, true);
            var api = initialApi(first, completeContent());
            String id = create(first, api.apiId());
            String path = sourcePath(api.apiId(), id) + "/publication";
            var pair = ordered(first, command(first, path, "POST", "{\"revision\":0}"), second,
                    command(second, path, "POST", "{\"revision\":0}"), "hold-lock");
            JsonNode published = json(pair.first(), 200);
            assertThat(json(pair.second(), 200)).isEqualTo(published);
            assertThat(published.path("versionNumber").intValue()).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(2L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_working_draft", Long.class)).isZero();
        }
    }

    // L-A3：发布在竞争创建之前提交时，旧基准必须冲突而不能静默开启下一轮。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void createAndPublicationDoNotSilentlyChangeTheRequestedBase(boolean publishFirst) throws Exception {
        try (var first = new Browser(); var second = new Browser()) {
            first.login("admin"); second.login("admin");
            var api = initialApi(first, completeContent());
            String id = create(first, api.apiId());
            String unused = UUID.randomUUID().toString();
            var create = command(publishFirst ? second : first, APIS + api.apiId() + "/working-drafts", "POST", createCommand(unused, 1));
            var publish = command(publishFirst ? first : second, sourcePath(api.apiId(), id) + "/publication", "POST", "{\"revision\":0}");
            var pair = ordered(first, publishFirst ? publish : create, second, publishFirst ? create : publish, "hold-lock");
            JsonNode firstBody = json(pair.first(), 200);
            if (publishFirst) problem(pair.second(), 409, "WORKING_DRAFT_BASE_CONFLICT");
            else {
                assertThat(firstBody.path("id").asText()).isEqualTo(id);
                assertThat(json(pair.second(), 200).path("versionNumber").intValue()).isEqualTo(2);
            }
            problem(first.get(sourcePath(api.apiId(), unused)), 404, "WORKING_DRAFT_NOT_FOUND");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft", Long.class)).isEqualTo(2L);
        }
    }

    // L-A10：下架先提交拒绝新版本；发布先提交时下架回执必须带新的当前来源。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unpublishAndPublicationUseOneManagementLock(boolean publishFirst) throws Exception {
        try (var first = new Browser(); var second = new Browser()) {
            first.login("admin"); second.login("admin");
            var api = initialApi(first, completeContent());
            String id = create(first, api.apiId());
            var publish = command(publishFirst ? first : second, sourcePath(api.apiId(), id) + "/publication", "POST", "{\"revision\":0}");
            var unpublish = command(publishFirst ? second : first, APIS + api.apiId() + "/unpublish", "POST", "");
            var pair = ordered(first, publishFirst ? publish : unpublish, second, publishFirst ? unpublish : publish, "hold-lock");
            json(pair.first(), 200);
            if (publishFirst) {
                JsonNode down = json(pair.second(), 200);
                assertThat(down.path("sourceDraftId").asText()).isEqualTo(id);
                assertThat(down.path("versionNumber").intValue()).isEqualTo(2);
            } else problem(pair.second(), 409, "API_NOT_PUBLISHED");
            assertThat(json(first.get(APIS + api.apiId()), 200).path("status").asText()).isEqualTo("UNPUBLISHED");
            problem(first.get("/api/catalog/" + api.apiId()), 404, "CATALOG_API_NOT_FOUND");
        }
    }

    // 三种命令分别覆盖撤权、禁用、重置密码与等待期限到达。
    static Stream<Arguments> authorityChanges() {
        return Stream.of("create", "update", "publish").flatMap(operation ->
                Stream.of("role", "enabled", "reset-password", "expiry").map(change -> Arguments.of(operation, change)));
    }

    // L-A12：HTTP 身份先通过，真实数据库等待结束后必须按新的资格拒绝写入。
    @ParameterizedTest
    @MethodSource("authorityChanges")
    void queuedCommandsRecheckAuthorityAndExpiry(String operation, String change) throws Exception {
        try (var control = new Browser(); var actor = new Browser()) {
            control.login("admin");
            String user = createAccount(control, actor, true);
            var api = initialApi(control, completeContent());
            String id = operation.equals("create") ? UUID.randomUUID().toString() : create(control, api.apiId());
            String path = operation.equals("create") ? APIS + api.apiId() + "/working-drafts"
                    : sourcePath(api.apiId(), id) + (operation.equals("publish") ? "/publication" : "");
            String body = operation.equals("create") ? createCommand(id, 1)
                    : operation.equals("update") ? saveCommand(0, completeContent().put("name", "不能写入")) : "{\"revision\":0}";
            var request = command(actor, path, operation.equals("update") ? "PUT" : "POST", body).build();
            HttpResponse<String> denied;
            if (change.equals("expiry")) {
                try (var blocker = jdbc.getDataSource().getConnection()) {
                    blocker.setAutoCommit(false);
                    try (var statement = blocker.createStatement()) {
                        statement.execute("SELECT pg_advisory_xact_lock(348345, 1)");
                        int pid;
                        try (var result = statement.executeQuery("SELECT pg_backend_pid()")) { result.next(); pid = result.getInt(1); }
                        var pending = actor.client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                        try {
                            awaitLockWait(pid);
                            clock.setInstant(AuthApiTests.TEST_NOW.plus(Duration.ofHours(12)));
                        } finally { blocker.rollback(); }
                        denied = pending.get(10, TimeUnit.SECONDS);
                    }
                }
                problem(denied, 401, "SESSION_EXPIRED");
                clock.setInstant(AuthApiTests.TEST_NOW);
            } else {
                String mutation = switch (change) {
                    case "role" -> "{\"role\":\"USER\"}";
                    case "enabled" -> "{\"enabled\":false}";
                    default -> "{\"temporaryPassword\":\"working-draft-temporary-password\"}";
                };
                var gate = ApiWorkingDraftTestFaults.pause();
                var revoke = control.client.sendAsync(command(control, "/api/admin/users/" + user + "/" + change,
                        change.equals("reset-password") ? "POST" : "PUT", mutation)
                        .header(ApiWorkingDraftTestFaults.HEADER, "pause:AUTHORITY_UPDATE").build(), HttpResponse.BodyHandlers.ofString());
                CompletableFuture<HttpResponse<String>> pending;
                try {
                    gate.awaitEntered();
                    pending = actor.client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                    awaitLockWait(gate.holderPid);
                } finally { gate.release(); }
                assertThat(revoke.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(change.equals("reset-password") ? 204 : 200);
                assertThat(ApiWorkingDraftTestFaults.hits("pause:AUTHORITY_UPDATE")).isEqualTo(1);
                denied = pending.get(10, TimeUnit.SECONDS);
                problem(denied, 401, "AUTHENTICATION_REQUIRED");
            }
            if (operation.equals("create")) problem(control.get(sourcePath(api.apiId(), id)), 404, "WORKING_DRAFT_NOT_FOUND");
            else assertSource(json(control.get(sourcePath(api.apiId(), id)), 200), api.apiId(), id, 1, 0, "EDITABLE", api.raw());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(1L);
        }
    }

    // L-A9：受理和发布的两种锁顺序都绑定一个不可变版本，不在响应时重新选版本。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void invocationAndPublicationBindTheVersionAtAdmission(boolean publishFirst) throws Exception {
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            calls.incrementAndGet();
            byte[] bytes = ("{\"path\":\"" + exchange.getRequestURI().getPath() + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        upstream.start();
        try (var admin = new Browser(); var owner = new Browser(); var caller = HttpClient.newHttpClient()) {
            admin.login("admin"); createAccount(admin, owner, false);
            String secret = json(owner.write("/api/keys", "POST", "{\"id\":\"" + UUID.randomUUID() + "\"}"), 201).path("secret").asText();
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            var api = initialApi(admin, completeContent().put("upstreamBaseUrl", origin).put("upstreamPath", "/v1"));
            String id = create(admin, api.apiId());
            json(admin.write(sourcePath(api.apiId(), id), "PUT", saveCommand(0,
                    completeContent().put("upstreamBaseUrl", origin).put("upstreamPath", "/v2"))), 200);
            var publication = command(admin, sourcePath(api.apiId(), id) + "/publication", "POST", "{\"revision\":1}");
            var invocation = invocation(api.apiId(), secret);
            var gate = ApiWorkingDraftTestFaults.pause();
            CompletableFuture<HttpResponse<String>> published;
            CompletableFuture<HttpResponse<String>> called;
            try {
                if (publishFirst) {
                    published = admin.client.sendAsync(publication.header(ApiWorkingDraftTestFaults.HEADER, "pause:POINTER_UPDATE").build(), HttpResponse.BodyHandlers.ofString());
                    gate.awaitEntered();
                    called = caller.sendAsync(invocation.build(), HttpResponse.BodyHandlers.ofString());
                } else {
                    called = caller.sendAsync(invocation.header(ApiWorkingDraftTestFaults.HEADER, "pause-admission").build(), HttpResponse.BodyHandlers.ofString());
                    gate.awaitEntered();
                    published = admin.client.sendAsync(publication.build(), HttpResponse.BodyHandlers.ofString());
                }
                awaitLockWait(gate.holderPid);
                assertThat(calls.get()).isZero();
            } finally { gate.release(); }
            json(published.get(10, TimeUnit.SECONDS), 200);
            assertInvocation(called.get(10, TimeUnit.SECONDS), api.apiId(), publishFirst ? 2 : 1, 200,
                    "{\"path\":\"/v" + (publishFirst ? 2 : 1) + "\"}");
            assertInvocation(caller.send(invocation(api.apiId(), secret).build(), HttpResponse.BodyHandlers.ofString()),
                    api.apiId(), 2, 200, "{\"path\":\"/v2\"}");
            assertThat(calls.get()).isEqualTo(2);
        } finally { upstream.stop(0); }
    }

    // L-A9：旧上游尚未响应时发布可完成，新受理使用新目标，旧错误响应仍报告版本 1。
    @Test
    void newPublicationDoesNotWaitForAnAdmittedOldUpstreamResponse() throws Exception {
        var oldEntered = new CountDownLatch(1);
        var releaseOld = new CountDownLatch(1);
        var oldCalls = new AtomicInteger();
        var newCalls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var upstreamThreads = Executors.newVirtualThreadPerTaskExecutor()) {
            upstream.setExecutor(upstreamThreads);
            upstream.createContext("/v1", exchange -> {
                oldCalls.incrementAndGet(); oldEntered.countDown();
                try {
                    if (!releaseOld.await(15, TimeUnit.SECONDS)) throw new AssertionError("old upstream not released");
                    byte[] bytes = "{\"version\":1}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(409, bytes.length); exchange.getResponseBody().write(bytes);
                } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
                finally { exchange.close(); }
            });
            upstream.createContext("/v2", exchange -> {
                newCalls.incrementAndGet();
                byte[] bytes = "{\"version\":2}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
            });
            upstream.start();
            try (var admin = new Browser(); var owner = new Browser(); var caller = HttpClient.newHttpClient()) {
                admin.login("admin"); createAccount(admin, owner, false);
                String secret = json(owner.write("/api/keys", "POST", "{\"id\":\"" + UUID.randomUUID() + "\"}"), 201).path("secret").asText();
                String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
                var api = initialApi(admin, completeContent().put("upstreamBaseUrl", origin).put("upstreamPath", "/v1"));
                String id = create(admin, api.apiId());
                json(admin.write(sourcePath(api.apiId(), id), "PUT", saveCommand(0,
                        completeContent().put("upstreamBaseUrl", origin).put("upstreamPath", "/v2"))), 200);
                var old = caller.sendAsync(invocation(api.apiId(), secret).build(), HttpResponse.BodyHandlers.ofString());
                assertThat(oldEntered.await(5, TimeUnit.SECONDS)).isTrue();
                json(admin.write(sourcePath(api.apiId(), id) + "/publication", "POST", "{\"revision\":1}"), 200);
                assertThat(old.isDone()).isFalse();
                assertInvocation(caller.send(invocation(api.apiId(), secret).build(), HttpResponse.BodyHandlers.ofString()),
                        api.apiId(), 2, 200, "{\"version\":2}");
                releaseOld.countDown();
                assertInvocation(old.get(10, TimeUnit.SECONDS), api.apiId(), 1, 409, "{\"version\":1}");
                assertThat(oldCalls.get()).isEqualTo(1); assertThat(newCalls.get()).isEqualTo(1);
            } finally { releaseOld.countDown(); upstream.stop(0); }
        }
    }

    record OrderedResponses(HttpResponse<String> first, HttpResponse<String> second) { }

    // 两个请求只有观察到明确阻塞方 PID 后才放行，发送顺序不充当锁顺序证据。
    private OrderedResponses ordered(Browser first, HttpRequest.Builder firstRequest, Browser second,
                                     HttpRequest.Builder secondRequest, String marker) throws Exception {
        var gate = ApiWorkingDraftTestFaults.pause();
        var leading = first.client.sendAsync(firstRequest.header(ApiWorkingDraftTestFaults.HEADER, marker).build(), HttpResponse.BodyHandlers.ofString());
        CompletableFuture<HttpResponse<String>> trailing;
        try {
            gate.awaitEntered();
            trailing = second.client.sendAsync(secondRequest.build(), HttpResponse.BodyHandlers.ofString());
            awaitLockWait(gate.holderPid);
        } finally { gate.release(); }
        return new OrderedResponses(leading.get(10, TimeUnit.SECONDS), trailing.get(10, TimeUnit.SECONDS));
    }

    // 轮询真实锁表并核对 PostgreSQL 给出的阻塞方，不按固定延时猜测竞争。
    private void awaitLockWait(int holderPid) {
        assertThat(holderPid).isPositive();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbc.queryForObject("SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a ON a.pid=l.pid "
                    + "WHERE l.locktype='advisory' AND l.classid=348345::oid AND l.objid=1::oid AND NOT l.granted "
                    + "AND ? = ANY(pg_blocking_pids(a.pid)) AND a.query LIKE '%pg_advisory_xact_lock%'", Integer.class, holderPid);
            if (waiting != null && waiting > 0) return;
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        throw new AssertionError("working draft contender never waited for the identified PostgreSQL holder");
    }

    // 令牌在持锁请求启动前获取，排除测试准备影响竞争顺序。
    private HttpRequest.Builder command(Browser actor, String path, String method, String body) throws Exception {
        return actor.jsonRequest(path, method, body, actor.csrf());
    }

    // 正常工作来源只通过管理 HTTP 创建。
    private String create(Browser admin, String api) throws Exception {
        String id = UUID.randomUUID().toString();
        json(admin.write(APIS + api + "/working-drafts", "POST", createCommand(id, 1)), 201);
        return id;
    }

    // 竞争管理员与调用 Key 所有人均通过公开账号及角色接口准备。
    private String createAccount(Browser admin, Browser actor, boolean administrator) throws Exception {
        String username = "working-concurrent-" + UUID.randomUUID();
        String id = json(admin.write("/api/admin/users", "POST", mapper.createObjectNode().put("username", username)
                .put("password", PASSWORD).toString()), 201).path("id").asText();
        if (administrator) json(admin.write("/api/admin/users/" + id + "/role", "PUT", "{\"role\":\"ADMIN\"}"), 200);
        actor.login(username); return id;
    }

    // 直接调用仅携带 Key，不复用管理 Cookie 或 CSRF。
    private HttpRequest.Builder invocation(String api, String secret) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/invoke/" + api))
                .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + secret).GET();
    }

    // 受理版本与上游原始响应一起核对，覆盖旧上游错误码的版本头。
    private void assertInvocation(HttpResponse<String> response, String api, int version, int status, String body) {
        assertThat(response.statusCode()).isEqualTo(status); assertThat(response.body()).isEqualTo(body);
        assertThat(response.headers().firstValue("X-API-ID").orElseThrow()).isEqualTo(api);
        assertThat(response.headers().firstValue("X-API-Version").orElseThrow()).isEqualTo(Integer.toString(version));
        assertThat(response.headers().firstValue("X-API-Response-Source").orElseThrow()).isEqualTo("upstream");
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotBlank();
    }
}
