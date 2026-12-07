package platform.identity.auth.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Instant;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Component;
import platform.identity.auth.CurrentUserResponse;
import platform.identity.auth.PlatformUserPrincipal;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.SessionService;
import platform.identity.auth.UserResponse;
import tools.jackson.databind.ObjectMapper;

// 登录成功后：写会话、返回身份和到期时间。
@Component
public class AuthSuccessHandler implements AuthenticationSuccessHandler {

    private final SessionService sessionService;
    private final ObjectMapper objectMapper;

    // 接收会话服务和 JSON 工具，分别负责写入会话和返回登录成功响应。
    public AuthSuccessHandler(SessionService sessionService, ObjectMapper objectMapper) {
        this.sessionService = sessionService;
        this.objectMapper = objectMapper;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
                                        Authentication authentication) throws IOException {
        // 取出认证成功后带完整字段的主体，再生成轻量会话身份。
        PlatformUserPrincipal principal = (PlatformUserPrincipal) authentication.getPrincipal();
        SessionPrincipal sessionPrincipal =
                new SessionPrincipal(principal.getId(), principal.getUsername(), principal.getRole(),
                        principal.getAuthVersion(), principal.mustChangePassword());

        // 用轻量身份替换认证主体，并覆盖会话里的安全上下文，
        // 避免把密码哈希序列化进会话。
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(
                sessionPrincipal, null, principal.getAuthorities()));
        SecurityContextHolder.setContext(context);
        HttpSession httpSession = request.getSession(false);
        if (httpSession != null) {
            httpSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
        }

        // 轮换并保存会话，拿回固定到期时间。
        Instant expiresAt = sessionService.startAuthenticatedSession(request, sessionPrincipal);

        // 组装当前用户信息，连同到期时间返回 200。
        UserResponse user = new UserResponse(
                String.valueOf(principal.getId()), principal.getUsername(), principal.getRole().name());
        CurrentUserResponse body = new CurrentUserResponse(user, expiresAt, principal.mustChangePassword());

        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), body);
    }
}
