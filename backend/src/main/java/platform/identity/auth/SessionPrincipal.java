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
    private final long authVersion;
    private final boolean mustChangePassword;

    // 用认证成功后的最小信息构造会话身份。
    public SessionPrincipal(Long userId, String username, Role role) {
        this(userId, username, role, 0);
    }

    // 将凭证校验使用的版本写入会话；旧序列化数据的新增基本类型字段默认为 0。
    public SessionPrincipal(Long userId, String username, Role role, long authVersion) {
        this(userId, username, role, authVersion, false);
    }

    // 旧序列化身份没有此布尔字段时默认为 false，原会话仍可按原版本验证。
    public SessionPrincipal(Long userId, String username, Role role, long authVersion, boolean mustChangePassword) {
        this.userId = userId;
        this.username = username;
        this.role = role;
        this.authVersion = authVersion;
        this.mustChangePassword = mustChangePassword;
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

    // 返回登录时的认证版本，用于拒绝安全状态变化后的旧会话。
    public long getAuthVersion() {
        return authVersion;
    }

    // 页面分流和受限访问都读取登录时保存的同一状态。
    public boolean mustChangePassword() {
        return mustChangePassword;
    }
}
