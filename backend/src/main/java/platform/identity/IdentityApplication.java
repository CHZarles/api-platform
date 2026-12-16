package platform.identity;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import platform.api.UpstreamTokenCodec;
import platform.identity.bootstrap.BootstrapProperties;

// @SpringBootApplication 表示这是 Spring Boot 的主类。
// 显式扫描身份、草稿、目录、个人 Key 和调用组件及其持久化实体。
@SpringBootApplication(scanBasePackages = {"platform.identity", "platform.api.draft", "platform.api.catalog", "platform.api.key", "platform.api.invocation"})
@EntityScan(basePackages = {"platform.identity", "platform.api.draft", "platform.api.key", "platform.api.invocation"})
// 让 Spring 读取 bootstrap.admin.username 和 bootstrap.admin.password 配置。
@EnableConfigurationProperties(BootstrapProperties.class)
public class IdentityApplication {

    // 启动时只读取一次部署密钥，未配置时保留无认证能力。
    @Bean
    UpstreamTokenCodec upstreamTokenCodec(Environment environment) {
        return new UpstreamTokenCodec(environment.getProperty("api.upstream-token.key-file"));
    }

    // 程序入口。SpringApplication.run 会启动整个应用。
    public static void main(String[] args) {
        SpringApplication.run(IdentityApplication.class, args);
    }
}
