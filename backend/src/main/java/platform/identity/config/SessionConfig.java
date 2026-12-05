package platform.identity.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.session.jdbc.config.annotation.web.http.EnableJdbcHttpSession;

// @Configuration：这个类定义交给 Spring 管理的配置。
// @EnableJdbcHttpSession：让会话数据存到 PostgreSQL 的 SPRING_SESSION 表里。
// maxInactiveIntervalInSeconds = 43200（12 小时）：
//   两次请求之间的最大空闲时间，超过就算过期。
@Configuration
@EnableJdbcHttpSession(maxInactiveIntervalInSeconds = 43200)
public class SessionConfig {
}
