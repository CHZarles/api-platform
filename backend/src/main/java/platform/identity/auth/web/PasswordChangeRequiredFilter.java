package platform.identity.auth.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import platform.identity.auth.SessionPrincipal;
import tools.jackson.databind.ObjectMapper;

public final class PasswordChangeRequiredFilter extends OncePerRequestFilter {
    private final ObjectMapper mapper;

    // 错误仍沿用所有 API 的公共 JSON 格式。
    public PasswordChangeRequiredFilter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    // 只限制 API，不影响公共静态文档。
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getServletPath().startsWith("/api/");
    }

    // 位于 CSRF 之后、登录和授权之前，不能由 permitAll 绕过待改密限制。
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof SessionPrincipal principal) {
            String path = request.getServletPath();
            boolean read = request.getMethod().equals("GET") || request.getMethod().equals("HEAD");
            boolean change = request.getMethod().equals("POST") && path.equals("/api/auth/change-password");
            boolean allowed = read && (path.equals("/api/auth/me") || path.equals("/api/auth/csrf"))
                    || request.getMethod().equals("POST") && path.equals("/api/auth/logout") || change;
            if (principal.mustChangePassword() && !allowed) {
                ErrorResponses.write(mapper, response, 403, "PASSWORD_CHANGE_REQUIRED", "请先设置新密码。",
                        ErrorResponses.requestId(request));
                return;
            }
            if (!principal.mustChangePassword() && change) {
                ErrorResponses.write(mapper, response, 403, "PASSWORD_CHANGE_NOT_REQUIRED", "当前账号无需强制改密。",
                        ErrorResponses.requestId(request));
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
