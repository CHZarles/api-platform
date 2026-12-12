package platform.identity;

import java.net.HttpURLConnection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@Import(AccountStatusTestFaults.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"identity.session.secure-cookie=false", "api.publication.republish-enabled=true"})
class ApiWorkingDraftBoundaryApiTests extends WorkingDraftHttpTestSupport {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @Autowired AuthApiTests.MutableClock clock;
    @Autowired PlatformTransactionManager transactions;

    record Route(String path, String method, String body) { }

    // 边界与损坏夹具只作用于本类临时数据库。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) { database(registry, postgres); }

    // 避免期限场景污染下一条正常认证。
    @BeforeEach
    void resetBoundary() { clock.setInstant(AuthApiTests.TEST_NOW); ApiWorkingDraftTestFaults.reset(); }

    // 所有新入口拒绝空查询标记与非空查询，错误优先于媒体及资源状态。
    @Test
    void everyRouteRejectsEvenAnEmptyQueryBeforeMediaOrBusinessChecks() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = create(admin, api.apiId());
            for (Route route : routes(api.apiId(), id)) {
                for (String suffix : List.of("?", "?unused=1")) {
                    var request = admin.request(route.path() + suffix).header("Content-Type", "text/plain")
                            .header("X-CSRF-TOKEN", admin.csrf()).method(route.method(),
                                    route.method().equals("GET") ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString("broken"));
                    var response = suffix.equals("?") ? sendEmptyQuery(admin, request.build(), route.method().equals("GET") ? "" : "broken")
                            : admin.send(request);
                    problem(response, 400, "INVALID_REQUEST");
                }
                if (route.method().equals("GET")) {
                    problem(admin.send(admin.request(route.path()).method("GET", HttpRequest.BodyPublishers.ofString("x"))),
                            400, "INVALID_REQUEST");
                }
            }
            assertSource(json(admin.get(sourcePath(api.apiId(), id)), 200), api.apiId(), id, 1, 0, "EDITABLE", api.raw());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(1L);
        }
    }

    // 缺少 CSRF 请求头时正文内令牌不能授权新写入；有效请求头之后才检查格式。
    @Test
    void csrfInsideAJsonBodyCannotAuthorizeAnyNewWrite() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = create(admin, api.apiId());
            for (Route route : routes(api.apiId(), id)) {
                if (route.method().equals("GET")) continue;
                String body = mapper.createObjectNode().put("_csrf", admin.csrf()).toString();
                problem(admin.send(admin.request(route.path()).header("Content-Type", "application/json")
                        .method(route.method(), HttpRequest.BodyPublishers.ofString(body))), 403, "CSRF_TOKEN_INVALID");
            }
            assertSource(json(admin.get(sourcePath(api.apiId(), id)), 200), api.apiId(), id, 1, 0, "EDITABLE", api.raw());
        }
    }

    // API 存在性优先于来源归属，即使编号实际上属于另一个真实 API。
    @Test
    void everyValidRouteReportsTheMissingApiBeforeTheSource() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = create(admin, api.apiId());
            for (Route route : routes(UUID.randomUUID().toString(), id)) {
                var response = route.method().equals("GET") ? admin.get(route.path())
                        : admin.write(route.path(), route.method(), route.body());
                problem(response, 404, "ADMIN_API_NOT_FOUND", "本次未查到此 API。");
            }
            assertSource(json(admin.get(sourcePath(api.apiId(), id)), 200), api.apiId(), id, 1, 0, "EDITABLE", api.raw());
        }
    }

    // HEAD 沿用三个 GET 的成功及未找到状态，不创建来源、不增加版本。
    @Test
    void allReadRoutesSupportHeadWithoutWritingOrReturningABody() throws Exception {
        try (var admin = new Browser(); var anonymous = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            for (String path : List.of(APIS + api.apiId() + "/working-draft", sourcePath(api.apiId(), id), receiptPath(api.apiId(), id))) {
                assertHead(admin, path, 404);
                assertHead(anonymous, path, 401);
            }
            json(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(id, 1)), 201);
            assertHead(admin, APIS + api.apiId() + "/working-draft", 200);
            assertHead(admin, sourcePath(api.apiId(), id), 200);
            assertHead(admin, receiptPath(api.apiId(), id), 404);
            json(admin.write(sourcePath(api.apiId(), id) + "/publication", "POST", "{\"revision\":0}"), 200);
            assertHead(admin, sourcePath(api.apiId(), id), 200);
            assertHead(admin, receiptPath(api.apiId(), id), 200);
            assertHead(admin, APIS + api.apiId() + "/working-draft", 404);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft", Long.class)).isEqualTo(2L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(2L);
        }
    }

    // 字节上限按 UTF-8 实际正文执行，严格解析与字符集规则同样约束历史重放。
    @Test
    void strictUtf8MediaSizeAndDepthApplyBeforeHistoricalReplay() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = create(admin, api.apiId());
            String path = sourcePath(api.apiId(), id) + "/publication";
            JsonNode version = json(admin.write(path, "POST", "{\"revision\":0}"), 200);
            String body = "{\"revision\":0}";
            String exact = body + " ".repeat(256 * 1024 - body.getBytes(StandardCharsets.UTF_8).length);
            assertThat(json(admin.write(path, "POST", exact), 200)).isEqualTo(version);
            problem(admin.write(path, "POST", exact + " "), 413, "DRAFT_BODY_TOO_LARGE");
            byte[] oversizedUtf8 = ("{\"value\":\"" + "汉".repeat(100000) + "\"}").getBytes(StandardCharsets.UTF_8);
            problem(admin.send(admin.request(path).header("Content-Type", "application/json").header("X-CSRF-TOKEN", admin.csrf())
                    .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(oversizedUtf8)))),
                    413, "DRAFT_BODY_TOO_LARGE");
            for (String media : List.of("application/json;charset=ISO-8859-1", "text/json", "application/problem+json", "invalid-media")) {
                problem(admin.send(admin.request(path).header("Content-Type", media).header("X-CSRF-TOKEN", admin.csrf())
                        .POST(HttpRequest.BodyPublishers.ofString(body))), 415, "UNSUPPORTED_MEDIA_TYPE");
            }
            assertThat(json(admin.send(admin.request(path).header("Content-Type", "application/json;charset=UTF-8")
                    .header("X-CSRF-TOKEN", admin.csrf()).POST(HttpRequest.BodyPublishers.ofString(body))), 200)).isEqualTo(version);
            problem(admin.send(admin.request(path).header("X-CSRF-TOKEN", admin.csrf()).POST(HttpRequest.BodyPublishers.ofString(body))),
                    415, "UNSUPPORTED_MEDIA_TYPE");
            for (byte[] bytes : List.of(new byte[]{(byte) 0xc3, 0x28}, new byte[]{(byte) 0xed, (byte) 0xa0, (byte) 0x80})) {
                problem(admin.send(admin.request(path).header("Content-Type", "application/json").header("X-CSRF-TOKEN", admin.csrf())
                        .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))), 400, "INVALID_REQUEST");
            }
            problem(admin.write(path, "POST", "{\"revision\":0,\"nested\":" + "[".repeat(65) + "0" + "]".repeat(65) + "}"),
                    400, "INVALID_REQUEST");
            problem(admin.write(path, "POST", "{\"revision\":0,\"secret-member\":1}"), 400, "VALIDATION_FAILED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(2L);
        }
    }

    // 六个新入口继续使用现有身份拒绝顺序，不因目标存在性而暴露资源。
    @ParameterizedTest
    @ValueSource(strings = {"disabled", "demoted", "reset", "restricted", "expired"})
    void everyRouteRejectsStaleOrRestrictedIdentity(String condition) throws Exception {
        try (var admin = new Browser(); var actor = new Browser()) {
            admin.login("admin");
            String username = "working-boundary-" + UUID.randomUUID();
            String user = json(admin.write("/api/admin/users", "POST", mapper.createObjectNode().put("username", username)
                    .put("password", PASSWORD).toString()), 201).path("id").asText();
            json(admin.write("/api/admin/users/" + user + "/role", "PUT", "{\"role\":\"ADMIN\"}"), 200);
            actor.login(username);
            var api = initialApi(admin, completeContent());
            String id = create(admin, api.apiId());
            String token = actor.csrf();
            if (condition.equals("disabled")) json(admin.write("/api/admin/users/" + user + "/enabled", "PUT", "{\"enabled\":false}"), 200);
            if (condition.equals("demoted")) json(admin.write("/api/admin/users/" + user + "/role", "PUT", "{\"role\":\"USER\"}"), 200);
            if (condition.equals("reset") || condition.equals("restricted")) {
                assertThat(admin.write("/api/admin/users/" + user + "/reset-password", "POST",
                        "{\"temporaryPassword\":\"working-boundary-temporary-password\"}").statusCode()).isEqualTo(204);
                if (condition.equals("restricted")) {
                    var response = actor.send(actor.request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                            .header("X-CSRF-TOKEN", actor.csrf()).POST(HttpRequest.BodyPublishers.ofString(
                                    "username=" + username + "&password=working-boundary-temporary-password")));
                    assertThat(response.statusCode()).isEqualTo(200);
                    token = actor.csrf();
                }
            }
            if (condition.equals("expired")) clock.setInstant(AuthApiTests.TEST_NOW.plus(Duration.ofHours(12)));
            try {
                for (Route route : routes(api.apiId(), id)) {
                    var request = actor.request(route.path()).header("Content-Type", "application/json")
                            .header("X-CSRF-TOKEN", token).method(route.method(), route.method().equals("GET")
                                    ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(route.body()));
                    problem(actor.send(request), condition.equals("restricted") ? 403 : 401,
                            condition.equals("restricted") ? "PASSWORD_CHANGE_REQUIRED" : condition.equals("expired")
                                    ? "SESSION_EXPIRED" : "AUTHENTICATION_REQUIRED");
                }
            } finally { clock.setInstant(AuthApiTests.TEST_NOW); }
            assertSource(json(admin.get(sourcePath(api.apiId(), id)), 200), api.apiId(), id, 1, 0, "EDITABLE", api.raw());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(1L);
        }
    }

    // L-A11、L-A13：归属已知的版本损坏必须报故障，不能过滤成未发布或继续建立新版本。
    @ParameterizedTest
    @ValueSource(strings = {"revision", "base", "snapshot", "snapshot-coercion", "occupied-slot", "foreign-version"})
    void corruptOwnedPublicationNeverBecomesA404OrASecondPublication(String corruption) throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var raw = completeContent();
            raw.set("inputFields", mapper.readTree("[{\"location\":\"QUERY\",\"name\":\"q\",\"type\":\"STRING\",\"required\":false}]"));
            var api = initialApi(admin, raw);
            String id = create(admin, api.apiId());
            String path = sourcePath(api.apiId(), id);
            json(admin.write(path + "/publication", "POST", "{\"revision\":0}"), 200);
            switch (corruption) {
                case "revision" -> jdbc.update("UPDATE api_config_version SET source_revision=1 WHERE source_draft_id=?", UUID.fromString(id));
                case "base" -> jdbc.update("UPDATE api_draft SET base_version_number=2 WHERE id=?", UUID.fromString(id));
                case "snapshot" -> jdbc.update("UPDATE api_config_version SET input_fields_json='broken' WHERE source_draft_id=?", UUID.fromString(id));
                case "snapshot-coercion" -> jdbc.update("UPDATE api_config_version SET input_fields_json=? WHERE source_draft_id=?",
                        "[{\"location\":\"QUERY\",\"name\":\"q\",\"type\":\"STRING\",\"required\":\"false\"}]", UUID.fromString(id));
                case "occupied-slot" -> jdbc.update("INSERT INTO api_working_draft(api_id,draft_id) VALUES (?,?)", UUID.fromString(api.apiId()), UUID.fromString(id));
                default -> {
                    var other = initialApi(admin, completeContent());
                    new TransactionTemplate(transactions).executeWithoutResult(status -> {
                        jdbc.update("UPDATE platform_api SET current_version_number=1 WHERE api_id=?", UUID.fromString(api.apiId()));
                        jdbc.update("UPDATE api_config_version SET api_id=? WHERE source_draft_id=?", UUID.fromString(other.apiId()), UUID.fromString(id));
                        jdbc.execute("SET CONSTRAINTS fk_platform_api_current_version IMMEDIATE");
                    });
                    problem(admin.get(sourcePath(other.apiId(), id)), 404, "WORKING_DRAFT_NOT_FOUND");
                    problem(admin.get(receiptPath(other.apiId(), id)), 404, "DRAFT_NOT_FOUND");
                }
            }
            List<String> before = fingerprint();
            problem(admin.get(path), 503, "DRAFT_READ_FAILED");
            problem(admin.get(receiptPath(api.apiId(), id)), 503, "DRAFT_PUBLICATION_READ_FAILED");
            problem(admin.write(path + "/publication", "POST", "{\"revision\":0}"), 503, "DRAFT_PUBLISH_FAILED");
            problem(admin.write(path, "PUT", saveCommand(0, completeContent())), 503, "DRAFT_UPDATE_FAILED");
            assertThat(fingerprint()).isEqualTo(before);
            problem(admin.get(DRAFTS + "/" + id + "/publication"), 404, "DRAFT_NOT_FOUND");
        }
    }

    // 非数组或类型被篡改的存储 JSON 不能转换成合法的可选字段后继续读写。
    @ParameterizedTest
    @ValueSource(strings = {"null", "[{\"required\":\"false\"}]"})
    void corruptEditableFieldsCannotBeNormalizedIntoValidContent(String fields) throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = create(admin, api.apiId());
            jdbc.update("UPDATE api_draft SET input_fields_json=? WHERE id=?", fields, UUID.fromString(id));
            List<String> before = fingerprint();
            String path = sourcePath(api.apiId(), id);
            problem(admin.get(path), 503, "DRAFT_READ_FAILED");
            problem(admin.get(APIS + api.apiId() + "/working-draft"), 503, "DRAFT_READ_FAILED");
            problem(admin.get(receiptPath(api.apiId(), id)), 503, "DRAFT_PUBLICATION_READ_FAILED");
            problem(admin.write(path, "PUT", saveCommand(0, completeContent())), 503, "DRAFT_UPDATE_FAILED");
            problem(admin.write(path + "/publication", "POST", "{\"revision\":0}"), 503, "DRAFT_PUBLISH_FAILED");
            assertThat(fingerprint()).isEqualTo(before);
        }
    }

    // 创建先判定编号与永久基准，尚未需要的损坏历史内容不能抢占规定的冲突响应。
    @Test
    void creationIdentityConflictsPrecedeDecodingAnExistingCorruptPublication() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = create(admin, api.apiId());
            JsonNode version = json(admin.write(sourcePath(api.apiId(), id) + "/publication", "POST", "{\"revision\":0}"), 200);
            String initialFields = jdbc.queryForObject("SELECT input_fields_json FROM api_config_version WHERE source_draft_id=?",
                    String.class, UUID.fromString(api.sourceId()));
            String initialRawFields = jdbc.queryForObject("SELECT input_fields_json FROM api_draft WHERE id=?",
                    String.class, UUID.fromString(api.sourceId()));
            String workingFields = jdbc.queryForObject("SELECT input_fields_json FROM api_config_version WHERE source_draft_id=?",
                    String.class, UUID.fromString(id));
            jdbc.update("UPDATE api_config_version SET input_fields_json='broken' WHERE source_draft_id IN (?,?)",
                    UUID.fromString(api.sourceId()), UUID.fromString(id));
            jdbc.update("UPDATE api_draft SET input_fields_json='broken' WHERE id=?", UUID.fromString(api.sourceId()));
            try {
                List<String> corruptFacts = fingerprint();
                String collection = APIS + api.apiId() + "/working-drafts";
                problem(admin.write(collection, "POST", createCommand(id, 2)), 409, "WORKING_DRAFT_ID_CONFLICT",
                        "此编号已用于其他建立操作，请读取原工作草稿。");
                problem(admin.write(collection, "POST", createCommand(id, 1)), 503, "WORKING_DRAFT_CREATE_FAILED");
                problem(admin.write(collection, "POST", createCommand(api.sourceId(), 2)), 409, "DRAFT_ID_EXISTS",
                        "编号已存在，本次未新建。");
                String initialAsWork = sourcePath(api.apiId(), api.sourceId());
                problem(admin.get(initialAsWork), 404, "WORKING_DRAFT_NOT_FOUND");
                problem(admin.write(initialAsWork, "PUT", saveCommand(0, completeContent())), 404, "WORKING_DRAFT_NOT_FOUND");
                problem(admin.write(initialAsWork + "/publication", "POST", "{\"revision\":0}"), 404, "WORKING_DRAFT_NOT_FOUND");
                assertThat(fingerprint()).isEqualTo(corruptFacts);
            } finally {
                jdbc.update("UPDATE api_draft SET input_fields_json=? WHERE id=?", initialRawFields, UUID.fromString(api.sourceId()));
                jdbc.update("UPDATE api_config_version SET input_fields_json=? WHERE source_draft_id=?", initialFields, UUID.fromString(api.sourceId()));
                jdbc.update("UPDATE api_config_version SET input_fields_json=? WHERE source_draft_id=?", workingFields, UUID.fromString(id));
            }
            assertThat(json(admin.get(receiptPath(api.apiId(), id)), 200)).isEqualTo(version);
            assertThat(json(admin.get(receiptPath(api.apiId(), api.sourceId())), 200)).isEqualTo(api.version());
            assertThat(json(admin.get(DRAFTS + "/" + api.sourceId() + "/publication"), 200)).isEqualTo(api.version());
        }
    }

    // 未冻结来源缺槽是关系损坏，稳定来源和回执读取不能把它当作正常未发布。
    @Test
    void anOwnedUnpublishedSourceWithoutItsSlotFailsClosed() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = create(admin, api.apiId());
            jdbc.update("DELETE FROM api_working_draft WHERE api_id=?", UUID.fromString(api.apiId()));
            List<String> before = fingerprint();
            problem(admin.get(sourcePath(api.apiId(), id)), 503, "DRAFT_READ_FAILED");
            problem(admin.get(receiptPath(api.apiId(), id)), 503, "DRAFT_PUBLICATION_READ_FAILED");
            problem(admin.write(sourcePath(api.apiId(), id), "PUT", saveCommand(0, completeContent())), 503, "DRAFT_UPDATE_FAILED");
            problem(admin.write(sourcePath(api.apiId(), id) + "/publication", "POST", "{\"revision\":0}"), 503, "DRAFT_PUBLISH_FAILED");
            assertThat(fingerprint()).isEqualTo(before);
        }
    }

    // 当前版本来源关系损坏时不能以生效快照反推原始值并建立一份看似正常的来源。
    @ParameterizedTest
    @ValueSource(strings = {"revision", "explicit-timeout"})
    void creatingFromACorruptCurrentFrozenSourceRollsBack(String corruption) throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            if (corruption.equals("revision")) jdbc.update("UPDATE api_draft SET revision=1 WHERE id=?", UUID.fromString(api.sourceId()));
            else jdbc.update("UPDATE api_draft SET timeout_seconds=30 WHERE id=?", UUID.fromString(api.sourceId()));
            List<String> before = fingerprint();
            String id = UUID.randomUUID().toString();
            problem(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(id, 1)),
                    503, "WORKING_DRAFT_CREATE_FAILED");
            problem(admin.get(sourcePath(api.apiId(), id)), 404, "WORKING_DRAFT_NOT_FOUND");
            assertThat(fingerprint()).isEqualTo(before);
        }
    }

    // 活动来源的过时基准不能通过共享来源的 200 回执掩盖。
    @Test
    void inconsistentActiveBaseCannotCoalesceSuccessfully() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String frozen = create(admin, api.apiId());
            json(admin.write(sourcePath(api.apiId(), frozen) + "/publication", "POST", "{\"revision\":0}"), 200);
            String active = UUID.randomUUID().toString();
            json(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(active, 2)), 201);
            jdbc.update("UPDATE api_draft SET base_version_number=1 WHERE id=?", UUID.fromString(active));
            List<String> before = fingerprint();
            problem(admin.get(APIS + api.apiId() + "/working-draft"), 503, "DRAFT_READ_FAILED");
            problem(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(UUID.randomUUID().toString(), 2)),
                    503, "WORKING_DRAFT_CREATE_FAILED");
            problem(admin.write(sourcePath(api.apiId(), active) + "/publication", "POST", "{\"revision\":0}"),
                    409, "WORKING_DRAFT_BASE_CONFLICT");
            assertThat(fingerprint()).isEqualTo(before);
        }
    }

    // 上限夹具只提高这一个来源的保存修订，保存被拒绝但完整内容仍能发布。
    @Test
    void maximumRevisionPreventsSavingButStillAllowsPublication() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = create(admin, api.apiId());
            jdbc.update("UPDATE api_draft SET revision=9007199254740991 WHERE id=?", UUID.fromString(id));
            String path = sourcePath(api.apiId(), id);
            problem(admin.write(path, "PUT", saveCommand(9007199254740991L, completeContent())), 409, "DRAFT_REVISION_LIMIT");
            JsonNode version = json(admin.write(path + "/publication", "POST", "{\"revision\":9007199254740991}"), 200);
            assertThat(version.path("sourceRevision").longValue()).isEqualTo(9007199254740991L);
            assertThat(version.path("versionNumber").intValue()).isEqualTo(2);
            assertThat(json(admin.write(path + "/publication", "POST", "{\"revision\":0}"), 200)).isEqualTo(version);
        }
    }

    // 明确的孤立上限夹具不声称生成数十亿历史；它保留当前来源、原始值与回执的合法关系。
    @Test
    void maximumVersionRejectsNewPublicationAfterCompletenessAndStillAllowsHistory() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String frozen = create(admin, api.apiId());
            json(admin.write(sourcePath(api.apiId(), frozen) + "/publication", "POST", "{\"revision\":0}"), 200);
            String fixtureSource = UUID.randomUUID().toString();
            json(admin.write(DRAFTS, "POST", completeContent().put("id", fixtureSource).toString()), 201);
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                jdbc.update("""
                        INSERT INTO api_config_version(api_id,version_number,source_draft_id,source_revision,name,description,
                          method,upstream_base_url,upstream_path,input_fields_json,upstream_auth,timeout_seconds,
                          timeout_defaulted,request_example,response_example)
                        SELECT api_id,2147483646,?,0,name,description,method,upstream_base_url,upstream_path,
                          input_fields_json,upstream_auth,timeout_seconds,timeout_defaulted,request_example,response_example
                        FROM api_config_version WHERE api_id=? AND version_number=1
                        """, UUID.fromString(fixtureSource), UUID.fromString(api.apiId()));
                jdbc.update("UPDATE api_draft SET base_version_number=2147483646 WHERE id=?", UUID.fromString(frozen));
                jdbc.update("UPDATE api_config_version SET version_number=2147483647 WHERE source_draft_id=?", UUID.fromString(frozen));
                jdbc.update("UPDATE platform_api SET current_version_number=2147483647 WHERE api_id=?", UUID.fromString(api.apiId()));
                jdbc.execute("SET CONSTRAINTS fk_platform_api_current_version IMMEDIATE");
            });
            String id = UUID.randomUUID().toString();
            json(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(id, Integer.MAX_VALUE)), 201);
            String path = sourcePath(api.apiId(), id);
            json(admin.write(path, "PUT", saveCommand(0, mapper.createObjectNode().put("name", "尚未完整"))), 200);
            problem(admin.write(path + "/publication", "POST", "{\"revision\":1}"), 422, "DRAFT_NOT_PUBLISHABLE");
            json(admin.write(path, "PUT", saveCommand(1, completeContent())), 200);
            problem(admin.write(path + "/publication", "POST", "{\"revision\":2}"), 409, "API_VERSION_LIMIT");
            JsonNode historical = json(admin.get(receiptPath(api.apiId(), frozen)), 200);
            assertThat(historical.path("versionNumber").intValue()).isEqualTo(Integer.MAX_VALUE);
            json(admin.write(APIS + api.apiId() + "/unpublish", "POST", ""), 200);
            assertThat(json(admin.write(sourcePath(api.apiId(), frozen) + "/publication", "POST", "{\"revision\":0}"), 200)).isEqualTo(historical);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(3L);
        }
    }

    // 新入口格式规则覆盖所有可写资源，配置未填、空数组与空行继续可区分。
    @Test
    void savePreservesAbsentEmptyAndPartialInputDefinitionsAndRejectsUnknownEnvelopeFields() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = create(admin, api.apiId());
            String path = sourcePath(api.apiId(), id);
            long revision = 0;
            for (String content : List.of("{\"name\":\"只有名称\"}", "{\"name\":\"空数组\",\"inputFields\":[]}",
                    "{\"name\":\"空行\",\"inputFields\":[{}]}", "{\"name\":\"显式false\",\"inputFields\":[{\"required\":false}]}")) {
                var raw = (tools.jackson.databind.node.ObjectNode) mapper.readTree(content);
                assertSource(json(admin.write(path, "PUT", saveCommand(revision, raw)), 200), api.apiId(), id, 1, ++revision, "EDITABLE", raw);
            }
            JsonNode invalid = problem(admin.write(path, "PUT", "{\"revision\":4,\"owner_api_id\":\"hidden\",\"configuration\":{\"name\":\"原样\"}}"),
                    400, "VALIDATION_FAILED");
            assertThat(invalid.toString()).doesNotContain("owner_api_id", "hidden");
            assertThat(invalid.path("errors").valueStream().anyMatch(error -> error.path("field").asText().equals("$")
                    && error.path("code").asText().equals("UNEXPECTED_FIELD"))).isTrue();
            assertThat(json(admin.get(path), 200).path("revision").intValue()).isEqualTo(4);
        }
    }

    // 全部资源共用固定的六条契约路径，安全测试不依赖实现中的路由注册。
    private List<Route> routes(String api, String id) {
        String source = sourcePath(api, id);
        return List.of(new Route(APIS + api + "/working-drafts", "POST", createCommand(UUID.randomUUID().toString(), 1)),
                new Route(APIS + api + "/working-draft", "GET", ""), new Route(source, "GET", ""),
                new Route(source, "PUT", saveCommand(0, completeContent())), new Route(source + "/publication", "POST", "{\"revision\":0}"),
                new Route(receiptPath(api, id), "GET", ""));
    }

    // HEAD 的正文必须为空，同时保留 GET 的公共响应头。
    private void assertHead(Browser browser, String path, int status) throws Exception {
        var response = browser.send(browser.request(path).method("HEAD", HttpRequest.BodyPublishers.noBody()));
        assertThat(response.statusCode()).isEqualTo(status); assertThat(response.body()).isEmpty();
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotBlank();
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
    }

    // JDK HttpClient 会删除空问号；独立 TCP 探针确认 URLConnection 保留该请求目标。
    private HttpResponse<String> sendEmptyQuery(Browser browser, HttpRequest request, String body) throws Exception {
        assertThat(request.uri().getRawQuery()).isEmpty();
        var connection = (HttpURLConnection) request.uri().toURL().openConnection();
        assertThat(connection.getURL().getFile()).isEqualTo(request.uri().getRawPath() + "?");
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(20000);
        connection.setReadTimeout(20000);
        connection.setRequestMethod(request.method());
        request.headers().map().forEach((name, values) -> values.forEach(value -> connection.addRequestProperty(name, value)));
        connection.setRequestProperty("Cookie", "SESSION=" + browser.session());
        try {
            if (!request.method().equals("GET")) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (var output = connection.getOutputStream()) { output.write(bytes); }
            }
            int status = connection.getResponseCode();
            var headers = new LinkedHashMap<String, List<String>>();
            connection.getHeaderFields().forEach((name, values) -> { if (name != null) headers.put(name, values); });
            byte[] bytes;
            try (var input = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                assertThat(input).as("empty-query probe has a response body").isNotNull();
                bytes = input.readNBytes(1024 * 1024 + 1);
            }
            assertThat(bytes.length).isLessThanOrEqualTo(1024 * 1024);
            return new EmptyQueryResponse(request, status, HttpHeaders.of(headers, (name, value) -> true),
                    new String(bytes, StandardCharsets.UTF_8));
        } finally { connection.disconnect(); }
    }

    private record EmptyQueryResponse(HttpRequest request, int statusCode, HttpHeaders headers, String body)
            implements HttpResponse<String> {
        // 探针禁用跳转，没有前一跳响应。
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }

        // 本机测试使用 HTTP，没有 TLS 会话。
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }

        // 保留带空查询标记的原请求 URI，供公共断言定位路由。
        @Override public URI uri() { return request.uri(); }

        // URLConnection 的本机探针使用 HTTP/1.1。
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    // 合法数据准备走 HTTP，仅上限与损坏关系使用明确隔离的 SQL 夹具。
    private String create(Browser admin, String api) throws Exception {
        String id = UUID.randomUUID().toString();
        json(admin.write(APIS + api + "/working-drafts", "POST", createCommand(id, 1)), 201); return id;
    }

    // 数据摘要证明失败没有自动修复或增加写入，断言输出不暴露原始配置。
    private List<String> fingerprint() {
        return List.of("api_draft", "api_config_version", "platform_api", "api_working_draft").stream().map(table ->
                jdbc.queryForObject("SELECT md5(COALESCE(string_agg(row_to_json(t)::text, '' ORDER BY row_to_json(t)::text), ''))"
                        + " FROM " + table + " t", String.class)).toList();
    }
}
