package platform.identity;

import java.net.CookieManager;
import java.net.Socket;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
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
class ApiWorkingDraftFaultApiTests extends WorkingDraftHttpTestSupport {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @Autowired AuthApiTests.MutableClock clock;

    // 故障测试独占数据库，生产上下文不加载注入器。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) { database(registry, postgres); }

    // 每个故障必须由本次 HTTP 命中，不能复用历史计数。
    @BeforeEach
    void resetFaults() { clock.setInstant(AuthApiTests.TEST_NOW); ApiWorkingDraftTestFaults.reset(); }

    // 断言失败也释放所有已安装的同步点。
    @AfterEach
    void releaseGates() {
        if (ApiWorkingDraftTestFaults.gate != null) ApiWorkingDraftTestFaults.gate.release();
        if (AccountStatusTestFaults.gate != null) AccountStatusTestFaults.gate.resume.countDown();
    }

    // 每个真实写步骤既覆盖 SQL 后故障，也覆盖不符合约定的影响行数。
    static Stream<Arguments> writeFaults() {
        return Stream.of(ApiWorkingDraftTestFaults.Step.SOURCE_INSERT, ApiWorkingDraftTestFaults.Step.SLOT_INSERT,
                ApiWorkingDraftTestFaults.Step.SOURCE_UPDATE, ApiWorkingDraftTestFaults.Step.VERSION_INSERT,
                ApiWorkingDraftTestFaults.Step.POINTER_UPDATE, ApiWorkingDraftTestFaults.Step.SLOT_DELETE,
                ApiWorkingDraftTestFaults.Step.REFERENCE_CHECK).flatMap(step ->
                (step == ApiWorkingDraftTestFaults.Step.REFERENCE_CHECK ? Stream.of("rollback")
                        : Stream.of("rollback", "zero", "two")).map(mode -> Arguments.of(step, mode)));
    }

