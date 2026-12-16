package platform.identity;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.node.ObjectNode;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@Isolated
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class ApiBearerTransportApiTests extends WorkingDraftHttpTestSupport {
    private static final String TOKEN = UUID.randomUUID() + ".~+/==";
    private static final byte[] RESULT = " {\"stock\":1.00} \n".getBytes(UTF_8);
    private static final byte[] ECHO = (" \n{\"value\":\"" + TOKEN + "\", \"amount\":1.00} ").getBytes(UTF_8);
    private static final byte[] ORDER = "\n{ \"quantity\" : 12.300, \"note\" : \"中文 +\" } \n".getBytes(UTF_8);
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    private static HttpsUpstream untrusted;
    private static HttpsUpstream stock;
    @AutoClose final Browser admin = new Browser();
    @AutoClose final Browser owner = new Browser();
    @AutoClose final HttpClient caller = HttpClient.newHttpClient();
    private final String keyId = UUID.randomUUID().toString();
    private String key;
    private int baseline;

    private enum Input { QUERY, BODY }

    private enum Method {
        GET(Input.QUERY), POST(Input.BODY), PUT(Input.BODY), PATCH(Input.BODY), DELETE(Input.QUERY);

        final Input input;

        // 只允许 GET 和 DELETE 携带查询，其余方法提交 JSON。
        Method(Input input) {
            this.input = input;
        }
    }

    // 两张证书分别在受信时完成真实握手，创建应用客户端前只保留第二张信任。
    @BeforeAll
    static void startUpstreams(@TempDir Path directory) throws Exception {
        untrusted = new HttpsUpstream(Files.createDirectory(directory.resolve("other")), RESULT);
        assertThat(untrusted.healthStatus()).isEqualTo(204);
        stock = new HttpsUpstream(Files.createDirectory(directory.resolve("stock")),
                ApiBearerTransportApiTests::reply, HttpsUpstream.Certificate.LOCALHOST);
        assertThat(stock.healthStatus()).isEqualTo(204);
    }

    // 按安装的逆序恢复信任设置，即使只完成了第一次启动。
    @AfterAll
    static void stopUpstreams() {
        try {
            if (stock != null) stock.close();
        } finally {
            if (untrusted != null) untrusted.close();
        }
    }

    // 上游故意设置认证响应头，平台只能返回状态和业务正文。
    private static void reply(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Authorization", "Bearer " + TOKEN);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/redirect")) {
            exchange.getResponseHeaders().set("Location", stock.origin() + "/target");
            exchange.sendResponseHeaders(302, -1);
            return;
        }
        boolean challenge = path.equals("/challenge");
        if (challenge) exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"stock\"");
        byte[] body = challenge || path.equals("/echo") ? ECHO : RESULT;
        exchange.sendResponseHeaders(challenge ? 401 : 201, body.length);
        exchange.getResponseBody().write(body);
    }

    // 本类只引用临时部署密钥及独立数据库。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        database(registry, postgres);
        registry.add("api.upstream-token.key-file", stock::keyFile);
    }

    // 管理员创建普通用户，由用户独立领取 Key，调用端不共享会话。
    @BeforeEach
    void prepare() throws Exception {
        baseline = stock.requests().size();
        admin.login("admin");
        String username = "stock-owner-" + UUID.randomUUID();
        json(admin.write("/api/admin/users", "POST", mapper.createObjectNode()
                .put("username", username).put("password", PASSWORD).toString()), 201);
        owner.login(username);
        key = json(owner.write("/api/keys", "POST", "{\"id\":\"" + keyId + "\"}"), 201).path("secret").asText();
        assertThat(key.isBlank() || key.equals(TOKEN)).isFalse();
        assertThat(caller.cookieHandler()).isEmpty();
    }

    // 五方法均按发布定义编码具名路径，查询保留原值，JSON 保留原字节。
    @ParameterizedTest
    @EnumSource(Method.class)
    void sendsOnlyPublishedCredentialAndBusinessInput(Method method) throws Exception {
        var configuration = bearer(stock.origin(), "/stock/{sku}").put("method", method.name());
        var fields = configuration.putArray("inputFields");
        fields.addObject().put("location", "PATH").put("name", "sku").put("type", "STRING").put("required", true);
        fields.addObject().put("location", method.input.name()).put("name", "note").put("type", "STRING").put("required", false);
        boolean jsonBody = method.input == Input.BODY;
        if (jsonBody) {
            fields.addObject().put("location", "BODY").put("name", "quantity").put("type", "NUMBER").put("required", true);
        }
        var api = initialApi(admin, configuration);
        String suffix = "/sku/%E4%B8%AD+A%20B" + (jsonBody ? "" : "?note=a+b%2B%252F");
        var request = withOwnerHeaders(api, suffix, key);
        if (jsonBody) request.header("Content-Type", "application/json; charset=UTF-8");
        var response = send(request.method(method.name(), jsonBody
                ? HttpRequest.BodyPublishers.ofByteArray(ORDER) : HttpRequest.BodyPublishers.noBody()));
        assertAdmitted(response, api, 201, "upstream");
        assertThat(Arrays.equals(response.body(), RESULT)).isTrue();
        var observed = singleRequest();
        assertThat(observed.method()).isEqualTo(method.name());
        assertThat(observed.target().equals("/stock/%E4%B8%AD%2BA%20B" + (jsonBody ? "" : "?note=a%20b%2B%252F"))).isTrue();
        assertThat(Arrays.equals(observed.body(), jsonBody ? ORDER : new byte[0])).isTrue();
        if (jsonBody) assertThat(observed.headers().allValues("Content-Type")).containsExactly("application/json");
    }

    // 明文 HTTP 的 NONE 版本仍能正常调用，不能转发平台 Key 或浏览器头。
    @Test
    void httpNoneSendsNoAuthorization() throws Exception {
        var received = new CopyOnWriteArrayList<HttpHeaders>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                received.add(HttpHeaders.of(exchange.getRequestHeaders(), (name, value) -> true));
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try {
            var origin = "http://127.0.0.1:" + server.getAddress().getPort();
            var api = initialApi(admin, completeContent().put("upstreamBaseUrl", origin));
            var response = send(withOwnerHeaders(api, "", key));
            assertAdmitted(response, api, 204, "upstream");
            assertThat(response.body().length).isZero();
            assertThat(received.size()).isOne();
            assertThat(received.getFirst().allValues("Authorization").isEmpty()).isTrue();
            assertPrivateHeadersAbsent(received.getFirst());
        } finally {
            server.stop(0);
        }
    }

    // 真实用户会话不能替代不存在或已撤销的 Key，缺字段也不能触发上游。
    @Test
    void rejectsInvalidKeysAndMissingPathBeforeAdmission() throws Exception {
        var configuration = bearer(stock.origin(), "/stock/{sku}");
        configuration.putArray("inputFields").addObject().put("location", "PATH").put("name", "sku")
                .put("type", "STRING").put("required", true);
        var api = initialApi(admin, configuration);
        assertProblem(send(withOwnerHeaders(api, "", key)), api, 422, "INVOCATION_INPUT_INVALID");
        assertProblem(send(withOwnerHeaders(api, "/sku/A", "apk_" + "A".repeat(43))), api, 401, "API_KEY_INVALID");
        json(owner.write("/api/keys/" + keyId + "/revoke", "POST", ""), 200);
        assertProblem(send(withOwnerHeaders(api, "/sku/A", key)), api, 401, "API_KEY_INVALID");
        assertThat(stock.requests().size()).isEqualTo(baseline);
    }

    // 证书受信但只含 localhost，直连 IP 排除双栈回退带来的连接拒绝。
    @Test
    void rejectsTrustedCertificateForWrongHostname() throws Exception {
        String origin = stock.origin().replace("localhost", "127.0.0.1");
        assertThatThrownBy(() -> stock.healthStatus(origin)).isInstanceOf(SSLException.class);
        var api = initialApi(admin, bearer(origin, "/stock"));
        assertProblem(invoke(api), api, 502, "UPSTREAM_CONNECTION_FAILED");
        assertThat(stock.requests().size()).isEqualTo(baseline);
    }

    // 主机地址与证书完全匹配，但应用启动时该证书已不在信任库。
    @Test
    void rejectsUntrustedCertificateForCorrectHost() throws Exception {
        assertThatThrownBy(untrusted::healthStatus).isInstanceOf(SSLHandshakeException.class);
        var api = initialApi(admin, bearer(untrusted.origin(), "/stock"));
        assertProblem(invoke(api), api, 502, "UPSTREAM_CONNECTION_FAILED");
        assertThat(untrusted.requests().size()).isZero();
        assertThat(stock.requests().size()).isEqualTo(baseline);
    }

    // 首跳带版本凭据，重定向不跟随，认证挑战不重试也不透传正文。
    @ParameterizedTest
    @CsvSource({"/redirect,UPSTREAM_REDIRECT_REJECTED", "/challenge,UPSTREAM_RESPONSE_INVALID"})
    void rejectsRedirectAndChallengeWithoutRetry(String path, String code) throws Exception {
        var api = initialApi(admin, bearer(stock.origin(), path));
        assertProblem(invoke(api), api, 502, code);
        assertThat(singleRequest().target().equals(path)).isTrue();
        assertThat(stock.requests().stream().noneMatch(request -> request.target().equals("/target"))).isTrue();
    }

    // 合法业务 JSON 即使回显真实 Token 也逐字节返回，断言不输出正文。
    @Test
    void returnsValidJsonContainingTokenUnchanged() throws Exception {
        var api = initialApi(admin, bearer(stock.origin(), "/echo"));
        var response = invoke(api);
        assertAdmitted(response, api, 201, "upstream");
        assertThat(Arrays.equals(response.body(), ECHO)).isTrue();
        assertThat(singleRequest().target().equals("/echo")).isTrue();
    }

    // 首版发布时绑定测试 Token，不从调用请求中推断上游身份。
    private ObjectNode bearer(String origin, String path) {
        return completeContent().put("upstreamBaseUrl", origin).put("upstreamPath", path)
                .put("upstreamAuth", "BEARER").put("upstreamToken", TOKEN);
    }

    // 固定目标只用个人 Key，不携带浏览器头。
    private HttpResponse<byte[]> invoke(InitialApi api) throws Exception {
        return send(admin.request("/api/invoke/" + api.apiId()).header("Authorization", "Bearer " + key));
    }

    // 调用客户端没有 Cookie 存储，显式提交真实会话、CSRF 和自定义头以检验隔离。
    private HttpRequest.Builder withOwnerHeaders(InitialApi api, String suffix, String credential) throws Exception {
        return admin.request("/api/invoke/" + api.apiId() + suffix)
                .header("Authorization", "Bearer " + credential)
                .header("Cookie", "SESSION=" + owner.session()).header("X-CSRF-TOKEN", owner.csrf())
                .header("X-Private", "caller-only");
    }

    // 调用响应一律不得带认证头或会话 Cookie。
    private HttpResponse<byte[]> send(HttpRequest.Builder request) throws Exception {
        var response = caller.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.headers().allValues("Authorization").isEmpty()).isTrue();
        assertThat(response.headers().allValues("Set-Cookie").isEmpty()).isTrue();
        return response;
    }

    // 已受理调用标明实际版本及来源，包括受理后的上游故障。
    private void assertAdmitted(HttpResponse<byte[]> response, InitialApi api, int status, String source) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().allValues("X-API-ID")).containsExactly(api.apiId());
        assertThat(response.headers().allValues("X-API-Version")).containsExactly("1");
        assertThat(response.headers().allValues("X-API-Response-Source")).containsExactly(source);
    }

    // 按本组受理前拒绝与受理后故障核对完整错误信封，不输出上游正文。
    private void assertProblem(HttpResponse<byte[]> response, InitialApi api, int status, String code) {
        var headers = response.headers();
        if (status == 502) {
            assertAdmitted(response, api, status, "platform");
        } else {
            assertThat(response.statusCode()).isEqualTo(status);
            assertThat(headers.allValues("X-API-Response-Source")).containsExactly("platform");
            assertThat(headers.allValues("X-API-ID")).isEmpty();
            assertThat(headers.allValues("X-API-Version")).isEmpty();
        }
        assertThat(headers.allValues("Location").isEmpty()).isTrue();
        assertThat(headers.allValues("WWW-Authenticate").equals(status == 401 ? List.of("Bearer") : List.of())).isTrue();
        var expected = mapper.createObjectNode().put("code", code).put("message", "API 调用未完成。")
                .put("request_id", headers.firstValue("X-Request-ID").orElseThrow());
        if (status == 422) {
            expected.putArray("errors").addObject().put("field", "path.sku").put("code", "REQUIRED")
                    .put("location", "PATH").put("message", "请提供此字段。");
        }
        assertThat(expected.equals(mapper.readTree(response.body()))).as("Expected %s", code).isTrue();
    }

    // 检查一次真实 HTTPS 请求，凭据断言失败时也不打印头值。
    private HttpsUpstream.Request singleRequest() {
        var requests = stock.requests();
        assertThat(requests.size()).isEqualTo(baseline + 1);
        var observed = requests.getLast();
        assertThat(observed.headers().allValues("Authorization").equals(List.of("Bearer " + TOKEN))).isTrue();
        assertPrivateHeadersAbsent(observed.headers());
        return observed;
    }

    // 两种上游认证方式均不得复制调用端的会话数据和任意私有头。
    private void assertPrivateHeadersAbsent(HttpHeaders headers) {
        for (var name : List.of("Cookie", "X-CSRF-TOKEN", "X-Private")) {
            assertThat(headers.allValues(name).isEmpty()).as("No upstream %s", name).isTrue();
        }
    }
}
