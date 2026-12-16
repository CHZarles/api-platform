package platform.identity;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@Isolated
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class ApiInvocationRecordApiTests extends WorkingDraftHttpTestSupport {
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    private static final String RECORDS = "/api/invocation-records";
    private static final String FAULT = "X-Test-Record-Fault";
    private final Browser admin = new Browser();
    private final Browser owner = new Browser();
    private final HttpClient caller = HttpClient.newHttpClient();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicBoolean receivedAnonymousGet = new AtomicBoolean();
    private final byte[] payload = " {\n  \"stock\": 7\n} \n".getBytes(StandardCharsets.UTF_8);
    private HttpServer upstream;
    private String ownerId;
    private String secret;

    // 使用独立临时库和正式管理员初始化流程。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        database(registry, postgres);
    }

    // 只在本类的独立上下文内按请求标记注入真实事务故障。
    @BeforeAll
    static void installFaults(@Autowired ConfigurableTransactionManager manager) {
        manager.addListener(new TransactionExecutionListener() {
            // 精确匹配本次请求的事务名和故障阶段。
            private boolean marked(TransactionExecution transaction, String phase) {
                return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                        && (transaction.getTransactionName() + "-" + phase).equals(attributes.getRequest().getHeader(FAULT));
            }

            // 实际 SQL 已执行，在事务提交前迫使回滚。
            @Override public void beforeCommit(TransactionExecution transaction) {
                if (marked(transaction, "rollback")) throw new IllegalStateException("test record rollback");
            }

            // 主库已提交后才丢失确认，后续 GET 仍可看到真实结果。
            @Override public void afterCommit(TransactionExecution transaction, Throwable failure) {
                if (failure == null && marked(transaction, "lost"))
                    throw new TransactionSystemException("test record confirmation lost");
            }
        });
    }

    // 每次通过管理端创建普通账号，并在独立 Cookie 客户端登录。
    private String loginUser(Browser browser) throws Exception {
        String username = "record-owner-" + UUID.randomUUID();
        var account = mapper.createObjectNode().put("username", username).put("password", PASSWORD);
        var user = json(admin.write("/api/admin/users", "POST", account.toString()), 201);
        assertThat(user.path("role").asText()).isEqualTo("USER");
        browser.login(username);
        return user.path("id").asText();
    }

    // 创建真实 Key 和可计数上游，不在断言中打印凭证。
    @BeforeEach
    void prepare() throws Exception {
        admin.login("admin");
        ownerId = loginUser(owner);
        var key = mapper.createObjectNode().put("id", UUID.randomUUID().toString());
        secret = json(owner.write("/api/keys", "POST", key.toString()), 201).path("secret").asText();
        assertThat(secret.matches("apk_[A-Za-z0-9_-]{43}")).isTrue();
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                var headers = exchange.getRequestHeaders();
                receivedAnonymousGet.set(exchange.getRequestMethod().equals("GET")
                        && exchange.getRequestURI().toString().equals("/stock")
                        && !headers.containsKey("Authorization") && !headers.containsKey("Cookie")
                        && headers.values().stream().flatMap(List::stream).noneMatch(value -> value.contains(secret)));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        upstream.start();
    }

    // 每个场景释放上游、调用客户端和独立会话。
    @AfterEach
    void closeClients() {
        if (upstream != null) upstream.stop(0);
        caller.close();
        owner.close();
        admin.close();
    }

    // 发布无参数或必填 sku 的库存查询，保存发布均不能发出上游请求。
    private InitialApi publish(boolean requiresSku) throws Exception {
        var content = completeContent().put("upstreamBaseUrl", "http://127.0.0.1:" + upstream.getAddress().getPort());
        if (requiresSku) content.set("inputFields", mapper.readTree("""
                [{"location":"QUERY","name":"sku","type":"STRING","required":true}]
                """));
        var api = initialApi(admin, content);
        assertThat(requests.get()).isZero();
        return api;
    }

    // 只携带 Key，始终用无 Cookie 客户端发送调用。
    private HttpRequest.Builder keyed(String path) {
        return owner.request(path).header("Authorization", "Bearer " + secret);
    }

    // 普通用户用 Key 成功调用后，以本人会话刷新同一条完成记录，不重发上游。
    @Test
    void ownerRefreshesCompletedInvocationRecordWithoutRepeatingUpstreamRequest() throws Exception {
        var api = publish(false);
        String suppliedId = UUID.randomUUID().toString();
        var request = keyed("/api/invoke/" + api.apiId()).header("X-Request-ID", suppliedId).GET().build();
        assertThat(caller.cookieHandler()).isEmpty();
        Instant before = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var response = caller.send(request, HttpResponse.BodyHandlers.ofByteArray());
        Instant after = Instant.now();
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).containsExactly(payload);
        assertThat(response.headers().allValues("Content-Type")).containsExactly("application/json");
        assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
        assertThat(response.headers().allValues("X-API-Response-Source")).containsExactly("upstream");
        assertThat(response.headers().allValues("X-API-ID")).containsExactly(api.apiId());
        assertThat(response.headers().allValues("X-API-Version")).containsExactly("1");
        assertThat(response.headers().allValues("Set-Cookie").isEmpty()).isTrue();
        String requestId = response.headers().firstValue("X-Request-ID").orElseThrow();
        assertThat(requestId).isNotEqualTo(suppliedId);
        assertThat(UUID.fromString(requestId).version()).isEqualTo(4);
        assertThat(requests.get()).isOne();
        assertThat(receivedAnonymousGet.get()).isTrue();

        var query = owner.get(RECORDS);
        var page = json(query, 200);
        assertThat(query.headers().firstValue("X-Request-ID").orElseThrow()).isNotEqualTo(requestId);
        assertThat(page.propertyNames()).containsExactlyInAnyOrder("items", "nextBefore");
        assertThat(page.path("nextBefore").isNull()).isTrue();
        var items = page.path("items");
        assertThat(items.isArray()).isTrue();
        assertThat(items.size()).isOne();
        var record = items.get(0);
        String startedAt = record.path("startedAt").asText();
        assertThat(startedAt).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,6})?Z");
        assertThat(Instant.parse(startedAt)).isBetween(before, after);
        var duration = record.path("durationMs");
        assertThat(duration.isIntegralNumber() && duration.canConvertToLong()).isTrue();
        assertThat(duration.longValue()).isNotNegative();
        var expected = mapper.createObjectNode().put("id", requestId).put("startedAt", startedAt)
                .put("userId", ownerId).put("apiId", api.apiId()).put("versionNumber", 1)
                .put("state", "COMPLETED").put("httpStatus", 200).put("responseSource", "upstream")
                .putNull("errorCode").put("upstreamAttempted", true);
        expected.set("durationMs", duration);
        assertThat(expected.equals(record)).as("Only the completed invocation metadata").isTrue();

        var refreshed = json(owner.get(RECORDS), 200);
        assertThat(page.equals(refreshed)).as("Same invocation record after refresh").isTrue();
        assertThat(requests.get()).isOne();
        AuthDocumentation.documentCatalog("invocation-records-own", query, owner.session(), mapper);
    }

    // 从真实调用响应收集分页期望编号，不从记录查询反推顺序。
    private String invokeForId(HttpRequest request) throws Exception {
        var response = caller.send(request, HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.headers().firstValue("X-Request-ID").orElseThrow();
    }

    // 满 50 条没有游标；第 51 条使同一微秒的记录跨页，其他用户的记录不能影响任一页。
    @Test
    void ownerPagesAcrossTiedStartTimesWithoutSkippingOrRepeatingRecords() throws Exception {
        String path = "/api/invoke/" + publish(false).apiId();
        try (var other = new Browser()) {
            loginUser(other);
            var key = mapper.createObjectNode().put("id", UUID.randomUUID().toString());
            String otherSecret = json(other.write("/api/keys", "POST", key.toString()), 201).path("secret").asText();
            String otherId = invokeForId(other.request(path).header("Authorization", "Bearer " + otherSecret).build());
            jdbc.update("UPDATE api_invocation_record SET started_at = '2026-01-01T00:00:00Z' WHERE id = ?",
                    UUID.fromString(otherId));
        }

        var request = keyed(path).build();
        var expected = new ArrayList<String>();
        for (int count = 0; count < 50; count++) expected.add(invokeForId(request));
        expected.sort(Comparator.reverseOrder());
        String tied = "2026-01-01T00:00:00.123456Z";
        jdbc.update("UPDATE api_invocation_record SET started_at = ?::timestamptz WHERE owner_id = ?",
                tied, Long.parseLong(ownerId));
        var full = json(owner.get(RECORDS), 200);
        assertThat(full.path("items").valueStream().map(item -> item.path("id").asText()).toList())
                .containsExactlyElementsOf(expected);
        assertThat(full.path("nextBefore").isNull()).isTrue();
        assertThat(requests.get()).isEqualTo(51);

        expected.add(invokeForId(request));
        expected.sort(Comparator.reverseOrder());
        String smallestId = expected.removeLast();
        expected.addFirst(smallestId);
        String newest = "2026-01-01T00:00:00.123457Z";
        jdbc.update("""
                UPDATE api_invocation_record
                SET started_at = CASE WHEN id = ? THEN ?::timestamptz ELSE ?::timestamptz END
                WHERE owner_id = ?
                """, UUID.fromString(smallestId), newest, tied, Long.parseLong(ownerId));
        var first = json(owner.get(RECORDS), 200);
        assertThat(first.path("items").valueStream().map(item -> item.path("id").asText()).toList())
                .containsExactlyElementsOf(expected.subList(0, 50));
        var cursor = first.path("nextBefore");
        assertThat(cursor.propertyNames()).containsExactlyInAnyOrder("startedAt", "id");
        assertThat(cursor.path("startedAt").asText()).isEqualTo(tied);
        assertThat(cursor.path("id").asText()).isEqualTo(expected.get(49));
        var second = json(owner.get(RECORDS + "?beforeTime=" + cursor.path("startedAt").asText()
                + "&beforeId=" + cursor.path("id").asText()), 200);
        assertThat(second.path("items").valueStream().map(item -> item.path("id").asText()).toList())
                .containsExactly(expected.getLast());
        assertThat(second.path("nextBefore").isNull()).isTrue();

        var older = json(owner.get(RECORDS + "?beforeTime=" + newest + "&beforeId=" + smallestId), 200);
        assertThat(older.path("items").valueStream().map(item -> item.path("id").asText()).toList())
                .containsExactlyElementsOf(expected.subList(1, 51));
        assertThat(older.path("nextBefore").isNull()).isTrue();
        assertThat(requests.get()).isEqualTo(52);
    }

    // 初始 INSERT 触发真实数据库约束，不能以调用成功掩盖写入失败。
    @Test
    void insertFailureBlocksUpstream() throws Exception {
        var api = publish(false);
        jdbc.execute("ALTER TABLE api_invocation_record ADD CONSTRAINT test_insert_failure CHECK (false) NOT VALID");
        try {
            admissionFailed(keyed("/api/invoke/" + api.apiId()));
        } finally {
            jdbc.execute("ALTER TABLE api_invocation_record DROP CONSTRAINT test_insert_failure");
        }
        assertThat(json(owner.get(RECORDS), 200).path("items").size()).isZero();
    }

    // 提交前回滚不可转发，提交后丢失确认也不能提前完成预备的 422。
    @Test
    void admissionMustCommitBeforeExecutionOrRejection() throws Exception {
        String path = "/api/invoke/" + publish(true).apiId();
        admissionFailed(keyed(path + "?sku=A").header(FAULT, "invocation-admit-rollback"));
        assertThat(json(owner.get(RECORDS), 200).path("items").size()).isZero();
        String validId = admissionFailed(keyed(path + "?sku=A").header(FAULT, "invocation-admit-lost"));
        String missingId = admissionFailed(keyed(path).header(FAULT, "invocation-admit-lost"));
        var items = json(owner.get(RECORDS), 200).path("items");
        assertThat(items.size()).isEqualTo(2);
        assertThat(List.of(items.get(0).path("id").asText(), items.get(1).path("id").asText()))
                .containsExactlyInAnyOrder(validId, missingId);
        items.forEach(this::unconfirmed);
    }

    // 所有受理事务故障沿用平台 503，没有版本头和网络副作用。
    private String admissionFailed(HttpRequest.Builder request) throws Exception {
        var response = caller.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
        problem(response, 503, "INVOCATION_READ_FAILED");
        assertThat(response.headers().allValues("X-API-Response-Source")).containsExactly("platform");
        assertThat(response.headers().allValues("X-API-ID")).isEmpty();
        assertThat(response.headers().allValues("X-API-Version")).isEmpty();
        assertThat(requests.get()).isZero();
        return response.headers().firstValue("X-Request-ID").orElseThrow();
    }

    // 未确认不能伪造失败、耗时或从未尝试上游。
    private void unconfirmed(JsonNode record) {
        assertThat(record.path("state").asText()).isEqualTo("UNCONFIRMED");
        for (String field : List.of("httpStatus", "responseSource", "durationMs", "errorCode", "upstreamAttempted"))
            assertThat(record.path(field).isNull()).as(field).isTrue();
    }

    // 完成事务回滚或已提交但确认丢失，都只能报告故障，不改原响应或重发上游。
    @ParameterizedTest
    @ValueSource(strings = {"rollback", "lost"})
    @ExtendWith(OutputCaptureExtension.class)
    void finishFailurePreservesUpstreamResult(String phase, CapturedOutput output) throws Exception {
        var api = publish(false);
        var request = keyed("/api/invoke/" + api.apiId()).header(FAULT, "invocation-record-finish-" + phase);
        var response = caller.send(request.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).containsExactly(payload);
        assertThat(response.headers().allValues("X-API-Response-Source")).containsExactly("upstream");
        assertThat(response.headers().allValues("X-API-ID")).containsExactly(api.apiId());
        assertThat(response.headers().allValues("X-API-Version")).containsExactly("1");
        String id = response.headers().firstValue("X-Request-ID").orElseThrow();
        var items = json(owner.get(RECORDS), 200).path("items");
        assertThat(items.size()).isOne();
        var item = items.get(0);
        assertThat(item.path("id").asText()).isEqualTo(id);
        if (phase.equals("rollback")) {
            unconfirmed(item);
        } else {
            assertThat(item.path("state").asText()).isEqualTo("COMPLETED");
            assertThat(item.path("httpStatus").intValue()).isEqualTo(200);
            assertThat(item.path("upstreamAttempted").isBoolean()).isTrue();
            assertThat(item.path("upstreamAttempted").booleanValue()).isTrue();
        }
        assertThat(requests.get()).isOne();
        String log = output.getAll();
        assertThat(log.contains("INVOCATION_RECORD_WRITE_FAILED request_id=" + id + " stage=finish reason=")).isTrue();
        assertThat(log.contains(secret) || log.contains("test record rollback") || log.contains("test record confirmation lost")).isFalse();
    }

    // 入口格式拒绝不留记录；完整版本后的缺参归属正确，不能由其他会话或 Key 查询。
    @Test
    void onlyOwnersSessionCanReadRecordedRejection() throws Exception {
        var api = publish(true);
        String path = "/api/invoke/" + api.apiId();
        problem(caller.send(keyed(path + "?sku=A&sku=B").build(), HttpResponse.BodyHandlers.ofString()),
                400, "INVALID_INVOCATION_REQUEST");
        assertThat(json(owner.get(RECORDS), 200).path("items").size()).isZero();
        var response = caller.send(keyed(path).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(json(response, 422).path("code").asText()).isEqualTo("INVOCATION_INPUT_INVALID");
        assertThat(response.headers().allValues("X-API-Version")).isEmpty();
        var items = json(owner.get(RECORDS), 200).path("items");
        assertThat(items.size()).isOne();
        var item = items.get(0);
        assertThat(item.path("id").asText()).isEqualTo(response.headers().firstValue("X-Request-ID").orElseThrow());
        assertThat(item.path("userId").asText()).isEqualTo(ownerId);
        assertThat(item.path("apiId").asText()).isEqualTo(api.apiId());
        assertThat(item.path("versionNumber").intValue()).isOne();
        assertThat(item.path("state").asText()).isEqualTo("COMPLETED");
        assertThat(item.path("httpStatus").intValue()).isEqualTo(422);
        assertThat(item.path("responseSource").asText()).isEqualTo("platform");
        assertThat(item.path("errorCode").asText()).isEqualTo("INVOCATION_INPUT_INVALID");
        assertThat(item.path("upstreamAttempted").isBoolean()).isTrue();
        assertThat(item.path("upstreamAttempted").booleanValue()).isFalse();
        try (var other = new Browser()) {
            loginUser(other);
            assertThat(json(other.get(RECORDS), 200).path("items").size()).isZero();
            problem(other.get(RECORDS + "?userId=" + ownerId), 400, "INVALID_REQUEST");
        }
        problem(admin.get(RECORDS), 403, "FORBIDDEN", "无权查看此范围的调用记录。");
        problem(caller.send(keyed(RECORDS).build(), HttpResponse.BodyHandlers.ofString()), 401, "AUTHENTICATION_REQUIRED");
        assertThat(requests.get()).isZero();
    }

    // 校验失败和读取失败都不能变成无条件列表或空页，会话仍能重读。
    @Test
    void invalidQueriesAndLostReadConfirmationAreNotEmptyPages() throws Exception {
        var invoked = caller.send(keyed("/api/invoke/" + publish(false).apiId()).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(invoked.statusCode()).isEqualTo(200);
        var page = json(owner.get(RECORDS), 200);
        var item = page.path("items").get(0);
        String id = item.path("id").asText();
        String time = item.path("startedAt").asText();
        String cursor = "beforeTime=" + time + "&beforeId=" + id;
        assertThat(json(owner.get(RECORDS + "?" + cursor), 200).path("items").size()).isZero();
        for (String query : List.of("beforeTime=" + time, "beforeId=" + id, cursor + "&%62eforeId=" + id,
                "beforeTime=%FF&beforeId=" + id, "beforeTime=2026-02-30T12:00:00Z&beforeId=" + id,
                "beforeTime=2026-01-01T12:00:00.1234567Z&beforeId=" + id, "beforeTime=" + time + "&beforeId="))
            problem(owner.get(RECORDS + "?" + query), 400, "INVALID_REQUEST");
        problem(owner.send(owner.request(RECORDS).method("GET", HttpRequest.BodyPublishers.ofString("x"))),
                400, "INVALID_REQUEST");
        problem(owner.send(owner.request(RECORDS).header(FAULT, "invocation-record-read-lost")),
                503, "INVOCATION_RECORD_READ_FAILED", "暂时无法读取调用记录，请稍后重试。");
        assertThat(json(owner.get(RECORDS), 200).equals(page)).isTrue();
        assertThat(requests.get()).isOne();
    }
}
