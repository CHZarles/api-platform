package platform.identity.auth.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpMethod;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.csrf.InvalidCsrfTokenException;
import org.springframework.security.web.csrf.MissingCsrfTokenException;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

// 已登录但权限不足、或 CSRF 令牌缺失/失效时返回 403。
@Component
public class ApiAccessDeniedHandler implements AccessDeniedHandler {

    private static final PathPatternRequestMatcher ACCOUNT_CREATION =
            PathPatternRequestMatcher.pathPattern(HttpMethod.POST, "/api/admin/users");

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
        if (ACCOUNT_CREATION.matches(request)) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_FORBIDDEN,
                    "ADMIN_REQUIRED", "只有管理员可以创建账号，请联系管理员。", ErrorResponses.requestId(request));
            return;
        }
        if (PathPatternRequestMatcher.pathPattern("/api/invocation-records").matches(request)) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_FORBIDDEN,
                    "FORBIDDEN", "无权查看此范围的调用记录。", ErrorResponses.requestId(request));
            return;
        }
        if (PathPatternRequestMatcher.pathPattern("/api/admin/api-drafts/**").matches(request)
                || PathPatternRequestMatcher.pathPattern("/api/admin/api-drafts").matches(request)) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_FORBIDDEN,
                    "ADMIN_REQUIRED", "只有管理员可以管理 API 草稿，请联系管理员。", ErrorResponses.requestId(request));
            return;
        }
        if (PathPatternRequestMatcher.pathPattern("/api/admin/apis/**").matches(request)) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_FORBIDDEN,
                    "ADMIN_REQUIRED", "只有管理员可以管理 API 状态，请联系管理员。", ErrorResponses.requestId(request));
            return;
        }
        if (PathPatternRequestMatcher.pathPattern("/api/admin/**").matches(request)) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_FORBIDDEN,
                    "ADMIN_REQUIRED", "只有管理员可以管理账号，请联系管理员。", ErrorResponses.requestId(request));
            return;
        }
        ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_FORBIDDEN,
                "FORBIDDEN", "没有权限执行此操作。", ErrorResponses.requestId(request));
    }
}
