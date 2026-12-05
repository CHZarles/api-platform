package platform.identity.auth;

import org.springframework.security.core.AuthenticationException;

// 会话保存失败时抛出，表示“还不能返回登录成功”。
public class SessionSaveException extends AuthenticationException {

    // 记录保存失败的原始异常，外层把它映射成 503 SESSION_SAVE_FAILED。
    public SessionSaveException(Throwable cause) {
        super("session save failed", cause);
    }
}
