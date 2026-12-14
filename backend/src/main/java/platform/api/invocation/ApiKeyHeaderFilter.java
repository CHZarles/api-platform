package platform.api.invocation;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.regex.Pattern;
import org.springframework.web.filter.OncePerRequestFilter;
import platform.api.ApiInputs.InvocationMethod;
import platform.api.key.ApiKeyVerifier;
import tools.jackson.databind.ObjectMapper;

// 只注册于调用安全链，方法和规范凭证先于所有配置读取。
final class ApiKeyHeaderFilter extends OncePerRequestFilter {
    static final String DIGEST_ATTRIBUTE = ApiKeyHeaderFilter.class.getName() + ".digest";
    static final String METHOD_ATTRIBUTE = ApiKeyHeaderFilter.class.getName() + ".method";
    private static final Pattern BEARER = Pattern.compile("(?i:Bearer)[ \\t]+([^ \\t,]+)");
    private final ApiKeyVerifier keys;
    private final ObjectMapper mapper;

    // 过滤器不是 Spring Servlet Bean，避免重复全局注册。
    ApiKeyHeaderFilter(ApiKeyVerifier keys, ObjectMapper mapper) { this.keys = keys; this.mapper = mapper; }

    // HEAD 和其他方法直接拒绝，不能通过 MVC 隐式执行 GET。
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            try {
                request.setAttribute(METHOD_ATTRIBUTE, InvocationMethod.valueOf(request.getMethod()));
            } catch (IllegalArgumentException unsupported) {
                throw InvocationProblem.methodNotAllowed(InvocationMethod.values());
            }
            var headers = Collections.list(request.getHeaders("Authorization"));
            if (headers.size() != 1) throw new InvocationProblem(401, "API_KEY_INVALID");
            var match = BEARER.matcher(headers.getFirst());
            if (!match.matches()) throw new InvocationProblem(401, "API_KEY_INVALID");
            var digest = keys.digest(match.group(1)).orElseThrow(() -> new InvocationProblem(401, "API_KEY_INVALID"));
            request.setAttribute(DIGEST_ATTRIBUTE, digest);
            chain.doFilter(request, response);
        } catch (InvocationProblem failure) { failure.write(mapper, request, response); }
    }
}
