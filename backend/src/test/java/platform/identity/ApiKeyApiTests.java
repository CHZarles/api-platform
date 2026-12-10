package platform.identity;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

// 用真实 HTTP 和独立会话验证行为，并单独核对摘要存储和事务交错。
@Testcontainers
@Import({AccountStatusTestFaults.class, ApiKeyTestFaults.class, platform.api.key.ApiKeyMaterialTestFaults.class})
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class ApiKeyApiTests {
    private static final String PASSWORD = "api-key-test-password";
    private static final String PATH = "/api/keys";
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired AuthApiTests.MutableClock clock;
    @Autowired JdbcTemplate jdbc;

    // 使用临时库，避免读取或清理用户的本地验收数据。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("bootstrap.admin.username", () -> "admin");
        registry.add("bootstrap.admin.password", () -> PASSWORD);
    }

    // 固定外部时钟，让创建时间和首次撤销时间有独立于回执的预期值。
    @BeforeEach
    void resetClock() {
        clock.setInstant(AuthApiTests.TEST_NOW);
        jdbc.update("DELETE FROM api_key");
    }

    // 用例结束时总是释放同步点，防止失败请求占用后续测试资源。
    @AfterEach
    void releaseGate() {
        if (AccountStatusTestFaults.gate != null) AccountStatusTestFaults.gate.resume.countDown();
        AccountStatusTestFaults.gate = null;
        clock.setInstant(AuthApiTests.TEST_NOW);
    }

    // 同一普通用户的第二份会话读取持久化结果，重复撤销不能重置首次撤销时间。
    @Test
    void ordinaryUserCreatesKeyReadsMetadataAfterRefreshAndRevokesIt() throws Exception {
        try (var admin = new Browser(); var creator = new Browser(); var reader = new Browser()) {
            assertJsonResponse(admin.login("admin"), 200);
            String username = "key-owner-" + UUID.randomUUID();
            var account = admin.post("/api/admin/users", mapper.createObjectNode()
                    .put("username", username).put("password", PASSWORD).toString());
            assertJsonResponse(account, 201);
            JsonNode user = json(account);
            assertThat(user.path("role").asText()).isEqualTo("USER");

            assertJsonResponse(creator.login(username), 200);
            assertJsonResponse(reader.login(username), 200);
            for (var browser : new Browser[] {creator, reader}) {
                var identity = browser.get("/api/auth/me");
                assertJsonResponse(identity, 200);
                JsonNode current = json(identity);
                assertThat(current.path("user").equals(user)).as("Independent ordinary-user identity").isTrue();
                assertThat(current.path("mustChangePassword").isBoolean()
                        && !current.path("mustChangePassword").booleanValue()).isTrue();
            }

            String id = UUID.randomUUID().toString();
            String detailPath = PATH + "/" + id;
            var created = creator.post(PATH, mapper.createObjectNode().put("id", id).toString());
            assertJsonResponse(created, 201);
            assertThat(created.headers().firstValue("Location").filter(detailPath::equals).isPresent())
                    .as("Creation Location contains only the public ID").isTrue();
            JsonNode result = json(created);
            assertThat(result.isObject() && result.size() == 2 && result.has("key") && result.has("secret"))
                    .as("Creation exposes only metadata and a one-time secret").isTrue();

            var metadata = mapper.createObjectNode().put("id", id)
                    .put("createdAt", AuthApiTests.TEST_NOW.toString()).putNull("revokedAt");
            assertThat(result.path("key").equals(metadata)).as("Created public metadata").isTrue();
            assertThat(result.path("secret").isString()).as("Created secret is a string").isTrue();
            String secret = result.path("secret").asText();
            assertThat(secret.matches("apk_[A-Za-z0-9_-]{43}"))
                    .as("One-time secret uses the documented format").isTrue();
            byte[] randomBytes = Base64.getUrlDecoder().decode(secret.substring(4));
            assertThat(randomBytes.length).isEqualTo(32);
            assertThat(Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes)
                    .equals(secret.substring(4))).as("Secret encoding is canonical").isTrue();

            assertPublicResponse(reader.get(detailPath), metadata, secret);
            assertPublicResponse(reader.get(detailPath), metadata, secret);
            var page = mapper.createObjectNode();
            page.putArray("items").add(metadata);
            page.putNull("nextAfter");
            assertPublicResponse(reader.get(PATH), page, secret);

            clock.setInstant(AuthApiTests.TEST_NOW.plusSeconds(30));
            var revoked = metadata.deepCopy().put("revokedAt", clock.instant().toString());
            assertPublicResponse(creator.post(detailPath + "/revoke", ""), revoked, secret);
            assertPublicResponse(reader.get(detailPath), revoked, secret);
            var revokedPage = mapper.createObjectNode();
            revokedPage.putArray("items").add(revoked);
            revokedPage.putNull("nextAfter");
            assertPublicResponse(reader.get(PATH), revokedPage, secret);

            clock.setInstant(AuthApiTests.TEST_NOW.plusSeconds(60));
            assertPublicResponse(reader.post(detailPath + "/revoke", ""), revoked, secret);
            assertPublicResponse(creator.get(detailPath), revoked, secret);
            assertPublicResponse(creator.get(PATH), revokedPage, secret);
        }
    }

    // 请求边界拒绝额外成员、隐式转换、重复 JSON、非 UTF-8 和非法查询。
    @Test
    void strictRequestBoundariesNeverInsertOrEchoSubmittedContent() throws Exception {
        try (var owner = ordinaryUser()) {
            String id = UUID.randomUUID().toString();
            String body = command(id);
            for (String invalid : List.of("", "null", "[]", "{}", "{\"id\":1}", "{\"id\":null}",
                    command(id.toUpperCase()), command("not-an-id"),
                    "{\"id\":\"" + id + "\",\"ownerId\":1}", "{\"id\":\"" + id + "\",\"id\":\"" + id + "\"}",
                    body + " {}", "{\"id\":\"" + id + "\",\"secret\":\"DO_NOT_ECHO_SUBMITTED_CONTENT\"}")) {
                var response = owner.raw(PATH, "POST", "application/json", invalid.getBytes(StandardCharsets.UTF_8), "", true, null);
                assertError(response, 400, "INVALID_REQUEST");
                assertThat(response.body().contains("DO_NOT_ECHO_SUBMITTED_CONTENT")).isFalse();
            }
            assertError(owner.raw(PATH, "POST", "application/json", new byte[] {(byte) 0xc3, 0x28}, "", true, null), 400, "INVALID_REQUEST");
            for (String type : List.of("text/plain", "application/problem+json", "application/json;charset=ISO-8859-1", "application/json;extra=value",
                    "application/json;bare", "application/json;", "application/json;charset=UTF-8;charset=UTF-8", "application/json;Charset=UTF-8;charset=UTF-8", ""))
                assertError(owner.raw(PATH, "POST", type, body.getBytes(StandardCharsets.UTF_8), "", true, null), 415, "UNSUPPORTED_MEDIA_TYPE");
            assertError(owner.post(PATH, " ".repeat(1025)), 413, "KEY_BODY_TOO_LARGE");
            assertError(owner.post(PATH + "?extra=1", body), 400, "INVALID_REQUEST");
            for (String query : List.of("?after=", "?after=" + id + "&after=" + id, "?extra=1", "?after=not-an-id", "?after=" + id + "&extra=1", "?=value", "?after=%C3%28"))
                assertError(owner.get(PATH + query), 400, "INVALID_REQUEST");
            for (String suffix : List.of("/" + id + "?secret=true", "/" + id.toUpperCase(), "/not-an-id"))
                assertError(owner.get(PATH + suffix), 400, "INVALID_REQUEST");
            for (String value : List.of(" ", "{}", "null")) assertError(owner.post(PATH + "/" + id + "/revoke", value), 400, "INVALID_REQUEST");
            assertError(owner.post(PATH + "/" + id + "/revoke", " ".repeat(1025)), 413, "KEY_BODY_TOO_LARGE");
            assertError(owner.post(PATH + "/" + id + "/revoke?extra=1", ""), 400, "INVALID_REQUEST");
            assertError(owner.post(PATH + "/not-an-id/revoke", ""), 400, "INVALID_REQUEST");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_key", Long.class)).isZero();
            String exact = body + " ".repeat(1024 - body.getBytes(StandardCharsets.UTF_8).length);
            assertJsonResponse(owner.raw(PATH, "POST", "application/json;charset=UTF-8", exact.getBytes(StandardCharsets.UTF_8), "", true, null), 201);
            assertError(owner.post(PATH + "/" + UUID.randomUUID() + "/revoke", ""), 404, "KEY_NOT_FOUND");
        }
    }

    // 不兼容的 Accept 沿用框架错误响应；实际写入不得发生，原会话必须仍可正常使用。
    @Test
    void incompatibleAcceptDoesNotCreateOrRevokeKeys() throws Exception {
        try (var owner = ordinaryUser()) {
            for (String accept : List.of("text/html", "application/vnd.example+json")) {
                assertJsonResponse(owner.get("/api/auth/me"), 200);
                String id = UUID.randomUUID().toString();
                String token = owner.csrf();
                var rejectedCreate = owner.client.send(owner.request(PATH).header("Accept", accept)
                        .header("Content-Type", "application/json").header("X-CSRF-TOKEN", token)
                        .POST(HttpRequest.BodyPublishers.ofString(command(id))).build(), HttpResponse.BodyHandlers.ofString());
                assertThat(rejectedCreate.statusCode()).isBetween(400, 499);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM api_key WHERE id=?", Long.class, UUID.fromString(id))).isZero();
                assertJsonResponse(owner.get("/api/auth/me"), 200);
                assertJsonResponse(owner.post(PATH, command(id)), 201);

                token = owner.csrf();
                var rejectedRevoke = owner.client.send(owner.request(PATH + "/" + id + "/revoke").header("Accept", accept)
                        .header("X-CSRF-TOKEN", token).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                assertThat(rejectedRevoke.statusCode()).isBetween(400, 499);
                assertThat(jdbc.queryForObject("SELECT revoked_at IS NULL FROM api_key WHERE id=?", Boolean.class,
                        UUID.fromString(id))).isTrue();
                assertJsonResponse(owner.get("/api/auth/me"), 200);
                assertJsonResponse(owner.post(PATH + "/" + id + "/revoke", ""), 200);
            }
        }
    }

    // 表单和 multipart 不得通过预消费正文绕过撤销空正文规则或 CSRF 请求头。
    @Test
    void formAndMultipartBodiesCannotBypassHeaderCsrfOrEmptyRevokeBody() throws Exception {
        try (var owner = ordinaryUser()) {
            String id = UUID.randomUUID().toString();
            assertJsonResponse(owner.post(PATH, command(id)), 201);
            String token = owner.csrf();
            String form = "_csrf=" + java.net.URLEncoder.encode(token, StandardCharsets.UTF_8);
            String multipart = "--key-boundary\r\nContent-Disposition: form-data; name=\"_csrf\"\r\n\r\n" + token + "\r\n--key-boundary--\r\n";
            for (boolean chunked : new boolean[] {false, true}) {
                for (boolean header : new boolean[] {false, true}) {
                    for (boolean large : new boolean[] {false, true}) {
                        for (boolean parts : new boolean[] {false, true}) {
                            String type = parts ? "multipart/form-data; boundary=key-boundary" : "application/x-www-form-urlencoded";
                            byte[] body = ((parts ? multipart : form) + (large ? " ".repeat(1025) : "")).getBytes(StandardCharsets.UTF_8);
                            var revoked = owner.wire(PATH + "/" + id + "/revoke", type, body, header ? token : null, chunked);
                            assertError(revoked, header ? large ? 413 : 400 : 403,
                                    header ? large ? "KEY_BODY_TOO_LARGE" : "INVALID_REQUEST" : "CSRF_TOKEN_INVALID");
                            var create = owner.wire(PATH, type, body, header ? token : null, chunked);
                            assertError(create, header ? 415 : 403, header ? "UNSUPPORTED_MEDIA_TYPE" : "CSRF_TOKEN_INVALID");
                            assertThat(jdbc.queryForObject("SELECT revoked_at IS NULL FROM api_key WHERE id=?", Boolean.class, UUID.fromString(id))).isTrue();
                            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_key", Long.class)).isEqualTo(1);
                        }
                    }
                }
            }
        }
    }

    // 非法百分号请求必须真正经过 Servlet 容器，并保持稳定 JSON 错误。
    @Test
    void malformedRawQueriesReturnStableInvalidRequest() throws Exception {
        try (var owner = ordinaryUser()) {
            for (String query : List.of("after=%ZZ", "after=%", "=value", "after=%C3%28")) {
                try (var socket = new java.net.Socket()) {
                    socket.connect(new java.net.InetSocketAddress("127.0.0.1", port), 15000);
                    socket.setSoTimeout(15000);
                    String request = "GET " + PATH + "?" + query + " HTTP/1.0\r\nHost: localhost\r\nCookie: SESSION=" + owner.session()
                            + "\r\nConnection: close\r\n\r\n";
                    socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    String response = new String(socket.getInputStream().readNBytes(16384), StandardCharsets.UTF_8);
                    assertThat(response.startsWith("HTTP/1.1 400 ") || response.startsWith("HTTP/1.0 400 ")).as("Raw query status; response omitted").isTrue();
                    int split = response.indexOf("\r\n\r\n");
                    assertThat(split >= 0).isTrue();
                    JsonNode body;
                    try { body = mapper.readTree(response.substring(split + 4)); }
                    catch (JacksonException failure) { throw new AssertionError("Raw query response is not JSON; body omitted"); }
                    assertThat(body.size() == 3 && body.path("code").asText().equals("INVALID_REQUEST")
                            && body.has("message") && body.has("request_id")).isTrue();
                    assertThat(response.substring(0, split).toLowerCase().contains("cache-control: no-store")).isTrue();
                }
            }
        }
    }

    // 独立用户不能读取、撤销或覆盖他人记录，多份 Key 互不替换。
    @Test
    void ownerScopedMetadataAndDigestOnlyStorage(CapturedOutput output) throws Exception {
        try (var alice = ordinaryUser(); var bob = ordinaryUser()) {
            String firstId = UUID.randomUUID().toString();
            var first = alice.post(PATH, command(firstId));
            assertJsonResponse(first, 201);
            String secret = json(first).path("secret").asText();
            var metadata = json(first).path("key");
            byte[] digest = jdbc.queryForObject("SELECT secret_digest FROM api_key WHERE id=?", byte[].class, UUID.fromString(firstId));
            assertThat(Arrays.equals(digest, MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.US_ASCII))))
                    .as("Storage contains exactly the whole-secret SHA-256 digest").isTrue();
            assertThat(Arrays.equals(digest, secret.getBytes(StandardCharsets.US_ASCII))).isFalse();
            assertThat(jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_name='api_key'", String.class))
                    .containsExactlyInAnyOrder("id", "owner_id", "secret_digest", "created_at", "revoked_at");
            assertError(bob.get(PATH + "/" + firstId), 404, "KEY_NOT_FOUND");
            assertError(bob.post(PATH + "/" + firstId + "/revoke", ""), 404, "KEY_NOT_FOUND");
            assertError(bob.post(PATH, command(firstId)), 409, "KEY_ID_EXISTS");
            assertPublicResponse(alice.get(PATH + "/" + firstId), metadata, secret);
            String secondId = UUID.randomUUID().toString();
            var second = alice.post(PATH, command(secondId));
            assertJsonResponse(second, 201);
            String secondSecret = json(second).path("secret").asText();
            assertThat(secondSecret.equals(secret)).isFalse();
            byte[] secondDigest = jdbc.queryForObject("SELECT secret_digest FROM api_key WHERE id=?", byte[].class,
                    UUID.fromString(secondId));
            assertThat(Arrays.equals(secondDigest, MessageDigest.getInstance("SHA-256")
                    .digest(secondSecret.getBytes(StandardCharsets.US_ASCII))))
                    .as("Second stored digest matches its own full secret").isTrue();
            assertError(alice.post(PATH, command(firstId)), 409, "KEY_ID_EXISTS");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_key", Long.class)).isEqualTo(2);
            assertThat(Arrays.equals(digest, jdbc.queryForObject("SELECT secret_digest FROM api_key WHERE id=?", byte[].class, UUID.fromString(firstId)))).isTrue();
            var bobPage = bob.get(PATH);
            assertJsonResponse(bobPage, 200);
            assertThat(json(bobPage).equals(mapper.readTree("{\"items\":[],\"nextAfter\":null}"))).isTrue();
            var head = alice.raw(PATH + "/" + firstId, "HEAD", "", new byte[0], "", false, null);
            assertThat(head.statusCode()).isEqualTo(200);
            assertThat(head.body().isEmpty()).isTrue();
            assertThat(head.headers().firstValue("Cache-Control").orElse("").contains("no-store")).isTrue();
            assertThat(output.getAll().contains(secret)).as("Application diagnostics omit the full secret").isFalse();
        }
    }

    // 真实摘要冲突须检查零行插入并回滚，不能误报编号冲突或打印摘要。
    @Test
    void digestCollisionAndGeneratorFailureAreConfirmedCreateFailures(CapturedOutput output) throws Exception {
        try (var owner = ordinaryUser()) {
            String id = UUID.randomUUID().toString();
            var first = owner.marked(PATH, command(id), "key-fixed-material");
            assertJsonResponse(first, 201);
            String secret = json(first).path("secret").asText();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.US_ASCII));
            String duplicateId = UUID.randomUUID().toString();
            assertError(owner.marked(PATH, command(duplicateId), "key-fixed-material"), 503, "KEY_CREATE_FAILED");
            assertError(owner.get(PATH + "/" + duplicateId), 404, "KEY_NOT_FOUND");
            String failedId = UUID.randomUUID().toString();
            assertError(owner.marked(PATH, command(failedId), "key-generator-fail"), 503, "KEY_CREATE_FAILED");
            assertError(owner.get(PATH + "/" + failedId), 404, "KEY_NOT_FOUND");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_key", Long.class)).isEqualTo(1);
            assertThat(output.getAll().contains(secret)).isFalse();
            assertThat(output.getAll().toLowerCase().contains(java.util.HexFormat.of().formatHex(digest))).as("Diagnostics omit the digest value").isFalse();
        }
    }

    // 未登录、管理员、缺 CSRF、过期和待改密身份先于请求解析拒绝。
    @Test
    void authorizationAndCsrfPrecedeRequestParsing() throws Exception {
        try (var anonymous = new Browser(); var admin = new Browser(); var owner = ordinaryUser()) {
            assertError(anonymous.get(PATH), 401, "AUTHENTICATION_REQUIRED");
            assertError(anonymous.raw(PATH, "POST", "text/plain", new byte[0], "", false, null), 401, "AUTHENTICATION_REQUIRED");
            assertJsonResponse(admin.login("admin"), 200);
            assertError(admin.get(PATH), 403, "FORBIDDEN");
            assertError(admin.post(PATH, "invalid"), 403, "FORBIDDEN");
            assertError(owner.raw(PATH, "POST", "text/plain", new byte[0], "", false, null), 403, "CSRF_TOKEN_INVALID");
            assertError(owner.raw(PATH, "POST", "text/plain", new byte[0], "", true, "invalid-token"), 403, "CSRF_TOKEN_INVALID");
            long ownerId = json(owner.get("/api/auth/me")).path("user").path("id").asLong();
            var reset = admin.raw("/api/admin/users/" + ownerId + "/reset-password", "POST", "application/json",
                    "{\"temporaryPassword\":\"temporary-api-key-password\"}".getBytes(StandardCharsets.UTF_8), "", true, null);
            assertThat(reset.statusCode()).isEqualTo(204);
            assertError(owner.get(PATH), 401, "AUTHENTICATION_REQUIRED");
            assertJsonResponse(owner.login(owner.username, "temporary-api-key-password"), 200);
            assertError(owner.get(PATH), 403, "PASSWORD_CHANGE_REQUIRED");
            assertError(owner.post(PATH, "invalid"), 403, "PASSWORD_CHANGE_REQUIRED");
            clock.setInstant(AuthApiTests.TEST_NOW.plus(Duration.ofHours(12)));
            assertError(owner.get(PATH), 401, "SESSION_EXPIRED");
        }
    }

    // 分页包含已撤销项并隔离他人数据，游标无需指向现有记录。
    @Test
    void paginatesOnlyOwnerMetadata() throws Exception {
        try (var owner = ordinaryUser(); var other = ordinaryUser()) {
            long ownerId = json(owner.get("/api/auth/me")).path("user").path("id").asLong();
            long otherId = json(other.get("/api/auth/me")).path("user").path("id").asLong();
            for (int index = 1; index <= 52; index++) {
                String id = String.format("00000000-0000-4000-8000-%012d", index);
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.US_ASCII));
                jdbc.update("INSERT INTO api_key(id,owner_id,secret_digest,created_at,revoked_at) VALUES (?,?,?,?,?)",
                        UUID.fromString(id), index == 51 ? otherId : ownerId, digest,
                        java.sql.Timestamp.from(AuthApiTests.TEST_NOW), index == 1 ? java.sql.Timestamp.from(AuthApiTests.TEST_NOW) : null);
            }
            var first = owner.get(PATH);
            assertJsonResponse(first, 200);
            var page = json(first);
            assertThat(page.size() == 2 && page.has("items") && page.has("nextAfter")).isTrue();
            assertThat(page.path("items").size()).isEqualTo(50);
            assertThat(page.path("items").get(0).path("revokedAt").isString()).isTrue();
            assertThat(page.path("nextAfter").asText()).isEqualTo("00000000-0000-4000-8000-000000000050");
            for (var item : page.path("items")) assertMetadata(item);
            var second = json(owner.get(PATH + "?after=" + page.path("nextAfter").asText()));
            assertThat(second.path("items").size()).isEqualTo(1);
            assertThat(second.path("items").get(0).path("id").asText()).isEqualTo("00000000-0000-4000-8000-000000000052");
            assertThat(second.path("nextAfter").isNull()).isTrue();
            assertJsonResponse(owner.get(PATH + "/00000000-0000-4000-8000-000000000052"), 200);
            assertJsonResponse(owner.get(PATH + "?after=00000000-0000-4000-8000-000000000000"), 200);
            assertError(owner.markedGet(PATH, "key-read"), 503, "KEY_READ_FAILED");
            assertError(owner.markedGet(PATH + "/00000000-0000-4000-8000-000000000052", "key-read"), 503, "KEY_READ_FAILED");
        }
    }

    // 写回调内真实回滚和提交确认丢失分别映射失败和未知。
    @Test
    void createAndRevokeDistinguishRollbackFromUnknownOutcome() throws Exception {
        try (var owner = ordinaryUser()) {
            for (String marker : List.of("begin", "key-create-after-write-fail", "commit")) {
                String id = UUID.randomUUID().toString();
                var response = owner.marked(PATH, command(id), marker);
                assertError(response, 503, marker.equals("commit") ? "KEY_CREATE_OUTCOME_UNKNOWN" : "KEY_CREATE_FAILED");
                var detail = owner.get(PATH + "/" + id);
                if (marker.equals("commit")) { assertJsonResponse(detail, 200); assertMetadata(json(detail)); }
                else assertError(detail, 404, "KEY_NOT_FOUND");
            }
            for (String marker : List.of("begin", "key-revoke-after-write-fail", "commit")) {
                String id = UUID.randomUUID().toString();
                assertJsonResponse(owner.post(PATH, command(id)), 201);
                assertError(owner.marked(PATH + "/" + id + "/revoke", "", marker), 503,
                        marker.equals("commit") ? "KEY_REVOKE_OUTCOME_UNKNOWN" : "KEY_REVOKE_FAILED");
                var detail = owner.get(PATH + "/" + id);
                assertJsonResponse(detail, 200);
                assertThat(json(detail).path("revokedAt").isNull()).isEqualTo(!marker.equals("commit"));
            }
            assertError(owner.marked(PATH + "/" + UUID.randomUUID() + "/revoke", "", "commit"), 503, "KEY_REVOKE_OUTCOME_UNKNOWN");
        }
    }

    // 在真实 INSERT 后暂停，独立读取看不到未提交记录，确认回滚后仍查不到。
    @Test
    void uncommittedCreateIsInvisibleUntilCommitAndRollbackIsReal() throws Exception {
        try (var owner = ordinaryUser(); var reader = new Browser(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertJsonResponse(reader.login(owner.username), 200);
            for (boolean rollback : new boolean[] {false, true}) {
                String id = UUID.randomUUID().toString();
                AccountStatusTestFaults.gate = new AccountStatusTestFaults.Gate();
                var gate = AccountStatusTestFaults.gate;
                String token = owner.csrf();
                var future = executor.submit(() -> owner.raw(PATH, "POST", "application/json", command(id).getBytes(StandardCharsets.UTF_8),
                        rollback ? "key-create-after-write-paused-fail" : "key-create-after-write-paused", true, token));
                try {
                    gate.awaitReached();
                    assertError(reader.get(PATH + "/" + id), 404, "KEY_NOT_FOUND");
                    for (var item : json(reader.get(PATH)).path("items")) assertThat(item.path("id").asText().equals(id)).isFalse();
                } finally { gate.resume.countDown(); }
                var created = future.get(20, TimeUnit.SECONDS);
                if (rollback) {
                    assertError(created, 503, "KEY_CREATE_FAILED");
                    assertError(reader.get(PATH + "/" + id), 404, "KEY_NOT_FOUND");
                } else {
                    assertJsonResponse(created, 201);
                    var detail = reader.get(PATH + "/" + id);
                    assertJsonResponse(detail, 200);
                    assertMetadata(json(detail));
                }
            }
        }
    }

    // 真实撤销 UPDATE 未提交时只读到旧状态，写后回滚保持原空撤销时间。
    @Test
    void uncommittedRevokeReadsOldStateAndRollbackPreservesIt() throws Exception {
        try (var owner = ordinaryUser(); var reader = new Browser(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertJsonResponse(reader.login(owner.username), 200);
            for (boolean rollback : new boolean[] {false, true}) {
                String id = UUID.randomUUID().toString();
                assertJsonResponse(owner.post(PATH, command(id)), 201);
                AccountStatusTestFaults.gate = new AccountStatusTestFaults.Gate();
                var gate = AccountStatusTestFaults.gate;
                String token = owner.csrf();
                var future = executor.submit(() -> owner.raw(PATH + "/" + id + "/revoke", "POST", "", new byte[0],
                        rollback ? "key-revoke-after-write-paused-fail" : "key-revoke-after-write-paused", true, token));
                try {
                    gate.awaitReached();
                    var before = reader.get(PATH + "/" + id);
                    assertJsonResponse(before, 200);
                    assertThat(json(before).path("revokedAt").isNull()).isTrue();
                } finally { gate.resume.countDown(); }
                var revoked = future.get(20, TimeUnit.SECONDS);
                if (rollback) assertError(revoked, 503, "KEY_REVOKE_FAILED");
                else assertJsonResponse(revoked, 200);
                var after = reader.get(PATH + "/" + id);
                assertJsonResponse(after, 200);
                assertThat(json(after).path("revokedAt").isNull()).isEqualTo(rollback);
            }
        }
    }

    // 同编号并发只能发出一份秘密，重复并发撤销返回稳定的首次时间。
    @Test
    void concurrentCreateAndRevokeKeepStableIdentityAndFirstRevocation() throws Exception {
        try (var first = ordinaryUser(); var second = new Browser(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertJsonResponse(second.login(first.username), 200);
            String firstToken = first.csrf();
            String secondToken = second.csrf();
            String id = UUID.randomUUID().toString();
            var one = executor.submit(() -> first.raw(PATH, "POST", "application/json", command(id).getBytes(StandardCharsets.UTF_8), "", true, firstToken));
            var two = executor.submit(() -> second.raw(PATH, "POST", "application/json", command(id).getBytes(StandardCharsets.UTF_8), "", true, secondToken));
            var createdOne = one.get(20, TimeUnit.SECONDS);
            var createdTwo = two.get(20, TimeUnit.SECONDS);
            assertThat(List.of(createdOne.statusCode(), createdTwo.statusCode())).containsExactlyInAnyOrder(201, 409);
            assertError(createdOne.statusCode() == 409 ? createdOne : createdTwo, 409, "KEY_ID_EXISTS");
            clock.setInstant(AuthApiTests.TEST_NOW.plusSeconds(7));
            var revokeOne = executor.submit(() -> first.raw(PATH + "/" + id + "/revoke", "POST", "", new byte[0], "", true, firstToken));
            var revokeTwo = executor.submit(() -> second.raw(PATH + "/" + id + "/revoke", "POST", "", new byte[0], "", true, secondToken));
            var firstResult = revokeOne.get(20, TimeUnit.SECONDS);
            var secondResult = revokeTwo.get(20, TimeUnit.SECONDS);
            assertJsonResponse(firstResult, 200);
            assertJsonResponse(secondResult, 200);
            assertThat(json(firstResult).equals(json(secondResult))).isTrue();
            assertThat(json(firstResult).path("revokedAt").asText()).isEqualTo(clock.instant().toString());
            clock.setInstant(AuthApiTests.TEST_NOW.plusSeconds(9));
            assertThat(json(first.post(PATH + "/" + id + "/revoke", "")).equals(json(firstResult))).isTrue();
            assertError(first.post(PATH, command(id)), 409, "KEY_ID_EXISTS");
            String idOne = UUID.randomUUID().toString();
            String idTwo = UUID.randomUUID().toString();
            var differentOne = executor.submit(() -> first.raw(PATH, "POST", "application/json", command(idOne).getBytes(StandardCharsets.UTF_8), "", true, firstToken));
            var differentTwo = executor.submit(() -> second.raw(PATH, "POST", "application/json", command(idTwo).getBytes(StandardCharsets.UTF_8), "", true, secondToken));
            assertJsonResponse(differentOne.get(20, TimeUnit.SECONDS), 201);
            assertJsonResponse(differentTwo.get(20, TimeUnit.SECONDS), 201);
        }
    }

    // 请求通过过滤器后等待，账号变更先提交时必须在锁内拒绝旧身份。
    @Test
    void identityRevocationAndExpiryAreRecheckedAfterWaiting() throws Exception {
        try (var admin = new Browser(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertJsonResponse(admin.login("admin"), 200);
            for (String change : List.of("disabled", "password", "role", "expiry")) {
              for (boolean revoke : new boolean[] {false, true}) {
                try (var owner = ordinaryUser()) {
                    long ownerId = json(owner.get("/api/auth/me")).path("user").path("id").asLong();
                    String id = UUID.randomUUID().toString();
                    if (revoke) assertJsonResponse(owner.post(PATH, command(id)), 201);
                    AccountStatusTestFaults.gate = new AccountStatusTestFaults.Gate();
                    var gate = AccountStatusTestFaults.gate;
                    String token = owner.csrf();
                    var pending = executor.submit(() -> owner.raw(revoke ? PATH + "/" + id + "/revoke" : PATH, "POST",
                            revoke ? "" : "application/json", revoke ? new byte[0] : command(id).getBytes(StandardCharsets.UTF_8),
                            "before-management", true, token));
                    try {
                        gate.awaitReached();
                        if (change.equals("expiry")) clock.setInstant(AuthApiTests.TEST_NOW.plus(Duration.ofHours(12)));
                        else {
                            String suffix = change.equals("disabled") ? "/enabled" : change.equals("password") ? "/reset-password" : "/role";
                            String body = change.equals("disabled") ? "{\"enabled\":false}" : change.equals("password")
                                    ? "{\"temporaryPassword\":\"another-temporary-key-password\"}" : "{\"role\":\"ADMIN\"}";
                            var response = admin.raw("/api/admin/users/" + ownerId + suffix, change.equals("password") ? "POST" : "PUT",
                                    "application/json", body.getBytes(StandardCharsets.UTF_8), "", true, null);
                            assertThat(response.statusCode()).isEqualTo(change.equals("password") ? 204 : 200);
                        }
                    } finally { gate.resume.countDown(); }
                    assertError(pending.get(20, TimeUnit.SECONDS), 401, change.equals("expiry") ? "SESSION_EXPIRED" : "AUTHENTICATION_REQUIRED");
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM api_key WHERE id=?", Long.class, UUID.fromString(id))).isEqualTo(revoke ? 1 : 0);
                    if (revoke) assertThat(jdbc.queryForObject("SELECT revoked_at IS NULL FROM api_key WHERE id=?", Boolean.class, UUID.fromString(id))).isTrue();
                    clock.setInstant(AuthApiTests.TEST_NOW);
                }
              }
            }
        }
    }

    // 真正被 PostgreSQL 管理锁阻塞的创建和撤销必须在获锁后重新检查截止时间。
    @Test
    void expiryWhileWaitingForRealDatabaseLockPreventsCreateAndRevoke() throws Exception {
        try (var owner = ordinaryUser(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String existingId = UUID.randomUUID().toString();
            assertJsonResponse(owner.post(PATH, command(existingId)), 201);
            for (boolean revoke : new boolean[] {false, true}) {
                clock.setInstant(AuthApiTests.TEST_NOW);
                assertJsonResponse(owner.login(owner.username), 200);
                String token = owner.csrf();
                String createdId = UUID.randomUUID().toString();
                try (var lock = java.sql.DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                    lock.setAutoCommit(false);
                    try (var statement = lock.createStatement()) { statement.execute("SELECT pg_advisory_xact_lock(348345, 1)"); }
                    var future = executor.submit(() -> owner.raw(revoke ? PATH + "/" + existingId + "/revoke" : PATH,
                            "POST", revoke ? "" : "application/json", revoke ? new byte[0] : command(createdId).getBytes(StandardCharsets.UTF_8),
                            "", true, token));
                    try {
                        awaitDatabaseLockWait();
                        clock.setInstant(AuthApiTests.TEST_NOW.plus(Duration.ofHours(12)));
                    } finally { lock.rollback(); }
                    assertError(future.get(20, TimeUnit.SECONDS), 401, "SESSION_EXPIRED");
                }
                assertThat(jdbc.queryForObject("SELECT count(*) FROM api_key WHERE id=?", Long.class, UUID.fromString(createdId))).isZero();
                assertThat(jdbc.queryForObject("SELECT revoked_at IS NULL FROM api_key WHERE id=?", Boolean.class, UUID.fromString(existingId))).isTrue();
            }
        }
    }

    // 只有数据库已经显示指定咨询锁等待时才推进时钟，避免把线程未调度误作等锁。
    private void awaitDatabaseLockWait() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT FROM pg_locks WHERE locktype='advisory' "
                    + "AND classid=348345 AND objid=1 AND objsubid=2 AND NOT granted "
                    + "AND database=(SELECT oid FROM pg_database WHERE datname=current_database()))", Boolean.class))) return;
            Thread.sleep(10);
        }
        throw new AssertionError("Key transaction did not wait for the expected database advisory lock");
    }

    // 先断言真实 HTTP 契约，再生成已脱敏的成功、拒绝与结果未知示例。
    @Test
    void documentsAssertedKeyContract() throws Exception {
        try (var owner = ordinaryUser()) {
            String id = UUID.randomUUID().toString();
            var created = owner.post(PATH, command(id));
            assertJsonResponse(created, 201);
            var result = json(created);
            assertThat(result.size() == 2 && result.has("key") && result.has("secret") && result.path("secret").isString()).isTrue();
            assertMetadata(result.path("key"));
            assertThat(result.path("key").path("id").asText().equals(id)).isTrue();
            String secret = result.path("secret").asText();
            assertThat(secret.matches("apk_[A-Za-z0-9_-]{43}")).isTrue();
            AuthDocumentation.documentKey("key-create", created, owner.session(), command(id), mapper);
            var detail = owner.get(PATH + "/" + id);
            assertPublicResponse(detail, result.path("key"), secret);
            AuthDocumentation.documentKey("key-detail", detail, owner.session(), "", mapper);
            var list = owner.get(PATH);
            assertJsonResponse(list, 200);
            var expectedPage = mapper.createObjectNode();
            expectedPage.putArray("items").add(result.path("key"));
            expectedPage.putNull("nextAfter");
            assertPublicResponse(list, expectedPage, secret);
            AuthDocumentation.documentKey("key-list", list, owner.session(), "", mapper);
            var duplicate = owner.post(PATH, command(id));
            assertError(duplicate, 409, "KEY_ID_EXISTS");
            AuthDocumentation.documentKey("key-conflict", duplicate, owner.session(), command(id), mapper);
            clock.setInstant(AuthApiTests.TEST_NOW.plusSeconds(1));
            var revoked = owner.post(PATH + "/" + id + "/revoke", "");
            var expected = result.path("key").deepCopy();
            ((tools.jackson.databind.node.ObjectNode) expected).put("revokedAt", clock.instant().toString());
            assertPublicResponse(revoked, expected, secret);
            AuthDocumentation.documentKey("key-revoke", revoked, owner.session(), "", mapper);
            var repeated = owner.post(PATH + "/" + id + "/revoke", "");
            assertPublicResponse(repeated, expected, secret);
            AuthDocumentation.documentKey("key-revoke-repeat", repeated, owner.session(), "", mapper);
            var missing = owner.get(PATH + "/" + UUID.randomUUID());
            assertError(missing, 404, "KEY_NOT_FOUND");
            AuthDocumentation.documentKey("key-not-found", missing, owner.session(), "", mapper);
            var invalid = owner.post(PATH, "{}");
            assertError(invalid, 400, "INVALID_REQUEST");
            AuthDocumentation.documentKey("key-invalid", invalid, owner.session(), "{}", mapper);
            for (String marker : List.of("begin", "commit")) {
                String unknownId = UUID.randomUUID().toString();
                var response = owner.marked(PATH, command(unknownId), marker);
                assertError(response, 503, marker.equals("commit") ? "KEY_CREATE_OUTCOME_UNKNOWN" : "KEY_CREATE_FAILED");
                AuthDocumentation.documentKey(marker.equals("commit") ? "key-create-outcome-unknown" : "key-create-failed",
                        response, owner.session(), command(unknownId), mapper);
            }
            String revokeId = UUID.randomUUID().toString();
            assertJsonResponse(owner.post(PATH, command(revokeId)), 201);
            for (String marker : List.of("begin", "commit")) {
                var response = owner.marked(PATH + "/" + revokeId + "/revoke", "", marker);
                assertError(response, 503, marker.equals("commit") ? "KEY_REVOKE_OUTCOME_UNKNOWN" : "KEY_REVOKE_FAILED");
                AuthDocumentation.documentKey(marker.equals("commit") ? "key-revoke-outcome-unknown" : "key-revoke-failed",
                        response, owner.session(), "", mapper);
            }
            var failedRead = owner.markedGet(PATH, "key-read");
            assertError(failedRead, 503, "KEY_READ_FAILED");
            AuthDocumentation.documentKey("key-read-failed", failedRead, owner.session(), "", mapper);
        }
    }

    // 公开元数据必须恰好包含固定三个成员，不允许摘要或秘密片段。
    private void assertMetadata(JsonNode value) {
        assertThat(value.isObject() && value.size() == 3 && value.has("id") && value.has("createdAt") && value.has("revokedAt")).isTrue();
        assertThat(value.path("id").isString() && value.path("createdAt").isString()).isTrue();
    }

    // 错误响应只检查布尔条件，不把异常正文作为断言诊断。
    private void assertError(HttpResponse<String> response, int status, String code) {
        assertJsonResponse(response, status);
        var value = json(response);
        assertThat(value.isObject() && value.size() == 3 && value.has("code") && value.has("message") && value.has("request_id")).isTrue();
        assertThat(code.equals(value.path("code").asText())).as("Expected stable error code %s; body omitted", code).isTrue();
        assertThat(response.headers().firstValue("X-Request-ID").filter(value.path("request_id").asText()::equals).isPresent()).isTrue();
    }

    // 创建已登录普通用户，并保留用户名供独立会话验证。
    private Browser ordinaryUser() throws Exception {
        var owner = new Browser();
        owner.username = "key-owner-" + UUID.randomUUID();
        try (var admin = new Browser()) {
            assertJsonResponse(admin.login("admin"), 200);
            assertJsonResponse(admin.post("/api/admin/users", mapper.createObjectNode().put("username", owner.username).put("password", PASSWORD).toString()), 201);
        }
        assertJsonResponse(owner.login(owner.username), 200);
        return owner;
    }

    // 命令仅含公开编号，不接收归属或完整值。
    private String command(String id) { return "{\"id\":\"" + id + "\"}"; }

    // 只输出状态和非秘密响应头，失败诊断不得打印完整创建正文。
    private void assertJsonResponse(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as("%s %s HTTP status; body omitted",
                response.request().method(), response.uri().getPath()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").filter(value -> value.startsWith("application/json")).isPresent()).isTrue();
        assertThat(response.headers().firstValue("Cache-Control").filter(value -> value.contains("no-store")).isPresent()).isTrue();
        assertThat(response.headers().firstValue("X-Request-ID").filter(value -> !value.isBlank()).isPresent()).isTrue();
    }

    // 严格匹配整个公开对象，以免新增秘密字段被宽松字段断言漏掉。
    private void assertPublicResponse(HttpResponse<String> response, JsonNode expected, String secret) {
        assertJsonResponse(response, 200);
        assertThat(json(response).equals(expected)).as("Response contains only expected public metadata").isTrue();
        assertThat(response.body().contains(secret)).as("Public response must not contain the full secret").isFalse();
    }

    // JSON 解析失败也不附带原文或异常原因，避免解析器把秘密片段写入报告。
    private JsonNode json(HttpResponse<String> response) {
        try {
            JsonNode value = mapper.readTree(response.body());
            assertThat(value != null).as("HTTP response has a JSON value").isTrue();
            return value;
        } catch (JacksonException failure) {
            throw new AssertionError("HTTP response is not valid JSON; body omitted");
        }
    }

    private class Browser implements AutoCloseable {
        private String username;
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies)
                .connectTimeout(Duration.ofSeconds(15)).build();

        // 每个客户端使用自己的 Cookie，且所有请求均有等待上限。
        private HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(15));
        }

        // 模拟页面刷新，只读取数据，不顺带获取 CSRF 或重发写入。
        private HttpResponse<String> get(String path) throws Exception {
            return client.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        // 从真实端点读取本客户端当前会话的 CSRF 令牌。
        private String csrf() throws Exception {
            var response = get("/api/auth/csrf");
            assertJsonResponse(response, 200);
            JsonNode value = json(response);
            assertThat(value.path("headerName").asText()).isEqualTo("X-CSRF-TOKEN");
            assertThat(value.path("token").isString() && !value.path("token").asText().isBlank()).isTrue();
            return value.path("token").asText();
        }

        // 登录始终经过现有会话与 CSRF 流程，不在测试中伪造认证身份。
        private HttpResponse<String> login(String username) throws Exception {
            return login(username, PASSWORD);
        }

        // 待改密场景使用已确认的临时密码登录，不改变共享默认密码。
        private HttpResponse<String> login(String username, String password) throws Exception {
            return client.send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(
                            "username=" + username + "&password=" + password)).build(), HttpResponse.BodyHandlers.ofString());
        }

        // 空正文用于撤销，非空正文按 JSON 提交；两者都使用登录后的当前令牌。
        private HttpResponse<String> post(String path, String body) throws Exception {
            var request = request(path).header("X-CSRF-TOKEN", csrf());
            if (!body.isEmpty()) request.header("Content-Type", "application/json");
            return client.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }

        // 带标记的写请求复用真实 CSRF 和当前 Cookie，不伪造认证。
        private HttpResponse<String> marked(String path, String body, String marker) throws Exception {
            return raw(path, "POST", body.isEmpty() ? "" : "application/json", body.getBytes(StandardCharsets.UTF_8), marker, true, null);
        }

        // 只读故障只作用于目标请求，身份和会话读取仍走真实数据库。
        private HttpResponse<String> markedGet(String path, String marker) throws Exception {
            return raw(path, "GET", "", new byte[0], marker, false, null);
        }

        // 精确控制媒体、原始字节、CSRF 和夹具标记，所有请求保持原等待上限。
        private HttpResponse<String> raw(String path, String method, String type, byte[] body,
                                         String marker, boolean csrf, String token) throws Exception {
            var request = request(path);
            if (!type.isEmpty()) request.header("Content-Type", type);
            if (csrf) request.header("X-CSRF-TOKEN", token == null ? csrf() : token);
            if (!marker.isEmpty()) request.header(AccountStatusTestFaults.HEADER, marker);
            return client.send(request.method(method, HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
        }

        // 未知长度发布器产生真实分块传输，Cookie 和可选 CSRF 仍来自当前会话。
        private HttpResponse<String> wire(String path, String type, byte[] body, String token, boolean chunked) throws Exception {
            var request = request(path).header("Content-Type", type);
            if (token != null) request.header("X-CSRF-TOKEN", token);
            var publisher = chunked ? HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(body))
                    : HttpRequest.BodyPublishers.ofByteArray(body);
            return client.send(request.POST(publisher).build(), HttpResponse.BodyHandlers.ofString());
        }

        // 文档生成器只收到 Cookie 副本，并在写盘之前用占位符替换。
        private String session() {
            return cookies.getCookieStore().getCookies().stream().filter(cookie -> cookie.getName().equals("SESSION"))
                    .findFirst().orElseThrow().getValue();
        }

        // 关闭独立 HTTP 客户端，不影响其他测试或用户运行中的服务。
        @Override
        public void close() {
            client.close();
        }
    }
}
