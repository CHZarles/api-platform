package platform.identity.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;
import platform.identity.auth.SessionService;
import platform.identity.auth.web.ApiAccessDeniedHandler;
import platform.identity.auth.web.ApiAuthenticationEntryPoint;
import platform.identity.auth.web.AuthFailureHandler;
import platform.identity.auth.web.AuthSuccessHandler;
import platform.identity.auth.web.LoginAuthenticationFilter;
import platform.identity.auth.web.SessionValidationFilter;
import tools.jackson.databind.ObjectMapper;

// @Configuration：这个类定义交给 Spring 管理的安全配置。
@Configuration
public class SecurityConfig {

    // 暴露全局 AuthenticationManager，供登录过滤器使用。
    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration configuration) throws Exception {
        return configuration.getAuthenticationManager();
    }

    // 定义哪些路径需要登录、哪些路径可以匿名访问。
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   AuthSuccessHandler successHandler,
                                                   AuthFailureHandler failureHandler,
                                                   ApiAuthenticationEntryPoint entryPoint,
                                                   ApiAccessDeniedHandler accessDeniedHandler,
                                                   AuthenticationManager authenticationManager,
                                                   SessionService sessionService, Clock clock,
                                                   ObjectMapper objectMapper) throws Exception {
        LoginAuthenticationFilter loginFilter = new LoginAuthenticationFilter(authenticationManager);
        loginFilter.setAuthenticationSuccessHandler(successHandler);
        loginFilter.setAuthenticationFailureHandler(failureHandler);
        SessionValidationFilter sessionValidation = new SessionValidationFilter(new OrRequestMatcher(
                PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/api/auth/me"),
                PathPatternRequestMatcher.pathPattern(HttpMethod.HEAD, "/api/auth/me"),
                PathPatternRequestMatcher.pathPattern(HttpMethod.POST, "/api/auth/logout")),
                sessionService, clock, objectMapper);

        http
                // 启用 CSRF 防护，令牌保存在会话里（默认方式）。
                .csrf(csrf -> {
                })
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/auth/csrf", "/api/auth/login").permitAll()
                        .anyRequest().authenticated())
                .addFilterBefore(sessionValidation, CsrfFilter.class)
                .addFilterAt(loginFilter, UsernamePasswordAuthenticationFilter.class)
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(accessDeniedHandler));
        return http.build();
    }

    // 会话 Cookie 的设置：路径为 /api，并带 HttpOnly。
    @Bean
    public CookieSerializer cookieSerializer() {
        DefaultCookieSerializer serializer = new DefaultCookieSerializer();
        serializer.setCookiePath("/api");
        serializer.setUseHttpOnlyCookie(true);
        return serializer;
    }
}
