package platform.identity;

import com.sun.net.httpserver.HttpServer;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

// 通过独立普通用户会话、真实 HTTP 和 PostgreSQL 验证目录阅读契约。
@Testcontainers
@Import(AccountStatusTestFaults.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"identity.session.secure-cookie=false", "api.publication.republish-enabled=true"})
class ApiCatalogApiTests {
    private static final String PASSWORD = "api-catalog-test-password";
    private static final String DRAFTS_PATH = "/api/admin/api-drafts";
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired AuthApiTests.MutableClock clock;

    // 使用本类独立测试库及初始化管理员，不接触本地服务数据。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("bootstrap.admin.username", () -> "admin");
        registry.add("bootstrap.admin.password", () -> PASSWORD);
    }

    // 每例清理独立数据库内的配置并复位时钟，避免分页与到期状态互相影响。
    @BeforeEach
    void resetCatalog() {
        clock.setInstant(AuthApiTests.TEST_NOW);
        jdbc.execute("TRUNCATE api_invocation_record, api_working_draft, platform_api, api_config_version, api_draft");
    }

    // 普通用户从目录打开已发布文档，刷新后仍读取同一版本及原始示例。
    @Test
    void ordinaryUserReadsPublishedCatalogAndSameDetailAfterRefresh() throws Exception {
        try (var admin = new Browser(); var ordinary = new Browser()) {
            var adminLogin = admin.login("admin");
            assertJsonResponse(adminLogin, 200);
            String adminId = mapper.readTree(adminLogin.body()).path("user").path("id").asText();
            assertThat(adminId).isNotBlank();

            String username = "catalog-reader-" + UUID.randomUUID();
            var account = mapper.createObjectNode().put("username", username).put("password", PASSWORD);
            var created = admin.write("/api/admin/users", "POST", account.toString());
            assertJsonResponse(created, 201);
            JsonNode user = mapper.readTree(created.body());
            assertThat(user.path("id").asText()).isNotBlank().isNotEqualTo(adminId);
            assertThat(user.path("role").asText()).isEqualTo("USER");

            String draftId = UUID.randomUUID().toString();
            String requestExample = " {\n  \"sku\": \"A001\", \"includeEmpty\": false\n} ";
            String responseExample = " {\n  \"count\": 9007199254740993,\n  \"warehouse\": \"A\"\n} ";
            var draft = mapper.createObjectNode().put("id", draftId)
                    .put("name", "库存查询").put("description", "按商品查询库存")
                    .put("method", "GET").put("upstreamBaseUrl", "http://127.0.0.1:18082")
                    .put("upstreamPath", "/catalog-private-upstream-stock").put("upstreamAuth", "NONE")
                    .put("timeoutSeconds", 5).put("requestExample", requestExample)
                    .put("responseExample", responseExample);
            draft.set("inputFields", mapper.readTree("""
                    [{"location":"QUERY","name":"sku","type":"STRING","required":true},
                     {"location":"QUERY","name":"includeEmpty","type":"BOOLEAN","required":false}]
                    """));
            var saved = admin.write(DRAFTS_PATH, "POST", draft.toString());
            assertJsonResponse(saved, 201);
            var published = admin.write(DRAFTS_PATH + "/" + draftId + "/publication", "POST", "{\"revision\":0}");
            assertJsonResponse(published, 200);
            JsonNode version = mapper.readTree(published.body());
            String apiId = version.path("apiId").asText();
            assertThat(apiId).matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
                    .isNotEqualTo(draftId);
            assertThat(version.path("versionNumber")).isEqualTo(mapper.readTree("1"));

            var userLogin = ordinary.login(username);
            assertJsonResponse(userLogin, 200);
            JsonNode loginIdentity = mapper.readTree(userLogin.body());
            assertThat(loginIdentity.path("user")).isEqualTo(user);
            assertThat(loginIdentity.path("user").path("role").asText()).isEqualTo("USER");
            assertThat(loginIdentity.path("mustChangePassword")).isEqualTo(mapper.readTree("false"));
            var identity = ordinary.get("/api/auth/me");
            assertJsonResponse(identity, 200);
            JsonNode currentIdentity = mapper.readTree(identity.body());
            assertThat(currentIdentity.path("user")).isEqualTo(user);
            assertThat(currentIdentity.path("mustChangePassword")).isEqualTo(mapper.readTree("false"));
            var forbidden = ordinary.get(DRAFTS_PATH + "/" + draftId);
            assertJsonResponse(forbidden, 403);
            assertThat(mapper.readTree(forbidden.body()).path("code").asText()).isEqualTo("ADMIN_REQUIRED");
            assertThat(mapper.readTree(forbidden.body()).path("request_id").asText())
                    .isEqualTo(forbidden.headers().firstValue("X-Request-ID").orElseThrow());

            var expectedList = mapper.createObjectNode();
            expectedList.putArray("items").addObject().put("apiId", apiId).put("name", "库存查询");
            expectedList.putNull("nextAfter");
            var catalog = ordinary.get("/api/catalog");
            assertJsonResponse(catalog, 200);
            assertThat(mapper.readTree(catalog.body())).isEqualTo(expectedList);

            var expectedDetail = mapper.createObjectNode().put("apiId", apiId).put("versionNumber", 1).put("invocationPath", "/api/invoke/" + apiId)
                    .put("name", "库存查询").put("description", "按商品查询库存").put("method", "GET")
                    .put("requestExample", requestExample).put("responseExample", responseExample);
            expectedDetail.set("inputFields", mapper.readTree("""
                    [{"location":"QUERY","name":"sku","type":"STRING","required":true},
                     {"location":"QUERY","name":"includeEmpty","type":"BOOLEAN","required":false}]
                    """));
            var detail = ordinary.get("/api/catalog/" + apiId);
            assertJsonResponse(detail, 200);
            assertThat(mapper.readTree(detail.body())).isEqualTo(expectedDetail);
            var refreshed = ordinary.get("/api/catalog/" + apiId);
            assertJsonResponse(refreshed, 200);
            assertThat(mapper.readTree(refreshed.body())).isEqualTo(expectedDetail);
        }
    }

    // 空目录不包含任何未发布来源，按来源编号和不存在编号均返回同一公开错误。
    @Test
    void emptyCatalogHidesIncompleteCompleteAndRejectedDrafts() throws Exception {
        try (var admin = new Browser(); var ordinary = new Browser()) {
            assertJsonResponse(admin.login("admin"), 200);
            loginReader(admin, ordinary);
            var incomplete = mapper.createObjectNode().put("id", UUID.randomUUID().toString()).put("name", "仅名称");
            var complete = completeDraft("完整未发布", "http://127.0.0.1:18082");
            for (var draft : List.of(incomplete, complete)) {
                assertJsonResponse(admin.write(DRAFTS_PATH, "POST", draft.toString()), 201);
            }
            assertProblem(admin.write(DRAFTS_PATH + "/" + incomplete.path("id").asText() + "/publication", "POST", "{\"revision\":0}"),
                    422, "DRAFT_NOT_PUBLISHABLE");
            var empty = ordinary.get("/api/catalog");
            assertJsonResponse(empty, 200);
            assertThat(mapper.readTree(empty.body())).isEqualTo(mapper.readTree("{\"items\":[],\"nextAfter\":null}"));
            AuthDocumentation.documentCatalog("catalog-empty", empty, ordinary.cookie(), mapper);
            for (String apiId : List.of(incomplete.path("id").asText(), complete.path("id").asText(), UUID.randomUUID().toString())) {
                var missing = ordinary.get("/api/catalog/" + apiId);
                assertProblem(missing, 404, "CATALOG_API_NOT_FOUND");
                assertThat(mapper.readTree(missing.body()).path("message").asText()).isEqualTo("本次未查到此 API。");
            }
            var missing = ordinary.get("/api/catalog/" + UUID.randomUUID());
            assertProblem(missing, 404, "CATALOG_API_NOT_FOUND");
            AuthDocumentation.documentCatalog("catalog-not-found", missing, ordinary.cookie(), mapper);
        }
    }

    // 真实插入后仍不泄露未提交文档，提交后同一编号可读，回滚后仍不存在。
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void catalogPublicationVisibilityFollowsCommitOrRollback(boolean commit) throws Exception {
        try (var admin = new Browser(); var ordinary = new Browser();
             var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            assertJsonResponse(admin.login("admin"), 200);
            loginReader(admin, ordinary);
            var identity = ordinary.get("/api/auth/me");
            assertJsonResponse(identity, 200);
            assertThat(mapper.readTree(identity.body()).path("user").path("role").asText()).isEqualTo("USER");
            var draft = completeDraft("发布可见性", "http://127.0.0.1:18082")
                    .put("description", "事务提交后可读").put("requestExample", " {\"sku\":\"A001\"} ")
                    .put("responseExample", " {\"available\":true} ");
            assertJsonResponse(admin.write(DRAFTS_PATH, "POST", draft.toString()), 201);
            var request = admin.request(DRAFTS_PATH + "/" + draft.path("id").asText() + "/publication")
                    .header("Content-Type", "application/json").header("X-CSRF-TOKEN", admin.csrf())
                    .header(AccountStatusTestFaults.HEADER, commit
                            ? "draft-publish-after-write-paused" : "draft-publish-after-write-paused-fail")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"revision\":0}"));
            var gate = new AccountStatusTestFaults.Gate();
            AccountStatusTestFaults.gate = gate;
            try {
                var pending = executor.submit(() -> admin.send(request));
                String apiId;
                try {
                    gate.awaitReached();
                    assertThat(gate.publicationApiId).isNotNull();
                    apiId = gate.publicationApiId.toString();
                    assertThat(apiId).isNotEqualTo(draft.path("id").asText());
                    var beforeCommit = ordinary.get("/api/catalog");
                    assertJsonResponse(beforeCommit, 200);
                    assertThat(mapper.readTree(beforeCommit.body()))
                            .isEqualTo(mapper.readTree("{\"items\":[],\"nextAfter\":null}"));
                    assertProblem(ordinary.get("/api/catalog/" + apiId), 404, "CATALOG_API_NOT_FOUND");
                    assertThat(gate.resume.getCount()).isEqualTo(1);
                    assertThat(pending.isDone()).isFalse();
                } finally {
                    gate.resume.countDown();
                }
                var published = pending.get(15, java.util.concurrent.TimeUnit.SECONDS);
                var catalog = ordinary.get("/api/catalog");
                assertJsonResponse(catalog, 200);
                if (commit) {
                    assertJsonResponse(published, 200);
                    JsonNode version = mapper.readTree(published.body());
                    assertThat(version.path("apiId").asText()).isEqualTo(apiId);
                    assertThat(version.path("versionNumber")).isEqualTo(mapper.readTree("1"));
                    var expectedList = mapper.createObjectNode();
                    expectedList.putArray("items").addObject().put("apiId", apiId).put("name", "发布可见性");
                    expectedList.putNull("nextAfter");
                    assertThat(mapper.readTree(catalog.body())).isEqualTo(expectedList);
                    var detail = ordinary.get("/api/catalog/" + apiId);
                    assertJsonResponse(detail, 200);
                    assertThat(mapper.readTree(detail.body())).isEqualTo(expectedEmptyDetail(apiId, "发布可见性")
                            .put("description", "事务提交后可读").put("requestExample", " {\"sku\":\"A001\"} ")
                            .put("responseExample", " {\"available\":true} "));
                } else {
                    assertProblem(published, 503, "DRAFT_PUBLISH_FAILED");
                    assertThat(mapper.readTree(catalog.body()))
                            .isEqualTo(mapper.readTree("{\"items\":[],\"nextAfter\":null}"));
                    assertProblem(ordinary.get("/api/catalog/" + apiId), 404, "CATALOG_API_NOT_FOUND");
                }
            } finally {
                gate.resume.countDown();
                AccountStatusTestFaults.gate = null;
            }
        }
    }

    // 同名版本按编号区分，重复发布不增条目，可选字段缺省与 JSON 标量原文分别保留。
    @Test
    void sameNamesStayDistinctAndOptionalExamplesRemainSourceText() throws Exception {
        try (var admin = new Browser(); var ordinary = new Browser(); var secondReader = new Browser()) {
            assertJsonResponse(admin.login("admin"), 200);
            loginReader(admin, ordinary);
            loginReader(admin, secondReader);
            var firstDraft = completeDraft("同名目录", "http://127.0.0.1:18082");
            var first = publish(admin, firstDraft);
            var secondDraft = completeDraft("同名目录", "http://127.0.0.1:18082")
                    .put("requestExample", "null").put("responseExample", " 9007199254740993 ");
            var second = publish(admin, secondDraft);
            var repeated = admin.write(DRAFTS_PATH + "/" + firstDraft.path("id").asText() + "/publication", "POST", "{\"revision\":0}");
            assertJsonResponse(repeated, 200);
            assertThat(mapper.readTree(repeated.body())).isEqualTo(first);
            var list = ordinary.get("/api/catalog");
            assertJsonResponse(list, 200);
            var expectedList = mapper.createObjectNode();
            var summaries = expectedList.putArray("items");
            for (String apiId : List.of(first.path("apiId").asText(), second.path("apiId").asText()).stream().sorted().toList()) {
                summaries.addObject().put("apiId", apiId).put("name", "同名目录");
            }
            expectedList.putNull("nextAfter");
            assertThat(mapper.readTree(list.body())).isEqualTo(expectedList);
            AuthDocumentation.documentCatalog("catalog-list", list, ordinary.cookie(), mapper);
            var expectedFirst = expectedEmptyDetail(first.path("apiId").asText(), "同名目录");
            var firstDetail = ordinary.get("/api/catalog/" + first.path("apiId").asText());
            assertJsonResponse(firstDetail, 200);
            assertThat(mapper.readTree(firstDetail.body())).isEqualTo(expectedFirst);
            var expectedSecond = expectedEmptyDetail(second.path("apiId").asText(), "同名目录")
                    .put("requestExample", "null").put("responseExample", " 9007199254740993 ");
            for (var reader : List.of(ordinary, secondReader)) {
                var detail = reader.get("/api/catalog/" + second.path("apiId").asText());
                assertJsonResponse(detail, 200);
                assertThat(mapper.readTree(detail.body())).isEqualTo(expectedSecond);
                if (reader == ordinary) AuthDocumentation.documentCatalog("catalog-detail", detail, reader.cookie(), mapper);
            }
            assertProblem(ordinary.get("/api/catalog/" + firstDraft.path("id").asText()), 404, "CATALOG_API_NOT_FOUND");
        }
    }

    // 真实发布的 51 个条目跨 V1、V2 和下架仍按 API 编号分页，历史版本不会产生重复条目。
    @Test
    void paginatesFiftyItemsWithoutDuplicatesOrOmissions() throws Exception {
        try (var admin = new Browser(); var ordinary = new Browser()) {
            assertJsonResponse(admin.login("admin"), 200);
            loginReader(admin, ordinary);
            var apiIds = new ArrayList<String>();
            for (int index = 0; index < 51; index++) {
                apiIds.add(publish(admin, completeDraft("分页条目", "http://127.0.0.1:18082")).path("apiId").asText());
            }
            apiIds.sort(String::compareTo);
            var first = ordinary.get("/api/catalog");
            assertJsonResponse(first, 200);
            JsonNode page = mapper.readTree(first.body());
            assertThat(page.path("items")).hasSize(50);
            var observed = new ArrayList<String>();
            for (var item : page.path("items")) observed.add(item.path("apiId").asText());
            assertThat(observed).containsExactlyElementsOf(apiIds.subList(0, 50));
            assertThat(page.path("nextAfter").asText()).isEqualTo(apiIds.get(49));
            var next = ordinary.get("/api/catalog?after=" + page.path("nextAfter").asText());
            assertJsonResponse(next, 200);
            JsonNode last = mapper.readTree(next.body());
            assertThat(last.path("items")).hasSize(1);
            assertThat(last.path("items").get(0).path("apiId").asText()).isEqualTo(apiIds.get(50));
            assertThat(last.has("nextAfter")).isTrue();
            assertThat(last.path("nextAfter").isNull()).isTrue();
            var exhausted = ordinary.get("/api/catalog?after=" + apiIds.get(50));
            assertJsonResponse(exhausted, 200);
            assertThat(mapper.readTree(exhausted.body())).isEqualTo(mapper.readTree("{\"items\":[],\"nextAfter\":null}"));
            var absentCursor = ordinary.get("/api/catalog?after=ffffffff-ffff-4fff-bfff-ffffffffffff");
            assertJsonResponse(absentCursor, 200);
            assertThat(mapper.readTree(absentCursor.body())).isEqualTo(mapper.readTree("{\"items\":[],\"nextAfter\":null}"));
            for (String apiId : List.of(apiIds.getFirst(), apiIds.getLast())) {
                String workId = UUID.randomUUID().toString();
                String collection = "/api/admin/apis/" + apiId + "/working-drafts";
                var created = admin.write(collection, "POST", mapper.createObjectNode().put("id", workId).put("baseVersionNumber", 1).toString());
                assertJsonResponse(created, 201);
                var content = ((ObjectNode) mapper.readTree(created.body()).path("configuration")).deepCopy().put("name", "分页第二版");
                var save = mapper.createObjectNode().put("revision", 0);
                save.set("configuration", content);
                assertJsonResponse(admin.write(collection + "/" + workId, "PUT", save.toString()), 200);
                var published = admin.write(collection + "/" + workId + "/publication", "POST", "{\"revision\":1}");
                assertJsonResponse(published, 200);
                assertThat(mapper.readTree(published.body()).path("versionNumber").intValue()).isEqualTo(2);
                var detail = ordinary.get("/api/catalog/" + apiId);
                assertJsonResponse(detail, 200);
                JsonNode current = mapper.readTree(detail.body());
                assertThat(current.path("versionNumber").intValue()).isEqualTo(2);
                assertThat(current.path("name").asText()).isEqualTo("分页第二版");
                assertThat(current.path("invocationPath").asText()).isEqualTo("/api/invoke/" + apiId);
            }
            var mixedFirst = ordinary.get("/api/catalog");
            assertJsonResponse(mixedFirst, 200);
            JsonNode mixedPage = mapper.readTree(mixedFirst.body());
            assertThat(mixedPage.path("items").valueStream().map(item -> item.path("apiId").asText()).toList())
                    .containsExactlyElementsOf(apiIds.subList(0, 50));
            assertThat(mixedPage.path("items").get(0).path("name").asText()).isEqualTo("分页第二版");
            assertThat(mixedPage.path("nextAfter").asText()).isEqualTo(apiIds.get(49));
            var mixedLast = ordinary.get("/api/catalog?after=" + mixedPage.path("nextAfter").asText());
            assertJsonResponse(mixedLast, 200);
            assertThat(mapper.readTree(mixedLast.body()).path("items")).hasSize(1);
            assertThat(mapper.readTree(mixedLast.body()).path("items").get(0).path("apiId").asText()).isEqualTo(apiIds.getLast());
            assertThat(mapper.readTree(mixedLast.body()).path("items").get(0).path("name").asText()).isEqualTo("分页第二版");
            assertThat(mapper.readTree(mixedLast.body()).path("nextAfter").isNull()).isTrue();
            assertJsonResponse(admin.write("/api/admin/apis/" + apiIds.getLast() + "/unpublish", "POST", ""), 200);
            var afterDown = ordinary.get("/api/catalog");
            assertJsonResponse(afterDown, 200);
            assertThat(mapper.readTree(afterDown.body()).path("items")).hasSize(50);
            assertThat(mapper.readTree(afterDown.body()).path("nextAfter").isNull()).isTrue();
            assertProblem(ordinary.get("/api/catalog/" + apiIds.getLast()), 404, "CATALOG_API_NOT_FOUND");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_api", Long.class)).isEqualTo(51L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(53L);
        }
    }

    // 已登录用户的路径和游标只接受小写规范 v4 UUID，拒绝多余或重复参数。
    @Test
    void rejectsMalformedIdsAndUnexpectedQueryParameters() throws Exception {
        try (var admin = new Browser(); var ordinary = new Browser()) {
            assertJsonResponse(admin.login("admin"), 200);
            loginReader(admin, ordinary);
            String valid = "abcdef12-1234-4123-8123-123456789abc";
            for (String invalid : List.of("", "broken", "1-1-4-8-1", valid.toUpperCase(),
                    "abcdef12-1234-1123-8123-123456789abc", "abcdef12-1234-4123-7123-123456789abc")) {
                assertProblem(ordinary.get("/api/catalog?after=" + invalid), 400, "INVALID_REQUEST");
                if (!invalid.isEmpty()) assertProblem(ordinary.get("/api/catalog/" + invalid), 400, "INVALID_REQUEST");
            }
            for (String path : List.of("/api/catalog?unknown=value", "/api/catalog?after=" + valid + "&after=" + valid,
                    "/api/catalog?after=" + valid + "&extra=value", "/api/catalog/" + valid + "?after=" + valid)) {
                assertProblem(ordinary.get(path), 400, "INVALID_REQUEST");
            }
            var invalid = ordinary.get("/api/catalog?after=broken");
            assertProblem(invalid, 400, "INVALID_REQUEST");
            AuthDocumentation.documentCatalog("catalog-invalid", invalid, ordinary.cookie(), mapper);
        }
    }

    // 两条读取路由先检查身份，畸形目标不会绕过撤权、待改密或固定期限。
    @ParameterizedTest
    @ValueSource(strings = {"anonymous", "restricted", "disabled", "role", "reset-password", "expiry"})
    void enforcesSessionRestrictionsBeforeParsingTargets(String state) throws Exception {
        try (var admin = new Browser()) {
            assertJsonResponse(admin.login("admin"), 200);
            String apiId = publish(admin, completeDraft("身份边界", "http://127.0.0.1:18082")).path("apiId").asText();
            for (String path : List.of("/api/catalog", "/api/catalog/" + apiId,
                    "/api/catalog?after=broken", "/api/catalog/not-a-uuid")) {
                clock.setInstant(AuthApiTests.TEST_NOW);
                try (var actor = new Browser()) {
                    if (!state.equals("anonymous")) {
                        var user = createReader(admin);
                        if (state.equals("restricted")) {
                            assertThat(admin.write("/api/admin/users/" + user.path("id").asText() + "/reset-password", "POST",
                                    "{\"temporaryPassword\":\"catalog-temporary-password\"}").statusCode()).isEqualTo(204);
                        }
                        var login = state.equals("restricted") ? actor.login(user.path("username").asText(), "catalog-temporary-password")
                                : actor.login(user.path("username").asText());
                        assertJsonResponse(login, 200);
                        String accountPath = "/api/admin/users/" + user.path("id").asText();
                        switch (state) {
                            case "disabled" -> assertJsonResponse(admin.write(accountPath + "/enabled", "PUT", "{\"enabled\":false}"), 200);
                            case "role" -> assertJsonResponse(admin.write(accountPath + "/role", "PUT", "{\"role\":\"ADMIN\"}"), 200);
                            case "reset-password" -> assertThat(admin.write(accountPath + "/reset-password", "POST",
                                    "{\"temporaryPassword\":\"catalog-temporary-password\"}").statusCode()).isEqualTo(204);
                            case "expiry" -> clock.setInstant(Instant.parse(mapper.readTree(login.body()).path("expiresAt").asText()));
                            default -> { }
                        }
                    }
                    String code = state.equals("restricted") ? "PASSWORD_CHANGE_REQUIRED"
                            : state.equals("expiry") ? "SESSION_EXPIRED" : "AUTHENTICATION_REQUIRED";
                    assertProblem(actor.get(path), state.equals("restricted") ? 403 : 401, code);
                } finally {
                    clock.setInstant(AuthApiTests.TEST_NOW);
                }
            }
        }
    }

    // 正常管理员同样能读取目录，HEAD 沿用 GET 的状态、鉴权和无正文行为。
    @Test
    void normalAdminAndHeadUseTheSameReadContract() throws Exception {
        try (var admin = new Browser(); var ordinary = new Browser(); var anonymous = new Browser()) {
            assertJsonResponse(admin.login("admin"), 200);
            loginReader(admin, ordinary);
            String apiId = publish(admin, completeDraft("HEAD 目录", "http://127.0.0.1:18082")).path("apiId").asText();
            for (String path : List.of("/api/catalog", "/api/catalog/" + apiId)) {
                var adminRead = admin.get(path);
                assertJsonResponse(adminRead, 200);
                var ordinaryRead = ordinary.get(path);
                assertJsonResponse(ordinaryRead, 200);
                assertThat(mapper.readTree(adminRead.body())).isEqualTo(mapper.readTree(ordinaryRead.body()));
                var head = ordinary.send(ordinary.request(path).method("HEAD", HttpRequest.BodyPublishers.noBody()));
                assertJsonResponse(head, 200);
                assertThat(head.body()).isEmpty();
                var denied = anonymous.send(anonymous.request(path).method("HEAD", HttpRequest.BodyPublishers.noBody()));
                assertJsonResponse(denied, 401);
                assertThat(denied.body()).isEmpty();
            }
            var missing = ordinary.send(ordinary.request("/api/catalog/" + UUID.randomUUID()).method("HEAD", HttpRequest.BodyPublishers.noBody()));
            assertJsonResponse(missing, 404);
            assertThat(missing.body()).isEmpty();
        }
    }

    // 只破坏独立测试库中的目录表，真实 SQL 故障不能被映射为空目录或未找到。
    @Test
    void actualStorageFailureReturnsUnavailableAndReadRecovers() throws Exception {
        try (var admin = new Browser(); var ordinary = new Browser()) {
            assertJsonResponse(admin.login("admin"), 200);
            loginReader(admin, ordinary);
            String apiId = publish(admin, completeDraft("故障后重读", "http://127.0.0.1:18082")).path("apiId").asText();
            jdbc.execute("ALTER TABLE api_config_version RENAME TO catalog_read_failure");
            try {
                var failed = ordinary.get("/api/catalog");
                assertProblem(failed, 503, "CATALOG_READ_FAILED");
                assertThat(mapper.readTree(failed.body()).path("message").asText()).isEqualTo("暂时无法读取 API 目录，请重试。");
                assertProblem(ordinary.get("/api/catalog/" + apiId), 503, "CATALOG_READ_FAILED");
                AuthDocumentation.documentCatalog("catalog-read-failed", failed, ordinary.cookie(), mapper);
            } finally {
                jdbc.execute("ALTER TABLE catalog_read_failure RENAME TO api_config_version");
            }
            assertJsonResponse(ordinary.get("/api/catalog"), 200);
            assertJsonResponse(ordinary.get("/api/catalog/" + apiId), 200);
        }
    }

    // 损坏字段 JSON、缺失布尔成员及无效枚举不能被默认为有效文档。
    @ParameterizedTest
    @ValueSource(strings = {"{", "null", "{}", "[null]", "[] true",
            "[{\"location\":\"QUERY\",\"name\":\"sku\",\"type\":\"STRING\"}]",
            "[{\"location\":\"QUERY\",\"name\":\"sku\",\"type\":\"STRING\",\"required\":null}]",
            "[{\"location\":\"QUERY\",\"name\":\"sku\",\"type\":\"STRING\",\"required\":\"false\"}]",
            "[{\"location\":\"BODY\",\"name\":\"sku\",\"type\":\"STRING\",\"required\":false}]",
            "[{\"location\":\"QUERY\",\"name\":\"sku\",\"type\":\"INVALID\",\"required\":false}]"})
    void corruptStoredFieldsReturnReadFailure(String corrupt) throws Exception {
        try (var admin = new Browser(); var ordinary = new Browser()) {
            assertJsonResponse(admin.login("admin"), 200);
            loginReader(admin, ordinary);
            String apiId = publish(admin, completeDraft("损坏字段", "http://127.0.0.1:18082")).path("apiId").asText();
            jdbc.update("UPDATE api_config_version SET input_fields_json=? WHERE api_id=?", corrupt, UUID.fromString(apiId));
            assertProblem(ordinary.get("/api/catalog/" + apiId), 503, "CATALOG_READ_FAILED");
            jdbc.update("UPDATE api_config_version SET input_fields_json='[]' WHERE api_id=?", UUID.fromString(apiId));
            var recovered = ordinary.get("/api/catalog/" + apiId);
            assertJsonResponse(recovered, 200);
            assertThat(mapper.readTree(recovered.body())).isEqualTo(expectedEmptyDetail(apiId, "损坏字段"));
        }
    }

    // 先证实上游计数器有效，再证明目录读取不联系在线或已离线的上游。
    @Test
    void readsNeverContactCountedUpstreamAndOfflineOriginStillWorks() throws Exception {
        var requests = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        upstream.start();
        String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
        try (var probe = HttpClient.newHttpClient(); var admin = new Browser(); var ordinary = new Browser()) {
            assertThat(probe.send(HttpRequest.newBuilder(URI.create(origin + "/positive-probe")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(204);
            assertThat(requests.get()).isEqualTo(1);
            requests.set(0);
            assertJsonResponse(admin.login("admin"), 200);
            loginReader(admin, ordinary);
            String online = publish(admin, completeDraft("在线文档", origin)).path("apiId").asText();
            for (String path : List.of("/api/catalog", "/api/catalog/" + online, "/api/catalog/" + online)) {
                assertJsonResponse(ordinary.get(path), 200);
            }
            assertThat(requests.get()).isZero();
            upstream.stop(0);
            String offline = publish(admin, completeDraft("离线文档", origin)).path("apiId").asText();
            assertJsonResponse(ordinary.get("/api/catalog"), 200);
            var detail = ordinary.get("/api/catalog/" + offline);
            assertJsonResponse(detail, 200);
            assertThat(mapper.readTree(detail.body())).isEqualTo(expectedEmptyDetail(offline, "离线文档"));
            assertThat(requests.get()).isZero();
        } finally {
            upstream.stop(0);
        }
    }

    // 用正常管理 HTTP 创建并登录独立普通用户，不复用管理员 Cookie。
    private void loginReader(Browser admin, Browser ordinary) throws Exception {
        var user = createReader(admin);
        assertJsonResponse(ordinary.login(user.path("username").asText()), 200);
    }

    // 账号业务数据只通过公开开户接口准备。
    private JsonNode createReader(Browser admin) throws Exception {
        var body = mapper.createObjectNode().put("username", "catalog-reader-" + UUID.randomUUID()).put("password", PASSWORD);
        var created = admin.write("/api/admin/users", "POST", body.toString());
        assertJsonResponse(created, 201);
        return mapper.readTree(created.body());
    }

    // 最小可发布配置使用无输入字段和无可选文档字段的完整管理契约。
    private ObjectNode completeDraft(String name, String origin) {
        var draft = mapper.createObjectNode().put("id", UUID.randomUUID().toString()).put("name", name)
                .put("method", "GET").put("upstreamBaseUrl", origin).put("upstreamPath", "/private-catalog-source")
                .put("upstreamAuth", "NONE");
        draft.putArray("inputFields");
        return draft;
    }

    // 保存和首次发布都通过管理员 HTTP，并保留服务器分配的平台编号。
    private JsonNode publish(Browser admin, ObjectNode draft) throws Exception {
        assertJsonResponse(admin.write(DRAFTS_PATH, "POST", draft.toString()), 201);
        var published = admin.write(DRAFTS_PATH + "/" + draft.path("id").asText() + "/publication", "POST", "{\"revision\":0}");
        assertJsonResponse(published, 200);
        return mapper.readTree(published.body());
    }

    // 预期文档从契约字面值构造，不从管理响应删除字段得到。
    private ObjectNode expectedEmptyDetail(String apiId, String name) {
        var expected = mapper.createObjectNode().put("apiId", apiId).put("versionNumber", 1).put("name", name).put("method", "GET")
                .put("invocationPath", "/api/invoke/" + apiId);
        expected.putArray("inputFields");
        return expected;
    }

    // 失败交互同时验证真实状态、公共错误结构及请求编号。
    private void assertProblem(HttpResponse<String> response, int status, String code) throws Exception {
        assertJsonResponse(response, status);
        JsonNode error = mapper.readTree(response.body());
        assertThat(error.path("code").asText()).isEqualTo(code);
        assertThat(error.path("request_id").asText()).isEqualTo(response.headers().firstValue("X-Request-ID").orElseThrow());
        assertThat(error.path("message").asText()).isNotBlank();
    }

    // 同时检查状态和公共响应头，失败时保留实际正文以定位 RED。
    private void assertJsonResponse(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as("HTTP response body: %s", response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotBlank();
    }

    private class Browser implements AutoCloseable {
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient client = HttpClient.newBuilder()
                .cookieHandler(cookies).build();

        // 请求始终指向本次测试的随机端口。
        private HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(15));
        }

        // 读取仅携带本客户端 Cookie，不请求 CSRF 令牌。
        private HttpResponse<String> get(String path) throws Exception {
            return send(request(path).GET());
        }

        // 仅为登录及管理写操作获取当前会话令牌。
        private String csrf() throws Exception {
            var response = get("/api/auth/csrf");
            assertJsonResponse(response, 200);
            String token = mapper.readTree(response.body()).path("token").asText();
            assertThat(token).isNotBlank();
            return token;
        }

        // 通过真实登录接口建立本客户端的独立会话。
        private HttpResponse<String> login(String username) throws Exception {
            return login(username, PASSWORD);
        }

        // 临时密码登录仍经过同一真实安全过滤器。
        private HttpResponse<String> login(String username, String password) throws Exception {
            return send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(
                            "username=" + username + "&password=" + password)));
        }

        // 仅向示例脱敏器提供当前客户端 Cookie，绝不写入示例正文。
        private String cookie() {
            return cookies.getCookieStore().getCookies().stream().filter(cookie -> cookie.getName().equals("SESSION"))
                    .findFirst().orElseThrow().getValue();
        }

        // 管理员通过公开 HTTP 接口准备账号和已发布配置。
        private HttpResponse<String> write(String path, String method, String body) throws Exception {
            return send(request(path).header("Content-Type", "application/json").header("X-CSRF-TOKEN", csrf())
                    .method(method, HttpRequest.BodyPublishers.ofString(body)));
        }

        // 保留原始响应供状态、正文及响应头断言使用。
        private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        // 释放每个独立客户端持有的资源。
        @Override
        public void close() {
            client.close();
        }
    }
}