    // L-A11：真实写入曾发生，任一步失败仍须原子回滚来源、版本、指针与活动槽。
    @ParameterizedTest
    @MethodSource("writeFaults")
    void failedWritesAndWrongAffectedRowsRollbackTheWholeCommand(ApiWorkingDraftTestFaults.Step step,
                                                                 String mode) throws Exception {
        String operation = switch (step) {
            case SOURCE_INSERT, SLOT_INSERT -> "create";
            case SOURCE_UPDATE -> "update";
            default -> "publish";
        };
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            String source = sourcePath(api.apiId(), id);
            if (!operation.equals("create")) create(admin, api.apiId(), id);
            String marker = mode + ":" + step.name();
            var response = admin.send(command(admin, api.apiId(), id, operation)
                    .header(ApiWorkingDraftTestFaults.HEADER, marker));
            problem(response, 503, failureCode(operation, false));
            assertThat(ApiWorkingDraftTestFaults.hits(marker)).isEqualTo(1);
            assertThat(json(admin.get(APIS + api.apiId()), 200).path("versionNumber").intValue()).isEqualTo(1);
            assertThat(json(admin.get(receiptPath(api.apiId(), api.sourceId())), 200)).isEqualTo(api.version());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(1L);
            if (operation.equals("create")) {
                problem(admin.get(source), 404, "WORKING_DRAFT_NOT_FOUND");
                problem(admin.get(APIS + api.apiId() + "/working-draft"), 404, "WORKING_DRAFT_NOT_FOUND");
                assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft", Long.class)).isEqualTo(1L);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM api_working_draft", Long.class)).isZero();
                create(admin, api.apiId(), id);
            } else {
                assertSource(json(admin.get(source), 200), api.apiId(), id, 1, 0, "EDITABLE", api.raw());
                problem(admin.get(receiptPath(api.apiId(), id)), 404, "DRAFT_NOT_PUBLISHED");
                assertThat(jdbc.queryForObject("SELECT count(*) FROM api_working_draft", Long.class)).isEqualTo(1L);
                JsonNode retried = json(admin.send(command(admin, api.apiId(), id, operation)), 200);
                assertThat(retried.path(operation.equals("update") ? "revision" : "versionNumber").intValue())
                        .isEqualTo(operation.equals("update") ? 1 : 2);
            }
        }
    }

    // 开始事务失败明确未写入，仍保留可由管理员主动重提的来源与修订。
    @ParameterizedTest
    @ValueSource(strings = {"create", "update", "publish"})
    void beginFailureIsConfirmedFailure(String operation) throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            if (!operation.equals("create")) create(admin, api.apiId(), id);
            problem(admin.send(command(admin, api.apiId(), id, operation)
                    .header(AccountStatusTestFaults.HEADER, "begin")), 503, failureCode(operation, false));
            if (operation.equals("create")) problem(admin.get(sourcePath(api.apiId(), id)), 404, "WORKING_DRAFT_NOT_FOUND");
            else assertSource(json(admin.get(sourcePath(api.apiId(), id)), 200), api.apiId(), id, 1, 0, "EDITABLE", api.raw());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(1L);
        }
    }

    // 提交确认丢失不能覆盖真实提交；只读核对后原编号重放保留既有结果。
    @ParameterizedTest
    @ValueSource(strings = {"create", "update", "publish"})
    void commitConfirmationLossIsUnknownAndReadsExposeTheCommittedFact(String operation) throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            if (!operation.equals("create")) create(admin, api.apiId(), id);
            problem(admin.send(command(admin, api.apiId(), id, operation)
                    .header(AccountStatusTestFaults.HEADER, "commit")), 503, failureCode(operation, true));
            JsonNode observed = committedFact(admin, api.apiId(), id, operation);
            if (operation.equals("update")) {
                problem(admin.send(command(admin, api.apiId(), id, operation)), 409, "DRAFT_REVISION_CONFLICT");
            } else {
                assertThat(json(admin.send(command(admin, api.apiId(), id, operation)), 200)).isEqualTo(observed);
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft", Long.class)).isEqualTo(2L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class))
                    .isEqualTo(operation.equals("publish") ? 2L : 1L);
        }
    }

    // 事务结束未知优先于回调中预备的冲突，不把不确定结局伪装为普通拒绝。
    @Test
    void completionFailureOverridesPreparedRevisionConflict() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            create(admin, api.apiId(), id);
            json(admin.send(command(admin, api.apiId(), id, "update")), 200);
            problem(admin.send(command(admin, api.apiId(), id, "update")
                    .header(AccountStatusTestFaults.HEADER, "commit")), 503, "DRAFT_UPDATE_OUTCOME_UNKNOWN");
            assertThat(json(admin.get(sourcePath(api.apiId(), id)), 200).path("revision").intValue()).isEqualTo(1);
        }
    }

    // 客户端在真实提交后断开，后续只 GET 原编号，不因没有 HTTP 回执重发命令。
    @ParameterizedTest
    @ValueSource(strings = {"create", "update", "publish"})
    void lostHttpResponseIsRecoveredByReadingOriginalSource(String operation) throws Exception {
        try (var admin = new Browser(); var socket = new Socket("localhost", port)) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            if (!operation.equals("create")) create(admin, api.apiId(), id);
            String token = admin.csrf();
            var cookies = (CookieManager) admin.client.cookieHandler().orElseThrow();
            String cookie = cookies.getCookieStore().getCookies().stream().filter(value -> value.getName().equals("SESSION"))
                    .findFirst().orElseThrow().getValue();
            String body = body(id, operation);
            String method = operation.equals("update") ? "PUT" : "POST";
            String path = path(api.apiId(), id, operation);
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            String headers = method + " " + path + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + bytes.length + "\r\nCookie: SESSION=" + cookie + "\r\nX-CSRF-TOKEN: " + token
                    + "\r\n" + AccountStatusTestFaults.HEADER + ": response-lost\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(bytes);
            socket.getOutputStream().flush();
            try {
                gate.awaitReached();
                socket.close();
                committedFact(admin, api.apiId(), id, operation);
            } finally { gate.resume.countDown(); }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft", Long.class)).isEqualTo(2L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class))
                    .isEqualTo(operation.equals("publish") ? 2L : 1L);
        }
    }

    // 提交前读不到来源不证明请求失败；同一在途创建提交后可按原编号查到。
    @Test
    void missingSourceBeforeCommitAndReadFaultDoNotCauseAnotherWrite() throws Exception {
        try (var admin = new Browser(); var observer = new Browser()) {
            admin.login("admin"); observer.login("admin");
            var api = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var pending = admin.client.sendAsync(command(admin, api.apiId(), id, "create")
                    .header(AccountStatusTestFaults.HEADER, "draft-before-commit").build(), HttpResponse.BodyHandlers.ofString());
            try {
                gate.awaitReached();
                problem(observer.get(sourcePath(api.apiId(), id)), 404, "WORKING_DRAFT_NOT_FOUND");
                problem(observer.send(observer.request(sourcePath(api.apiId(), id)).GET()
                        .header(ApiWorkingDraftTestFaults.HEADER, "read-fail")), 503, "DRAFT_READ_FAILED");
                assertThat(ApiWorkingDraftTestFaults.hits("read-fail")).isEqualTo(1);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft", Long.class)).isEqualTo(1L);
            } finally { gate.resume.countDown(); }
            JsonNode created = json(pending.get(10, TimeUnit.SECONDS), 201);
            assertThat(json(observer.get(sourcePath(api.apiId(), id)), 200)).isEqualTo(created);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft", Long.class)).isEqualTo(2L);
        }
    }

    // 已发布历史读取故障与未形成结果明确区分，不把损坏读取显示成 404。
    @Test
    void historicalReadFailureIsNotNotPublished() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            create(admin, api.apiId(), id);
            JsonNode published = json(admin.send(command(admin, api.apiId(), id, "publish")), 200);
            problem(admin.send(admin.request(receiptPath(api.apiId(), id)).GET()
                    .header(ApiWorkingDraftTestFaults.HEADER, "read-fail")), 503, "DRAFT_PUBLICATION_READ_FAILED");
            assertThat(ApiWorkingDraftTestFaults.hits("read-fail")).isEqualTo(1);
            assertThat(json(admin.get(receiptPath(api.apiId(), id)), 200)).isEqualTo(published);
        }
    }

    // 未提交的新版本、当前引用和槽删除不能分别泄露给并发只读请求。
    @Test
    void readersSeeOneCommittedPublicationStateWhileTheWriteIsPaused() throws Exception {
        try (var admin = new Browser(); var observer = new Browser()) {
            admin.login("admin"); observer.login("admin");
            var api = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            create(admin, api.apiId(), id);
            var gate = ApiWorkingDraftTestFaults.pause();
            var pending = admin.client.sendAsync(command(admin, api.apiId(), id, "publish")
                    .header(ApiWorkingDraftTestFaults.HEADER, "pause:SLOT_DELETE").build(), HttpResponse.BodyHandlers.ofString());
            try {
                gate.awaitEntered();
                assertThat(ApiWorkingDraftTestFaults.hits("pause:SLOT_DELETE")).isEqualTo(1);
                assertSource(json(observer.get(sourcePath(api.apiId(), id)), 200), api.apiId(), id, 1, 0, "EDITABLE", api.raw());
                assertSource(json(observer.get(APIS + api.apiId() + "/working-draft"), 200), api.apiId(), id, 1, 0, "EDITABLE", api.raw());
                problem(observer.get(receiptPath(api.apiId(), id)), 404, "DRAFT_NOT_PUBLISHED");
                assertThat(json(observer.get(APIS + api.apiId()), 200).path("versionNumber").intValue()).isEqualTo(1);
            } finally { gate.release(); }
            JsonNode published = json(pending.get(10, TimeUnit.SECONDS), 200);
            assertThat(json(observer.get(receiptPath(api.apiId(), id)), 200)).isEqualTo(published);
            assertSource(json(observer.get(sourcePath(api.apiId(), id)), 200), api.apiId(), id, 1, 0, "FROZEN", api.raw());
            problem(observer.get(APIS + api.apiId() + "/working-draft"), 404, "WORKING_DRAFT_NOT_FOUND");
        }
    }

    // 正常准备工作来源始终经过公开 HTTP。
    private void create(Browser admin, String api, String id) throws Exception {
        json(admin.write(APIS + api + "/working-drafts", "POST", createCommand(id, 1)), 201);
    }

    // 统一三个命令的测试输入，所有错误期待仍来自契约。
    private java.net.http.HttpRequest.Builder command(Browser admin, String api, String id, String operation) throws Exception {
        return admin.jsonRequest(path(api, id, operation), operation.equals("update") ? "PUT" : "POST", body(id, operation), admin.csrf());
    }

    // 每次写命令使用同一已读取修订，不在失败后自动更新输入。
    private String body(String id, String operation) {
        return switch (operation) {
            case "create" -> createCommand(id, 1);
            case "update" -> saveCommand(0, completeContent().put("name", "已提交修改"));
            default -> "{\"revision\":0}";
        };
    }

    // 地址按公开资源归属构造，不查询服务内部状态。
    private String path(String api, String id, String operation) {
        return operation.equals("create") ? APIS + api + "/working-drafts"
                : sourcePath(api, id) + (operation.equals("publish") ? "/publication" : "");
    }

    // 错误分类区分已回滚和确认丢失，不能从实际响应反推期望。
    private static String failureCode(String operation, boolean unknown) {
        String prefix = switch (operation) {
            case "create" -> "WORKING_DRAFT_CREATE";
            case "update" -> "DRAFT_UPDATE";
            default -> "DRAFT_PUBLISH";
        };
        return prefix + (unknown ? "_OUTCOME_UNKNOWN" : "_FAILED");
    }

    // 只读核对明确验证保存修订或该来源的不可变历史，不读当前指针冒充历史。
    private JsonNode committedFact(Browser admin, String api, String id, String operation) throws Exception {
        JsonNode observed = json(admin.get(operation.equals("publish") ? receiptPath(api, id) : sourcePath(api, id)), 200);
        assertThat(observed.path(operation.equals("publish") ? "sourceDraftId" : "id").asText()).isEqualTo(id);
        assertThat(observed.path(operation.equals("publish") ? "versionNumber" : "revision").longValue())
                .isEqualTo(operation.equals("publish") ? 2 : operation.equals("update") ? 1 : 0);
        if (operation.equals("update")) assertThat(observed.path("configuration").path("name").asText()).isEqualTo("已提交修改");
        return observed;
    }
}
