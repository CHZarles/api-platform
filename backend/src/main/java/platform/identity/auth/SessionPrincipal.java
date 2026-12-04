package platform.identity.auth;

import java.io.Serializable;
import platform.identity.user.Role;

// 登录后放进会话的“精简身份”：只有展示和执行权限所需的最小信息。
// 不保存密码、密码哈希或完整的 JPA 实体。
public final class SessionPrincipal implements Serializable {

    // 固定的序列化版本号：以后改动这个类时，要保证旧会话还能兼容或主动失效。
    private static final long serialVersionUID = 1L;

    private final Long userId;
    private final String username;
    private final Role role;

    // 用认证成功后的最小信息构造会话身份。
    public SessionPrincipal(Long userId, String username, Role role) {
        this.userId = userId;
        this.username = username;
        this.role = role;
    }

    // 返回用户 ID，用于标记会话属于哪个用户。
    public Long getUserId() {
        return userId;
    }

    // 返回登录名，用于展示和日志。
    public String getUsername() {
        return username;
    }

    // 返回角色，用于权限判断。
    public Role getRole() {
        return role;
    }
}
