package platform.identity.auth.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.stereotype.Component;
import platform.identity.auth.CredentialReadException;
import platform.identity.auth.PasswordUpgradeAuthenticationProvider.CredentialUpdateException;
import platform.identity.auth.SessionSaveException;
import tools.jackson.databind.ObjectMapper;

// 登录失败后：把错误映射成稳定的 JSON 响应。
@Component
public class AuthFailureHandler implements AuthenticationFailureHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(AuthFailureHandler.class);
    private final ObjectMapper objectMapper;

    // 接收 JSON 序列化工具，用于把登录失败写成 JSON 响应。
    public AuthFailureHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void onAuthenticationFailure(HttpServletRequest request, HttpServletResponse response,
                                        AuthenticationException exception) throws IOException {
        // 表单校验失败（400）：可能带字段错误列表。
        if (exception instanceof LoginValidationException validation) {
            if (validation.getHttpStatus() == HttpServletResponse.SC_METHOD_NOT_ALLOWED) {
                response.setHeader("Allow", "POST");
            }
            if (validation.getErrors().isEmpty()) {
                ErrorResponses.write(objectMapper, response, validation.getHttpStatus(),
                        validation.getCode(), validation.getMessage(), requestId(request));
            } else {
                ErrorResponses.writeValidation(objectMapper, response, validation.getHttpStatus(),
                        validation.getCode(), validation.getMessage(), requestId(request), validation.getErrors());
            }
            return;
        }
        // 会话保存失败（503）：不返回登录成功。
        if (exception instanceof SessionSaveException) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "SESSION_SAVE_FAILED", "暂时无法完成登录，请稍后重试。", requestId(request));
            return;
        }
        // 查询账号时数据库故障（503）。
        if (exception instanceof CredentialReadException) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "CREDENTIAL_READ_FAILED", "暂时无法完成登录，请稍后重试。", requestId(request));
            return;
        }
        if (exception instanceof CredentialUpdateException) {
            String requestId = requestId(request);
            LOGGER.warn("CREDENTIAL_UPDATE_FAILED request_id={}", requestId);
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "CREDENTIAL_UPDATE_FAILED", "暂时无法完成登录，请稍后重试。", requestId);
            return;
        }
        // 凭证错误和账号禁用统一提示，不向未登录用户透露账号状态（401）。
        if (exception instanceof BadCredentialsException || exception instanceof DisabledException) {
            ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_UNAUTHORIZED,
                    "INVALID_CREDENTIALS", "无法登录，请检查用户名、密码或联系管理员", requestId(request));
            return;
        }
        // 其它未预期的错误（500）。
        ErrorResponses.write(objectMapper, response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR", "服务器内部错误", requestId(request));
    }

    // 读取本次请求编号，供错误响应使用；没有时返回 null。
    private String requestId(HttpServletRequest request) {
        return ErrorResponses.requestId(request);
    }
}
