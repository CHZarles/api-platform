package platform.identity.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;
import org.springframework.session.web.http.CookieHttpSessionIdResolver;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.HttpSessionIdResolver;
import org.springframework.session.jdbc.config.annotation.web.http.EnableJdbcHttpSession;

// @Configuration：这个类定义交给 Spring 管理的配置。
// @EnableJdbcHttpSession：让会话数据存到 PostgreSQL 的 SPRING_SESSION 表里。
// maxInactiveIntervalInSeconds = 43200（12 小时）：
//   两次请求之间的最大空闲时间，超过就算过期。
@Configuration
@EnableJdbcHttpSession(maxInactiveIntervalInSeconds = 43200)
public class SessionConfig {

    // 调用路径不解析或回写网页 Cookie，其余路径沿用现有 Cookie 序列化器。
    @Bean
    HttpSessionIdResolver httpSessionIdResolver(CookieSerializer cookieSerializer) {
        var cookies = new CookieHttpSessionIdResolver();
        cookies.setCookieSerializer(cookieSerializer);
        return new HttpSessionIdResolver() {
            // 调用请求不向 Spring Session 提供任何 Cookie 中的会话编号。
            @Override
            public java.util.List<String> resolveSessionIds(jakarta.servlet.http.HttpServletRequest request) {
                return isInvocation(request) ? java.util.List.of() : cookies.resolveSessionIds(request);
            }

            // 调用响应不能签发网页登录会话 Cookie。
            @Override
            public void setSessionId(jakarta.servlet.http.HttpServletRequest request,
                                     jakarta.servlet.http.HttpServletResponse response, String sessionId) {
                if (!isInvocation(request)) cookies.setSessionId(request, response, sessionId);
            }

            // 调用响应不能因错误子路径撤销调用者的网页 Cookie。
            @Override
            public void expireSession(jakarta.servlet.http.HttpServletRequest request,
                                      jakarta.servlet.http.HttpServletResponse response) {
                if (!isInvocation(request)) cookies.expireSession(request, response);
            }

            // 调用范围包含固定入口及其后备错误子路径。
            private boolean isInvocation(jakarta.servlet.http.HttpServletRequest request) {
                String path = request.getServletPath();
                return path.equals("/api/invoke") || path.startsWith("/api/invoke/");
            }
        };
    }
}
