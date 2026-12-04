package platform.identity.auth;

import org.springframework.security.authentication.InternalAuthenticationServiceException;

// 登录时按用户名查询账号遇到存储故障时抛出。
public class CredentialReadException extends InternalAuthenticationServiceException {

    // 记录引起查询故障的原始异常，外层只显示固定的 503 错误信息。
    public CredentialReadException(Throwable cause) {
        super("credential read failed", cause);
    }
}
