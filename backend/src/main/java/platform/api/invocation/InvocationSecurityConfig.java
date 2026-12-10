package platform.api.invocation;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import platform.api.key.ApiKeyVerifier;
import tools.jackson.databind.ObjectMapper;

// 调用路径优先进入完全无会话的安全链，网页认证保持原配置。
@Configuration
class InvocationSecurityConfig {
    // 唯一调用入口自行认证 Key，不加载 Cookie 或保存网页认证状态。
    @Bean
    @Order(1)
    SecurityFilterChain invocationChain(HttpSecurity http, ApiKeyVerifier keys, ObjectMapper mapper) throws Exception {
        http.securityMatcher("/api/invoke", "/api/invoke/**")
                .securityContext(context -> context.securityContextRepository(new NullSecurityContextRepository()))
                .sessionManagement(session -> session.disable())
                .anonymous(anonymous -> anonymous.disable())
                .requestCache(cache -> cache.requestCache(new NullRequestCache()))
                .csrf(csrf -> csrf.disable()).cors(cors -> cors.disable())
                .formLogin(form -> form.disable()).httpBasic(basic -> basic.disable()).logout(logout -> logout.disable())
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterBefore(new ApiKeyHeaderFilter(keys, mapper), SecurityContextHolderFilter.class);
        return http.build();
    }
}
