package platform.api.invocation;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import platform.api.invocation.InvocationModels.InvocationMethod;
import platform.identity.auth.web.ErrorResponses;
import tools.jackson.databind.ObjectMapper;

// 仅承载固定的公开错误，不保存输入、网络地址或内部异常。
final class InvocationProblem extends RuntimeException {
    final int status;
    final String code;
    final List<ErrorResponses.FieldError> errors;
    private final Set<InvocationMethod> allowed;

    // 普通拒绝使用稳定错误类别。
    InvocationProblem(int status, String code) { this(status, code, List.of()); }

    // 字段错误只引用已经发布的字段名称和固定类别。
    InvocationProblem(int status, String code, List<ErrorResponses.FieldError> errors) {
        this(status, code, errors, Set.of());
    }

    // 只从入口或已验证版本的枚举生成允许方法。
    static InvocationProblem methodNotAllowed(InvocationMethod... methods) {
        return new InvocationProblem(405, "INVOCATION_METHOD_NOT_ALLOWED", List.of(), Set.of(methods));
    }

    // 固定错误字段和方法，避免反射调用者传入的头。
    private InvocationProblem(int status, String code, List<ErrorResponses.FieldError> errors, Set<InvocationMethod> allowed) {
        super("API 调用未完成。");
        this.status = status;
        this.code = code;
        this.errors = List.copyOf(errors);
        this.allowed = allowed;
    }

    // 过滤器和控制器共用错误格式并保持平台来源。
    void write(ObjectMapper mapper, HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("X-API-Response-Source", "platform");
        if (status == 401) response.setHeader("WWW-Authenticate", "Bearer");
        if (status == 405) response.setHeader("Allow", allowed.stream().sorted().map(Enum::name).collect(Collectors.joining(", ")));
        if (errors.isEmpty()) ErrorResponses.write(mapper, response, status, code, getMessage(), ErrorResponses.requestId(request));
        else ErrorResponses.writeValidation(mapper, response, status, code, getMessage(), ErrorResponses.requestId(request), errors);
    }

    // HTTP 输入错误不回显原值。
    static InvocationProblem invalidRequest() { return new InvocationProblem(400, "INVALID_INVOCATION_REQUEST"); }
}
