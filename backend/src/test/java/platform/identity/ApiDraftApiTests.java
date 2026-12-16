package platform.identity;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

// 通过真实 HTTP、会话和 PostgreSQL 验证草稿契约。
@Testcontainers
@Import({AccountStatusTestFaults.class, ApiDraftTestFaults.class})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class ApiDraftApiTests {
    static final String PASSWORD = "api-draft-test-password";
    static final String PATH = "/api/admin/api-drafts";
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired AuthApiTests.MutableClock clock;

    // 测试数据库独立于本地验收服务。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("bootstrap.admin.username", () -> "admin");
        registry.add("bootstrap.admin.password", () -> PASSWORD);
    }

    // 每个测试重置时钟及草稿，避免其他用例的数据挤出首屏分页。
    @BeforeEach
    void resetClock() {
        clock.setInstant(AuthApiTests.TEST_NOW);
        jdbc.execute("TRUNCATE api_invocation_record, api_working_draft, platform_api, api_config_version, api_draft");
    }

    // 完整草稿首次发布后，独立管理员会话读取同一版本及全部生效配置。
    @Test
    void publishesCompleteDraftAndReadsSameVersionIndependently() throws Exception {
        try (var admin = new Browser(); var reader = new Browser()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            assertThat(reader.login("admin").statusCode()).isEqualTo(200);
            String id = UUID.randomUUID().toString();
            var content = mapper.createObjectNode();
            content.put("name", "库存查询").put("description", "按仓库查库存")
                    .put("method", "GET").put("upstreamBaseUrl", "http://127.0.0.1:18082").put("upstreamPath", "/stock")
                    .put("upstreamAuth", "NONE").put("timeoutSeconds", 5)
                    .put("requestExample", "{\"warehouse\":\"A\"}")
                    .put("responseExample", " { \"count\":9007199254740993 } ");
            content.set("inputFields", mapper.readTree("""
                    [{"location":"QUERY","name":"warehouse","type":"STRING","required":false}]
                    """));
            var saved = admin.write(PATH, "POST", content.deepCopy().put("id", id).toString());
            assertThat(saved.statusCode()).isEqualTo(201);
            var baseline = admin.get(PATH + "/" + id + "/edit");
            assertThat(baseline.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(baseline.body()).path("revision").longValue()).isZero();

            String publicationPath = PATH + "/" + id + "/publication";
            var published = admin.write(publicationPath, "POST", "{\"revision\":0}");
            assertThat(published.statusCode()).as("publication response: %s", published.body()).isEqualTo(200);
            JsonNode version = mapper.readTree(published.body());
            String apiId = version.path("apiId").asText();
            assertThat(apiId).matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
                    .isNotEqualTo(id);
            var configuration = content.deepCopy().put("timeoutDefaulted", false);
            var expected = mapper.createObjectNode();
            expected.put("apiId", apiId).put("versionNumber", 1).put("sourceDraftId", id).put("sourceRevision", 0);
            expected.set("configuration", configuration);
            assertThat(version).isEqualTo(expected);
            assertThat(published.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");

            var retrieved = reader.get(publicationPath);
            assertThat(retrieved.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(retrieved.body())).isEqualTo(expected);
            assertThat(retrieved.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
            AuthDocumentation.documentDraft("publish-draft", published, admin.cookie(), "{\"revision\":0}", mapper);
            AuthDocumentation.documentDraft("draft-publication", retrieved, reader.cookie(), "", mapper);
        }
    }

    // 不完整配置及行错误一次定位，手动补齐后同一来源可首次发布。
    @Test
    void rejectsIncompletePublicationThenPublishesSavedRepair() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"同名\"}");
            String path = PATH + "/" + id;
            JsonNode baseline = mapper.readTree(admin.get(path + "/edit").body());
            var absent = admin.get(path + "/publication");
            assertProblem(absent, 404, "DRAFT_NOT_PUBLISHED");
            AuthDocumentation.documentDraft("draft-not-published", absent, admin.cookie(), "", mapper);
            var invalid = admin.write(path + "/publication", "POST", "{\"revision\":0}");
            assertProblem(invalid, 422, "DRAFT_NOT_PUBLISHABLE");
            assertThat(mapper.readTree(invalid.body()).path("errors").valueStream().map(error -> error.path("field").asText()).toList())
                    .containsExactly("method", "upstreamBaseUrl", "upstreamPath", "inputFields", "upstreamAuth");
            AuthDocumentation.documentDraft("draft-not-publishable", invalid, admin.cookie(), "{\"revision\":0}", mapper);
            assertThat(mapper.readTree(admin.get(path + "/edit").body())).isEqualTo(baseline);
            String fields = "[{},{\"location\":\"PATH\",\"name\":\"x\",\"type\":\"STRING\",\"required\":false},"
                    + "{\"location\":\"BODY\",\"name\":\"x\",\"type\":\"STRING\",\"required\":false},"
                    + "{\"location\":\"QUERY\",\"name\":\"warehouse\",\"type\":\"STRING\",\"required\":false},"
                    + "{\"location\":\"QUERY\",\"name\":\"warehouse\",\"type\":\"NUMBER\",\"required\":true}]";
            var content = completeContent();
            content.set("inputFields", mapper.readTree(fields));
            assertThat(admin.write(path, "PUT", content.deepCopy().put("revision", 0).toString()).statusCode()).isEqualTo(200);
            var rows = admin.write(path + "/publication", "POST", "{\"revision\":1}");
            assertProblem(rows, 422, "DRAFT_NOT_PUBLISHABLE");
            assertThat(mapper.readTree(rows.body()).path("errors").valueStream().map(error -> error.path("field").asText()).toList()).containsExactly(
                    "inputFields[0].location", "inputFields[0].name", "inputFields[0].type", "inputFields[0].required",
                    "inputFields[1].required", "inputFields[2].location", "inputFields[4].name", "upstreamPath");
            assertThat(mapper.readTree(rows.body()).path("errors").valueStream().map(error -> error.path("code").asText()).toList())
                    .containsExactly("REQUIRED", "REQUIRED", "REQUIRED", "REQUIRED", "INVALID_FORMAT", "UNSUPPORTED_LOCATION", "DUPLICATE_NAME", "INVALID_FORMAT");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isZero();
            assertThat(admin.write(path, "PUT", completeContent().put("revision", 1).toString()).statusCode()).isEqualTo(200);
            assertThat(admin.write(path + "/publication", "POST", "{\"revision\":2}").statusCode()).isEqualTo(200);
        }
    }

    // 超时默认仅进入版本，显式边界、原始示例与完整字段顺序均可独立读回。
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 30, 120})
    void publicationPreservesEffectiveTimeoutAndFieldOrder(int timeout) throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            var content = completeContent();
            var fields = mapper.createArrayNode();
            for (String type : java.util.List.of("STRING", "NUMBER", "BOOLEAN", "ARRAY", "OBJECT")) {
                fields.addObject().put("location", "QUERY").put("name", type).put("type", type).put("required", false);
            }
            fields.addObject().put("location", "QUERY").put("name", "string").put("type", "STRING").put("required", true);
            content.set("inputFields", fields);
            content.put("requestExample", " { \"large\":9007199254740993, \"scale\":1e9999 } ");
            content.put("responseExample", "null");
            if (timeout != 0) content.put("timeoutSeconds", timeout);
            assertThat(admin.write(PATH, "POST", content.deepCopy().put("id", id).toString()).statusCode()).isEqualTo(201);
            var response = admin.write(PATH + "/" + id + "/publication", "POST", "{\"revision\":0}");
            assertThat(response.statusCode()).isEqualTo(200);
            var expected = content.deepCopy().put("timeoutSeconds", timeout == 0 ? 30 : timeout).put("timeoutDefaulted", timeout == 0);
            assertThat(mapper.readTree(response.body()).path("configuration")).isEqualTo(expected);
            assertThat(mapper.readTree(admin.get(PATH + "/" + id).body()).has("timeoutSeconds")).isEqualTo(timeout != 0);
        }
    }

    // 旧修订先拒绝，首次发布后合法旧修订返回同一快照，冻结优先于修订检查。
    @Test
    void publicationUsesViewedRevisionAndFreezesSourceWithoutChangingReadShapes() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = createCompleteDraft(admin);
            String path = PATH + "/" + id;
            assertThat(admin.write(path, "PUT", completeContent().put("revision", 0).toString()).statusCode()).isEqualTo(200);
            var conflict = admin.write(path + "/publication", "POST", "{\"revision\":0}");
            assertProblem(conflict, 409, "DRAFT_REVISION_CONFLICT");
            AuthDocumentation.documentDraft("draft-publish-conflict", conflict, admin.cookie(), "{\"revision\":0}", mapper);
            var baseline = mapper.readTree(admin.get(path + "/edit").body());
            var result = admin.write(path + "/publication", "POST", "{\"revision\":1}");
            assertThat(result.statusCode()).isEqualTo(200);
            var repeated = admin.write(path + "/publication", "POST", "{\"revision\":0}");
            assertThat(repeated.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(repeated.body())).isEqualTo(mapper.readTree(result.body()));
            AuthDocumentation.documentDraft("draft-publish-repeat", repeated, admin.cookie(), "{\"revision\":0}", mapper);
            for (long revision : new long[]{0, 1, 9007199254740991L}) {
                String body = completeContent().put("revision", revision).put("name", "禁止修改").toString();
                var frozen = admin.write(path, "PUT", body);
                assertProblem(frozen, 409, "DRAFT_ALREADY_PUBLISHED");
                AuthDocumentation.documentDraft("draft-already-published", frozen, admin.cookie(), body, mapper);
            }
            assertThat(mapper.readTree(admin.get(path + "/edit").body())).isEqualTo(baseline);
            assertThat(mapper.readTree(admin.get(path).body())).isEqualTo(baseline.path("draft"));
            assertThat(admin.get(PATH).body()).contains(id, "DRAFT");
            assertThat(mapper.readTree(admin.get(path + "/publication").body())).isEqualTo(mapper.readTree(result.body()));
            String maximum = createCompleteDraft(admin);
            jdbc.update("UPDATE api_draft SET revision=9007199254740991 WHERE id=?", UUID.fromString(maximum));
            assertThat(admin.write(PATH + "/" + maximum + "/publication", "POST", "{\"revision\":9007199254740991}").statusCode()).isEqualTo(200);
        }
    }

    // 真实插入后回滚、提交确认丢失和读取失败分别保持可核对的结果。
    @ParameterizedTest
    @ValueSource(strings = {"begin", "locked-read", "draft-publish-after-identity", "draft-publish-after-write",
            "draft-publish-after-reference-check", "commit"})
    void distinguishesPublicationRollbackUnknownAndReadFailure(String fault) throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = createCompleteDraft(admin);
            String path = PATH + "/" + id + "/publication";
            var baseline = mapper.readTree(admin.get(PATH + "/" + id + "/edit").body());
            var response = admin.send(admin.json(path, "POST", "{\"revision\":0}", admin.csrf()).header(AccountStatusTestFaults.HEADER, fault));
            boolean committed = fault.equals("commit");
            assertProblem(response, 503, committed ? "DRAFT_PUBLISH_OUTCOME_UNKNOWN" : "DRAFT_PUBLISH_FAILED");
            AuthDocumentation.documentDraft(committed ? "draft-publish-outcome-unknown" : "draft-publish-failed", response, admin.cookie(), "{\"revision\":0}", mapper);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(committed ? 1 : 0);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_api", Long.class)).isEqualTo(committed ? 1 : 0);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_api a JOIN api_config_version v "
                    + "ON v.api_id=a.api_id AND v.version_number=a.current_version_number", Long.class))
                    .isEqualTo(committed ? 1 : 0);
            var read = admin.get(path);
            if (committed) {
                assertThat(read.statusCode()).isEqualTo(200);
                var failed = admin.send(admin.request(path).header(AccountStatusTestFaults.HEADER, "publication-read").GET());
                assertProblem(failed, 503, "DRAFT_PUBLICATION_READ_FAILED");
                AuthDocumentation.documentDraft("draft-publication-read-failed", failed, admin.cookie(), "", mapper);
                assertThat(mapper.readTree(admin.get(path).body())).isEqualTo(mapper.readTree(read.body()));
                jdbc.update("UPDATE api_config_version SET input_fields_json='invalid' WHERE source_draft_id=?", UUID.fromString(id));
                assertProblem(admin.get(path), 503, "DRAFT_PUBLICATION_READ_FAILED");
            } else assertProblem(read, 404, "DRAFT_NOT_PUBLISHED");
            assertThat(mapper.readTree(admin.get(PATH + "/" + id + "/edit").body())).isEqualTo(baseline);
            if (!committed) {
                assertThat(admin.write(PATH + "/" + id, "PUT", completeContent().put("revision", 0).toString()).statusCode())
                        .isEqualTo(200);
            }
        }
    }

    // 未提交版本不可见，独立管理员发布同一来源只形成同一版本。
    @Test
    void concurrentPublicationReturnsOneCommittedVersionAndSeparateSameNameApi() throws Exception {
        try (var first = new Browser(); var second = new Browser(); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            first.login("admin");
            String username = "publication-admin-" + UUID.randomUUID();
            long user = createUser(first, username);
            jdbc.update("UPDATE platform_user SET role='ADMIN' WHERE id=?", user);
            assertThat(second.login(username).statusCode()).isEqualTo(200);
            String id = createCompleteDraft(first);
            String path = PATH + "/" + id + "/publication";
            var firstRequest = first.json(path, "POST", "{\"revision\":0}", first.csrf()).header(AccountStatusTestFaults.HEADER, "draft-before-commit");
            var secondRequest = second.json(path, "POST", "{\"revision\":0}", second.csrf());
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var one = executor.submit(() -> first.send(firstRequest));
            java.util.concurrent.Future<HttpResponse<String>> two;
            try {
                gate.awaitReached();
                assertProblem(second.get(path), 404, "DRAFT_NOT_PUBLISHED");
                two = executor.submit(() -> second.send(secondRequest));
            } finally {
                gate.resume.countDown();
            }
            var firstResult = one.get(15, java.util.concurrent.TimeUnit.SECONDS);
            var secondResult = two.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(firstResult.statusCode()).isEqualTo(200);
            assertThat(secondResult.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(secondResult.body())).isEqualTo(mapper.readTree(firstResult.body()));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_api", Long.class)).isEqualTo(1);
            String other = createCompleteDraft(first);
            var otherResult = first.write(PATH + "/" + other + "/publication", "POST", "{\"revision\":0}");
            assertThat(otherResult.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(otherResult.body()).path("apiId")).isNotEqualTo(mapper.readTree(firstResult.body()).path("apiId"));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_api", Long.class)).isEqualTo(2);
        }
    }

    // 发布前严格拒绝命令格式与未知成员，已发布来源也不能绕过边界。
    @Test
    void rejectsInvalidPublicationCommandsAndPaths() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String path = PATH + "/" + createCompleteDraft(admin) + "/publication";
            for (String body : java.util.List.of("{}", "{\"revision\":null}", "{\"revision\":0.0}", "{\"revision\":\"0\"}",
                    "{\"revision\":-1}", "{\"revision\":9007199254740992}", "{\"revision\":0,\"name\":\"x\"}")) {
                assertProblem(admin.write(path, "POST", body), 400, "VALIDATION_FAILED");
            }
            for (String body : java.util.List.of("[]", "{bad}", "{} {}", "{\"revision\":0,\"revision\":0}"))
                assertProblem(admin.write(path, "POST", body), 400, "INVALID_REQUEST");
            assertProblem(admin.write(path, "POST", " ".repeat(256 * 1024 + 1)), 413, "DRAFT_BODY_TOO_LARGE");
            assertProblem(admin.send(admin.request(path).header("Content-Type", "text/plain").header("X-CSRF-TOKEN", admin.csrf())
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))), 415, "UNSUPPORTED_MEDIA_TYPE");
            assertProblem(admin.get(path + "?unknown=true"), 400, "INVALID_REQUEST");
            assertProblem(admin.write(path + "?unknown=true", "POST", "{}"), 400, "INVALID_REQUEST");
            assertProblem(admin.get(PATH + "/invalid/publication"), 400, "INVALID_REQUEST");
            String missing = PATH + "/" + UUID.randomUUID() + "/publication";
            assertProblem(admin.get(missing), 404, "DRAFT_NOT_FOUND");
            assertProblem(admin.write(missing, "POST", "{\"revision\":0}"), 404, "DRAFT_NOT_FOUND");
            assertThat(admin.write(path, "POST", "{\"revision\":0}").statusCode()).isEqualTo(200);
            assertProblem(admin.write(path, "POST", "{\"revision\":0,\"apiId\":\"ignored\"}"), 400, "VALIDATION_FAILED");
        }
    }

    // 测试内容明确选择无输入，目标离线不影响发布。
    tools.jackson.databind.node.ObjectNode completeContent() {
        var content = mapper.createObjectNode().put("name", "同名").put("method", "GET")
                .put("upstreamBaseUrl", "http://127.0.0.1:1").put("upstreamPath", "/stock").put("upstreamAuth", "NONE");
        content.set("inputFields", mapper.createArrayNode());
        return content;
    }

    // 通过真实保存入口准备可发布来源。
    String createCompleteDraft(Browser admin) throws Exception {
        String id = UUID.randomUUID().toString();
        assertThat(admin.write(PATH, "POST", completeContent().put("id", id).toString()).statusCode()).isEqualTo(201);
        return id;
    }

    // 修改先提交时拒绝旧发布依据，发布先提交时拒绝迟到保存。
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void serializesPublicationAndSourceUpdates(boolean publishFirst) throws Exception {
        try (var writer = new Browser(); var other = new Browser(); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            writer.login("admin");
            other.login("admin");
            String id = createCompleteDraft(writer);
            String path = PATH + "/" + id;
            String changed = completeContent().put("name", "修改后").put("revision", 0).toString();
            var first = writer.json(publishFirst ? path + "/publication" : path, publishFirst ? "POST" : "PUT",
                    publishFirst ? "{\"revision\":0}" : changed, writer.csrf()).header(AccountStatusTestFaults.HEADER, "draft-before-commit");
            var next = other.json(publishFirst ? path : path + "/publication", publishFirst ? "PUT" : "POST",
                    publishFirst ? changed : "{\"revision\":0}", other.csrf());
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var pending = executor.submit(() -> writer.send(first));
            java.util.concurrent.Future<HttpResponse<String>> second;
            try {
                gate.awaitReached();
                second = executor.submit(() -> other.send(next));
            } finally {
                gate.resume.countDown();
            }
            assertThat(pending.get(15, java.util.concurrent.TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            assertProblem(second.get(15, java.util.concurrent.TimeUnit.SECONDS), 409,
                    publishFirst ? "DRAFT_ALREADY_PUBLISHED" : "DRAFT_REVISION_CONFLICT");
            var source = mapper.readTree(writer.get(path + "/edit").body());
            assertThat(source.path("revision").longValue()).isEqualTo(publishFirst ? 0 : 1);
            assertThat(source.path("draft").path("name").asText()).isEqualTo(publishFirst ? "同名" : "修改后");
            if (!publishFirst) assertThat(writer.write(path + "/publication", "POST", "{\"revision\":1}").statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(writer.get(path + "/publication").body()).path("sourceRevision").longValue()).isEqualTo(publishFirst ? 0 : 1);
        }
    }

    // 通过过滤器后失权或到期仍在发布锁内拒绝，已有版本重试也须复查权限。
    @ParameterizedTest
    @ValueSource(strings = {"role", "enabled", "reset-password", "expiry", "existing"})
    void rechecksPublicationAuthorityAfterFilter(String change) throws Exception {
        try (var control = new Browser(); var actor = new Browser(); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            control.login("admin");
            String username = "publish-actor-" + UUID.randomUUID();
            long user = createUser(control, username);
            jdbc.update("UPDATE platform_user SET role='ADMIN' WHERE id=?", user);
            JsonNode identity = mapper.readTree(actor.login(username).body());
            String id = createCompleteDraft(control);
            String path = PATH + "/" + id + "/publication";
            JsonNode original = null;
            if (change.equals("existing")) {
                var published = control.write(path, "POST", "{\"revision\":0}");
                assertThat(published.statusCode()).isEqualTo(200);
                original = mapper.readTree(published.body());
            }
            var request = actor.json(path, "POST", "{\"revision\":0}", actor.csrf()).header(AccountStatusTestFaults.HEADER, "before-management");
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var pending = executor.submit(() -> actor.send(request));
            try {
                gate.awaitReached();
                if (change.equals("expiry")) clock.setInstant(java.time.Instant.parse(identity.path("expiresAt").asText()));
                else {
                    String operation = change.equals("existing") ? "role" : change;
                    String body = switch (operation) {
                        case "role" -> "{\"role\":\"USER\"}";
                        case "enabled" -> "{\"enabled\":false}";
                        default -> "{\"temporaryPassword\":\"publication-temporary-password\"}";
                    };
                    assertThat(control.write("/api/admin/users/" + user + "/" + operation, operation.equals("reset-password") ? "POST" : "PUT", body).statusCode())
                            .isEqualTo(operation.equals("reset-password") ? 204 : 200);
                }
            } finally {
                gate.resume.countDown();
            }
            assertProblem(pending.get(15, java.util.concurrent.TimeUnit.SECONDS), 401, change.equals("expiry") ? "SESSION_EXPIRED" : "AUTHENTICATION_REQUIRED");
            clock.setInstant(AuthApiTests.TEST_NOW);
            if (original == null) assertProblem(control.get(path), 404, "DRAFT_NOT_PUBLISHED");
            else assertThat(mapper.readTree(control.get(path).body())).isEqualTo(original);
        }
    }

    // 发布和查阅均沿用身份顺序，CSRF 拒绝不改变来源且允许主动重提。
    @Test
    void publicationEnforcesIdentityAndCsrfBeforeParsing() throws Exception {
        try (var admin = new Browser(); var anonymous = new Browser(); var ordinary = new Browser(); var restricted = new Browser()) {
            JsonNode identity = mapper.readTree(admin.login("admin").body());
            String path = PATH + "/" + createCompleteDraft(admin) + "/publication";
            assertProblem(anonymous.get(path), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(anonymous.write(path, "POST", "{}"), 401, "AUTHENTICATION_REQUIRED");
            String username = "publish-user-" + UUID.randomUUID();
            long user = createUser(admin, username);
            ordinary.login(username);
            assertProblem(ordinary.get(path), 403, "ADMIN_REQUIRED");
            assertProblem(ordinary.write(path, "POST", "{}"), 403, "ADMIN_REQUIRED");
            assertProblem(ordinary.send(ordinary.json(path, "POST", "{}", "invalid")), 403, "CSRF_TOKEN_INVALID");
            jdbc.update("UPDATE platform_user SET role='ADMIN', must_change_password=true WHERE id=?", user);
            restricted.login(username);
            assertProblem(restricted.get(path), 403, "PASSWORD_CHANGE_REQUIRED");
            assertProblem(restricted.write(path, "POST", "{}"), 403, "PASSWORD_CHANGE_REQUIRED");
            assertProblem(admin.send(admin.json(path, "POST", "{\"revision\":0}", "invalid")), 403, "CSRF_TOKEN_INVALID");
            assertProblem(admin.get(path), 404, "DRAFT_NOT_PUBLISHED");
            assertThat(admin.write(path, "POST", "{\"revision\":0}").statusCode()).isEqualTo(200);
            String token = admin.csrf();
            clock.setInstant(java.time.Instant.parse(identity.path("expiresAt").asText()));
            assertProblem(admin.get(path), 401, "SESSION_EXPIRED");
            assertProblem(admin.send(admin.json(path, "POST", "{\"revision\":0}", token)), 401, "SESSION_EXPIRED");
        }
    }

    // 实际提交回执丢失后仅查阅，手动重提仍返回原版本。
    @Test
    void reconcilesLostPublicationResponseWithoutAnotherVersion() throws Exception {
        try (var admin = new Browser(); var socket = new java.net.Socket("localhost", port)) {
            admin.login("admin");
            String path = PATH + "/" + createCompleteDraft(admin) + "/publication";
            String body = "{\"revision\":0}";
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            String request = "POST " + path + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + body.length() + "\r\nCookie: SESSION=" + admin.cookie()
                    + "\r\nX-CSRF-TOKEN: " + admin.csrf() + "\r\n" + AccountStatusTestFaults.HEADER + ": response-lost\r\nConnection: close\r\n\r\n" + body;
            socket.getOutputStream().write(request.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            try {
                gate.awaitReached();
                socket.close();
            } finally {
                gate.resume.countDown();
            }
            var result = admin.get(path);
            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(admin.write(path, "POST", body).body())).isEqualTo(mapper.readTree(result.body()));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(1);
        }
    }

    // 修改沿用原编号，独立读取及重复保存分别确认内容和修订。
    @Test
    void updatesOriginalDraftAndReadsCommittedContent() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"原名称\"}").statusCode()).isEqualTo(201);
            var initial = admin.get(PATH + "/" + id + "/edit");
            assertThat(initial.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(initial.body()).path("revision").longValue()).isZero();
            String body = "{\"revision\":0,\"name\":\"修改名称\",\"description\":\"修改说明\"}";
            var updated = admin.write(PATH + "/" + id, "PUT", body);
            assertThat(updated.statusCode()).isEqualTo(200);
            JsonNode expected = mapper.readTree("{\"id\":\"" + id + "\",\"status\":\"DRAFT\",\"name\":\"修改名称\",\"description\":\"修改说明\"}");
            assertThat(mapper.readTree(updated.body()).path("draft")).isEqualTo(expected);
            assertThat(mapper.readTree(updated.body()).path("revision").longValue()).isEqualTo(1);
            assertThat(mapper.readTree(admin.get(PATH + "/" + id).body())).isEqualTo(expected);
            assertThat(mapper.readTree(admin.get(PATH + "/" + id + "/edit").body())).isEqualTo(mapper.readTree(updated.body()));
            assertThat(mapper.readTree(admin.write(PATH + "/" + id, "PUT", body.replace("\"revision\":0", "\"revision\":1")).body()).path("revision").longValue()).isEqualTo(2);
            AuthDocumentation.documentDraft("draft-edit-detail", initial, admin.cookie(), "", mapper);
            AuthDocumentation.documentDraft("update-draft", updated, admin.cookie(), body, mapper);
        }
    }

    // UPDATE 后回滚与提交确认丢失分别通过独立读取证明旧值或新值。
    @ParameterizedTest
    @ValueSource(strings = {"begin", "locked-read", "draft-update-after-write", "commit"})
    void distinguishesUpdateRollbackAndUnknownCommit(String fault) throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"原内容\"}").statusCode()).isEqualTo(201);
            String body = "{\"revision\":0,\"name\":\"修改内容\"}";
            var response = admin.send(admin.json(PATH + "/" + id, "PUT", body, admin.csrf())
                    .header(AccountStatusTestFaults.HEADER, fault));
            boolean committed = fault.equals("commit");
            assertProblem(response, 503, committed ? "DRAFT_UPDATE_OUTCOME_UNKNOWN" : "DRAFT_UPDATE_FAILED");
            JsonNode current = mapper.readTree(admin.get(PATH + "/" + id + "/edit").body());
            assertThat(current.path("draft").path("name").asText()).isEqualTo(committed ? "修改内容" : "原内容");
            assertThat(current.path("revision").longValue()).isEqualTo(committed ? 1 : 0);
            if (committed) AuthDocumentation.documentDraft("draft-update-outcome-unknown", response, admin.cookie(), body, mapper);
        }
    }

    // 整份替换保留示例原文和字段行序，省略或 null 可清空旧配置。
    @Test
    void replacesCompleteConfigurationWithoutChangingOtherDrafts() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            String other = UUID.randomUUID().toString();
            String original = "{\"name\":\"同名\",\"description\":\"旧说明\",\"method\":\"GET\",\"upstreamBaseUrl\":\"http://127.0.0.1:1\","
                    + "\"upstreamPath\":\"/old\",\"inputFields\":[{}, {\"required\":false}],\"upstreamAuth\":\"NONE\","
                    + "\"timeoutSeconds\":120,\"requestExample\":\"null\",\"responseExample\":\"{}\"}";
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + id + "\"," + original.substring(1)).statusCode()).isEqualTo(201);
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + other + "\"," + original.substring(1)).statusCode()).isEqualTo(201);
            JsonNode otherBefore = mapper.readTree(admin.get(PATH + "/" + other).body());
            String body = "{\"revision\":0,\"name\":\"同名\",\"description\":\"新说明\",\"method\":\"GET\","
                    + "\"upstreamBaseUrl\":\"http://169.254.169.254\",\"upstreamPath\":\"/new\",\"upstreamAuth\":\"NONE\","
                    + "\"timeoutSeconds\":1,\"inputFields\":[{\"name\":\"第二行\",\"required\":false},{}, {\"location\":\"BODY\",\"type\":\"ARRAY\"}],"
                    + "\"requestExample\":\" { \\\"count\\\":9007199254740993, \\\"scale\\\":1e9999 } \",\"responseExample\":\"null\"}";
            assertThat(admin.write(PATH + "/" + id, "PUT", body).statusCode()).isEqualTo(200);
            var expected = (tools.jackson.databind.node.ObjectNode) mapper.readTree(body);
            expected.remove("revision");
            expected.put("id", id).put("status", "DRAFT");
            assertThat(mapper.readTree(admin.get(PATH + "/" + id).body())).isEqualTo(expected);
            assertThat(mapper.readTree(admin.get(PATH + "/" + other).body())).isEqualTo(otherBefore);
            long revision = 1;
            for (String extras : java.util.List.of(",\"description\":\"\",\"method\":null,\"inputFields\":null",
                    ",\"inputFields\":[]", ",\"inputFields\":[{}]", ",\"inputFields\":[{\"required\":false}]", ",\"requestExample\":\"null\"", "")) {
                String replacement = "{\"revision\":" + revision + ",\"name\":\"仅名称\"" + extras + "}";
                assertThat(admin.write(PATH + "/" + id, "PUT", replacement).statusCode()).isEqualTo(200);
                var stored = mapper.readTree(admin.get(PATH + "/" + id + "/edit").body());
                var exact = (tools.jackson.databind.node.ObjectNode) mapper.readTree(replacement);
                exact.remove("revision");
                exact.remove("description");
                exact.remove("method");
                if (exact.path("inputFields").isNull()) exact.remove("inputFields");
                exact.put("id", id).put("status", "DRAFT");
                assertThat(stored.path("draft")).isEqualTo(exact);
                assertThat(stored.path("revision").longValue()).isEqualTo(++revision);
            }
        }
    }

    // 更新边界拒绝非法修订、未知成员和格式错误，逐次读取证明零写入。
    @Test
    void rejectsInvalidUpdatesWithoutChangingBaseline() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"原内容\"}");
            JsonNode baseline = mapper.readTree(admin.get(PATH + "/" + id + "/edit").body());
            String[][] cases = {
                    {"{\"name\":\"更新\"}", "revision", "REQUIRED"},
                    {"{\"revision\":0}", "name", "REQUIRED"},
                    {"{\"revision\":null,\"name\":\"更新\"}", "revision", "INVALID_TYPE"},
                    {"{\"revision\":0.0,\"name\":\"更新\"}", "revision", "INVALID_TYPE"},
                    {"{\"revision\":0e0,\"name\":\"更新\"}", "revision", "INVALID_TYPE"},
                    {"{\"revision\":\"0\",\"name\":\"更新\"}", "revision", "INVALID_TYPE"},
                    {"{\"revision\":false,\"name\":\"更新\"}", "revision", "INVALID_TYPE"},
                    {"{\"revision\":-1,\"name\":\"更新\"}", "revision", "OUT_OF_RANGE"},
                    {"{\"revision\":9007199254740992,\"name\":\"更新\"}", "revision", "OUT_OF_RANGE"},
                    {"{\"revision\":999999999999999999999999,\"name\":\"更新\"}", "revision", "OUT_OF_RANGE"},
                    {"{\"revision\":0,\"name\":\"更新\",\"id\":\"" + id + "\"}", "$", "UNEXPECTED_FIELD"},
                    {"{\"revision\":0,\"name\":\"更新\",\"status\":\"DRAFT\"}", "$", "UNEXPECTED_FIELD"},
                    {"{\"revision\":0,\"name\":\"更新\",\"timeoutSeconds\":121,\"requestExample\":\"{bad}\"}", "timeoutSeconds", "OUT_OF_RANGE"}
            };
            for (String[] entry : cases) {
                var response = admin.write(PATH + "/" + id, "PUT", entry[0]);
                assertProblem(response, 400, "VALIDATION_FAILED");
                assertThat(mapper.readTree(response.body()).path("errors").toString()).contains("\"field\":\"" + entry[1] + "\"", "\"code\":\"" + entry[2] + "\"");
                assertThat(mapper.readTree(admin.get(PATH + "/" + id + "/edit").body())).isEqualTo(baseline);
                if (entry[1].equals("timeoutSeconds")) AuthDocumentation.documentDraft("draft-update-invalid", response, admin.cookie(), entry[0], mapper);
            }
            for (String body : java.util.List.of("{\"revision\":0,\"revision\":0,\"name\":\"更新\"}", "[]", "{} {}", "{bad}")) {
                assertProblem(admin.write(PATH + "/" + id, "PUT", body), 400, "INVALID_REQUEST");
            }
            assertProblem(admin.send(admin.request(PATH + "/" + id).header("Content-Type", "text/plain")
                    .header("X-CSRF-TOKEN", admin.csrf()).PUT(HttpRequest.BodyPublishers.ofString("{}"))), 415, "UNSUPPORTED_MEDIA_TYPE");
            assertProblem(admin.write(PATH + "/" + id + "?unknown=true", "PUT", "{}"), 400, "INVALID_REQUEST");
            assertProblem(admin.write(PATH + "/invalid", "PUT", "{}"), 400, "INVALID_REQUEST");
            assertProblem(admin.get(PATH + "/" + id + "/edit?unknown=true"), 400, "INVALID_REQUEST");
            assertProblem(admin.write(PATH + "/" + id, "PUT", " ".repeat(256 * 1024 + 1)), 413, "DRAFT_BODY_TOO_LARGE");
            assertThat(mapper.readTree(admin.get(PATH + "/" + id + "/edit").body())).isEqualTo(baseline);
            String missing = UUID.randomUUID().toString();
            assertProblem(admin.write(PATH + "/" + missing, "PUT", "{\"revision\":0,\"name\":\"不存在\"}"), 404, "DRAFT_NOT_FOUND");
            assertProblem(admin.get(PATH + "/" + missing + "/edit"), 404, "DRAFT_NOT_FOUND");
        }
    }

    // 同一修订的两个实际请求只有一个提交，配置不得混合。
    @Test
    void concurrentUpdatesRejectStaleRevisionAndPreserveWinningConfiguration() throws Exception {
        try (var first = new Browser(); var second = new Browser(); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            first.login("admin");
            second.login("admin");
            String id = UUID.randomUUID().toString();
            first.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"原内容\"}");
            assertThat(mapper.readTree(first.get(PATH + "/" + id + "/edit").body()).path("revision").longValue()).isZero();
            assertThat(mapper.readTree(second.get(PATH + "/" + id + "/edit").body()).path("revision").longValue()).isZero();
            String oneBody = "{\"revision\":0,\"name\":\"first\",\"description\":\"first description\",\"inputFields\":[{\"name\":\"first field\"}]}";
            String twoBody = "{\"revision\":0,\"name\":\"second\",\"description\":\"second description\",\"inputFields\":[{\"name\":\"second field\"}]}";
            var oneRequest = first.json(PATH + "/" + id, "PUT", oneBody, first.csrf());
            var twoRequest = second.json(PATH + "/" + id, "PUT", twoBody, second.csrf());
            var one = executor.submit(() -> first.send(oneRequest));
            var two = executor.submit(() -> second.send(twoRequest));
            var firstResponse = one.get(15, java.util.concurrent.TimeUnit.SECONDS);
            var secondResponse = two.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(java.util.List.of(firstResponse.statusCode(), secondResponse.statusCode())).containsExactlyInAnyOrder(200, 409);
            var rejected = firstResponse.statusCode() == 409 ? firstResponse : secondResponse;
            assertProblem(rejected, 409, "DRAFT_REVISION_CONFLICT");
            JsonNode winner = mapper.readTree(firstResponse.statusCode() == 200 ? firstResponse.body() : secondResponse.body());
            assertThat(winner.path("revision").longValue()).isEqualTo(1);
            assertThat(mapper.readTree(first.get(PATH + "/" + id + "/edit").body())).isEqualTo(winner);
            String prefix = firstResponse.statusCode() == 200 ? "first" : "second";
            assertThat(winner.path("draft").path("name").asText()).isEqualTo(prefix);
            assertThat(winner.path("draft").path("description").asText()).isEqualTo(prefix + " description");
            assertThat(winner.path("draft").path("inputFields").get(0).path("name").asText()).isEqualTo(prefix + " field");
            AuthDocumentation.documentDraft("draft-update-conflict", rejected,
                    firstResponse.statusCode() == 409 ? first.cookie() : second.cookie(),
                    firstResponse.statusCode() == 409 ? oneBody : twoBody, mapper);
            assertProblem(first.write(PATH + "/" + id, "PUT", oneBody), 409, "DRAFT_REVISION_CONFLICT");
            assertThat(mapper.readTree(first.get(PATH + "/" + id + "/edit").body())).isEqualTo(winner);
            assertThat(first.write(PATH + "/" + id, "PUT", oneBody.replace("\"revision\":0", "\"revision\":1")).statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(first.get(PATH + "/" + id + "/edit").body()).path("revision").longValue()).isEqualTo(2);
        }
    }

    // 安全整数边界可以读取，达到上限后拒绝保存且不回绕。
    @Test
    void refusesRevisionOverflowWithoutChangingContent() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"边界\"}");
            jdbc.update("UPDATE api_draft SET revision=9007199254740990 WHERE id=?", UUID.fromString(id));
            var saved = admin.write(PATH + "/" + id, "PUT", "{\"revision\":9007199254740990,\"name\":\"最后保存\"}");
            assertThat(saved.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(saved.body()).path("revision").longValue()).isEqualTo(9007199254740991L);
            assertProblem(admin.write(PATH + "/" + id, "PUT", "{\"revision\":9007199254740991,\"name\":\"不应保存\"}"), 409, "DRAFT_REVISION_LIMIT");
            assertThat(mapper.readTree(admin.get(PATH + "/" + id + "/edit").body())).isEqualTo(mapper.readTree(saved.body()));
        }
    }

    // 编辑读取不依赖令牌；CSRF 拒绝后只有主动重提才修改同一基线。
    @Test
    void editReadNeedsNoCsrfAndRejectedUpdateCanBeManuallyRetried() throws Exception {
        try (var admin = new Browser(); var anonymous = new Browser(); var ordinary = new Browser(); var restricted = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"原内容\"}");
            String editPath = PATH + "/" + id + "/edit";
            String updatePath = PATH + "/" + id;
            String body = "{\"revision\":0,\"name\":\"主动修改\"}";
            assertProblem(anonymous.get(editPath), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(anonymous.write(updatePath, "PUT", "{}"), 401, "AUTHENTICATION_REQUIRED");
            String username = "edit-user-" + UUID.randomUUID();
            long user = createUser(admin, username);
            ordinary.login(username);
            assertProblem(ordinary.get(editPath), 403, "ADMIN_REQUIRED");
            assertProblem(ordinary.write(updatePath, "PUT", "{}"), 403, "ADMIN_REQUIRED");
            jdbc.update("UPDATE platform_user SET role='ADMIN', must_change_password=true WHERE id=?", user);
            restricted.login(username);
            assertProblem(restricted.get(editPath), 403, "PASSWORD_CHANGE_REQUIRED");
            assertProblem(restricted.write(updatePath, "PUT", "{}"), 403, "PASSWORD_CHANGE_REQUIRED");
            assertProblem(admin.send(admin.json(updatePath, "PUT", body, "invalid")), 403, "CSRF_TOKEN_INVALID");
            var baseline = admin.get(editPath);
            assertThat(baseline.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(baseline.body()).path("revision").longValue()).isZero();
            admin.csrf();
            assertThat(mapper.readTree(admin.get(editPath).body())).isEqualTo(mapper.readTree(baseline.body()));
            assertThat(admin.write(updatePath, "PUT", body).statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(admin.get(editPath).body()).path("revision").longValue()).isEqualTo(1);
        }
    }

    // 过滤器通过后先撤权、禁用、重置或到期，锁内复核拒绝更新。
    @ParameterizedTest
    @ValueSource(strings = {"role", "enabled", "reset-password", "expiry"})
    void rechecksAuthorityInsideUpdatingTransaction(String change) throws Exception {
        try (var control = new Browser(); var actor = new Browser(); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            control.login("admin");
            String name = "edit-actor-" + UUID.randomUUID();
            long user = createUser(control, name);
            jdbc.update("UPDATE platform_user SET role='ADMIN' WHERE id=?", user);
            JsonNode identity = mapper.readTree(actor.login(name).body());
            String id = UUID.randomUUID().toString();
            control.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"原内容\"}");
            JsonNode original = mapper.readTree(control.get(PATH + "/" + id + "/edit").body());
            var request = actor.json(PATH + "/" + id, "PUT", "{\"revision\":0,\"name\":\"禁止修改\"}", actor.csrf())
                    .header(AccountStatusTestFaults.HEADER, "before-management");
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var pending = executor.submit(() -> actor.send(request));
            try {
                gate.awaitReached();
                if (change.equals("expiry")) clock.setInstant(java.time.Instant.parse(identity.path("expiresAt").asText()));
                else {
                    String body = switch (change) {
                        case "role" -> "{\"role\":\"USER\"}";
                        case "enabled" -> "{\"enabled\":false}";
                        default -> "{\"temporaryPassword\":\"edit-temporary-password\"}";
                    };
                    assertThat(control.write("/api/admin/users/" + user + "/" + change, change.equals("reset-password") ? "POST" : "PUT", body).statusCode())
                            .isEqualTo(change.equals("reset-password") ? 204 : 200);
                }
            } finally {
                gate.resume.countDown();
            }
            assertProblem(pending.get(15, java.util.concurrent.TimeUnit.SECONDS), 401,
                    change.equals("expiry") ? "SESSION_EXPIRED" : "AUTHENTICATION_REQUIRED");
            clock.setInstant(AuthApiTests.TEST_NOW);
            assertThat(mapper.readTree(control.get(PATH + "/" + id + "/edit").body())).isEqualTo(original);
        }
    }

    // 修改未提交时只读到旧内容，提交后同一编号返回完整新内容。
    @Test
    void editReadsSeeCommittedConfigurationAndRecoverFromReadFailure() throws Exception {
        try (var admin = new Browser(); var reader = new Browser(); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            admin.login("admin");
            reader.login("admin");
            String id = UUID.randomUUID().toString();
            admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"旧内容\"}");
            JsonNode original = mapper.readTree(reader.get(PATH + "/" + id + "/edit").body());
            var request = admin.json(PATH + "/" + id, "PUT", "{\"revision\":0,\"name\":\"新内容\"}", admin.csrf())
                    .header(AccountStatusTestFaults.HEADER, "draft-before-commit");
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var pending = executor.submit(() -> admin.send(request));
            try {
                gate.awaitReached();
                assertThat(mapper.readTree(reader.get(PATH + "/" + id + "/edit").body())).isEqualTo(original);
            } finally {
                gate.resume.countDown();
            }
            var saved = pending.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(saved.statusCode()).isEqualTo(200);
            assertProblem(reader.send(reader.request(PATH + "/" + id + "/edit")
                    .header(AccountStatusTestFaults.HEADER, "draft-detail-read").GET()), 503, "DRAFT_READ_FAILED");
            assertThat(mapper.readTree(reader.get(PATH + "/" + id + "/edit").body())).isEqualTo(mapper.readTree(saved.body()));
        }
    }

    // 客户端真实断连丢失修改回执，核对只读取当前内容和修订。
    @Test
    void lostUpdateResponseCanBeCheckedWithoutRepeatingPut() throws Exception {
        try (var admin = new Browser(); var socket = new java.net.Socket("localhost", port)) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"original\"}");
            String body = "{\"revision\":0,\"name\":\"response lost\"}";
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            String request = "PUT " + PATH + "/" + id + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + body.length() + "\r\nCookie: SESSION=" + admin.cookie()
                    + "\r\nX-CSRF-TOKEN: " + admin.csrf() + "\r\n" + AccountStatusTestFaults.HEADER + ": response-lost\r\nConnection: close\r\n\r\n" + body;
            socket.getOutputStream().write(request.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            try {
                gate.awaitReached();
                socket.close();
            } finally {
                gate.resume.countDown();
            }
            JsonNode current = mapper.readTree(admin.get(PATH + "/" + id + "/edit").body());
            assertThat(current.path("revision").longValue()).isEqualTo(1);
            assertThat(current.path("draft").path("name").asText()).isEqualTo("response lost");
            assertThat(admin.write(PATH + "/" + id, "PUT", "{\"revision\":1,\"name\":\"later save\"}").statusCode()).isEqualTo(200);
            JsonNode later = mapper.readTree(admin.get(PATH + "/" + id + "/edit").body());
            assertThat(later.path("revision").longValue()).isEqualTo(2);
            assertThat(later.path("draft").path("name").asText()).isEqualTo("later save");
        }
    }

    // 仅名称即可创建，独立读取返回同一编号和草稿状态。
    @Test
    void savesNameOnlyAndReadsPersistedDetail() throws Exception {
        try (var admin = new Browser()) {
            assertThat(admin.login("admin").statusCode()).isEqualTo(200);
            String id = UUID.randomUUID().toString();
            String body = "{\"id\":\"" + id + "\",\"name\":\"库存查询\"}";
            var created = admin.write(PATH, "POST", body);
            assertThat(created.statusCode()).isEqualTo(201);
            assertThat(created.headers().firstValue("Location").orElseThrow()).isEqualTo(PATH + "/" + id);
            JsonNode expected = mapper.readTree(body.replace("}", ",\"status\":\"DRAFT\"}"));
            assertThat(mapper.readTree(created.body())).isEqualTo(expected);
            var detail = admin.get(PATH + "/" + id);
            assertThat(detail.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(detail.body())).isEqualTo(expected);
            assertThat(detail.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
            AuthDocumentation.documentDraft("create-draft", created, admin.cookie(), body, mapper);
            AuthDocumentation.documentDraft("draft-detail", detail, admin.cookie(), "", mapper);
            var list = admin.get(PATH);
            assertThat(list.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(list.body()).path("items").toString()).contains(id);
            AuthDocumentation.documentDraft("list-drafts", list, admin.cookie(), "", mapper);
        }
    }

    // 完整配置、同名记录及示例原文分别保存；列表不携带详情配置。
    @Test
    void preservesFullConfigurationAndDistinctSameNameDrafts() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String first = UUID.randomUUID().toString();
            var body = mapper.createObjectNode();
            body.put("id", first).put("name", "库存查询").put("description", "第一份\n说明")
                    .put("method", "GET").put("upstreamBaseUrl", "HTTP://[::1]:18082/").put("upstreamPath", "/stock%20count")
                    .put("upstreamAuth", "NONE").put("timeoutSeconds", 120)
                    .put("requestExample", " { \"count\":9007199254740993, \"scale\":1e9999 } ")
                    .put("responseExample", "null");
            body.set("inputFields", mapper.readTree("[{\"required\":false},{},{\"name\":\"库存\",\"location\":\"BODY\",\"type\":\"ARRAY\"}]"));
            var created = admin.write(PATH, "POST", body.toString());
            assertThat(created.statusCode()).isEqualTo(201);
            var expected = body.deepCopy().put("status", "DRAFT");
            assertThat(mapper.readTree(admin.get(PATH + "/" + first).body())).isEqualTo(expected);
            String second = UUID.randomUUID().toString();
            String other = "{\"id\":\"" + second + "\",\"name\":\"库存查询\",\"description\":\"第二份\"}";
            assertThat(admin.write(PATH, "POST", other).statusCode()).isEqualTo(201);
            assertThat(mapper.readTree(admin.get(PATH + "/" + second).body()).path("description").asText()).isEqualTo("第二份");
            assertThat(mapper.readTree(admin.get(PATH + "/" + first).body())).isEqualTo(expected);
            assertProblem(admin.write(PATH, "POST", other.replace(second, first)), 409, "DRAFT_ID_EXISTS");
            assertThat(mapper.readTree(admin.get(PATH + "/" + first).body())).isEqualTo(expected);
            for (JsonNode item : mapper.readTree(admin.get(PATH).body()).path("items")) {
                assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "name", "status");
            }
        }
    }

    // 缺项、显式空集合、空行和 JSON 空值示例保持各自语义。
    @Test
    void distinguishesMissingEmptyAndPartialValues() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            for (String extra : java.util.List.of("", ",\"inputFields\":null,\"description\":\"\"",
                    ",\"inputFields\":[]", ",\"inputFields\":[{}]", ",\"inputFields\":[{\"required\":false,\"name\":null}]",
                    ",\"upstreamPath\":\"/alone\",\"requestExample\":\"null\"")) {
                String id = UUID.randomUUID().toString();
                var created = admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"仅名称\"" + extra + "}");
                assertThat(created.statusCode()).as(extra).isEqualTo(201);
                var stored = mapper.readTree(admin.get(PATH + "/" + id).body());
                assertThat(stored).isEqualTo(mapper.readTree(created.body()));
                if (extra.contains("[]")) assertThat(stored.path("inputFields").size()).isZero();
                if (extra.contains("[{}]")) assertThat(stored.path("inputFields").get(0).isEmpty()).isTrue();
                if (extra.contains("false")) assertThat(stored.path("inputFields").get(0).path("required").booleanValue()).isFalse();
                if (extra.contains("null,\"description")) assertThat(stored.has("inputFields") || stored.has("description")).isFalse();
            }
        }
    }

    // 多个错误一并定位，错误响应不回显任意未知字段或提交值。
    @Test
    void rejectsIndependentFieldErrorsWithoutInserting() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            String body = "{\"id\":\"" + id + "\",\"name\":\"库存查询\",\"upstreamBaseUrl\":\"secret-invalid-origin\","
                    + "\"inputFields\":[{\"required\":\"false\",\"secret-member\":true}],\"requestExample\":\"{bad}\",\"secret-root\":true}";
            var invalid = admin.write(PATH, "POST", body);
            assertProblem(invalid, 400, "VALIDATION_FAILED");
            assertThat(invalid.body()).doesNotContain("secret-");
            assertThat(mapper.readTree(invalid.body()).path("errors").valueStream().map(item -> item.path("field").asText()).toList())
                    .contains("$", "upstreamBaseUrl", "inputFields[0]", "inputFields[0].required", "requestExample");
            assertProblem(admin.get(PATH + "/" + id), 404, "DRAFT_NOT_FOUND");
            AuthDocumentation.documentDraft("draft-invalid", invalid, admin.cookie(), body, mapper);
        }
    }

    // 按字段表验证格式、类型、码点长度、Unicode 空白、数组数量与枚举边界。
    @Test
    void validatesAllProvidedValuesWithoutImplicitConversions() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String[][] cases = {
                    {"\"name\":null", "name", "REQUIRED"}, {"\"name\":\"\\u0085\\u00a0\"", "name", "REQUIRED"},
                    {"\"name\":1", "name", "INVALID_TYPE"}, {"\"name\":\"" + "名".repeat(129) + "\"", "name", "OUT_OF_RANGE"},
                    {"\"description\":false", "description", "INVALID_TYPE"}, {"\"description\":\"" + "x".repeat(4097) + "\"", "description", "OUT_OF_RANGE"},
                    {"\"description\":\"\\u0000\"", "description", "INVALID_FORMAT"}, {"\"description\":\"\\ud800\"", "description", "INVALID_FORMAT"},
                    {"\"method\":\"TRACE\"", "method", "INVALID_FORMAT"}, {"\"upstreamAuth\":\"Bearer\"", "upstreamAuth", "INVALID_FORMAT"},
                    {"\"timeoutSeconds\":\"30\"", "timeoutSeconds", "INVALID_TYPE"}, {"\"timeoutSeconds\":1e1", "timeoutSeconds", "INVALID_TYPE"},
                    {"\"timeoutSeconds\":1.0", "timeoutSeconds", "INVALID_TYPE"}, {"\"timeoutSeconds\":0", "timeoutSeconds", "OUT_OF_RANGE"},
                    {"\"timeoutSeconds\":121", "timeoutSeconds", "OUT_OF_RANGE"}, {"\"timeoutSeconds\":999999999999", "timeoutSeconds", "OUT_OF_RANGE"},
                    {"\"inputFields\":[null]", "inputFields[0]", "INVALID_TYPE"}, {"\"inputFields\":{}", "inputFields", "INVALID_TYPE"},
                    {"\"inputFields\":[" + "{},".repeat(100) + "{}]", "inputFields", "OUT_OF_RANGE"},
                    {"\"inputFields\":[{\"location\":\"HEADER\",\"type\":\"INT\",\"name\":\"\"}]", "inputFields[0].location", "INVALID_FORMAT"},
                    {"\"requestExample\":\"\"", "requestExample", "INVALID_FORMAT"}, {"\"requestExample\":\"{\\\"x\\\":1,\\\"x\\\":2}\"", "requestExample", "INVALID_FORMAT"},
                    {"\"responseExample\":\"true false\"", "responseExample", "INVALID_FORMAT"},
                    {"\"id\":\"00000000-0000-1000-8000-000000000000\"", "id", "INVALID_FORMAT"}
            };
            for (String[] entry : cases) {
                String id = UUID.randomUUID().toString();
                String base = "{\"id\":\"" + id + "\",\"name\":\"有效名称\"";
                if (entry[0].startsWith("\"name\"")) base = "{\"id\":\"" + id + "\"";
                if (entry[0].startsWith("\"id\"")) base = "{\"name\":\"有效名称\"";
                var invalid = admin.write(PATH, "POST", base + "," + entry[0] + "}");
                assertProblem(invalid, 400, "VALIDATION_FAILED");
                assertThat(mapper.readTree(invalid.body()).path("errors").toString()).as(entry[0]).contains("\"field\":\"" + entry[1] + "\"", "\"code\":\"" + entry[2] + "\"");
                assertProblem(admin.get(PATH + "/" + id), 404, "DRAFT_NOT_FOUND");
            }
            assertProblem(admin.write(PATH, "POST", "{}"), 400, "VALIDATION_FAILED");
            String unicode = "😀".repeat(128);
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + UUID.randomUUID() + "\",\"name\":\"" + unicode + "\"}").statusCode()).isEqualTo(201);
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + UUID.randomUUID() + "\",\"name\":\"\\ufeff\"}").statusCode()).isEqualTo(201);
        }
    }

    // 原点与固定路径只做 URI 校验，包括本机、内网和元数据地址。
    @Test
    void validatesUriSyntaxWithoutResolvingOrCallingUpstream() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var upstream = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            exchange.close();
        });
        upstream.start();
        try (var admin = new Browser(); var probe = HttpClient.newHttpClient()) {
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            assertThat(probe.send(HttpRequest.newBuilder(URI.create(origin)).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            assertThat(calls.get()).isEqualTo(1);
            calls.set(0);
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"上游不调用\",\"upstreamBaseUrl\":\"" + origin + "\",\"upstreamPath\":\"/stock\"}").statusCode()).isEqualTo(201);
            assertThat(admin.get(PATH + "/" + id).statusCode()).isEqualTo(200);
            assertThat(admin.get(PATH + "/" + id + "/edit").statusCode()).isEqualTo(200);
            assertThat(admin.write(PATH + "/" + id, "PUT", "{\"revision\":0,\"name\":\"修改不调用\",\"upstreamBaseUrl\":\"" + origin
                    + "\",\"upstreamPath\":\"/stock\"}").statusCode()).isEqualTo(200);
            assertThat(admin.get(PATH + "/" + id + "/edit").statusCode()).isEqualTo(200);
            String publicationPath = PATH + "/" + id + "/publication";
            assertProblem(admin.write(publicationPath, "POST", "{\"revision\":1}"), 422, "DRAFT_NOT_PUBLISHABLE");
            assertThat(admin.write(PATH + "/" + id, "PUT", completeContent().put("upstreamBaseUrl", origin).put("revision", 1).toString()).statusCode()).isEqualTo(200);
            assertThat(admin.write(publicationPath, "POST", "{\"revision\":2}").statusCode()).isEqualTo(200);
            assertThat(admin.write(publicationPath, "POST", "{\"revision\":0}").statusCode()).isEqualTo(200);
            assertThat(admin.get(publicationPath).statusCode()).isEqualTo(200);
            for (String base : java.util.List.of("https://example.invalid/", "http://10.0.0.1:1", "http://169.254.169.254", "http://[::1]:65535")) {
                String originId = UUID.randomUUID().toString();
                assertThat(admin.write(PATH, "POST", completeContent().put("id", originId).put("upstreamBaseUrl", base).toString()).statusCode()).as(base).isEqualTo(201);
                assertThat(admin.write(PATH + "/" + originId + "/publication", "POST", "{\"revision\":0}").statusCode()).as(base).isEqualTo(200);
            }
            for (String base : java.util.List.of("", "http://user:pass@example.com", "http://host/path", "http://host?x=1", "http://host#x", "ftp://host", "http://host:0", "http://host:65536", "http://host:", "http://host:abc", "http:///")) {
                assertProblem(admin.write(PATH, "POST", "{\"id\":\"" + UUID.randomUUID() + "\",\"name\":\"原点\",\"upstreamBaseUrl\":\"" + base + "\"}"), 400, "VALIDATION_FAILED");
            }
            for (String path : java.util.List.of("", "relative", "//host/path", "/a b", "/a?b", "/a#b", "/x{id}", "/{id}.json", "/{{id}}", "/{}", "/{id", "/bad%2", "/bad%GG")) {
                assertProblem(admin.write(PATH, "POST", "{\"id\":\"" + UUID.randomUUID() + "\",\"name\":\"路径\",\"upstreamPath\":\"" + path + "\"}"), 400, "VALIDATION_FAILED");
            }
            assertThat(admin.get("/api/invoke/" + id).statusCode()).isGreaterThanOrEqualTo(400);
            assertThat(admin.get("/api/apis/" + id + "/invoke").statusCode()).isGreaterThanOrEqualTo(400);
            assertThat(calls.get()).isZero();
        } finally {
            upstream.stop(0);
        }
    }

    // 实际 UTF-8 字节数、严格 JSON 和容器深度均在字段校验前检查。
    @Test
    void enforcesStrictJsonBytesDepthAndMediaTypes() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String token = admin.csrf();
            for (String body : java.util.List.of("", "[]", "null", "{} {}", "{\"x\":{\"a\":1,\"a\":2}}", "{\"name\":\"a\",\"name\":\"b\"}", "{\"x\":NaN}", "{\"x\":01}", "/*x*/{}", "[".repeat(65) + "0" + "]".repeat(65))) {
                assertProblem(admin.send(admin.json(PATH, "POST", body, token)), 400, "INVALID_REQUEST");
            }
            for (String media : java.util.List.of("text/plain", "application/json;charset=ISO-8859-1", "application/json;charset=UTF-16", "application/invalid")) {
                assertProblem(admin.send(admin.request(PATH).header("Content-Type", media).header("X-CSRF-TOKEN", token).POST(HttpRequest.BodyPublishers.ofString("{}"))), 415, "UNSUPPORTED_MEDIA_TYPE");
            }
            assertProblem(admin.send(admin.request(PATH).header("Content-Type", "application/json").header("X-CSRF-TOKEN", token)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[]{(byte) 0xff}))), 400, "INVALID_REQUEST");
            String id = UUID.randomUUID().toString();
            String base = "{\"id\":\"" + id + "\",\"name\":\"字节边界\"}";
            int remaining = 256 * 1024 - base.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            String exact = base + " ".repeat(remaining);
            assertThat(admin.write(PATH, "POST", exact).statusCode()).isEqualTo(201);
            assertProblem(admin.write(PATH, "POST", exact + " "), 413, "DRAFT_BODY_TOO_LARGE");
            String example = "[".repeat(64) + "0" + "]".repeat(64);
            var accepted = mapper.createObjectNode().put("id", UUID.randomUUID().toString()).put("name", "深度").put("requestExample", example);
            assertThat(admin.write(PATH, "POST", accepted.toString()).statusCode()).isEqualTo(201);
            accepted.put("id", UUID.randomUUID().toString()).put("requestExample", "[" + example + "]");
            assertProblem(admin.write(PATH, "POST", accepted.toString()), 400, "VALIDATION_FAILED");
            for (String path : java.util.List.of(PATH + "?x=1", PATH + "?after=", PATH + "?after=bad", PATH + "?after=" + id + "&after=" + id,
                    PATH + "/BAD", PATH + "/" + id + "?after=" + id)) assertProblem(admin.get(path), 400, "INVALID_REQUEST");
            assertProblem(admin.write(PATH + "?after=" + id, "POST", base), 400, "INVALID_REQUEST");
        }
    }

    // 51 条记录的游标分页不重不漏，详情不依赖是否出现在首页。
    @Test
    void paginatesByUuidWithoutReadingConfigurations() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            jdbc.update("DELETE FROM api_draft");
            assertThat(mapper.readTree(admin.get(PATH).body())).isEqualTo(mapper.readTree("{\"items\":[],\"nextAfter\":null}"));
            var ids = new java.util.TreeSet<String>();
            for (int index = 0; index < 51; index++) {
                String id = UUID.randomUUID().toString();
                ids.add(id);
                assertThat(admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"同名\"}").statusCode()).isEqualTo(201);
            }
            JsonNode page = mapper.readTree(admin.get(PATH).body());
            assertThat(page.path("items").size()).isEqualTo(50);
            var seen = new java.util.ArrayList<>(page.path("items").valueStream().map(item -> item.path("id").asText()).toList());
            assertThat(page.path("nextAfter").asText()).isEqualTo(seen.getLast());
            JsonNode last = mapper.readTree(admin.get(PATH + "?after=" + page.path("nextAfter").asText()).body());
            assertThat(last.path("items").size()).isEqualTo(1);
            assertThat(last.path("nextAfter").isNull()).isTrue();
            seen.addAll(last.path("items").valueStream().map(item -> item.path("id").asText()).toList());
            assertThat(seen).containsExactlyElementsOf(ids);
            assertThat(admin.get(PATH + "/" + ids.last()).statusCode()).isEqualTo(200);
        }
    }

    // 会话与角色拒绝优先于草稿字段解析，普通用户不能探测编号。
    @Test
    void enforcesAnonymousOrdinaryRestrictedAndRevokedIdentities() throws Exception {
        try (var admin = new Browser(); var anonymous = new Browser(); var ordinary = new Browser(); var restricted = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            assertProblem(anonymous.get(PATH), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(anonymous.get(PATH + "/" + id), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(anonymous.write(PATH, "POST", "{}"), 401, "AUTHENTICATION_REQUIRED");
            String username = "draft-" + UUID.randomUUID();
            long user = createUser(admin, username);
            ordinary.login(username);
            assertProblem(ordinary.get(PATH), 403, "ADMIN_REQUIRED");
            assertProblem(ordinary.get(PATH + "/" + id), 403, "ADMIN_REQUIRED");
            assertProblem(ordinary.write(PATH, "POST", "{}"), 403, "ADMIN_REQUIRED");
            assertProblem(ordinary.send(ordinary.json(PATH, "POST", "{}", "invalid")), 403, "CSRF_TOKEN_INVALID");
            jdbc.update("UPDATE platform_user SET role = 'ADMIN', must_change_password = true WHERE id = ?", user);
            restricted.login(username);
            assertProblem(restricted.get(PATH), 403, "PASSWORD_CHANGE_REQUIRED");
            assertProblem(restricted.get(PATH + "/" + id), 403, "PASSWORD_CHANGE_REQUIRED");
            assertProblem(restricted.write(PATH, "POST", "{}"), 403, "PASSWORD_CHANGE_REQUIRED");
            for (String change : java.util.List.of("enabled = false", "role = 'USER'", "must_change_password = true", "auth_version = auth_version + 1")) {
                jdbc.update("UPDATE platform_user SET enabled = true, role = 'ADMIN', must_change_password = false WHERE id = ?", user);
                try (var stale = new Browser()) {
                    stale.login(username);
                    String token = stale.csrf();
                    jdbc.update("UPDATE platform_user SET " + change
                            + (change.startsWith("auth_version") ? "" : ", auth_version = auth_version + 1") + " WHERE id = ?", user);
                    assertProblem(stale.get(PATH), 401, "AUTHENTICATION_REQUIRED");
                    assertProblem(stale.get(PATH + "/" + id), 401, "AUTHENTICATION_REQUIRED");
                    assertProblem(stale.send(stale.json(PATH, "POST", "{}", token)), 401, "AUTHENTICATION_REQUIRED");
                }
            }
        }
    }

    // 两名正常管理员共享已保存草稿，过期会话拒绝全部入口。
    @Test
    void sharesDraftsAmongAdministratorsAndRejectsExpiredSession() throws Exception {
        try (var admin = new Browser(); var second = new Browser()) {
            JsonNode identity = mapper.readTree(admin.login("admin").body());
            long user = createUser(admin, "draft-admin-" + UUID.randomUUID());
            jdbc.update("UPDATE platform_user SET role = 'ADMIN' WHERE id = ?", user);
            second.login(jdbc.queryForObject("SELECT username FROM platform_user WHERE id = ?", String.class, user));
            String id = UUID.randomUUID().toString();
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"共享\"}").statusCode()).isEqualTo(201);
            assertThat(second.get(PATH + "/" + id).statusCode()).isEqualTo(200);
            assertThat(second.get(PATH).body()).contains(id);
            String token = admin.csrf();
            clock.setInstant(java.time.Instant.parse(identity.path("expiresAt").asText()));
            assertProblem(admin.get(PATH), 401, "SESSION_EXPIRED");
            assertProblem(admin.get(PATH + "/" + id), 401, "SESSION_EXPIRED");
            assertProblem(admin.send(admin.json(PATH, "POST", "{}", token)), 401, "SESSION_EXPIRED");
        }
    }

    // 开启、锁内读取及插入故障确认未保存，提交确认丢失只可按编号核对。
    @ParameterizedTest
    @ValueSource(strings = {"begin", "locked-read", "draft-write", "commit"})
    void distinguishesConfirmedRollbackAndUnknownCommit(String fault) throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            String body = "{\"id\":\"" + id + "\",\"name\":\"事务结果\"}";
            var response = admin.send(admin.json(PATH, "POST", body, admin.csrf()).header(AccountStatusTestFaults.HEADER, fault));
            assertProblem(response, 503, fault.equals("commit") ? "DRAFT_CREATE_OUTCOME_UNKNOWN" : "DRAFT_CREATE_FAILED");
            assertThat(admin.get(PATH + "/" + id).statusCode()).isEqualTo(fault.equals("commit") ? 200 : 404);
            if (fault.equals("commit")) AuthDocumentation.documentDraft("draft-outcome-unknown", response, admin.cookie(), body, mapper);
        }
    }

    // 查询失败与不存在不同，解除单次故障后仍读到同一条记录。
    @Test
    void reportsListAndDetailReadFailuresWithoutLosingData() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            assertThat(admin.write(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"读取恢复\"}").statusCode()).isEqualTo(201);
            assertProblem(admin.send(admin.request(PATH).header(AccountStatusTestFaults.HEADER, "draft-list-read").GET()), 503, "DRAFT_READ_FAILED");
            assertProblem(admin.send(admin.request(PATH + "/" + id).header(AccountStatusTestFaults.HEADER, "draft-detail-read").GET()), 503, "DRAFT_READ_FAILED");
            assertThat(admin.get(PATH).body()).contains(id);
            assertThat(admin.get(PATH + "/" + id).statusCode()).isEqualTo(200);
        }
    }

    // 过滤器通过后先失权或到期，锁内复核仍禁止插入。
    @ParameterizedTest
    @ValueSource(strings = {"role", "enabled", "reset-password", "expiry"})
    void rechecksAuthorityInsideTheCreatingTransaction(String change) throws Exception {
        try (var control = new Browser(); var actor = new Browser(); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            control.login("admin");
            String name = "draft-actor-" + UUID.randomUUID();
            long user = createUser(control, name);
            jdbc.update("UPDATE platform_user SET role = 'ADMIN' WHERE id = ?", user);
            JsonNode identity = mapper.readTree(actor.login(name).body());
            String id = UUID.randomUUID().toString();
            var request = actor.json(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"过时权限\"}", actor.csrf())
                    .header(AccountStatusTestFaults.HEADER, "before-management");
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var pending = executor.submit(() -> actor.send(request));
            try {
                gate.awaitReached();
                if (change.equals("expiry")) clock.setInstant(java.time.Instant.parse(identity.path("expiresAt").asText()));
                else {
                    String body = switch (change) {
                        case "role" -> "{\"role\":\"USER\"}";
                        case "enabled" -> "{\"enabled\":false}";
                        default -> "{\"temporaryPassword\":\"draft-temporary-password\"}";
                    };
                    assertThat(control.write("/api/admin/users/" + user + "/" + change, change.equals("reset-password") ? "POST" : "PUT", body).statusCode())
                            .isEqualTo(change.equals("reset-password") ? 204 : 200);
                }
            } finally {
                gate.resume.countDown();
            }
            assertProblem(pending.get(15, java.util.concurrent.TimeUnit.SECONDS), 401, change.equals("expiry") ? "SESSION_EXPIRED" : "AUTHENTICATION_REQUIRED");
            clock.setInstant(AuthApiTests.TEST_NOW);
            assertProblem(control.get(PATH + "/" + id), 404, "DRAFT_NOT_FOUND");
        }
    }

    // 未提交时读取可为 404，提交后按同一编号重读可见。
    @Test
    void readBeforeCommitMayMissThenFindsCommittedDraft() throws Exception {
        try (var admin = new Browser(); var reader = new Browser(); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            admin.login("admin");
            reader.login("admin");
            String id = UUID.randomUUID().toString();
            var request = admin.json(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"提交交错\"}", admin.csrf())
                    .header(AccountStatusTestFaults.HEADER, "draft-before-commit");
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            var pending = executor.submit(() -> admin.send(request));
            try {
                gate.awaitReached();
                assertProblem(reader.get(PATH + "/" + id), 404, "DRAFT_NOT_FOUND");
            } finally {
                gate.resume.countDown();
            }
            assertThat(pending.get(15, java.util.concurrent.TimeUnit.SECONDS).statusCode()).isEqualTo(201);
            assertThat(reader.get(PATH + "/" + id).statusCode()).isEqualTo(200);
        }
    }

    // 同编号并发只插入一份，失败请求不得覆盖获胜内容。
    @Test
    void concurrentSameIdCreatesExactlyOneRecord() throws Exception {
        try (var first = new Browser(); var second = new Browser(); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            first.login("admin");
            second.login("admin");
            String id = UUID.randomUUID().toString();
            var firstRequest = first.json(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"first\"}", first.csrf());
            var secondRequest = second.json(PATH, "POST", "{\"id\":\"" + id + "\",\"name\":\"second\"}", second.csrf());
            var one = executor.submit(() -> first.send(firstRequest));
            var two = executor.submit(() -> second.send(secondRequest));
            var firstResult = one.get(15, java.util.concurrent.TimeUnit.SECONDS);
            var secondResult = two.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(java.util.List.of(firstResult.statusCode(), secondResult.statusCode())).containsExactlyInAnyOrder(201, 409);
            assertThat(mapper.readTree(first.get(PATH + "/" + id).body()).path("name").asText())
                    .isEqualTo(firstResult.statusCode() == 201 ? "first" : "second");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft WHERE id = ?", Long.class, UUID.fromString(id))).isEqualTo(1L);
        }
    }

    // 客户端在实际提交后断开，按原编号仍只读到一份记录。
    @Test
    void lostResponseCanBeReconciledByTheOriginalId() throws Exception {
        try (var admin = new Browser(); var socket = new java.net.Socket("localhost", port)) {
            admin.login("admin");
            String id = UUID.randomUUID().toString();
            String body = "{\"id\":\"" + id + "\",\"name\":\"response lost\"}";
            String token = admin.csrf();
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            String request = "POST " + PATH + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + body.length() + "\r\nCookie: SESSION=" + admin.cookie()
                    + "\r\nX-CSRF-TOKEN: " + token + "\r\n" + AccountStatusTestFaults.HEADER + ": response-lost\r\nConnection: close\r\n\r\n" + body;
            socket.getOutputStream().write(request.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            try {
                gate.awaitReached();
                socket.close();
            } finally {
                gate.resume.countDown();
            }
            assertThat(admin.get(PATH + "/" + id).statusCode()).isEqualTo(200);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_draft WHERE id = ?", Long.class, UUID.fromString(id))).isEqualTo(1L);
        }
    }

    // 用真实开户接口准备权限测试的账号。
    long createUser(Browser admin, String username) throws Exception {
        var created = admin.write("/api/admin/users", "POST", "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        return Long.parseLong(mapper.readTree(created.body()).path("id").asText());
    }

    // 错误码与请求编号保持公共错误结构。
    void assertProblem(HttpResponse<String> response, int status, String code) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(mapper.readTree(response.body()).path("code").asText()).isEqualTo(code);
        assertThat(mapper.readTree(response.body()).path("request_id").asText())
                .isEqualTo(response.headers().firstValue("X-Request-ID").orElseThrow());
    }

    class Browser implements AutoCloseable {
        final HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();

        // 使用随机端口构造本次测试的请求。
        HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        }

        // 读请求不依赖 CSRF。
        HttpResponse<String> get(String path) throws Exception {
            return send(request(path).GET());
        }

        // 获取当前会话的写令牌。
        String csrf() throws Exception {
            var response = get("/api/auth/csrf");
            assertThat(response.statusCode()).isEqualTo(200);
            return mapper.readTree(response.body()).path("token").asText();
        }

        // 登录经过真实安全过滤器。
        HttpResponse<String> login(String username) throws Exception {
            return send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(
                            "username=" + username + "&password=" + PASSWORD)));
        }

        // 为管理写入准备正确的令牌。
        HttpResponse<String> write(String path, String method, String body) throws Exception {
            return send(json(path, method, body, csrf()));
        }

        // 显式令牌便于固定并发交错。
        HttpRequest.Builder json(String path, String method, String body, String token) {
            return request(path).header("Content-Type", "application/json").header("X-CSRF-TOKEN", token)
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        }

        // 返回原始 HTTP 回执用于契约与文档断言。
        HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        // 读取会话 Cookie，供断连请求和文档生成使用；文档输出前会脱敏。
        String cookie() {
            return ((CookieManager) client.cookieHandler().orElseThrow()).getCookieStore().getCookies().stream()
                    .filter(cookie -> cookie.getName().equals("SESSION")).findFirst().orElseThrow().getValue();
        }

        // 释放每个独立客户端。
        @Override
        public void close() {
            client.close();
        }
    }
}
