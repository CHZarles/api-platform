package platform.identity;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.net.InetSocketAddress;
import java.net.http.HttpHeaders;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.HttpClients;

// 仅供隔离测试类使用，在 Spring 创建上游客户端前安装临时信任库。
final class HttpsUpstream implements AutoCloseable {
    enum Certificate {
        LOOPBACK("127.0.0.1", "IP"), LOCALHOST("localhost", "DNS");

        final String host;
        final String san;

        // 临时证书只含一种主机标识，便于单独检验名称不匹配。
        Certificate(String host, String type) {
            this.host = host;
            this.san = "SAN=" + type + ":" + host;
        }
    }

    record Request(String method, String target, HttpHeaders headers, byte[] body) {
        // 保存独立的原始字节快照。
        Request {
            body = body.clone();
        }

        // 各次断言不共享可写的正文。
        @Override
        public byte[] body() {
            return body.clone();
        }

        // 测试失败时不展开私有目标、认证头或正文。
        @Override
        public String toString() {
            return "Request[method=" + method + "]";
        }
    }

    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final Map<String, String> previous = new HashMap<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpsServer server;
    private final Path keyFile;
    private final Certificate certificate;

    // 固定回包的测试沿用原有 JSON 响应。
    HttpsUpstream(Path directory, byte[] payload) throws Exception {
        this(directory, exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
        });
    }

    // 使用带回环地址 SAN 的临时证书，独立处理并发请求并在记录后交给测试回包。
    HttpsUpstream(Path directory, HttpHandler reply) throws Exception {
        this(directory, reply, Certificate.LOOPBACK);
    }

    // 只改变证书名称与匹配的访问地址，不修改客户端校验策略。
    HttpsUpstream(Path directory, HttpHandler reply, Certificate certificate) throws Exception {
        this.certificate = certificate;
        keyFile = Files.write(directory.resolve("token.key"), Base64.getEncoder().encode(new SecureRandom().generateSeed(32)));
        var store = directory.resolve("server.p12");
        String password = UUID.randomUUID().toString();
        var keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "upstream", "-keyalg", "EC", "-dname", "CN=Test Upstream",
                "-ext", "BC=ca:true", "-ext", certificate.san, "-validity", "1",
                "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass:env", "STORE_PASSWORD");
        keytool.environment().put("STORE_PASSWORD", password);
        if (keytool.inheritIO().start().waitFor() != 0) throw new IllegalStateException("Test certificate generation failed");

        var keys = KeyStore.getInstance(store.toFile(), password.toCharArray());
        var trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("upstream", keys.getCertificate("upstream"));
        var trustFile = directory.resolve("trust.p12");
        try (var output = Files.newOutputStream(trustFile)) {
            trust.store(output, password.toCharArray());
        }
        SSLContext.getDefault();
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, password.toCharArray());
        var tls = SSLContext.getInstance("TLS");
        tls.init(managers.getKeyManagers(), null, null);
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try (exchange) {
                if (exchange.getRequestURI().toString().equals("/health")) {
                    exchange.sendResponseHeaders(204, -1);
                    return;
                }
                requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                        HttpHeaders.of(exchange.getRequestHeaders(), (name, value) -> true),
                        exchange.getRequestBody().readAllBytes()));
                reply.handle(exchange);
            }
        });
        server.start();
        Map.of("javax.net.ssl.trustStore", trustFile.toString(), "javax.net.ssl.trustStoreType", "PKCS12",
                "javax.net.ssl.trustStorePassword", password)
                .forEach((name, value) -> previous.put(name, System.setProperty(name, value)));
    }

    // 返回测试应用启动时加载的密钥文件路径。
    String keyFile() {
        return keyFile.toString();
    }

    // 只公开本次随机端口上的 HTTPS 原点。
    String origin() {
        return "https://" + certificate.host + ":" + server.getAddress().getPort();
    }

    // 用与正式客户端相同的默认 TLS 和主机名校验完成真实握手。
    int healthStatus() throws Exception {
        return healthStatus(origin());
    }

    // 可对同一监听端口使用不同主机名，区分握手校验失败和连接拒绝。
    int healthStatus(String origin) throws Exception {
        try (var client = HttpClients.createDefault()) {
            return client.execute(new HttpGet(origin + "/health"), response -> response.getCode());
        }
    }

    // 保留所有业务请求，排除独立健康检查。
    List<Request> requests() {
        return List.copyOf(requests);
    }

    // 关闭监听并恢复测试前的 JVM 信任设置。
    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
        previous.forEach((name, value) -> {
            if (value == null) System.clearProperty(name);
            else System.setProperty(name, value);
        });
    }
}
