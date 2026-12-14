package platform.identity;

import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.restdocs.ManualRestDocumentation;
import org.springframework.restdocs.RestDocumentationContext;
import org.springframework.restdocs.generate.RestDocumentationGenerator;
import org.springframework.restdocs.operation.OperationRequest;
import org.springframework.restdocs.operation.OperationRequestFactory;
import org.springframework.restdocs.operation.OperationResponse;
import org.springframework.restdocs.operation.OperationResponseFactory;
import org.springframework.restdocs.snippet.RestDocumentationContextPlaceholderResolverFactory;
import org.springframework.restdocs.snippet.StandardWriterResolver;
import org.springframework.restdocs.snippet.WriterResolver;
import org.springframework.restdocs.templates.StandardTemplateResourceResolver;
import org.springframework.restdocs.templates.TemplateEngine;
import org.springframework.restdocs.templates.TemplateFormats;
import org.springframework.restdocs.templates.mustache.MustacheTemplateEngine;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.restdocs.http.HttpDocumentation.httpRequest;
import static org.springframework.restdocs.http.HttpDocumentation.httpResponse;

final class AuthDocumentation {

    private AuthDocumentation() {
    }

    static void document(String name, HttpResponse<String> exchange, String session, String form,
                         ObjectMapper mapper) throws Exception {
        String requestBody = form.replaceFirst("(&password=)[^&]*$", "$1REDACTED_PASSWORD");
        String password = null;
        if (!form.isEmpty()) {
            assertThat(requestBody.endsWith("&password=REDACTED_PASSWORD") && !requestBody.equals(form))
                    .as("password field was redacted").isTrue();
            password = form.substring(form.indexOf("&password=") + "&password=".length());
        }
        write(name, exchange, session, requestBody, password, mapper);
    }

    static void documentJson(String name, HttpResponse<String> exchange, String session, String json,
                             ObjectMapper mapper) throws Exception {
        ObjectNode body = (ObjectNode) mapper.readTree(json);
        String field = body.has("temporaryPassword") ? "temporaryPassword" : body.has("newPassword") ? "newPassword" : "password";
        String password = body.path(field).asText();
        assertThat(password).as("original JSON password").isNotEmpty();
        body.put(field, "REDACTED_PASSWORD");
        String requestBody = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(body);
        write(name, exchange, session, requestBody, password, mapper);
    }

    // 状态接口只记录布尔值，沿用统一的 Cookie 和令牌脱敏。
    static void documentStatus(String name, HttpResponse<String> exchange, String session, boolean enabled,
                               ObjectMapper mapper) throws Exception {
        write(name, exchange, session, "{\"enabled\":" + enabled + "}", null, mapper);
    }

    // 角色示例只含公开枚举值，Cookie 和令牌仍走统一脱敏。
    static void documentRole(String name, HttpResponse<String> exchange, String session, String role,
                             ObjectMapper mapper) throws Exception {
        write(name, exchange, session, "{\"role\":\"" + role + "\"}", null, mapper);
    }

    // 草稿示例仅使用测试构造的无敏感配置，沿用 Cookie 和令牌脱敏。
    static void documentDraft(String name, HttpResponse<String> exchange, String session, String requestBody,
                              ObjectMapper mapper) throws Exception {
        write(name, exchange, session, requestBody, null, mapper);
    }

    // 目录示例来自已断言的只读交互，沿用统一 Cookie 和令牌脱敏。
    static void documentCatalog(String name, HttpResponse<String> exchange, String session,
                                ObjectMapper mapper) throws Exception {
        write(name, exchange, session, "", null, mapper);
    }

    // Key 的断言通过后先在内存脱敏，再交给公共示例写入器。
    static void documentKey(String name, HttpResponse<String> exchange, String session, String requestBody,
                            ObjectMapper mapper) throws Exception {
        String responseBody = exchange.body();
        String secret = null;
        try {
            var body = mapper.readTree(responseBody);
            if (body != null && body.has("secret")) {
                assertThat(body.isObject() && body.path("secret").isString()).as("Key example has a string secret; body omitted").isTrue();
                secret = body.path("secret").asText();
                ((ObjectNode) body).put("secret", "REDACTED_API_KEY");
                responseBody = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(body);
                assertThat(!secret.isEmpty() && !responseBody.contains(secret)).as("Key example secret is redacted").isTrue();
            }
        } catch (tools.jackson.core.JacksonException failure) {
            throw new AssertionError("Key example response is invalid JSON; body omitted");
        }
        write(name, exchange, session, requestBody, secret, mapper, responseBody);
    }

