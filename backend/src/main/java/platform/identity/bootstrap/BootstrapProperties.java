package platform.identity.bootstrap;

import org.springframework.boot.context.properties.ConfigurationProperties;

// record 是一种只存放数据的简化类写法。
// Spring 从配置里填充这些值：
//   bootstrap.admin.username  ->  username
//   bootstrap.admin.password  ->  password
@ConfigurationProperties(prefix = "bootstrap.admin")
public record BootstrapProperties(String username, String password) {
}
