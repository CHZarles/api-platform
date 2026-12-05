package platform.identity.auth.web;

import java.util.List;
import org.springframework.security.core.AuthenticationException;

// 登录表单校验失败时抛出：携带错误码、HTTP 状态和字段错误。
public class LoginValidationException extends AuthenticationException {

    private final String code;                                  // 稳定错误码，如 VALIDATION_FAILED
    private final int httpStatus;                               // 对应的 HTTP 状态码，如 400
    private final List<ErrorResponses.FieldError> errors;       // 字段错误列表

    // 用错误码、提示文案、HTTP 状态和字段错误构造校验异常。
    public LoginValidationException(String code, String message, int httpStatus,
                                    List<ErrorResponses.FieldError> errors) {
        super(message);
        this.code = code;
        this.httpStatus = httpStatus;
        this.errors = errors;
    }

    // 返回稳定错误码，供失败处理器映射响应。
    public String getCode() {
        return code;
    }

    // 返回对应的 HTTP 状态码。
    public int getHttpStatus() {
        return httpStatus;
    }

    // 返回字段错误列表；没有字段错误时为空列表。
    public List<ErrorResponses.FieldError> getErrors() {
        return errors;
    }
}
