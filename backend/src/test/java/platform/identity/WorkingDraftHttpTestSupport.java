package platform.identity;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

// 两种发布开关上下文共用真实 HTTP 客户端，不依赖尚未实现的服务或数据类型。
abstract class WorkingDraftHttpTestSupport {
    static final String PASSWORD = "working-draft-test-password";
    static final String DRAFTS = "/api/admin/api-drafts";
    static final String APIS = "/api/admin/apis/";
    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;

    record InitialApi(String apiId, String sourceId, JsonNode version, ObjectNode raw) { }

    // 每个具体测试类提供自己的容器，避免共享已停止容器的应用上下文。
    static void database(DynamicPropertyRegistry registry, PostgreSQLContainer postgres) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("bootstrap.admin.username", () -> "admin");
        registry.add("bootstrap.admin.password", () -> PASSWORD);
    }

    // 只引用 V11 已有表；未来新增引用表也随隔离测试数据一起清空。
    @BeforeEach
    void clearApiFixtures() {
        jdbc.execute("TRUNCATE platform_api, api_config_version, api_draft CASCADE");
    }

    // 返回完整但没有默认超时的原始配置，发布不需要目标在线。
    ObjectNode completeContent() {
        var content = mapper.createObjectNode().put("name", "库存查询").put("method", "GET")
                .put("upstreamBaseUrl", "http://127.0.0.1:1").put("upstreamPath", "/stock")
                .put("upstreamAuth", "NONE");
        content.set("inputFields", mapper.createArrayNode());
        return content;
    }

    // 所有正常 API 准备都经过旧保存与首次发布 HTTP，先证明 V11 基线可用。
    InitialApi initialApi(Browser admin, ObjectNode content) throws Exception {
        String sourceId = UUID.randomUUID().toString();
        json(admin.write(DRAFTS, "POST", content.deepCopy().put("id", sourceId).toString()), 201);
        JsonNode version = json(admin.write(DRAFTS + "/" + sourceId + "/publication", "POST",
                "{\"revision\":0}"), 200);
        assertThat(version.path("versionNumber").intValue()).isEqualTo(1);
        assertThat(version.path("sourceDraftId").asText()).isEqualTo(sourceId);
        return new InitialApi(version.path("apiId").asText(), sourceId, version, content.deepCopy());
    }

    // 建立命令只包含客户端来源编号与已读取的基准版本。
    String createCommand(String id, int base) {
        return mapper.createObjectNode().put("id", id).put("baseVersionNumber", base).toString();
    }

    // 保存把修订与原始配置分别放在已确认的外层结构中。
    String saveCommand(long revision, ObjectNode configuration) {
        var command = mapper.createObjectNode().put("revision", revision);
        command.set("configuration", configuration);
        return command.toString();
    }

    // 指定来源地址始终包含 API 归属，不根据版本号选择不同接口。
    String sourcePath(String apiId, String sourceId) {
        return APIS + apiId + "/working-drafts/" + sourceId;
    }

    // 历史回执按原来源定位，不读取当前版本代替命令结果。
    String receiptPath(String apiId, String sourceId) {
        return APIS + apiId + "/publications/" + sourceId;
    }

    // JSON 回执同时验证状态、缓存策略、媒体类型和请求编号。
    JsonNode json(HttpResponse<String> response, int status) throws Exception {
        assertThat(response.statusCode()).as("%s %s", response.request().method(), response.request().uri().getPath())
                .isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotBlank();
        return mapper.readTree(response.body());
    }

    // 普通错误体与字段错误体只有各自允许的成员。
    JsonNode problem(HttpResponse<String> response, int status, String code) throws Exception {
        JsonNode body = json(response, status);
        if (code.equals("VALIDATION_FAILED") || code.equals("DRAFT_NOT_PUBLISHABLE")) {
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "request_id", "errors");
            assertThat(body.path("errors").isArray()).isTrue();
            assertThat(body.path("errors").size()).isPositive();
        } else {
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "request_id");
        }
        assertThat(body.path("code").asText()).isEqualTo(code);
        assertThat(body.path("message").asText()).isNotBlank();
        assertThat(body.path("request_id").asText())
                .isEqualTo(response.headers().firstValue("X-Request-ID").orElseThrow());
        return body;
    }

    // 对新契约固定的业务文案逐项核对，避免正确 code 搭配误导消息。
    JsonNode problem(HttpResponse<String> response, int status, String code, String message) throws Exception {
        JsonNode body = problem(response, status, code);
        assertThat(body.path("message").asText()).isEqualTo(message);
        return body;
    }

    // 六项来源详情保持原始配置，不掺入旧草稿状态或生效默认值。
    void assertSource(JsonNode source, String apiId, String id, int base, long revision,
                      String state, ObjectNode content) {
        assertThat(source.propertyNames()).containsExactlyInAnyOrder(
                "id", "apiId", "baseVersionNumber", "revision", "state", "configuration");
        assertThat(source.path("id").asText()).isEqualTo(id);
        assertThat(source.path("apiId").asText()).isEqualTo(apiId);
        assertThat(source.path("baseVersionNumber").intValue()).isEqualTo(base);
        assertThat(source.path("revision").longValue()).isEqualTo(revision);
        assertThat(source.path("state").asText()).isEqualTo(state);
        assertThat(source.path("configuration")).isEqualTo(content);
        assertThat(source.path("configuration").has("timeoutDefaulted")).isFalse();
    }

    // 独立 Cookie 客户端经过真实认证、安全过滤器和随机端口服务。
    class Browser implements AutoCloseable {
        final HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();

        // 每个请求有明确上限，失败不会无限等待测试进程。
        HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(20));
        }

        // 读取不携带 CSRF，也不执行任何写入恢复。
        HttpResponse<String> get(String path) throws Exception {
            return send(request(path).GET());
        }

        // 使用当前 Cookie 会话获取服务端发布的 CSRF 令牌。
        String csrf() throws Exception {
            var response = get("/api/auth/csrf");
            assertThat(response.statusCode()).isEqualTo(200);
            return mapper.readTree(response.body()).path("token").asText();
        }

        // 文档生成器仅在内存核对原 Cookie 已脱敏，不把真实会话写入片段。
        String session() {
            return ((CookieManager) client.cookieHandler().orElseThrow()).getCookieStore().getCookies().stream()
                    .filter(cookie -> cookie.getName().equals("SESSION")).map(java.net.HttpCookie::getValue).findFirst().orElseThrow();
        }

        // 成功登录是后续新接口断言的前置事实。
        void login(String username) throws Exception {
            var response = send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(
                            "username=" + username + "&password=" + PASSWORD)));
            assertThat(response.statusCode()).isEqualTo(200);
        }

        // 普通管理写入总是显式发送请求头令牌。
        HttpResponse<String> write(String path, String method, String body) throws Exception {
            return send(jsonRequest(path, method, body, csrf()));
        }

        // 使用指定请求头令牌，便于验证失效令牌的拒绝顺序。
        HttpRequest.Builder jsonRequest(String path, String method, String body, String token) {
            return request(path).header("Content-Type", "application/json").header("X-CSRF-TOKEN", token)
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        }

        // 保留原始回执，测试自行检查接口承诺而非服务内部结果。
        HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        // 测试结束释放独立客户端及其连接。
        @Override
        public void close() {
            client.close();
        }
    }
}
