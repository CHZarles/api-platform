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

        String requestBody = form.replaceFirst("(&password=)[^&]*$", "$1REDACTED_PASSWORD");
        exchange.headers().firstValue("Content-Type").ifPresent(value -> responseHeaders.set("Content-Type", value));
        exchange.headers().firstValue("Cache-Control").ifPresent(value -> responseHeaders.set("Cache-Control", value));
        exchange.headers().firstValue("X-Request-ID").ifPresent(value -> responseHeaders.set("X-Request-ID", value));
        for (String cookie : exchange.headers().allValues("Set-Cookie")) {
            assertThat(cookie).startsWith("SESSION=").contains(";");
            responseHeaders.add(HttpHeaders.SET_COOKIE, cookie.replaceFirst("^SESSION=[^;]+", "SESSION=REDACTED_SESSION_ID"));
        }

        String responseBody = exchange.body();
        if (name.equals("csrf")) {
            ObjectNode json = (ObjectNode) mapper.readTree(responseBody);
            token = json.get("token").asText();
            json.put("token", "REDACTED_CSRF_TOKEN");
            responseBody = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(json);
        }

        String sanitized = requestHeaders.toString() + requestBody + responseHeaders + responseBody;
        if (!form.isEmpty()) {
            assertThat(requestBody.endsWith("&password=REDACTED_PASSWORD") && !requestBody.equals(form))
                    .as("password field was redacted").isTrue();
            assertThat(sanitized.contains(form.substring(form.indexOf("&password=") + "&password=".length())))
                    .as("example contains the original password").isFalse();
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
                URI.create("https://api.example.invalid" + exchange.request().uri().getRawPath()),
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
