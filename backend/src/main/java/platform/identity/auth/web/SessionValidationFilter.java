package platform.identity.auth.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.SessionService;
import tools.jackson.databind.ObjectMapper;

public final class SessionValidationFilter extends OncePerRequestFilter {

    private final RequestMatcher protectedRequests;
    private final SessionService sessionService;
    private final Clock clock;
    private final ObjectMapper objectMapper;

    // 接收受保护路径、会话服务、时钟和错误响应所需的 JSON 工具。
    public SessionValidationFilter(RequestMatcher protectedRequests, SessionService sessionService,
                                   Clock clock, ObjectMapper objectMapper) {
        this.protectedRequests = protectedRequests;
        this.sessionService = sessionService;
        this.clock = clock;
        this.objectMapper = objectMapper;
    }

    // 仅检查受保护接口，允许匿名会话获取令牌和登录。
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !protectedRequests.matches(request);
    }

    // 在 CSRF 检查前验证认证身份和截止时间，通过后把截止时间交给后续处理。
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        Instant expiresAt = authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof SessionPrincipal
                ? sessionService.currentExpiresAt(request) : null;
        if (expiresAt == null) {
            HttpSession session = authentication == null ? null : request.getSession(false);
            if (session != null) {
                session.invalidate();
            }
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_UNAUTHORIZED,
                    "AUTHENTICATION_REQUIRED", "请先登录。", ErrorResponses.requestId(request));
            return;
        }
        if (!clock.instant().isBefore(expiresAt)) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_UNAUTHORIZED,
                    "SESSION_EXPIRED", "登录已过期，请重新登录。", ErrorResponses.requestId(request));
            return;
        }
        request.setAttribute("expiresAt", expiresAt);
        chain.doFilter(request, response);
    }
}
