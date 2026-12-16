package platform.api.invocation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.hc.client5.http.classic.methods.HttpDelete;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPatch;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpPut;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import static platform.api.invocation.InvocationModels.*;

// 一次受理只发一个请求，总截止时间包含 DNS、正文收发和 JSON 校验。
@Component
class UpstreamClient implements DisposableBean {
    private final CloseableHttpClient client;
    private final ExecutorService executor;

    // 共享客户端禁用重试、跳转、认证、Cookie 和自动解压。
    UpstreamClient() {
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setConnectionConfigResolver(route -> ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofSeconds(120)).setSocketTimeout(Timeout.ofSeconds(120)).build()).build();
        client = HttpClients.custom().setConnectionManager(connections)
                .disableAutomaticRetries().disableRedirectHandling().disableCookieManagement()
                .disableContentCompression().disableAuthCaching().build();
        executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    // 最终等待边界控制总时限，超时同时取消请求和虚拟线程。
    UpstreamResponse execute(AdmittedCall call) {
        int seconds = call.published().timeoutSeconds();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        HttpUriRequestBase request = switch (call.published().method()) {
            case GET -> new HttpGet(call.target());
            case POST -> new HttpPost(call.target());
            case PUT -> new HttpPut(call.target());
            case PATCH -> new HttpPatch(call.target());
            case DELETE -> new HttpDelete(call.target());
        };
        call.body().ifPresent(body -> {
            request.setEntity(new ByteArrayEntity(body.bytes(), ContentType.APPLICATION_JSON));
            request.setHeader("Content-Type", "application/json");
        });
        request.setPath(call.target().getRawPath() + (call.target().getRawQuery() == null ? "" : "?" + call.target().getRawQuery()));
        request.setHeader("Accept", "application/json");
        request.setHeader("Accept-Encoding", "identity");
        call.published().upstreamToken().ifPresent(token -> request.setHeader("Authorization", token.authorizationValue()));
        request.setConfig(RequestConfig.custom().setAuthenticationEnabled(false).setHardCancellationEnabled(true)
                .setConnectTimeout(Timeout.ofSeconds(seconds)).setConnectionRequestTimeout(Timeout.ofSeconds(seconds))
                .setResponseTimeout(Timeout.ofSeconds(seconds)).build());
        var future = executor.submit(() -> read(request));
        try {
            var result = future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (System.nanoTime() >= deadline) throw new TimeoutException();
            return result;
        } catch (TimeoutException failure) { throw new InvocationProblem(504, "UPSTREAM_TIMEOUT"); }
        catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new InvocationProblem(500, "INVOCATION_FAILED");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof InvocationProblem problem) throw problem;
            if (failure.getCause() instanceof java.net.SocketTimeoutException)
                throw new InvocationProblem(504, "UPSTREAM_TIMEOUT");
            if (failure.getCause() instanceof IOException) throw new InvocationProblem(502, "UPSTREAM_CONNECTION_FAILED");
            throw new InvocationProblem(500, "INVOCATION_FAILED");
        } finally {
            request.cancel();
            future.cancel(true);
        }
    }

    // 资源处理器在返回前完整读取并验证原正文，绝不复制上游响应头。
    private UpstreamResponse read(HttpUriRequestBase request) throws IOException {
        return client.execute(request, response -> {
            int status = response.getCode();
            if (status >= 300 && status <= 399) throw new InvocationProblem(502, "UPSTREAM_REDIRECT_REJECTED");
            if (status == 204) return new UpstreamResponse(204, new byte[0]);
            if (status == 401 || status == 405 || status == 206)
                throw new InvocationProblem(502, "UPSTREAM_RESPONSE_INVALID");
            if (status < 200 || status > 599) throw new InvocationProblem(502, "UPSTREAM_RESPONSE_INVALID");
            try {
                var types = response.getHeaders("Content-Type");
                if (types.length != 1) throw new IllegalArgumentException("Invalid media type");
                var media = MediaType.parseMediaType(types[0].getValue());
                if (!media.getType().equalsIgnoreCase("application") || !(media.getSubtype().equalsIgnoreCase("json")
                        || media.getSubtype().toLowerCase(java.util.Locale.ROOT).endsWith("+json"))
                        || media.getCharset() != null && !media.getCharset().equals(StandardCharsets.UTF_8))
                    throw new IllegalArgumentException("Invalid media type");
                for (var encoding : response.getHeaders("Content-Encoding"))
                    if (!encoding.getValue().trim().equalsIgnoreCase("identity")) throw new IllegalArgumentException("Invalid encoding");
            } catch (IllegalArgumentException failure) { throw new InvocationProblem(502, "UPSTREAM_RESPONSE_INVALID"); }
            byte[] body = response.getEntity() == null ? new byte[0] : response.getEntity().getContent().readAllBytes();
            try { InvocationJson.check(InvocationJson.utf8(body)); }
            catch (RuntimeException | java.nio.charset.CharacterCodingException failure) {
                throw new InvocationProblem(502, "UPSTREAM_RESPONSE_INVALID");
            }
            return new UpstreamResponse(status, body);
        });
    }

    // Spring 关闭时同时释放网络池和虚拟线程执行器。
    @Override
    public void destroy() throws Exception {
        client.close();
        executor.shutdownNow();
    }
}
