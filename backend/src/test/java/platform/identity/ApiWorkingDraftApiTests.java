package platform.identity;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

// 新来源的正常发布显式开启；默认关闭行为由独立应用上下文验证。
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"identity.session.secure-cookie=false", "api.publication.republish-enabled=true"})
class ApiWorkingDraftApiTests extends WorkingDraftHttpTestSupport {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    // 本类独占数据库与引导管理员。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        database(registry, postgres);
    }

    // 通过成功与拒绝断言后生成六个新端点的安全示例，查询令牌探针不进入文档。
    @Test
    void documentsVerifiedWorkingSourceLifecycle() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var raw = completeContent();
            var api = initialApi(admin, raw);
            String id = UUID.randomUUID().toString();
            String path = sourcePath(api.apiId(), id);
            String createBody = createCommand(id, 1);
            var created = admin.write(APIS + api.apiId() + "/working-drafts", "POST", createBody);
            JsonNode source = json(created, 201);
            assertSource(source, api.apiId(), id, 1, 0, "EDITABLE", raw);
            assertThat(created.headers().firstValue("Location").orElseThrow()).isEqualTo(path);
            AuthDocumentation.documentDraft("working-draft-create", created, admin.session(), createBody, mapper);
            var active = admin.get(APIS + api.apiId() + "/working-draft");
            assertThat(json(active, 200)).isEqualTo(source);
            AuthDocumentation.documentDraft("working-draft-active", active, admin.session(), "", mapper);
            var changed = raw.deepCopy().put("name", "库存查询第二版");
            String saveBody = saveCommand(0, changed);
            var saved = admin.write(path, "PUT", saveBody);
            assertSource(json(saved, 200), api.apiId(), id, 1, 1, "EDITABLE", changed);
            AuthDocumentation.documentDraft("working-draft-save", saved, admin.session(), saveBody, mapper);
            var published = admin.write(path + "/publication", "POST", "{\"revision\":1}");
            JsonNode receipt = json(published, 200);
            assertThat(receipt.propertyNames()).containsExactlyInAnyOrder("apiId", "versionNumber", "sourceDraftId", "sourceRevision", "configuration");
            assertThat(receipt.path("apiId").asText()).isEqualTo(api.apiId());
            assertThat(receipt.path("versionNumber").intValue()).isEqualTo(2);
            assertThat(receipt.path("sourceDraftId").asText()).isEqualTo(id);
            assertThat(receipt.path("sourceRevision").longValue()).isEqualTo(1);
            AuthDocumentation.documentDraft("working-draft-publish", published, admin.session(), "{\"revision\":1}", mapper);
            var frozen = admin.get(path);
            assertSource(json(frozen, 200), api.apiId(), id, 1, 1, "FROZEN", changed);
            AuthDocumentation.documentDraft("working-draft-source", frozen, admin.session(), "", mapper);
            var historical = admin.get(receiptPath(api.apiId(), id));
            assertThat(json(historical, 200)).isEqualTo(receipt);
            AuthDocumentation.documentDraft("working-draft-receipt", historical, admin.session(), "", mapper);
            var rejected = admin.write(path, "PUT", saveBody);
            problem(rejected, 409, "DRAFT_ALREADY_PUBLISHED", "此来源已形成配置版本，无法继续修改。");
            AuthDocumentation.documentDraft("working-draft-frozen", rejected, admin.session(), saveBody, mapper);
        }
    }

    // L-A3、L-A4：复制原始值，另一管理员取回既有来源而不重置内容或修订。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void createsSharedSourceFromRawInputWithoutInjectingPublishedDefaults(boolean explicitTimeout) throws Exception {
        try (var admin = new Browser(); var other = new Browser()) {
            admin.login("admin");
            createAccount(admin, other, true);
            var raw = completeContent().put("description", "保留原始配置")
                    .put("requestExample", " { \"n\":9007199254740993, \"scale\":1e9999 } ")
                    .put("responseExample", "null");
            raw.set("inputFields", mapper.readTree("""
                    [{"location":"QUERY","name":"second","type":"STRING","required":false},
                     {"location":"QUERY","name":"first","type":"NUMBER","required":false}]
                    """));
            if (explicitTimeout) raw.put("timeoutSeconds", 30);
            var api = initialApi(admin, raw);
            String id = UUID.randomUUID().toString();
            String collection = APIS + api.apiId() + "/working-drafts";
            String path = sourcePath(api.apiId(), id);

            var created = admin.write(collection, "POST", createCommand(id, 1));
            JsonNode source = json(created, 201);
            assertSource(source, api.apiId(), id, 1, 0, "EDITABLE", raw);
            assertThat(created.headers().firstValue("Location").orElseThrow()).isEqualTo(path);
            assertThat(json(other.get(path), 200)).isEqualTo(source);
            assertThat(json(other.get(APIS + api.apiId() + "/working-draft"), 200)).isEqualTo(source);

            var changed = raw.deepCopy().put("name", "另一管理员已保存");
            JsonNode saved = json(other.write(path, "PUT", saveCommand(0, changed)), 200);
            assertSource(saved, api.apiId(), id, 1, 1, "EDITABLE", changed);
            String unusedId = UUID.randomUUID().toString();
            var existing = admin.write(collection, "POST", createCommand(unusedId, 1));
            assertThat(json(existing, 200)).isEqualTo(saved);
            assertThat(existing.headers().firstValue("Location").orElseThrow()).isEqualTo(path);
            assertThat(json(admin.write(collection, "POST", createCommand(id, 1)), 200)).isEqualTo(saved);
            problem(admin.get(sourcePath(api.apiId(), unusedId)), 404, "WORKING_DRAFT_NOT_FOUND",
                    "本次未查到此 API 的工作草稿。");
            assertThat(json(admin.get(DRAFTS + "/" + api.sourceId() + "/publication"), 200)).isEqualTo(api.version());
        }
    }

    // L-A3：读取不存在的活动来源没有写副作用，并区分已存在 API 与来源归属。
    @Test
    void readDoesNotCreateAndUnifiedReceiptRecognizesInitialV1Ownership() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String absent = UUID.randomUUID().toString();
            problem(admin.get(APIS + api.apiId() + "/working-draft"), 404, "WORKING_DRAFT_NOT_FOUND");
            problem(admin.get(sourcePath(api.apiId(), absent)), 404, "WORKING_DRAFT_NOT_FOUND");
            problem(admin.get(sourcePath(api.apiId(), api.sourceId())), 404, "WORKING_DRAFT_NOT_FOUND");
            assertThat(json(admin.get(receiptPath(api.apiId(), api.sourceId())), 200)).isEqualTo(api.version());
            json(admin.write(DRAFTS, "POST", "{\"id\":\"" + absent + "\",\"name\":\"未首次发布\"}"), 201);
            problem(admin.get(receiptPath(api.apiId(), absent)), 404, "DRAFT_NOT_FOUND", "本次未查到此 API 的来源。");
            problem(admin.get(APIS + UUID.randomUUID() + "/working-draft"), 404, "ADMIN_API_NOT_FOUND", "本次未查到此 API。");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft", Long.class)).isEqualTo(2L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(1L);
        }
    }

    // L-A4、L-A5：整体保存保留部分配置并递增修订，旧修订不能覆盖，线上仍为 V1。
    @Test
    void replacesSavedConfigurationAndRejectsStaleRevisionWithoutChangingCurrentVersion() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent().put("description", "旧说明").put("timeoutSeconds", 7));
            String id = UUID.randomUUID().toString();
            String path = sourcePath(api.apiId(), id);
            json(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(id, 1)), 201);
            var partial = mapper.createObjectNode().put("name", "等待补全");
            partial.set("inputFields", mapper.readTree("[{}]"));
            var submitted = partial.deepCopy().putNull("description").putNull("timeoutSeconds");
            JsonNode saved = json(admin.write(path, "PUT", saveCommand(0, submitted)), 200);
            assertSource(saved, api.apiId(), id, 1, 1, "EDITABLE", partial);
            problem(admin.write(path, "PUT", saveCommand(0, completeContent().put("name", "过时覆盖"))),
                    409, "DRAFT_REVISION_CONFLICT", "草稿已被修改，请重新读取后再提交。");
            assertThat(json(admin.get(path), 200)).isEqualTo(saved);
            JsonNode repeated = json(admin.write(path, "PUT", saveCommand(1, partial)), 200);
            assertSource(repeated, api.apiId(), id, 1, 2, "EDITABLE", partial);
            problem(admin.write(path + "/publication", "POST", "{\"revision\":1}"), 409, "DRAFT_REVISION_CONFLICT");
            JsonNode invalid = problem(admin.write(path + "/publication", "POST", "{\"revision\":2}"),
                    422, "DRAFT_NOT_PUBLISHABLE", "请补齐草稿并保存后再发布。");
            assertThat(invalid.path("errors").valueStream().map(error -> error.path("field").asText()).toList())
                    .contains("configuration.method", "configuration.upstreamBaseUrl", "configuration.upstreamPath",
                            "configuration.upstreamAuth", "configuration.inputFields[0].required");
            JsonNode state = json(admin.get(APIS + api.apiId()), 200);
            assertThat(state.path("versionNumber").intValue()).isEqualTo(1);
            assertThat(state.path("sourceDraftId").asText()).isEqualTo(api.sourceId());
            JsonNode catalog = json(admin.get("/api/catalog/" + api.apiId()), 200);
            assertThat(catalog.path("versionNumber").intValue()).isEqualTo(1);
            assertThat(catalog.path("name").asText()).isEqualTo(api.raw().path("name").asText());
            assertThat(json(admin.get(DRAFTS + "/" + api.sourceId() + "/publication"), 200)).isEqualTo(api.version());
            problem(admin.get(receiptPath(api.apiId(), id)), 404, "DRAFT_NOT_PUBLISHED", "本次尚未查到配置版本。");
        }
    }

    // L-A6、L-A7、L-A8：发布使用同一 API，冻结原来源，后续版本与旧回放各保留自己的历史。
    @Test
    void publishesV2AndV3WithStableIdentityAndImmutableSourceReceipts() throws Exception {
        try (var admin = new Browser(); var observer = new Browser()) {
            admin.login("admin");
            observer.login("admin");
            var api = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            String collection = APIS + api.apiId() + "/working-drafts";
            String path = sourcePath(api.apiId(), id);
            json(admin.write(collection, "POST", createCommand(id, 1)), 201);
            var changed = completeContent().put("name", "发布第二版").put("upstreamPath", "/stock-v2")
                    .put("timeoutSeconds", 7).put("responseExample", " { \"version\": 2 } ");
            json(admin.write(path, "PUT", saveCommand(0, changed)), 200);
            var effective = changed.deepCopy().put("timeoutDefaulted", false);
            var v2 = mapper.createObjectNode().put("apiId", api.apiId()).put("versionNumber", 2)
                    .put("sourceDraftId", id).put("sourceRevision", 1);
            v2.set("configuration", effective);
            assertThat(json(admin.write(path + "/publication", "POST", "{\"revision\":1}"), 200)).isEqualTo(v2);
            assertThat(json(observer.get(receiptPath(api.apiId(), id)), 200)).isEqualTo(v2);
            assertSource(json(observer.get(path), 200), api.apiId(), id, 1, 1, "FROZEN", changed);
            problem(admin.get(APIS + api.apiId() + "/working-draft"), 404, "WORKING_DRAFT_NOT_FOUND");
            problem(admin.write(path, "PUT", saveCommand(0, changed)), 409, "DRAFT_ALREADY_PUBLISHED",
                    "此来源已形成配置版本，无法继续修改。");

            String nextId = UUID.randomUUID().toString();
            String nextPath = sourcePath(api.apiId(), nextId);
            JsonNode next = json(admin.write(collection, "POST", createCommand(nextId, 2)), 201);
            assertSource(next, api.apiId(), nextId, 2, 0, "EDITABLE", changed);
            assertThat(json(admin.write(path + "/publication", "POST", "{\"revision\":0}"), 200)).isEqualTo(v2);
            var v3 = v2.deepCopy().put("versionNumber", 3).put("sourceDraftId", nextId).put("sourceRevision", 0);
            assertThat(json(admin.write(nextPath + "/publication", "POST", "{\"revision\":0}"), 200)).isEqualTo(v3);
            assertThat(json(admin.write(path + "/publication", "POST", "{\"revision\":0}"), 200)).isEqualTo(v2);
            assertThat(json(admin.get(receiptPath(api.apiId(), api.sourceId())), 200)).isEqualTo(api.version());
            assertThat(json(admin.get(DRAFTS + "/" + api.sourceId() + "/publication"), 200)).isEqualTo(api.version());

            JsonNode state = json(admin.get(APIS + api.apiId()), 200);
            assertThat(state.path("apiId").asText()).isEqualTo(api.apiId());
            assertThat(state.path("invocationPath").asText()).isEqualTo("/api/invoke/" + api.apiId());
            assertThat(state.path("versionNumber").intValue()).isEqualTo(3);
            assertThat(state.path("sourceDraftId").asText()).isEqualTo(nextId);
            JsonNode catalog = json(observer.get("/api/catalog/" + api.apiId()), 200);
            assertThat(catalog.path("versionNumber").intValue()).isEqualTo(3);
            assertThat(catalog.path("invocationPath").asText()).isEqualTo("/api/invoke/" + api.apiId());
            assertThat(json(observer.get("/api/catalog"), 200).path("items").size()).isEqualTo(1);
            var replayedCreate = admin.write(collection, "POST", createCommand(id, 1));
            assertSource(json(replayedCreate, 200), api.apiId(), id, 1, 1, "FROZEN", changed);
            assertThat(replayedCreate.headers().firstValue("Location").orElseThrow()).isEqualTo(path);
            json(admin.write(APIS + api.apiId() + "/unpublish", "POST", ""), 200);
            assertThat(json(admin.write(path + "/publication", "POST", "{\"revision\":0}"), 200)).isEqualTo(v2);
            assertThat(json(observer.get(receiptPath(api.apiId(), nextId)), 200)).isEqualTo(v3);
        }
    }

    // L-A3：编号冲突和基准冲突不能被“已有共享来源”的成功结果遮蔽。
    @Test
    void checksIdOwnershipAndBaseBeforeReturningAnExistingSharedSource() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            var other = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            String otherId = UUID.randomUUID().toString();
            String collection = APIS + api.apiId() + "/working-drafts";
            json(admin.write(collection, "POST", createCommand(id, 1)), 201);
            json(admin.write(APIS + other.apiId() + "/working-drafts", "POST", createCommand(otherId, 1)), 201);
            problem(admin.write(collection, "POST", createCommand(id, 2)), 409, "WORKING_DRAFT_ID_CONFLICT",
                    "此编号已用于其他建立操作，请读取原工作草稿。");
            problem(admin.write(collection, "POST", createCommand(api.sourceId(), 1)), 409, "DRAFT_ID_EXISTS",
                    "编号已存在，本次未新建。");
            problem(admin.write(collection, "POST", createCommand(otherId, 1)), 409, "DRAFT_ID_EXISTS");
            problem(admin.write(collection, "POST", createCommand(UUID.randomUUID().toString(), 2)),
                    409, "WORKING_DRAFT_BASE_CONFLICT", "API 当前版本已变化，请重新读取后确认。");
            json(admin.write(sourcePath(api.apiId(), id) + "/publication", "POST", "{\"revision\":0}"), 200);
            problem(admin.write(collection, "POST", createCommand(UUID.randomUUID().toString(), 1)),
                    409, "WORKING_DRAFT_BASE_CONFLICT");
            assertThat(json(admin.write(collection, "POST", createCommand(id, 1)), 200).path("state").asText()).isEqualTo("FROZEN");
        }
    }

    // L-A12：活动与冻结来源都不能通过旧入口绕过归属，也不能借另一个 API 读取或发布。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void isolatesWorkingSourcesFromInitialDraftRoutesAndOtherApis(boolean frozen) throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            var other = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            String path = sourcePath(api.apiId(), id);
            json(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(id, 1)), 201);
            if (frozen) json(admin.write(path + "/publication", "POST", "{\"revision\":0}"), 200);
            for (String suffix : List.of("", "/edit", "/publication")) {
                problem(admin.get(DRAFTS + "/" + id + suffix), 404, "DRAFT_NOT_FOUND", "本次未查到此编号的草稿。");
            }
            problem(admin.write(DRAFTS + "/" + id, "PUT", completeContent().put("revision", 0).toString()), 404, "DRAFT_NOT_FOUND");
            problem(admin.write(DRAFTS + "/" + id + "/publication", "POST", "{\"revision\":0}"), 404, "DRAFT_NOT_FOUND");
            problem(admin.write(DRAFTS, "POST", completeContent().put("id", id).toString()), 409, "DRAFT_ID_EXISTS");
            var oldIds = json(admin.get(DRAFTS), 200).path("items").valueStream().map(item -> item.path("id").asText()).toList();
            assertThat(oldIds).containsExactlyInAnyOrder(api.sourceId(), other.sourceId());
            String wrongOwnerPath = sourcePath(other.apiId(), id);
            problem(admin.get(wrongOwnerPath), 404, "WORKING_DRAFT_NOT_FOUND");
            problem(admin.write(wrongOwnerPath, "PUT", saveCommand(0, completeContent())), 404, "WORKING_DRAFT_NOT_FOUND");
            problem(admin.write(wrongOwnerPath + "/publication", "POST", "{\"revision\":0}"), 404, "WORKING_DRAFT_NOT_FOUND");
            problem(admin.get(receiptPath(other.apiId(), id)), 404, "DRAFT_NOT_FOUND");
            problem(admin.get(receiptPath(api.apiId(), other.sourceId())), 404, "DRAFT_NOT_FOUND");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_api", Long.class)).isEqualTo(2L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(frozen ? 3L : 2L);
        }
    }

    // L-A10：下架后仍允许建立和保存，状态拒绝先于旧修订且不会恢复目录可见性。
    @Test
    void permitsEditingWhileUnpublishedButRejectsNewPublicationBeforeRevisionConflict() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            json(admin.write(APIS + api.apiId() + "/unpublish", "POST", ""), 200);
            String id = UUID.randomUUID().toString();
            String path = sourcePath(api.apiId(), id);
            json(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(id, 1)), 201);
            var changed = completeContent().put("name", "下架期间编辑");
            assertSource(json(admin.write(path, "PUT", saveCommand(0, changed)), 200), api.apiId(), id, 1, 1, "EDITABLE", changed);
            problem(admin.write(path + "/publication", "POST", "{\"revision\":0}"),
                    409, "API_NOT_PUBLISHED", "API 已下架，不能发布新版本。");
            assertSource(json(admin.get(path), 200), api.apiId(), id, 1, 1, "EDITABLE", changed);
            assertThat(json(admin.get(APIS + api.apiId()), 200).path("status").asText()).isEqualTo("UNPUBLISHED");
            problem(admin.get("/api/catalog/" + api.apiId()), 404, "CATALOG_API_NOT_FOUND");
            assertThat(json(admin.get(receiptPath(api.apiId(), api.sourceId())), 200)).isEqualTo(api.version());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(1L);
        }
    }

    // A1、A6：归档后另一位管理员仍能查阅最后保存的只读草稿和原发布版本。
    @Test
    void archivingUnpublishedApiPreservesReadOnlyDraftAndOriginalPublication() throws Exception {
        try (var admin = new Browser(); var observer = new Browser()) {
            admin.login("admin");
            createAccount(admin, observer, true);
            var api = initialApi(admin, completeContent());
            String root = APIS + api.apiId();
            var expected = mapper.createObjectNode().put("apiId", api.apiId()).put("invocationPath", "/api/invoke/" + api.apiId())
                    .put("sourceDraftId", api.sourceId()).put("sourceRevision", 0).put("versionNumber", 1).put("status", "UNPUBLISHED");
            assertThat(json(admin.write(root + "/unpublish", "POST", ""), 200)).isEqualTo(expected);
            String id = UUID.randomUUID().toString();
            String path = sourcePath(api.apiId(), id);
            json(admin.write(root + "/working-drafts", "POST", createCommand(id, 1)), 201);
            var changed = completeContent().put("name", "下架后保存的库存查询");
            assertSource(json(admin.write(path, "PUT", saveCommand(0, changed)), 200), api.apiId(), id, 1, 1, "EDITABLE", changed);

            expected.put("status", "ARCHIVED");
            var archived = admin.write(root + "/archive", "POST", "");
            assertThat(json(archived, 200)).isEqualTo(expected);
            assertThat(json(observer.get(root), 200)).isEqualTo(expected);
            var readOnly = observer.get(root + "/working-draft");
            var current = json(readOnly, 200);
            assertSource(current, api.apiId(), id, 1, 1, "READ_ONLY", changed);
            problem(observer.write(path, "PUT", saveCommand(1, completeContent())), 409, "API_ARCHIVED");
            assertThat(json(observer.get(path), 200)).isEqualTo(current);
            assertThat(json(observer.get(receiptPath(api.apiId(), api.sourceId())), 200)).isEqualTo(api.version());
            problem(observer.get(receiptPath(api.apiId(), id)), 404, "DRAFT_NOT_PUBLISHED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(1L);
            AuthDocumentation.documentDraft("api-archive", archived, admin.session(), "", mapper);
            AuthDocumentation.documentDraft("working-draft-read-only", readOnly, observer.session(), "", mapper);
        }
    }

    // A2、A3、A7：核对在线、无目标、请求格式和身份拒绝，并独立读取下架状态。
    @Test
    void archiveRejectsOnlineMissingMalformedAndUnauthorizedRequests() throws Exception {
        try (var admin = new Browser(); var ordinary = new Browser(); var anonymous = new Browser()) {
            admin.login("admin");
            createAccount(admin, ordinary, false);
            var api = initialApi(admin, completeContent());
            String root = APIS + api.apiId();
            String archive = root + "/archive";
            var online = admin.write(archive, "POST", "");
            problem(online, 409, "API_NOT_UNPUBLISHED", "请先下架 API。");
            AuthDocumentation.documentDraft("api-archive-online", online, admin.session(), "", mapper);
            assertThat(json(admin.get(root), 200).path("status").asText()).isEqualTo("PUBLISHED");

            JsonNode down = json(admin.write(root + "/unpublish", "POST", ""), 200);
            problem(anonymous.write(archive, "POST", ""), 401, "AUTHENTICATION_REQUIRED");
            problem(ordinary.write(archive, "POST", ""), 403, "ADMIN_REQUIRED");
            problem(admin.send(admin.request(archive).POST(HttpRequest.BodyPublishers.noBody())), 403, "CSRF_TOKEN_INVALID");
            problem(admin.send(admin.request(archive).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("_csrf=" + admin.csrf()))), 403, "CSRF_TOKEN_INVALID");
            problem(admin.write(archive + "?extra=1", "POST", ""), 400, "INVALID_REQUEST");
            problem(admin.write(archive, "POST", "{}"), 400, "INVALID_REQUEST");
            problem(admin.write(APIS + "not-a-uuid/archive", "POST", ""), 400, "INVALID_REQUEST");
            String draft = UUID.randomUUID().toString();
            json(admin.write(DRAFTS, "POST", mapper.createObjectNode().put("id", draft).put("name", "仅有草稿").toString()), 201);
            for (String id : List.of(UUID.randomUUID().toString(), draft)) {
                problem(admin.write(APIS + id + "/archive", "POST", ""), 404, "ADMIN_API_NOT_FOUND", "本次未查到此 API。");
            }
            assertThat(json(admin.get(root), 200)).isEqualTo(down);
            problem(admin.get(DRAFTS + "/" + draft + "/publication"), 404, "DRAFT_NOT_PUBLISHED");
        }
    }

    // A1、A6：归档保留 V1 和 V2 的回执，同编号重放返回对应来源，新编号与只读写入受限。
    @Test
    void archivedSourcesReplayTheirOwnDetailsAndPublicationReceipts() throws Exception {
        try (var admin = new Browser(); var observer = new Browser()) {
            admin.login("admin");
            createAccount(admin, observer, true);
            var api = initialApi(admin, completeContent());
            String root = APIS + api.apiId();
            String collection = root + "/working-drafts";
            String publishedId = UUID.randomUUID().toString();
            String publishedPath = sourcePath(api.apiId(), publishedId);
            json(admin.write(collection, "POST", createCommand(publishedId, 1)), 201);
            var second = completeContent().put("name", "第二版");
            json(admin.write(publishedPath, "PUT", saveCommand(0, second)), 200);
            JsonNode v2 = json(admin.write(publishedPath + "/publication", "POST", "{\"revision\":1}"), 200);
            String openId = UUID.randomUUID().toString();
            String openPath = sourcePath(api.apiId(), openId);
            json(admin.write(collection, "POST", createCommand(openId, 2)), 201);
            var partial = mapper.createObjectNode().put("name", "待补全的草稿");
            json(admin.write(openPath, "PUT", saveCommand(0, partial)), 200);
            json(admin.write(root + "/unpublish", "POST", ""), 200);
            var expected = mapper.createObjectNode().put("apiId", api.apiId()).put("invocationPath", "/api/invoke/" + api.apiId())
                    .put("sourceDraftId", publishedId).put("sourceRevision", 1).put("versionNumber", 2).put("status", "ARCHIVED");
            assertThat(json(admin.write(root + "/archive", "POST", ""), 200)).isEqualTo(expected);

            var frozen = observer.write(collection, "POST", createCommand(publishedId, 1));
            assertSource(json(frozen, 200), api.apiId(), publishedId, 1, 1, "FROZEN", second);
            assertThat(frozen.headers().firstValue("Location").orElseThrow()).isEqualTo(publishedPath);
            var readOnly = observer.write(collection, "POST", createCommand(openId, 2));
            assertSource(json(readOnly, 200), api.apiId(), openId, 2, 1, "READ_ONLY", partial);
            assertThat(readOnly.headers().firstValue("Location").orElseThrow()).isEqualTo(openPath);
            problem(observer.write(collection, "POST", createCommand(openId, 1)), 409, "WORKING_DRAFT_ID_CONFLICT");
            problem(observer.write(collection, "POST", createCommand(api.sourceId(), 2)), 409, "DRAFT_ID_EXISTS");
            String unused = UUID.randomUUID().toString();
            for (int base : List.of(1, 2)) {
                problem(observer.write(collection, "POST", createCommand(unused, base)), 409, "API_ARCHIVED", "API 已归档。");
            }
            String missing = sourcePath(api.apiId(), unused);
            problem(observer.write(missing, "PUT", saveCommand(0, second)), 404, "WORKING_DRAFT_NOT_FOUND");
            problem(observer.write(missing + "/publication", "POST", "{\"revision\":0}"), 404, "WORKING_DRAFT_NOT_FOUND");
            problem(observer.write(publishedPath, "PUT", saveCommand(0, partial)), 409, "DRAFT_ALREADY_PUBLISHED");
            problem(observer.write(openPath, "PUT", saveCommand(0, second)), 409, "API_ARCHIVED", "API 已归档。");
            problem(observer.write(openPath + "/publication", "POST", "{\"revision\":0}"), 409, "API_ARCHIVED", "API 已归档。");
            problem(observer.get(receiptPath(api.apiId(), openId)), 404, "DRAFT_NOT_PUBLISHED");
            assertThat(json(observer.get(root + "/working-draft"), 200)).isEqualTo(json(readOnly, 200));
            assertThat(json(observer.get(publishedPath), 200)).isEqualTo(json(frozen, 200));
            assertThat(json(observer.write(publishedPath + "/publication", "POST", "{\"revision\":0}"), 200)).isEqualTo(v2);
            assertThat(json(observer.get(receiptPath(api.apiId(), publishedId)), 200)).isEqualTo(v2);
            assertThat(json(observer.write(DRAFTS + "/" + api.sourceId() + "/publication", "POST", "{\"revision\":0}"), 200)).isEqualTo(api.version());
            assertThat(json(observer.get(receiptPath(api.apiId(), api.sourceId())), 200)).isEqualTo(api.version());
            var rejected = observer.write(root + "/unpublish", "POST", "");
            problem(rejected, 409, "API_ARCHIVED", "API 已归档。");
            AuthDocumentation.documentDraft("api-unpublish-archived", rejected, observer.session(), "", mapper);
            assertThat(json(observer.get(root), 200)).isEqualTo(expected);
        }
    }

    // 字段格式先于资源存在性，并保留数值词法、嵌套对象及安全错误路径。
    @Test
    void validatesCommandEnvelopesAndNestedConfigurationBeforeLookingUpResources() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String apiId = UUID.randomUUID().toString();
            String id = UUID.randomUUID().toString();
            String collection = APIS + apiId + "/working-drafts";
            for (String number : List.of("null", "\"1\"", "1.0", "1e0", "true")) {
                JsonNode invalid = problem(admin.write(collection, "POST", "{\"id\":\"" + id + "\",\"baseVersionNumber\":" + number + "}"),
                        400, "VALIDATION_FAILED");
                assertFieldError(invalid, "baseVersionNumber", "INVALID_TYPE");
            }
            for (String number : List.of("0", "-1", "2147483648", "999999999999999999999")) {
                JsonNode invalid = problem(admin.write(collection, "POST", "{\"id\":\"" + id + "\",\"baseVersionNumber\":" + number + "}"),
                        400, "VALIDATION_FAILED");
                assertFieldError(invalid, "baseVersionNumber", "OUT_OF_RANGE");
            }
            assertFieldError(problem(admin.write(collection, "POST", "{\"id\":\"" + id + "\"}"), 400, "VALIDATION_FAILED"),
                    "baseVersionNumber", "REQUIRED");
            assertFieldError(problem(admin.write(collection, "POST", "{\"id\":null,\"baseVersionNumber\":1}"), 400, "VALIDATION_FAILED"),
                    "id", "REQUIRED");
            String path = sourcePath(apiId, id);
            assertFieldError(problem(admin.write(path, "PUT", "{\"revision\":0}"), 400, "VALIDATION_FAILED"), "configuration", "REQUIRED");
            for (String value : List.of("null", "[]", "1", "\"name\"")) {
                assertFieldError(problem(admin.write(path, "PUT", "{\"revision\":0,\"configuration\":" + value + "}"),
                        400, "VALIDATION_FAILED"), "configuration", "INVALID_TYPE");
            }
            JsonNode nested = problem(admin.write(path, "PUT", """
                    {"revision":0,"configuration":{"name":"校验","inputFields":[{"required":"false"}]}}
                    """), 400, "VALIDATION_FAILED");
            assertFieldError(nested, "configuration.inputFields[0].required", "INVALID_TYPE");
            JsonNode unknown = problem(admin.write(path, "PUT", """
                    {"revision":0,"configuration":{"name":"校验","do-not-echo-this-member":true}}
                    """), 400, "VALIDATION_FAILED");
            assertFieldError(unknown, "configuration", "UNEXPECTED_FIELD");
            assertThat(unknown.toString()).doesNotContain("do-not-echo-this-member");
        }
    }

    // 非法正文和 HTTP 边界优先于历史成功，HEAD 沿用已验证的读取结果但无正文。
    @Test
    void validatesHttpBoundaryBeforeHistoricalReplayAndSupportsReadOnlyHead() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            String path = sourcePath(api.apiId(), id);
            json(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(id, 1)), 201);
            json(admin.write(path + "/publication", "POST", "{\"revision\":0}"), 200);
            String publish = path + "/publication";
            for (String body : List.of("", "null", "[]", "{} {}", "{\"revision\":0,\"revision\":0}",
                    "{\"revision\":0,\"nested\":{\"x\":1,\"x\":2}}")) {
                problem(admin.write(publish, "POST", body), 400, "INVALID_REQUEST");
            }
            for (String number : List.of("null", "\"0\"", "0.0", "0e0", "true")) {
                assertFieldError(problem(admin.write(publish, "POST", "{\"revision\":" + number + "}"),
                        400, "VALIDATION_FAILED"), "revision", "INVALID_TYPE");
            }
            assertFieldError(problem(admin.write(publish, "POST", "{\"revision\":9007199254740992}"),
                    400, "VALIDATION_FAILED"), "revision", "OUT_OF_RANGE");
            String token = admin.csrf();
            problem(admin.send(admin.request(publish).header("Content-Type", "text/plain").header("X-CSRF-TOKEN", token)
                    .POST(HttpRequest.BodyPublishers.ofString("{\"revision\":0}"))), 415, "UNSUPPORTED_MEDIA_TYPE");
            problem(admin.send(admin.request(publish).header("Content-Type", "application/json").header("X-CSRF-TOKEN", token)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[]{(byte) 0xff}))), 400, "INVALID_REQUEST");
            problem(admin.write(publish, "POST", " ".repeat(256 * 1024 + 1)), 413, "DRAFT_BODY_TOO_LARGE");
            problem(admin.write(publish + "?unused=1", "POST", "{\"revision\":0}"), 400, "INVALID_REQUEST");
            problem(admin.get(path + "?unused=1"), 400, "INVALID_REQUEST");
            problem(admin.send(admin.request(path).method("GET", HttpRequest.BodyPublishers.ofString("x"))), 400, "INVALID_REQUEST");
            var head = admin.send(admin.request(receiptPath(api.apiId(), id)).method("HEAD", HttpRequest.BodyPublishers.noBody()));
            assertThat(head.statusCode()).isEqualTo(200);
            assertThat(head.body()).isEmpty();
            assertThat(head.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
            assertThat(head.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
            assertThat(head.headers().firstValue("X-Request-ID").orElseThrow()).isNotBlank();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(2L);
        }
    }

    // L-A12：身份与 CSRF 在业务格式之前拒绝；表单和查询中的令牌不能代替请求头。
    @Test
    void checksIdentityAndHeaderOnlyCsrfBeforeParsingCommands() throws Exception {
        try (var admin = new Browser(); var anonymous = new Browser(); var ordinary = new Browser()) {
            admin.login("admin");
            createAccount(admin, ordinary, false);
            String api = UUID.randomUUID().toString();
            String id = UUID.randomUUID().toString();
            String collection = APIS + api + "/working-drafts";
            String source = sourcePath(api, id);
            for (String path : List.of(APIS + api + "/working-draft", source, receiptPath(api, id))) {
                problem(anonymous.get(path), 401, "AUTHENTICATION_REQUIRED");
                problem(ordinary.get(path), 403, "ADMIN_REQUIRED");
            }
            for (String path : List.of(collection, source, source + "/publication")) {
                String method = path.equals(source) ? "PUT" : "POST";
                problem(anonymous.write(path, method, "broken"), 401, "AUTHENTICATION_REQUIRED");
                problem(ordinary.write(path, method, "broken"), 403, "ADMIN_REQUIRED");
                problem(ordinary.send(ordinary.jsonRequest(path, method, "broken", "invalid")), 403, "CSRF_TOKEN_INVALID");
                String token = admin.csrf();
                String encoded = URLEncoder.encode(token, StandardCharsets.UTF_8);
                problem(admin.send(admin.request(path).header("Content-Type", "application/x-www-form-urlencoded")
                        .method(method, HttpRequest.BodyPublishers.ofString("_csrf=" + encoded))), 403, "CSRF_TOKEN_INVALID");
                problem(admin.send(admin.request(path + "?_csrf=" + encoded).header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofString("{}"))), 403, "CSRF_TOKEN_INVALID");
            }
        }
    }

    // L-A5：管理操作从不访问上游，计数器先由真实探测证明能够观察网络请求。
    @Test
    void creationSaveAndPublicationNeverCallTheConfiguredUpstream() throws Exception {
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            calls.incrementAndGet();
            byte[] bytes = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        upstream.start();
        try (var admin = new Browser(); var probe = java.net.http.HttpClient.newHttpClient()) {
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            assertThat(probe.send(HttpRequest.newBuilder(java.net.URI.create(origin)).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            assertThat(calls.get()).isEqualTo(1);
            calls.set(0);
            admin.login("admin");
            var api = initialApi(admin, completeContent().put("upstreamBaseUrl", origin));
            String id = UUID.randomUUID().toString();
            String path = sourcePath(api.apiId(), id);
            json(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(id, 1)), 201);
            json(admin.write(path, "PUT", saveCommand(0, completeContent().put("upstreamBaseUrl", origin).put("upstreamPath", "/changed"))), 200);
            json(admin.write(path + "/publication", "POST", "{\"revision\":1}"), 200);
            json(admin.get(path), 200);
            json(admin.get(receiptPath(api.apiId(), id)), 200);
            assertThat(calls.get()).isZero();
        } finally {
            upstream.stop(0);
        }
    }

    // 账号与管理员角色均通过现有 HTTP 准备，普通用户保持原资格。
    private void createAccount(Browser admin, Browser actor, boolean administrator) throws Exception {
        String username = "working-user-" + UUID.randomUUID();
        JsonNode user = json(admin.write("/api/admin/users", "POST", mapper.createObjectNode()
                .put("username", username).put("password", PASSWORD).toString()), 201);
        if (administrator) json(admin.write("/api/admin/users/" + user.path("id").asText() + "/role", "PUT", "{\"role\":\"ADMIN\"}"), 200);
        actor.login(username);
    }

    // 字段错误绑定公开路径和稳定 code，不依赖内部校验器顺序。
    private void assertFieldError(JsonNode response, String field, String code) {
        assertThat(response.path("errors").valueStream().anyMatch(error ->
                error.path("field").asText().equals(field) && error.path("code").asText().equals(code))).isTrue();
    }
}
