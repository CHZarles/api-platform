package platform.identity.auth.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import platform.identity.validation.IdentityValidation;

// 登录过滤器：在交给 Spring Security 校验凭证之前，先做原始值校验。
public class LoginAuthenticationFilter extends UsernamePasswordAuthenticationFilter {

    // 指定登录入口路径，并把校验交给 AuthenticationManager。
    public LoginAuthenticationFilter(AuthenticationManager authenticationManager) {
        super(authenticationManager);
        setFilterProcessesUrl("/api/auth/login");
    }

    // 登录请求入口：依次检查内容类型、请求格式和原始值，再交给 Spring Security 校验。
    @Override
    public Authentication attemptAuthentication(HttpServletRequest request, HttpServletResponse response)
            throws AuthenticationException {
        if (!request.getMethod().equals("POST")) {
            throw new LoginValidationException("METHOD_NOT_ALLOWED", "此接口不支持该请求方法。",
                    HttpServletResponse.SC_METHOD_NOT_ALLOWED, List.of());
        }
        checkMediaType(request);
        checkRequestShape(request);
        validateRawValues(request);
        return super.attemptAuthentication(request, response);
    }

    // 检查请求的 Content-Type 必须是表单编码，否则返回 415。
    private void checkMediaType(HttpServletRequest request) {
        String contentType = request.getContentType();
        if (contentType == null
                || !contentType.toLowerCase(Locale.ROOT).startsWith("application/x-www-form-urlencoded")) {
            throw new LoginValidationException("UNSUPPORTED_MEDIA_TYPE",
                    "请求内容类型有误，请检查 Content-Type。", HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE, List.of());
        }
    }

    // 检查凭证不能来自查询串，也不能重复出现，否则返回 400 INVALID_REQUEST。
    private void checkRequestShape(HttpServletRequest request) {
        String query = request.getQueryString();
        if (query != null && queryHasCredentialParam(query)) {
            throw invalidRequest();
        }
        if (hasMultipleValues(request, "username") || hasMultipleValues(request, "password")) {
            throw invalidRequest();
        }
    }

    // 精确判断查询串里是否真的出现了 username 或 password 参数名。
    private boolean queryHasCredentialParam(String query) {
        for (String pair : query.split("&")) {
            String name = URLDecoder.decode(pair.split("=", 2)[0], StandardCharsets.UTF_8);
            if ("username".equals(name) || "password".equals(name)) {
                return true;
            }
        }
        return false;
    }

    // 构造“请求格式有误”错误。
    private LoginValidationException invalidRequest() {
        return new LoginValidationException("INVALID_REQUEST",
                "请求格式有误，请检查提交内容。", HttpServletResponse.SC_BAD_REQUEST, List.of());
    }

    // 判断某个参数是否在请求里出现了多次。
    private boolean hasMultipleValues(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        return values != null && values.length > 1;
    }

    // 按原始值校验用户名和密码；有问题时返回 400 VALIDATION_FAILED。
    private void validateRawValues(HttpServletRequest request) {
        String username = request.getParameter("username");
        String password = request.getParameter("password");
        List<ErrorResponses.FieldError> errors = new ArrayList<>();
        String usernameError = IdentityValidation.usernameError(username);
        if (usernameError != null) {
            errors.add(new ErrorResponses.FieldError("username", usernameError, usernameMessage(usernameError)));
        }
        String passwordError = IdentityValidation.loginPasswordError(password);
        if (passwordError != null) {
            errors.add(new ErrorResponses.FieldError("password", passwordError, "请输入密码。"));
        }
        if (!errors.isEmpty()) {
            throw new LoginValidationException("VALIDATION_FAILED",
                    "请检查账号信息。", HttpServletResponse.SC_BAD_REQUEST, errors);
        }
    }

    // 把用户名字段错误码翻译成给用户看的提示文案。
    private String usernameMessage(String code) {
        return switch (code) {
            case "REQUIRED" -> "请输入用户名。";
            case "TOO_SHORT" -> "用户名至少需要 1 个字符。";
            case "TOO_LONG" -> "用户名最多允许 64 个字符。";
            default -> "请移除用户名首尾的空白和其中的控制字符。";
        };
    }
}
