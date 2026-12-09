package platform.identity;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import platform.identity.bootstrap.BootstrapProperties;

// @SpringBootApplication 表示这是 Spring Boot 的主类。
// 显式扫描身份、草稿和目录组件，持久化实体仍限于身份与草稿包。
@SpringBootApplication(scanBasePackages = {"platform.identity", "platform.api.draft", "platform.api.catalog"})
@EntityScan(basePackages = {"platform.identity", "platform.api.draft"})
// 让 Spring 读取 bootstrap.admin.username 和 bootstrap.admin.password 配置。
@EnableConfigurationProperties(BootstrapProperties.class)
public class IdentityApplication {

    // 程序入口。SpringApplication.run 会启动整个应用。
    public static void main(String[] args) {
        SpringApplication.run(IdentityApplication.class, args);
    }
}
