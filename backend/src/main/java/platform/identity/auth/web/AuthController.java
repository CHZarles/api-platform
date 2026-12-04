package platform.identity.auth.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import platform.identity.auth.CurrentUserResponse;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.SessionService;
import platform.identity.auth.UserResponse;
import tools.jackson.databind.ObjectMapper;

// @RestController：处理 HTTP 请求并返回 JSON 数据。
@RestController
public class AuthController {

    private final SessionService sessionService;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    // 接收会话服务、JSON 工具和时钟，分别处理会话、响应序列化和时间判断。
    public AuthController(SessionService sessionService, ObjectMapper objectMapper, Clock clock) {
        this.sessionService = sessionService;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    // GET /api/auth/csrf：返回本次会话的 CSRF 令牌和它要放进的请求头名。
    // 令牌生成或保存失败时返回 503 CSRF_TOKEN_UNAVAILABLE。
    @GetMapping("/api/auth/csrf")
    public void csrf(HttpServletRequest request, HttpServletResponse response) throws IOException {
        // 从请求属性里取 Spring Security 生成的 CSRF 令牌。
        CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        String tokenValue = null;
        try {
            // 令牌生成或读取可能失败，失败时按“拿不到”处理。
            tokenValue = token == null ? null : token.getToken();
        } catch (RuntimeException ex) {
            tokenValue = null;
        }
        // 令牌缺失、为空时返回 503，让前端提示重试。
        if (tokenValue == null || tokenValue.isBlank()) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "CSRF_TOKEN_UNAVAILABLE", "暂时无法获取页面验证信息，请重试。", ErrorResponses.requestId(request));
            return;
        }
        // 把令牌值和请求头名一起返回给前端。
        Map<String, String> body = new LinkedHashMap<>();
        body.put("token", tokenValue);
        body.put("headerName", token.getHeaderName());
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), body);
    }

    // GET /api/auth/me：返回当前登录身份和固定截止时间。
    @GetMapping("/api/auth/me")
    public void me(Authentication authentication, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        // 主体不是会话身份，说明登录状态异常，清会话并返回 401。
        Object principal = authentication.getPrincipal();
        if (!(principal instanceof SessionPrincipal sessionPrincipal)) {
            invalidate(request);
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_UNAUTHORIZED,
                    "AUTHENTICATION_REQUIRED", "请先登录。", ErrorResponses.requestId(request));
            return;
        }
        // 读不到固定截止时间，说明会话不完整，清会话并返回 401。
        Instant expiresAt = sessionService.currentExpiresAt(request);
        if (expiresAt == null) {
            invalidate(request);
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_UNAUTHORIZED,
                    "AUTHENTICATION_REQUIRED", "请先登录。", ErrorResponses.requestId(request));
            return;
        }
        // 已到或超过截止时间，返回 401 SESSION_EXPIRED。
        if (!clock.instant().isBefore(expiresAt)) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_UNAUTHORIZED,
                    "SESSION_EXPIRED", "登录已过期，请重新登录。", ErrorResponses.requestId(request));
            return;
        }
        // 组装当前用户信息，连同到期时间一起返回。
        UserResponse user = new UserResponse(
                String.valueOf(sessionPrincipal.getUserId()), sessionPrincipal.getUsername(), sessionPrincipal.getRole().name());
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), new CurrentUserResponse(user, expiresAt));
    }

    // POST /api/auth/logout：撤销当前会话，由 Spring Session 下发清除 Cookie。
    @PostMapping("/api/auth/logout")
    public void logout(HttpServletRequest request, HttpServletResponse response) {
        // 撤销当前会话后返回 204，表示已退出、无响应体。
        invalidate(request);
        response.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }

    // 让当前会话失效（退出或身份无效时使用）。
    private void invalidate(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
    }
}
