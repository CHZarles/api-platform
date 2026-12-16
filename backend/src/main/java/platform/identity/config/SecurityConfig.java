package platform.identity.config;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;
import platform.identity.auth.PasswordUpgradeAuthenticationProvider;
import platform.identity.auth.PlatformUserDetailsService;
import platform.identity.auth.SessionService;
import platform.identity.auth.web.ApiAccessDeniedHandler;
import platform.identity.auth.web.ApiAuthenticationEntryPoint;
import platform.identity.auth.web.AuthController;
import platform.identity.auth.web.AuthFailureHandler;
import platform.identity.auth.web.AuthSuccessHandler;
import platform.identity.auth.web.LoginAuthenticationFilter;
import platform.identity.auth.web.SessionValidationFilter;
import platform.identity.auth.web.PasswordChangeRequiredFilter;
import tools.jackson.databind.ObjectMapper;

// @Configuration：这个类定义交给 Spring 管理的安全配置。
@Configuration
public class SecurityConfig {

    @Bean
    public PasswordUpgradeAuthenticationProvider authenticationProvider(PlatformUserDetailsService users,
                                                                        PasswordEncoder passwordEncoder) {
        return new PasswordUpgradeAuthenticationProvider(users, passwordEncoder);
    }

    // 暴露全局 AuthenticationManager，供登录过滤器使用。
    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration configuration) throws Exception {
        return configuration.getAuthenticationManager();
    }

    // 定义哪些路径需要登录、哪些路径可以匿名访问。
    @Bean
    @Order(2)
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   AuthSuccessHandler successHandler,
                                                   AuthFailureHandler failureHandler,
                                                   ApiAuthenticationEntryPoint entryPoint,
                                                   ApiAccessDeniedHandler accessDeniedHandler,
                                                   AuthenticationManager authenticationManager,
                                                   Clock clock, ObjectMapper objectMapper, JdbcTemplate jdbc) throws Exception {
        LoginAuthenticationFilter loginFilter = new LoginAuthenticationFilter(authenticationManager);
        loginFilter.setAuthenticationSuccessHandler(successHandler);
        loginFilter.setAuthenticationFailureHandler(failureHandler);
        var publicRequests = new OrRequestMatcher(
                PathPatternRequestMatcher.pathPattern("/api/auth/csrf"),
                PathPatternRequestMatcher.pathPattern("/api/auth/login"),
                PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/docs/"),
                PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/docs/index.html"),
                PathPatternRequestMatcher.pathPattern(HttpMethod.HEAD, "/docs/"),
                PathPatternRequestMatcher.pathPattern(HttpMethod.HEAD, "/docs/index.html"));
        SessionValidationFilter sessionValidation = new SessionValidationFilter(
                new NegatedRequestMatcher(publicRequests), clock, objectMapper, jdbc);

        http
                // 启用 CSRF 防护，令牌保存在会话里（默认方式）。
                .csrf(csrf -> {
                    csrf.csrfTokenRequestHandler(new CsrfTokenRequestHandler() {
                        private final XorCsrfTokenRequestAttributeHandler delegate = new XorCsrfTokenRequestAttributeHandler();

                        // 所有路由继续使用框架的 XOR 令牌发布语义。
                        @Override
                        public void handle(jakarta.servlet.http.HttpServletRequest request, jakarta.servlet.http.HttpServletResponse response,
                                           java.util.function.Supplier<CsrfToken> token) {
                            delegate.handle(request, response, token);
                        }

                        // Key、下架、归档和工作来源写入只接受请求头，保留完整正文供路由验证。
                        @Override
                        public String resolveCsrfTokenValue(jakarta.servlet.http.HttpServletRequest request, CsrfToken token) {
                            String path = request.getServletPath();
                            boolean adminLifecycle = path.startsWith("/api/admin/apis/")
                                    && (path.endsWith("/unpublish") || path.endsWith("/archive"));
                            boolean headerOnlyPost = request.getMethod().equals("POST")
                                    && (path.equals("/api/keys") || path.startsWith("/api/keys/") || adminLifecycle);
                            boolean workingWrite = (request.getMethod().equals("POST") || request.getMethod().equals("PUT"))
                                    && path.startsWith("/api/admin/apis/") && path.contains("/working-drafts");
                            if ((headerOnlyPost || workingWrite) && request.getHeader(token.getHeaderName()) == null) return null;
                            return delegate.resolveCsrfTokenValue(request, token);
                        }
                    });
                })
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(publicRequests).permitAll()
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        .requestMatchers("/api/keys", "/api/keys/**").hasRole("USER")
                        .requestMatchers("/api/invocation-records").hasRole("USER")
                        .anyRequest().authenticated())
                .addFilterBefore(sessionValidation, CsrfFilter.class)
                .addFilterAfter(new PasswordChangeRequiredFilter(objectMapper), CsrfFilter.class)
                .addFilterAt(loginFilter, UsernamePasswordAuthenticationFilter.class)
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(accessDeniedHandler));
        return http.build();
    }

    // 配置会话 Cookie 的作用范围、HTTPS 标记和认证后的有效期。
    @Bean
    public CookieSerializer cookieSerializer(Clock clock, @Value("${identity.session.secure-cookie}") boolean forceSecure) {
        DefaultCookieSerializer serializer = new DefaultCookieSerializer() {
            // 匿名会话和退出沿用框架默认行为，认证会话按原截止时间签发。
            @Override
            public void writeCookieValue(CookieValue cookieValue) {
                // Spring Session 在删除数据库记录前就标记了 Cookie 待清除。
                if (cookieValue.getCookieMaxAge() == 0 && Boolean.TRUE.equals(cookieValue.getRequest()
                        .getAttribute(AuthController.LOGOUT_REVOCATION_FAILED_ATTRIBUTE))) {
                    return;
                }
                if (cookieValue.getCookieMaxAge() != 0) {
                    Instant expiresAt = SessionService.currentExpiresAt(cookieValue.getRequest());
                    if (expiresAt != null) {
                        long remainingSeconds = Duration.between(clock.instant(), expiresAt).toSeconds();
                        cookieValue.setCookieMaxAge((int) Math.clamp(remainingSeconds, 0, Integer.MAX_VALUE));
                    }
                }
                super.writeCookieValue(cookieValue);
            }
        };
        serializer.setCookiePath("/api");
        serializer.setUseHttpOnlyCookie(true);
        if (forceSecure) {
            serializer.setUseSecureCookie(true);
        }
        return serializer;
    }
}
