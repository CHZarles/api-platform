package platform.identity.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

// @Configuration：这个类定义交给 Spring 管理的配置。
@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/docs/").setViewName("forward:/docs/index.html");
    }

    // 给所有 /api 响应加上两个公共响应头：
    //   X-Request-ID：调用入口始终新生成；其他入口沿用已有编号或新生成。
    //   Cache-Control: no-store：禁止浏览器缓存这些接口的响应。
    @Bean
    public FilterRegistrationBean<OncePerRequestFilter> apiHeadersFilter() {
        OncePerRequestFilter filter = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                    throws ServletException, IOException {
                boolean invocation = request.getServletPath().equals("/api/invoke")
                        || request.getServletPath().startsWith("/api/invoke/");
                String requestId = invocation ? null : request.getHeader("X-Request-ID");
                if (requestId == null || requestId.isBlank()) {
                    requestId = UUID.randomUUID().toString();
                }
                request.setAttribute("requestId", requestId);
                response.setHeader("X-Request-ID", requestId);
                response.setHeader("Cache-Control", "no-store");
                if (invocation) response.setHeader("X-API-Response-Source", "platform");
                chain.doFilter(request, response);
            }
        };
        FilterRegistrationBean<OncePerRequestFilter> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/api/*");
        // 先于安全和会话过滤器执行，确保公共响应头在写响应体之前就位。
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }
}
