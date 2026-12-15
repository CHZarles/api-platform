package platform.identity;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@Isolated
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"identity.session.secure-cookie=false", "api.publication.republish-enabled=true"})
class ApiBearerCredentialsApiTests extends WorkingDraftHttpTestSupport {
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @AutoClose static HttpsUpstream stock;
    @AutoClose final Browser admin = new Browser();
    private final String tokenA = UUID.randomUUID() + ".~+/==";
    private final String tokenB = UUID.randomUUID() + "_-=";
    private int expectedCalls;

    private enum Source { INITIAL, WORKING }

    private record Draft(String id, String apiId, String path) {
        // 初始来源首次发布后才有 API 编号。
        boolean initial() {
            return apiId == null;
        }

        // 本组工作来源都以首版为基准。
        int publishedVersion() {
            return initial() ? 1 : 2;
        }

        // 工作来源的配置错误定位到嵌套对象。
        String field(String name) {
            return initial() ? name : "configuration." + name;
        }
    }

    // 在隔离的应用上下文启动前安装本类临时证书与部署密钥。
    @BeforeAll
    static void startStock(@TempDir Path directory) throws Exception {
        stock = new HttpsUpstream(directory, "{}".getBytes(StandardCharsets.UTF_8));
    }

    // 沿用工作来源的数据库和账号配置，仅本类指向临时密钥。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        database(registry, postgres);
        registry.add("api.upstream-token.key-file", stock::keyFile);
    }

    // 各测试独立计算上游请求增量。
    @BeforeEach
    void login() throws Exception {
        expectedCalls = stock.requests().size();
        admin.login("admin");
    }

    // 只有显式 Key 调用允许访问上游。
    @AfterEach
    void assertNoExtraCalls() {
        assertThat(stock.requests().size()).isEqualTo(expectedCalls);
    }

    // 两种来源显式保持后，实际发布并调用的仍是原始凭据。
    @ParameterizedTest
    @EnumSource(Source.class)
    void keepsTokenWhenBearerIsSelectedWithoutNewInput(Source source) throws Exception {
        var draft = withToken(source);
        save(draft, 0, bearer(), configured());
        String apiId = publish(draft, 1, configured());
        invoke(apiId, personalKey(), draft.publishedVersion(), tokenA);
    }

    // 替换只影响草稿，工作来源发布前线上仍使用 V1 的原值。
    @ParameterizedTest
    @EnumSource(Source.class)
    void replacesTokenOnlyOnPublication(Source source) throws Exception {
        var draft = withToken(source);
        save(draft, 0, bearer().put("upstreamToken", tokenB), configured());
        save(draft, 1, bearer(), configured());
        String key = personalKey();
        if (!draft.initial()) invoke(draft.apiId(), key, 1, tokenA);
        String apiId = publish(draft, 2, configured());
        invoke(apiId, key, draft.publishedVersion(), tokenB);
    }

    // NONE、漏交和显式 null 均清除已保存的凭据，再选 Bearer 不恢复。
    @ParameterizedTest
    @EnumSource(Source.class)
    void clearingAuthPreventsTokenResurrection(Source source) throws Exception {
        var none = bearer().put("upstreamAuth", "NONE");
        var omitted = bearer();
        omitted.remove("upstreamAuth");
        for (var clear : List.of(none, omitted, bearer().putNull("upstreamAuth"))) {
            var draft = withToken(source);
            save(draft, 0, clear, clear.hasNonNull("upstreamAuth") ? none : omitted);
            save(draft, 1, bearer(), bearer().put("upstreamTokenConfigured", false));
            rejectPublication(draft, 2, draft.field("upstreamToken") + " REQUIRED");
        }
    }

    // 缺少凭据时拒绝发布，补齐后可发布并调用。只用已断言且脱敏的交互生成示例。
    @Test
    void completesBearerDraftAfterPublicationRejection() throws Exception {
        String id = UUID.randomUUID().toString();
        var draft = new Draft(id, null, DRAFTS + "/" + id);
        String input = bearer().put("id", id).toString();
        var created = admin.write(DRAFTS, "POST", input);
        var incomplete = assertReadback(draft, 0, bearer().put("upstreamTokenConfigured", false));
        assertThat(incomplete.path("draft").equals(json(created, 201))).as("Incomplete draft metadata").isTrue();
        var rejected = rejectPublication(draft, 0, "upstreamToken REQUIRED");

        var update = bearer().put("revision", 0).put("upstreamToken", tokenA);
        var saved = admin.write(draft.path(), "PUT", update.toString());
        var edited = admin.get(draft.path() + "/edit");
        var expected = mapper.createObjectNode().put("revision", 1);
        expected.set("draft", configured().put("id", id).put("status", "DRAFT"));
        assertThat(expected.equals(json(saved, 200))).as("Saved draft metadata").isTrue();
        assertThat(expected.equals(json(edited, 200))).as("Editable draft metadata").isTrue();

        String command = "{\"revision\":1}";
        var published = admin.write(draft.path() + "/publication", "POST", command);
        String apiId = assertPublished(draft, 1, configured(), published);
        String key = personalKey();
        var invoked = invoke(apiId, key, 1, tokenA);
        assertThat(invoked.body().equals("{}")).as("Original stock response").isTrue();

        String redacted = update.put("upstreamToken", "REDACTED_UPSTREAM_TOKEN").toString();
        assertThat(redacted.contains(tokenA)).isFalse();
        String session = admin.session();
        AuthDocumentation.documentDraft("bearer-create", created, session, input, mapper);
        AuthDocumentation.documentDraft("bearer-missing-token", rejected, session, "{\"revision\":0}", mapper);
        AuthDocumentation.documentDraft("bearer-save", saved, session, redacted, mapper);
        AuthDocumentation.documentDraft("bearer-edit", edited, session, "", mapper);
        AuthDocumentation.documentDraft("bearer-publish", published, session, command, mapper);
        InvocationDocumentation.documentText("bearer-invoke", invoked, key);
    }

    // HTTP 可暂存，发布时同时报告缺少凭据和原点错误，切换 NONE 后可发布。
    @ParameterizedTest
    @EnumSource(Source.class)
    void rejectsHttpBearerButAllowsHttpNone(Source source) throws Exception {
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        upstream.start();
        try (var probe = HttpClient.newHttpClient()) {
            var draft = withToken(source);
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            var http = bearer().put("upstreamBaseUrl", origin);
            var none = http.deepCopy().put("upstreamAuth", "NONE");
            String originError = draft.field("upstreamBaseUrl") + " INVALID_FORMAT";
            save(draft, 0, http.deepCopy().put("upstreamToken", tokenB), http.deepCopy().put("upstreamTokenConfigured", true));
            rejectPublication(draft, 1, originError);
            save(draft, 1, none, none);
            save(draft, 2, http, http.deepCopy().put("upstreamTokenConfigured", false));
            rejectPublication(draft, 3, draft.field("upstreamToken") + " REQUIRED", originError);
            save(draft, 3, none, none);
            publish(draft, 4, none);
            assertThat(calls.get()).isZero();
            var request = HttpRequest.newBuilder(URI.create(origin + "/stock")).GET().build();
            assertThat(probe.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
            assertThat(calls.get()).isOne();
        } finally {
            upstream.stop(0);
        }
    }

    // 拒绝非法值与回写只读标志，逐次读取原修订，最后调用确认旧凭据仍有效。
    @ParameterizedTest
    @EnumSource(Source.class)
    void invalidPutsLeaveRevisionAndTokenIntact(Source source) throws Exception {
        var draft = withToken(source);
        String token = draft.field("upstreamToken");
        var unselected = bearer().put("upstreamToken", tokenB);
        unselected.remove("upstreamAuth");
        record Invalid(ObjectNode content, String error) { }
        for (var invalid : List.of(
                new Invalid(bearer().putNull("upstreamToken"), token + " INVALID_TYPE"),
                new Invalid(bearer().put("upstreamToken", 17), token + " INVALID_TYPE"),
                new Invalid(bearer().put("upstreamToken", ""), token + " INVALID_FORMAT"),
                new Invalid(bearer().put("upstreamToken", "a=b"), token + " INVALID_FORMAT"),
                new Invalid(bearer().put("upstreamToken", "Bearer " + tokenB), token + " INVALID_FORMAT"),
                new Invalid(bearer().put("upstreamToken", tokenB + " "), token + " INVALID_FORMAT"),
                new Invalid(bearer().put("upstreamAuth", "NONE").put("upstreamToken", tokenB), token + " INVALID_FORMAT"),
                new Invalid(unselected, token + " INVALID_FORMAT"),
                new Invalid(configured(), (draft.initial() ? "$" : "configuration") + " UNEXPECTED_FIELD"))) {
            var rejected = problem(put(draft, 0, invalid.content()), 400, "VALIDATION_FAILED");
            assertErrors(rejected, invalid.error());
            assertReadback(draft, 0, configured());
        }
        String apiId = publish(draft, 0, configured());
        invoke(apiId, personalKey(), draft.publishedVersion(), tokenA);
    }

    // 显式指定超时，使版本回执与原始配置只差默认值标志。
    private ObjectNode bearer() {
        return completeContent().put("upstreamBaseUrl", stock.origin()).put("upstreamAuth", "BEARER")
                .put("timeoutSeconds", 5);
    }

    // 已保存的凭据只投影为布尔值。
    private ObjectNode configured() {
        return bearer().put("upstreamTokenConfigured", true);
    }

    // 初始来源直接设置 A，工作来源从已发布的 V1 继承 A。
    private Draft withToken(Source source) throws Exception {
        var initial = create(bearer().put("upstreamToken", tokenA), configured());
        if (source == Source.INITIAL) return initial;
        String apiId = publish(initial, 0, configured());
        String id = UUID.randomUUID().toString();
        var draft = new Draft(id, apiId, sourcePath(apiId, id));
        var created = json(admin.write(APIS + apiId + "/working-drafts", "POST", createCommand(id, 1)), 201);
        assertThat(assertReadback(draft, 0, configured()).equals(created)).as("Inherited metadata").isTrue();
        return draft;
    }

    // 用独立 GET 对照创建回执，完整比对但不在失败诊断里展示正文。
    private Draft create(ObjectNode input, ObjectNode expected) throws Exception {
        String id = UUID.randomUUID().toString();
        var draft = new Draft(id, null, DRAFTS + "/" + id);
        var created = json(admin.write(DRAFTS, "POST", input.deepCopy().put("id", id).toString()), 201);
        assertThat(assertReadback(draft, 0, expected).path("draft").equals(created)).as("Created metadata").isTrue();
        return draft;
    }

    // 初始来源和工作来源分别使用顶层与嵌套的整体替换请求。
    private HttpResponse<String> put(Draft draft, int revision, ObjectNode content) throws Exception {
        String body = draft.initial() ? content.deepCopy().put("revision", revision).toString() : saveCommand(revision, content);
        return admin.write(draft.path(), "PUT", body);
    }

    // 成功保存的修订和元数据必须与再次读取一致。
    private void save(Draft draft, int revision, ObjectNode input, ObjectNode expected) throws Exception {
        var saved = json(put(draft, revision, input), 200);
        assertThat(assertReadback(draft, revision + 1, expected).equals(saved)).as("Saved metadata").isTrue();
    }

    // 严格核对详情和编辑回执的全部字段，任何秘密、掩码或密文字段都会失败。
    private JsonNode assertReadback(Draft draft, int revision, ObjectNode metadata) throws Exception {
        var detail = json(admin.get(draft.path()), 200);
        var expected = mapper.createObjectNode().put("revision", revision);
        if (draft.initial()) {
            var content = metadata.deepCopy().put("id", draft.id()).put("status", "DRAFT");
            assertThat(content.equals(detail)).as("Initial draft metadata").isTrue();
            expected.set("draft", content);
            detail = json(admin.get(draft.path() + "/edit"), 200);
        } else {
            expected.put("id", draft.id()).put("apiId", draft.apiId()).put("baseVersionNumber", 1).put("state", "EDITABLE");
            expected.set("configuration", metadata);
        }
        assertThat(expected.equals(detail)).as("Editable metadata at revision %d", revision).isTrue();
        return detail;
    }

    // 仅用已保存的修订发起发布。
    private String publish(Draft draft, int revision, ObjectNode metadata) throws Exception {
        var response = admin.write(draft.path() + "/publication", "POST", "{\"revision\":" + revision + "}");
        return assertPublished(draft, revision, metadata, response);
    }

    // 发布与按来源读取的全量回执必须相同。
    private String assertPublished(Draft draft, int revision, ObjectNode metadata, HttpResponse<String> response) throws Exception {
        var receipt = json(response, 200);
        String apiId = draft.initial() ? receipt.path("apiId").asText() : draft.apiId();
        var expected = mapper.createObjectNode().put("apiId", apiId).put("sourceDraftId", draft.id())
                .put("sourceRevision", revision).put("versionNumber", draft.publishedVersion());
        expected.set("configuration", metadata.deepCopy().put("timeoutDefaulted", false));
        assertThat(expected.equals(receipt)).as("Publication metadata").isTrue();
        assertThat(expected.equals(json(admin.get(receiptPath(apiId, draft.id())), 200))).as("Historical metadata").isTrue();
        return apiId;
    }

    // 发布失败保留原来源及修订。
    private HttpResponse<String> rejectPublication(Draft draft, int revision, String... errors) throws Exception {
        String path = draft.initial() ? draft.path() + "/edit" : draft.path();
        var before = json(admin.get(path), 200);
        var response = admin.write(draft.path() + "/publication", "POST", "{\"revision\":" + revision + "}");
        assertErrors(problem(response, 422, "DRAFT_NOT_PUBLISHABLE"), errors);
        assertThat(before.equals(json(admin.get(path), 200))).as("Unchanged draft after rejection").isTrue();
        return response;
    }

    // 对齐字段路径、错误码及顺序，错误体不得回显提交的凭据。
    private void assertErrors(JsonNode problem, String... errors) {
        assertThat(problem.toString().contains(tokenA) || problem.toString().contains(tokenB)).isFalse();
        assertThat(problem.path("errors").valueStream()
                .map(error -> error.path("field").asText() + " " + error.path("code").asText()).toList())
                .containsExactly(errors);
    }

    // 普通用户通过独立会话领取个人 Key。
    private String personalKey() throws Exception {
        try (var owner = new Browser()) {
            String username = "stock-owner-" + UUID.randomUUID();
            json(admin.write("/api/admin/users", "POST", mapper.createObjectNode()
                    .put("username", username).put("password", PASSWORD).toString()), 201);
            owner.login(username);
            return json(owner.write("/api/keys", "POST", "{\"id\":\"" + UUID.randomUUID() + "\"}"), 201)
                    .path("secret").asText();
        }
    }

    // 无 Cookie 客户端只发送平台 Key，HTTPS 上游恰好收到一次已发布的凭据。
    private HttpResponse<String> invoke(String apiId, String key, int version, String token) throws Exception {
        try (var caller = HttpClient.newHttpClient()) {
            assertThat(caller.cookieHandler()).isEmpty();
            var request = admin.request("/api/invoke/" + apiId).header("Authorization", "Bearer " + key).GET().build();
            assertThat(stock.requests().size()).isEqualTo(expectedCalls);
            var response = caller.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().allValues("X-API-ID")).containsExactly(apiId);
            assertThat(response.headers().allValues("X-API-Version")).containsExactly(Integer.toString(version));
            assertThat(response.headers().allValues("X-API-Response-Source")).containsExactly("upstream");
            var requests = stock.requests();
            expectedCalls++;
            assertThat(requests.size()).isEqualTo(expectedCalls);
            assertThat(requests.getLast().headers().allValues("Authorization").equals(List.of("Bearer " + token)))
                    .as("Exactly one published credential for V%d", version).isTrue();
            return response;
        }
    }
}
