package platform.identity.auth.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.csrf.InvalidCsrfTokenException;
import org.springframework.security.web.csrf.MissingCsrfTokenException;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

// 已登录但权限不足、或 CSRF 令牌缺失/失效时返回 403。
@Component
public class ApiAccessDeniedHandler implements AccessDeniedHandler {

    private final ObjectMapper objectMapper;

    // 接收 JSON 序列化工具，用于把错误写成 JSON 响应。
    public ApiAccessDeniedHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response,
                       AccessDeniedException accessDeniedException) throws IOException {
        // CSRF 令牌缺失或失效：单独返回 CSRF_TOKEN_INVALID。
        if (accessDeniedException instanceof MissingCsrfTokenException
                || accessDeniedException instanceof InvalidCsrfTokenException) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_FORBIDDEN,
                    "CSRF_TOKEN_INVALID", "页面验证信息已失效。", ErrorResponses.requestId(request));
            return;
        }
        // 其它权限不足：返回 FORBIDDEN。
        ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_FORBIDDEN,
                "FORBIDDEN", "没有权限执行此操作。", ErrorResponses.requestId(request));
    }
}
