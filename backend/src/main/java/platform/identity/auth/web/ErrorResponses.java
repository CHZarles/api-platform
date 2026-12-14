package platform.identity.auth.web;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import tools.jackson.databind.ObjectMapper;

// 统一的错误响应体。request_id 与响应头 X-Request-ID 相同。
public final class ErrorResponses {

    // 私有构造器：这个类只放静态工具方法，不允许创建实例。
    private ErrorResponses() {
    }

    // 普通错误响应：code 是稳定错误码，message 是给用户看的文案。
    public record ErrorResponse(String code, String message, String request_id) {
    }

    // 单个字段错误：field 是字段名，code 是字段错误码。
    public record FieldError(String field, String code, String message,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             String location) {
        // 无位置的既有响应保持三字段结构。
        public FieldError(String field, String code, String message) { this(field, code, message, null); }
    }

    // 带字段错误的校验响应：errors 里列出所有有问题的字段。
    public record ValidationErrorResponse(String code, String message, String request_id,
                                          List<FieldError> errors) {
    }

    // 写一个普通错误响应（没有字段错误列表）。
    public static void write(ObjectMapper mapper, HttpServletResponse response,
                             int status, String code, String message, String requestId) throws IOException {
        prepare(response, status);
        mapper.writeValue(response.getWriter(), new ErrorResponse(code, message, requestId));
    }

    // 写一个带字段错误列表的校验响应。
    public static void writeValidation(ObjectMapper mapper, HttpServletResponse response,
                                       int status, String code, String message, String requestId,
                                       List<FieldError> errors) throws IOException {
        prepare(response, status);
        mapper.writeValue(response.getWriter(), new ValidationErrorResponse(code, message, requestId, errors));
    }

    // 公共的响应准备：设置状态码、内容类型和编码。
    private static void prepare(HttpServletResponse response, int status) {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
    }

    // 从请求属性里读取本次请求的编号（由 WebConfig 的过滤器写入）。
    public static String requestId(HttpServletRequest request) {
        Object value = request.getAttribute("requestId");
        return value == null ? null : value.toString();
    }
}
