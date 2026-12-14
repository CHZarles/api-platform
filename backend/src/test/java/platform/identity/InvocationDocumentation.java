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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.restdocs.http.HttpDocumentation.httpRequest;
import static org.springframework.restdocs.http.HttpDocumentation.httpResponse;

final class InvocationDocumentation {
    // 调用示例单独处理 Bearer 头，不改变已有会话示例的脱敏流程。
    private InvocationDocumentation() { }

    // 仅在行为断言通过后记录交互，秘密在交给文档写入器前替换。
    static void document(String name, HttpResponse<byte[]> exchange, String secret) throws Exception {
        document(name, exchange, exchange.body(), new byte[0], secret);
    }

    // 已断言的 POST 原正文随真实回执生成示例，不再发起调用。
    static void documentPost(String name, HttpResponse<byte[]> exchange, byte[] requestBody, String secret) throws Exception {
        document(name, exchange, exchange.body(), requestBody, secret);
    }

    // HTTP 边界已解析的 UTF-8 JSON 同样使用 Bearer 脱敏和原回执头。
    static void documentText(String name, HttpResponse<String> exchange, String secret) throws Exception {
        document(name, exchange, exchange.body().getBytes(StandardCharsets.UTF_8), new byte[0], secret);
    }

    // 仅凭已断言回执构造示例，不另发调用。
    private static void document(String name, HttpResponse<?> exchange, byte[] body, byte[] requestBody, String secret) throws Exception {
        HttpHeaders requestHeaders = new HttpHeaders();
        exchange.request().headers().firstValue("Accept").ifPresent(value -> requestHeaders.set("Accept", value));
        exchange.request().headers().firstValue("Content-Type").ifPresent(value -> requestHeaders.set("Content-Type", value));
        if (exchange.request().headers().firstValue("Authorization").isPresent()) {
            requestHeaders.set("Authorization", "Bearer REDACTED_API_KEY");
        }
        HttpHeaders responseHeaders = new HttpHeaders();
        for (String header : List.of("Content-Type", "Cache-Control", "X-Request-ID", "X-API-Response-Source",
                "X-API-ID", "X-API-Version", "WWW-Authenticate")) {
            exchange.headers().firstValue(header).ifPresent(value -> responseHeaders.set(header, value));
        }
        URI original = exchange.request().uri();
        URI uri = URI.create("https://api.example.invalid" + original.getRawPath()
                + (original.getRawQuery() == null ? "" : "?" + original.getRawQuery()));
        String sanitized = uri + requestHeaders.toString() + responseHeaders
                + new String(requestBody, StandardCharsets.UTF_8) + new String(body, StandardCharsets.UTF_8);
        if (secret != null && !secret.isEmpty()) {
            assertThat(!sanitized.contains(secret)).as("Invocation example omits the original credential").isTrue();
        }
        assertThat(exchange.headers().allValues("Set-Cookie").isEmpty())
                .as("Invocation examples do not expose a session Cookie").isTrue();
        OperationRequest request = new OperationRequestFactory().create(uri,
                HttpMethod.valueOf(exchange.request().method()), requestBody, requestHeaders, List.of());
        OperationResponse response = new OperationResponseFactory().create(HttpStatusCode.valueOf(exchange.statusCode()),
                responseHeaders, body);
        ManualRestDocumentation documentation = new ManualRestDocumentation();
        documentation.beforeTest(ApiInvocationBoundaryTests.class, name);
        try {
            RestDocumentationContext context = documentation.beforeOperation();
            Map<String, Object> attributes = new HashMap<>();
            attributes.put(RestDocumentationContext.class.getName(), context);
            var format = TemplateFormats.asciidoctor();
            attributes.put(WriterResolver.class.getName(), new StandardWriterResolver(
                    new RestDocumentationContextPlaceholderResolverFactory(), "UTF-8", format));
            attributes.put(TemplateEngine.class.getName(), new MustacheTemplateEngine(new StandardTemplateResourceResolver(format)));
            new RestDocumentationGenerator<OperationRequest, OperationResponse>(name, value -> value, value -> value,
                    httpRequest(), httpResponse()).handle(request, response, attributes);
        } finally {
            documentation.afterTest();
        }
    }
}
