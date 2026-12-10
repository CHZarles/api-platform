package platform.api.invocation;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import platform.identity.auth.web.ErrorResponses;
import tools.jackson.databind.ObjectMapper;

// 仅承载固定的公开错误，不保存输入、网络地址或内部异常。
final class InvocationProblem extends RuntimeException {
    final int status;
    final String code;
    final List<ErrorResponses.FieldError> errors;

    // 普通拒绝使用稳定错误类别。
    InvocationProblem(int status, String code) { this(status, code, List.of()); }

    // 字段错误只引用已经发布的字段名称和固定类别。
    InvocationProblem(int status, String code, List<ErrorResponses.FieldError> errors) {
        super("API 调用未完成。");
        this.status = status;
        this.code = code;
        this.errors = List.copyOf(errors);
    }

    // 过滤器和控制器共用错误格式并保持平台来源。
    void write(ObjectMapper mapper, HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("X-API-Response-Source", "platform");
        if (status == 401) response.setHeader("WWW-Authenticate", "Bearer");
        if (status == 405) response.setHeader("Allow", "GET");
        if (errors.isEmpty()) ErrorResponses.write(mapper, response, status, code, getMessage(), ErrorResponses.requestId(request));
        else ErrorResponses.writeValidation(mapper, response, status, code, getMessage(), ErrorResponses.requestId(request), errors);
    }

    // HTTP 输入错误不回显原值。
    static InvocationProblem invalidRequest() { return new InvocationProblem(400, "INVALID_INVOCATION_REQUEST"); }
}