    // 既有示例保持原来源，Key 示例使用已脱敏的响应副本。
    private static void write(String name, HttpResponse<String> exchange, String session, String requestBody,
                              String password, ObjectMapper mapper) throws Exception {
        write(name, exchange, session, requestBody, password, mapper, exchange.body());
    }

    // 只有脱敏后的头和正文才交给 REST Docs，写盘前检查全部秘密标记。
    private static void write(String name, HttpResponse<String> exchange, String session, String requestBody,
                              String password, ObjectMapper mapper, String responseBody) throws Exception {
        HttpHeaders requestHeaders = new HttpHeaders();
        HttpHeaders responseHeaders = new HttpHeaders();
        exchange.request().headers().firstValue("Content-Type").ifPresent(value -> requestHeaders.set("Content-Type", value));
        String token = exchange.request().headers().firstValue("X-CSRF-TOKEN").orElse("");
        if (!token.isEmpty()) {
            requestHeaders.set("X-CSRF-TOKEN", "REDACTED_CSRF_TOKEN");
        }
        if (session != null) {
            assertThat(session).isNotBlank();
            requestHeaders.set(HttpHeaders.COOKIE, "SESSION=REDACTED_SESSION_ID");
        }

        exchange.headers().firstValue("Content-Type").ifPresent(value -> responseHeaders.set("Content-Type", value));
        exchange.headers().firstValue("Cache-Control").ifPresent(value -> responseHeaders.set("Cache-Control", value));
        exchange.headers().firstValue("X-Request-ID").ifPresent(value -> responseHeaders.set("X-Request-ID", value));
        exchange.headers().firstValue("Location").ifPresent(value -> responseHeaders.set("Location", value));
        exchange.headers().firstValue("WWW-Authenticate").ifPresent(value -> responseHeaders.set("WWW-Authenticate", value));
        for (String cookie : exchange.headers().allValues("Set-Cookie")) {
            assertThat(cookie.startsWith("SESSION=") && cookie.contains(";")).as("Session Cookie has expected format; value omitted").isTrue();
            responseHeaders.add(HttpHeaders.SET_COOKIE, cookie.replaceFirst("^SESSION=[^;]+", "SESSION=REDACTED_SESSION_ID"));
        }

        if (name.equals("csrf")) {
            ObjectNode json = (ObjectNode) mapper.readTree(responseBody);
            token = json.get("token").asText();
            json.put("token", "REDACTED_CSRF_TOKEN");
            responseBody = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(json);
        }

        String sanitized = requestHeaders.toString() + requestBody + responseHeaders + responseBody;
        if (password != null) {
            assertThat(sanitized.contains(password)).as("example contains the original password").isFalse();
        }
        if (!token.isEmpty()) {
            assertThat(sanitized.contains(token)).as("example contains the original CSRF token").isFalse();
        }
        if (session != null) {
            assertThat(sanitized.contains(session)).as("example contains the original request session ID").isFalse();
        }
        for (String cookie : exchange.headers().allValues("Set-Cookie")) {
            String value = cookie.substring("SESSION=".length(), cookie.indexOf(';'));
            if (!value.isEmpty()) {
                assertThat(sanitized.contains(value)).as("example contains the original response session ID").isFalse();
            }
        }

        OperationRequest request = new OperationRequestFactory().create(
                URI.create("https://api.example.invalid" + exchange.request().uri().getRawPath()
                        + (exchange.request().uri().getRawQuery() == null ? "" : "?" + exchange.request().uri().getRawQuery())),
                HttpMethod.valueOf(exchange.request().method()), requestBody.getBytes(StandardCharsets.UTF_8),
                requestHeaders, List.of());
        OperationResponse response = new OperationResponseFactory().create(HttpStatusCode.valueOf(exchange.statusCode()),
                responseHeaders, responseBody.getBytes(StandardCharsets.UTF_8));
        ManualRestDocumentation documentation = new ManualRestDocumentation();
        documentation.beforeTest(AuthApiTests.class, name);
        try {
            RestDocumentationContext context = documentation.beforeOperation();
            Map<String, Object> attributes = new HashMap<>();
            attributes.put(RestDocumentationContext.class.getName(), context);
            var format = TemplateFormats.asciidoctor();
            attributes.put(WriterResolver.class.getName(), new StandardWriterResolver(
                    new RestDocumentationContextPlaceholderResolverFactory(), "UTF-8", format));
            attributes.put(TemplateEngine.class.getName(), new MustacheTemplateEngine(new StandardTemplateResourceResolver(format)));
            new RestDocumentationGenerator<OperationRequest, OperationResponse>(name, value -> value, value -> value,
                    httpRequest(), httpResponse())
                    .handle(request, response, attributes);
        } finally {
            documentation.afterTest();
        }
    }
}
