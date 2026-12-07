package platform.identity.auth.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;
import platform.identity.auth.CurrentUserResponse;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.UserResponse;
import tools.jackson.databind.ObjectMapper;

// @RestController：处理 HTTP 请求并返回 JSON 数据。
@RestController
public class AuthController {

    public static final String LOGOUT_REVOCATION_FAILED_ATTRIBUTE = AuthController.class.getName() + ".revocationFailed";

    private static final Logger LOGGER = LoggerFactory.getLogger(AuthController.class);

    private final ObjectMapper objectMapper;

    // 接收 JSON 工具，用于序列化接口响应。
    public AuthController(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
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
    public void me(Authentication authentication, @RequestAttribute("expiresAt") Instant expiresAt,
                   HttpServletResponse response)
            throws IOException {
        SessionPrincipal sessionPrincipal = (SessionPrincipal) authentication.getPrincipal();
        // 组装当前用户信息，连同到期时间一起返回。
        UserResponse user = new UserResponse(
                String.valueOf(sessionPrincipal.getUserId()), sessionPrincipal.getUsername(), sessionPrincipal.getRole().name());
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), new CurrentUserResponse(user, expiresAt,
                sessionPrincipal.mustChangePassword()));
    }

    // POST /api/auth/logout：确认会话撤销后返回 204，撤销结果未确认时返回 503。
    @PostMapping("/api/auth/logout")
    public void logout(HttpServletRequest request, HttpServletResponse response) throws IOException {
        HttpSession session = request.getSession(false);
        try {
            if (session != null) {
                session.invalidate();
            }
        } catch (DataAccessException | TransactionException ex) {
            request.setAttribute(LOGOUT_REVOCATION_FAILED_ATTRIBUTE, true);
            String requestId = ErrorResponses.requestId(request);
            LOGGER.warn("SESSION_REVOCATION_FAILED request_id={} exception_type={}",
                    requestId, ex.getClass().getSimpleName());
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "SESSION_REVOCATION_FAILED", "暂时无法确认已退出，请重试。", requestId);
            return;
        }
        response.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }
}
