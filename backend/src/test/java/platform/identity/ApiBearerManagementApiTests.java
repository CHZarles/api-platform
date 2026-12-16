package platform.identity;

import java.net.Socket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
@Isolated
@DirtiesContext
@Import(AccountStatusTestFaults.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"identity.session.secure-cookie=false", "api.publication.republish-enabled=true"})
class ApiBearerManagementApiTests extends BearerManagementSupport {
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    private enum Loss { COMMIT, DISCONNECT }

    // 启用再次发布的上下文独占测试库。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        database(registry, postgres);
    }

    // 普通用户和无效 CSRF 都不能建立、替换或发布凭据，后续真实调用仍使用 A。
    @ParameterizedTest
    @EnumSource(Source.class)
    void deniesUnauthorizedWrites(Source source) throws Exception {
        var draft = target(source);
        deny(create(draft, tokenB));
        createWithA(draft);
        problem(owner.get(draft.edit()), 403, "ADMIN_REQUIRED");
        deny(save(draft, 0, bearer().put("upstreamToken", tokenB)));
        deny(publish(draft, 0));
        readDraft(draft, 0, configured(), "EDITABLE");
        publishAndInvokeA(draft, 0, configured());
    }

    // 两次拒绝分别比较全部业务行，不能只看修订或已设置标志。
    private void deny(Write write) throws Exception {
        var before = rows();
        problem(owner.send(write.request(owner)), 403, "ADMIN_REQUIRED");
        assertThat(rows().equals(before)).as("No ordinary-user write").isTrue();
        problem(admin.send(admin.jsonRequest(write.path(), write.method(), write.body(), "invalid")),
                403, "CSRF_TOKEN_INVALID");
        assertThat(rows().equals(before)).as("No write with invalid CSRF").isTrue();
    }

    // 第二名管理员先通过 HTTP 认证，在真实撤权事务之后取得管理锁时必须拒绝替换。
    @ParameterizedTest
    @EnumSource(Source.class)
    void rechecksAuthorityAfterLockWait(Source source) throws Exception {
        var draft = target(source);
        createWithA(draft);
        var before = rows();
        try (var actor = new Browser()) {
            String name = "bearer-admin-" + UUID.randomUUID();
            String role = "/api/admin/users/" + account(name) + "/role";
            json(admin.write(role, "PUT", "{\"role\":\"ADMIN\"}"), 200);
            actor.login(name);
            var replace = save(draft, 0, bearer().put("upstreamToken", tokenB)).request(actor).build();
            String marker = "pause:AUTHORITY_UPDATE";
            var revoke = admin.jsonRequest(role, "PUT", "{\"role\":\"USER\"}", admin.csrf())
                    .header(ApiWorkingDraftTestFaults.HEADER, marker).build();
            var gate = ApiWorkingDraftTestFaults.pause();
            try {
                var demotion = admin.client.sendAsync(revoke, HttpResponse.BodyHandlers.ofString());
                gate.awaitEntered();
                var queued = actor.client.sendAsync(replace, HttpResponse.BodyHandlers.ofString());
                await().atMost(Duration.ofSeconds(4)).until(() -> jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM pg_locks waiting
                          WHERE waiting.locktype='advisory' AND waiting.classid=348345 AND waiting.objid=1
                            AND NOT waiting.granted AND ? = ANY(pg_blocking_pids(waiting.pid)))
                        """, Boolean.class, gate.holderPid));
                assertThat(queued.isDone()).isFalse();
                gate.release();
                json(demotion.get(10, TimeUnit.SECONDS), 200);
                assertThat(ApiWorkingDraftTestFaults.hits(marker)).isOne();
                problem(queued.get(10, TimeUnit.SECONDS), 401, "AUTHENTICATION_REQUIRED");
            } finally {
                gate.release();
            }
        }
        assertThat(rows().equals(before)).as("No write by demoted administrator").isTrue();
        readDraft(draft, 0, configured(), "EDITABLE");
        publishAndInvokeA(draft, 0, configured());
    }

    // 工作来源复制显式 30 秒，初始来源保存时才填入；过期写入不能改变修订、凭据或超时来源。
    @ParameterizedTest
    @EnumSource(Source.class)
    void staleRevisionCannotReplaceOrPublish(Source source) throws Exception {
        var expected = configured().put("timeoutSeconds", 30);
        var draft = target(source, bearer().put("timeoutSeconds", 30));
        createWithA(draft, draft.initial() ? configured() : expected);
        var saved = json(admin.send(save(draft, 0, bearer().put("timeoutSeconds", 30)).request(admin)), 200);
        assertThat(readDraft(draft, 1, expected, "EDITABLE").equals(saved)).isTrue();
        var before = rows();
        for (var write : List.of(save(draft, 0, bearer().put("upstreamToken", tokenB)), publish(draft, 0))) {
            problem(admin.send(write.request(admin)), 409, "DRAFT_REVISION_CONFLICT");
            assertThat(rows().equals(before)).as("Stale %s", write.method()).isTrue();
        }
        readDraft(draft, 1, expected, "EDITABLE");
        publishAndInvokeA(draft, 1, expected);
    }

    // 真实密文写入后再触发回滚，覆盖复制、保存和发布，不依赖加密前的故障。
    @ParameterizedTest
    @EnumSource(Source.class)
    void rollsBackEncryptedWrites(Source source) throws Exception {
        var draft = target(source);
        if (source == Source.WORKING) {
            rollback(create(draft, tokenA), ApiWorkingDraftTestFaults.Step.SOURCE_INSERT);
        }
        createWithA(draft);
        rollback(save(draft, 0, bearer().put("upstreamToken", tokenB)), ApiWorkingDraftTestFaults.Step.SOURCE_UPDATE);
        rollback(publish(draft, 0), ApiWorkingDraftTestFaults.Step.VERSION_INSERT);
        readDraft(draft, 0, configured(), "EDITABLE");
        publishAndInvokeA(draft, 0, configured());
    }

    // 只认真实 SQL 成功影响一行之后的故障，并逐行比较事务前后状态。
    private void rollback(Write write, ApiWorkingDraftTestFaults.Step step) throws Exception {
        var before = rows();
        String marker = "rollback:" + step;
        problem(admin.send(write.request(admin).header(ApiWorkingDraftTestFaults.HEADER, marker)),
                503, write.operation() + "_FAILED");
        assertThat(ApiWorkingDraftTestFaults.hits(marker)).isOne();
        assertThat(rows().equals(before)).as("Atomic rollback after %s", step).isTrue();
    }

    // 逐次只读核对原编号，每个命令只发一次。工作来源从 V1 复制的未填超时一直保留到 V2。
    @ParameterizedTest
    @CsvSource({"INITIAL,COMMIT", "WORKING,COMMIT", "INITIAL,DISCONNECT", "WORKING,DISCONNECT"})
    void recoversCommittedWritesWithoutResending(Source source, Loss loss, CapturedOutput output) throws Exception {
        var draft = target(source);
        lose(create(draft, tokenA), loss);
        var created = rows();
        var detail = readDraft(draft, 0, configured(), "EDITABLE");
        if (draft.initial()) assertThat(json(admin.get(draft.path()), 200).equals(detail.path("draft"))).isTrue();
        assertThat(rows().equals(created)).isTrue();

        lose(save(draft, 0, bearer().put("upstreamToken", tokenB)), loss);
        var saved = rows();
        readDraft(draft, 1, configured(), "EDITABLE");
        assertThat(rows().equals(saved)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Integer.class))
                .isEqualTo(draft.version() - 1);

        lose(publish(draft, 1), loss);
        var published = rows();
        String history = draft.initial() ? draft.path() + "/publication" : receiptPath(draft.apiId(), draft.id());
        var receipt = json(admin.get(history), 200);
        String apiId = verifyVersion(receipt, draft, 1, configured());
        assertThat(rows().equals(published)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft", Integer.class)).isEqualTo(draft.version());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Integer.class)).isEqualTo(draft.version());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_working_draft", Integer.class)).isZero();
        await().until(() -> output.getAll().lines().filter(line -> line.contains("draft_id=" + draft.id())).count() == 3);
        invoke(apiId, draft.version(), tokenB);
    }

    // 提交后抛异常与提交后断开 TCP 都不自动重发任何业务请求。
    private void lose(Write write, Loss loss) throws Exception {
        if (loss == Loss.COMMIT) {
            problem(admin.send(write.request(admin).header(AccountStatusTestFaults.HEADER, "commit")),
                    503, write.operation() + "_OUTCOME_UNKNOWN");
            return;
        }
        var gate = new AccountStatusTestFaults.Gate();
        AccountStatusTestFaults.gate = gate;
        try (var socket = new Socket("localhost", port)) {
            byte[] bytes = write.body().getBytes(UTF_8);
            String headers = write.method() + " " + write.path() + " HTTP/1.1\r\nHost: localhost\r\n"
                    + "Content-Type: application/json\r\nContent-Length: " + bytes.length
                    + "\r\nX-CSRF-TOKEN: " + admin.csrf() + "\r\nCookie: SESSION=" + admin.session()
                    + "\r\n" + AccountStatusTestFaults.HEADER + ": response-lost\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(headers.getBytes(US_ASCII));
            socket.getOutputStream().write(bytes);
            socket.getOutputStream().flush();
            gate.awaitReached();
        } finally {
            gate.resume.countDown();
            AccountStatusTestFaults.gate = null;
        }
    }

    // 归档保留未发布来源及其密文，只读详情和 V1 历史都不得显示凭据。
    @Test
    void archivedSourceStaysReadOnly() throws Exception {
        var draft = target(Source.WORKING);
        createWithA(draft);
        String root = APIS + draft.apiId();
        var original = ciphertext(draft);
        json(admin.write(root + "/unpublish", "POST", ""), 200);
        json(admin.write(root + "/archive", "POST", ""), 200);
        var before = rows();
        var detail = readDraft(draft, 0, configured(), "READ_ONLY");
        assertThat(json(admin.get(root + "/working-draft"), 200).equals(detail)).isTrue();
        for (var write : List.of(save(draft, 0, bearer().put("upstreamToken", tokenB)), publish(draft, 0))) {
            problem(admin.send(write.request(admin)), 409, "API_ARCHIVED");
            assertThat(rows().equals(before)).as("No %s while archived", write.method()).isTrue();
        }
        assertThat(java.util.Arrays.equals(original, ciphertext(draft))).isTrue();
        verifyFirstVersion(draft);
        problem(admin.get(receiptPath(draft.apiId(), draft.id())), 404, "DRAFT_NOT_PUBLISHED");
    }

    // 只取目标来源的密文字节，归档前后不比较生命周期列。
    private byte[] ciphertext(Draft draft) {
        var ciphertext = jdbc.queryForObject("SELECT upstream_token_ciphertext FROM api_draft WHERE id=?",
                byte[].class, UUID.fromString(draft.id()));
        assertThat(ciphertext != null && ciphertext.length > 0).isTrue();
        return ciphertext;
    }

    // 未被替换的草稿必须实际发布并只发送 A，不能只依赖已设置标志。
    private void publishAndInvokeA(Draft draft, int revision, ObjectNode expected) throws Exception {
        var receipt = json(admin.send(publish(draft, revision).request(admin)), 200);
        String apiId = verifyVersion(receipt, draft, revision, expected);
        if (!draft.initial()) {
            readDraft(draft, revision, expected, "FROZEN");
            verifyFirstVersion(draft);
        }
        invoke(apiId, draft.version(), tokenA);
    }
}

@Testcontainers
@Isolated
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class ApiBearerManagementDisabledApiTests extends BearerManagementSupport {
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    // 不提供再次发布开关，验证应用默认值。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        database(registry, postgres);
    }

    // 关闭再次发布仍可复制 A 并暂存 B，拒绝新版本后 V1 历史、指针和实际认证都不变。
    @Test
    void permitsCopyAndReplacementButKeepsV1Live() throws Exception {
        var draft = target(Source.WORKING);
        createWithA(draft);
        var saved = json(admin.send(save(draft, 0, bearer().put("upstreamToken", tokenB)).request(admin)), 200);
        var before = rows();
        problem(admin.send(publish(draft, 1).request(admin)), 409, "API_REPUBLICATION_DISABLED");
        assertThat(rows().equals(before)).as("No disabled publication").isTrue();
        assertThat(readDraft(draft, 1, configured(), "EDITABLE").equals(saved)).isTrue();
        assertThat(json(admin.get(APIS + draft.apiId()), 200).path("versionNumber").asInt()).isOne();
        verifyFirstVersion(draft);
        problem(admin.get(receiptPath(draft.apiId(), draft.id())), 404, "DRAFT_NOT_PUBLISHED");
        invoke(draft.apiId(), 1, tokenA);
    }
}

@ExtendWith(OutputCaptureExtension.class)
abstract class BearerManagementSupport extends WorkingDraftHttpTestSupport {
    @AutoClose static HttpsUpstream stock;
    @AutoClose final Browser admin = new Browser();
    @AutoClose final Browser owner = new Browser();
    final String tokenA = UUID.randomUUID() + ".~+/==";
    final String tokenB = UUID.randomUUID() + "_-=";
    private int expectedCalls;

    enum Source { INITIAL, WORKING }

    record Draft(String id, String path, JsonNode first) {
        // 初始来源发布前还没有 API 编号和 V1 回执。
        boolean initial() { return first == null; }

        // 工作来源始终沿用首次发布给出的 API 编号。
        String apiId() { return first.path("apiId").asText(); }

        // 本组工作来源均以 V1 为基准。
        int version() { return initial() ? 1 : 2; }

        // 初始来源必须通过编辑入口读取修订。
        String edit() { return initial() ? path + "/edit" : path; }
    }

    enum Operation { DRAFT_CREATE, WORKING_DRAFT_CREATE, DRAFT_UPDATE, DRAFT_PUBLISH }

    record Write(String path, Operation operation, String body) {
        // 只有整体保存使用 PUT，其余命令使用 POST。
        String method() { return operation == Operation.DRAFT_UPDATE ? "PUT" : "POST"; }

        // 认证和 CSRF 均来自当前请求方自己的会话。
        HttpRequest.Builder request(Browser actor) throws Exception {
            return actor.jsonRequest(path, method(), body, actor.csrf());
        }

        // 失败诊断不打印含凭据的正文。
        @Override public String toString() { return operation + " " + path; }
    }

    // 每个隔离上下文在创建应用前安装独立的临时证书。
    @BeforeAll
    static void startStock(@TempDir Path directory) throws Exception {
        stock = new HttpsUpstream(directory, "{}".getBytes(UTF_8));
    }

    // 两种开关状态都使用当前上游夹具的临时部署密钥。
    @DynamicPropertySource
    static void keyFile(DynamicPropertyRegistry registry) {
        registry.add("api.upstream-token.key-file", stock::keyFile);
    }

    // 各用例独立登录管理员与普通用户，并记录本次上游请求基线。
    @BeforeEach
    void login() throws Exception {
        ApiWorkingDraftTestFaults.reset();
        expectedCalls = stock.requests().size();
        admin.login("admin");
        String name = "bearer-owner-" + UUID.randomUUID();
        account(name);
        owner.login(name);
    }

    // 通过公开管理接口创建普通账号，是否提权由相应场景决定。
    String account(String name) throws Exception {
        return json(admin.write("/api/admin/users", "POST", mapper.createObjectNode()
                .put("username", name).put("password", PASSWORD).toString()), 201).path("id").asText();
    }

    // 管理操作零上游请求，日志和错误信息都不输出两份临时凭据。
    @AfterEach
    void checkOutputs(CapturedOutput output) {
        ApiWorkingDraftTestFaults.reset();
        assertThat(stock.requests().size()).isEqualTo(expectedCalls);
        assertThat(output.getAll().contains(tokenA) || output.getAll().contains(tokenB)).isFalse();
    }

    // 在解析任何管理回执前先阻止测试失败信息暴露 Token。
    @Override
    JsonNode json(HttpResponse<String> response, int status) throws Exception {
        String text = response.headers().map() + response.body();
        assertThat(text.contains(tokenA) || text.contains(tokenB)).isFalse();
        return super.json(response, status);
    }

    // 原始配置省略超时，只有发布后才应出现有效默认值。
    ObjectNode bearer() {
        return completeContent().put("upstreamBaseUrl", stock.origin()).put("upstreamAuth", "BEARER");
    }

    // 所有可见配置均只包含凭据是否存在的标志。
    ObjectNode configured() {
        return bearer().put("upstreamTokenConfigured", true);
    }

    // 默认从未填写超时的 V1 复制工作来源。
    Draft target(Source source) throws Exception {
        return target(source, bearer());
    }

    // 初始来源只分配编号，工作来源先用指定的原始配置发布 V1/A。
    Draft target(Source source, ObjectNode firstConfig) throws Exception {
        String id = UUID.randomUUID().toString();
        if (source == Source.INITIAL) return new Draft(id, DRAFTS + "/" + id, null);
        var api = initialApi(admin, firstConfig.deepCopy().put("upstreamToken", tokenA));
        verifyVersion(api.version(), new Draft(api.sourceId(), DRAFTS + "/" + api.sourceId(), null), 0,
                firstConfig.deepCopy().put("upstreamTokenConfigured", true));
        return new Draft(id, sourcePath(api.apiId(), id), api.version());
    }

    // 初始命令提交凭据，复制命令只能提交编号和基准。
    Write create(Draft draft, String token) {
        return draft.initial()
                ? new Write(DRAFTS, Operation.DRAFT_CREATE, bearer().put("id", draft.id()).put("upstreamToken", token).toString())
                : new Write(APIS + draft.apiId() + "/working-drafts", Operation.WORKING_DRAFT_CREATE, createCommand(draft.id(), 1));
    }

    // 默认配置不把生效的 30 秒当作显式输入。
    void createWithA(Draft draft) throws Exception {
        createWithA(draft, configured());
    }

    // 在首次保存前逐字段核对新建回执和读回的原始配置。
    void createWithA(Draft draft, ObjectNode expected) throws Exception {
        var created = json(admin.send(create(draft, tokenA).request(admin)), 201);
        var read = readDraft(draft, 0, expected, "EDITABLE");
        assertThat(created.equals(draft.initial() ? read.path("draft") : read)).isTrue();
    }

    // 两类 PUT 的配置分别位于根对象和 configuration。
    Write save(Draft draft, int revision, ObjectNode input) {
        return new Write(draft.path(), Operation.DRAFT_UPDATE, draft.initial()
                ? input.put("revision", revision).toString() : saveCommand(revision, input));
    }

    // 发布只提交管理员已读的修订，不携带凭据。
    Write publish(Draft draft, int revision) {
        return new Write(draft.path() + "/publication", Operation.DRAFT_PUBLISH, "{\"revision\":" + revision + "}");
    }

    // 全量比对两个编辑入口的元数据和存储中的原始超时，失败时不打印正文。
    JsonNode readDraft(Draft draft, int revision, ObjectNode metadata, String state) throws Exception {
        var expected = mapper.createObjectNode().put("revision", revision);
        if (draft.initial()) {
            expected.set("draft", metadata.deepCopy().put("id", draft.id()).put("status", "DRAFT"));
        } else {
            expected.put("id", draft.id()).put("apiId", draft.apiId()).put("baseVersionNumber", 1).put("state", state);
            expected.set("configuration", metadata);
        }
        var detail = json(admin.get(draft.edit()), 200);
        assertThat(expected.equals(detail)).as("Raw metadata at revision %d", revision).isTrue();
        assertThat(jdbc.queryForObject("SELECT timeout_seconds FROM api_draft WHERE id=?", Integer.class,
                UUID.fromString(draft.id()))).isEqualTo(metadata.has("timeoutSeconds") ? 30 : null);
        return detail;
    }

    // 校验版本的来源、修订、认证元数据与默认超时标志。
    String verifyVersion(JsonNode receipt, Draft draft, int revision, ObjectNode raw) {
        String apiId = draft.initial() ? receipt.path("apiId").asText() : draft.apiId();
        var expected = mapper.createObjectNode().put("apiId", apiId).put("sourceDraftId", draft.id())
                .put("sourceRevision", revision).put("versionNumber", draft.version());
        expected.set("configuration", raw.deepCopy().put("timeoutSeconds", 30)
                .put("timeoutDefaulted", !raw.has("timeoutSeconds")));
        assertThat(expected.equals(receipt)).as("Published metadata for V%d", draft.version()).isTrue();
        return apiId;
    }

    // 新来源的管理状态不改变原来源的 V1 历史。
    void verifyFirstVersion(Draft draft) throws Exception {
        String history = receiptPath(draft.apiId(), draft.first().path("sourceDraftId").asText());
        assertThat(json(admin.get(history), 200).equals(draft.first())).isTrue();
    }

    // 逐行快照包含密文、修订、活动槽、当前指针及所有历史版本。
    List<String> rows() {
        return jdbc.queryForList("""
                SELECT to_jsonb(d)::text FROM api_draft d
                UNION ALL SELECT to_jsonb(v)::text FROM api_config_version v
                UNION ALL SELECT to_jsonb(a)::text FROM platform_api a
                UNION ALL SELECT to_jsonb(w)::text FROM api_working_draft w
                ORDER BY 1
                """, String.class);
    }

    // 无 Cookie 的独立客户端只携带个人 Key，HTTPS 上游必须只收到对应版本的唯一凭据。
    void invoke(String apiId, int version, String token) throws Exception {
        var key = json(owner.write("/api/keys", "POST", "{\"id\":\"" + UUID.randomUUID() + "\"}"), 201);
        try (var caller = HttpClient.newHttpClient()) {
            assertThat(caller.cookieHandler()).isEmpty();
            var request = admin.request("/api/invoke/" + apiId)
                    .header("Authorization", "Bearer " + key.path("secret").asText()).GET().build();
            assertThat(stock.requests().size()).isEqualTo(expectedCalls);
            var response = caller.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().allValues("X-API-Version")).containsExactly(Integer.toString(version));
            assertThat(response.headers().allValues("X-API-Response-Source")).containsExactly("upstream");
            var requests = stock.requests();
            assertThat(requests.size()).isEqualTo(++expectedCalls);
            assertThat(requests.getLast().headers().allValues("Authorization").equals(List.of("Bearer " + token)))
                    .as("Only the V%d credential", version).isTrue();
        }
    }
}
