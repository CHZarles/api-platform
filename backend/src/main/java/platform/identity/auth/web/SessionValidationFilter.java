package platform.identity.auth.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.convert.ConversionFailedException;
import org.springframework.core.serializer.support.SerializationFailedException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.transaction.TransactionException;
import org.springframework.web.filter.OncePerRequestFilter;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.SessionService;
import tools.jackson.databind.ObjectMapper;

public final class SessionValidationFilter extends OncePerRequestFilter {

    private static final Logger LOGGER = LoggerFactory.getLogger(SessionValidationFilter.class);

    private final RequestMatcher protectedRequests;
    private final Clock clock;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbc;

    // 接收受保护路径、时钟和错误响应所需的 JSON 工具。
    public SessionValidationFilter(RequestMatcher protectedRequests, Clock clock, ObjectMapper objectMapper,
                                   JdbcTemplate jdbc) {
        this.protectedRequests = protectedRequests;
        this.clock = clock;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
    }

    // 登录额外检查残留待改密会话，其他匿名入口沿用原行为。
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !protectedRequests.matches(request) && !isLogin(request);
    }

    // 在 CSRF 检查前验证认证身份和截止时间，通过后把截止时间交给后续处理。
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication;
        Instant expiresAt;
        try {
            // Spring Security 首次读取认证身份时才从数据库加载会话。
            authentication = SecurityContextHolder.getContext().getAuthentication();
            expiresAt = authentication != null && authentication.isAuthenticated()
                    && authentication.getPrincipal() instanceof SessionPrincipal
                    ? SessionService.currentExpiresAt(request) : null;
        } catch (ConversionFailedException ex) {
            if (!(ex.getCause() instanceof SerializationFailedException)) {
                throw ex;
            }
            rejectSession(request.getSession(false), request, response);
            return;
        } catch (DataAccessException | TransactionException ex) {
            String requestId = ErrorResponses.requestId(request);
            LOGGER.warn("SESSION_READ_FAILED request_id={} exception_type={}",
                    requestId, ex.getClass().getSimpleName());
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "SESSION_READ_FAILED", "暂时无法读取登录状态，请重试。", requestId);
            return;
        }
        if (isLogin(request) && !(authentication != null
                && authentication.getPrincipal() instanceof SessionPrincipal principal
                && principal.mustChangePassword())) {
            chain.doFilter(request, response);
            return;
        }
        if (expiresAt == null) {
            rejectSession(authentication == null ? null : request.getSession(false), request, response);
            return;
        }
        if (!clock.instant().isBefore(expiresAt)) {
            if (isLogin(request)) {
                clearSession(request.getSession(false), request);
            }
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_UNAUTHORIZED,
                    "SESSION_EXPIRED", "登录已过期，请重新登录。", ErrorResponses.requestId(request));
            return;
        }
        try {
            SessionPrincipal principal = (SessionPrincipal) authentication.getPrincipal();
            if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT FROM platform_user WHERE id = ? AND enabled AND auth_version = ?)
                    """, Boolean.class, principal.getUserId(), principal.getAuthVersion()))) {
                rejectSession(request.getSession(false), request, response);
                return;
            }
        } catch (DataAccessException | TransactionException failure) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "ACCOUNT_STATUS_READ_FAILED", "暂时无法读取账号状态，请重试。", ErrorResponses.requestId(request));
            return;
        }
        request.setAttribute("expiresAt", expiresAt);
        chain.doFilter(request, response);
    }

    // 撤销无法使用的会话，由 Spring Session 清除对应 Cookie，并返回重新登录提示。
    private void rejectSession(HttpSession session, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        clearSession(session, request);
        ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_UNAUTHORIZED,
                "AUTHENTICATION_REQUIRED", "请先登录。", ErrorResponses.requestId(request));
    }

    // 识别需要在密码认证前处理残留受限身份的登录入口。
    private boolean isLogin(HttpServletRequest request) {
        return request.getMethod().equals("POST") && request.getServletPath().equals("/api/auth/login");
    }

    // 无效会话清理失败时仍拒绝访问；账号版本是撤销的权威依据。
    private void clearSession(HttpSession session, HttpServletRequest request) {
        if (session != null) {
            try {
                session.invalidate();
            } catch (DataAccessException | TransactionException failure) {
                LOGGER.warn("SESSION_CLEANUP_FAILED request_id={} exception_type={}",
                        ErrorResponses.requestId(request), failure.getClass().getSimpleName());
            }
        }
        SecurityContextHolder.clearContext();
    }
}
