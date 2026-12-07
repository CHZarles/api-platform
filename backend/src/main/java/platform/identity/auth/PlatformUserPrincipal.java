package platform.identity.auth;

import java.util.Collection;
import java.util.List;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import platform.identity.user.Role;

// Spring Security 认证成功后的“当前用户”对象。
// 它带用户 ID、用户名、密码哈希和角色，供认证流程使用。
public final class PlatformUserPrincipal implements UserDetails {

    private final Long id;
    private final String username;
    private final String password;
    private final Role role;
    private final boolean enabled;
    private final long authVersion;
    private final boolean mustChangePassword;

    // 用查库得到的用户信息构造当前用户对象，认证流程后续会使用这些数据。
    public PlatformUserPrincipal(Long id, String username, String password, Role role,
                                 boolean enabled, long authVersion) {
        this(id, username, password, role, enabled, authVersion, false);
    }

    // 同一条账号记录提供密码、版本和待改密状态，避免混用并发更新前后的身份。
    public PlatformUserPrincipal(Long id, String username, String password, Role role,
                                 boolean enabled, long authVersion, boolean mustChangePassword) {
        this.id = id;
        this.username = username;
        this.password = password;
        this.role = role;
        this.enabled = enabled;
        this.authVersion = authVersion;
        this.mustChangePassword = mustChangePassword;
    }

    // 用户 ID（数据库主键）。
    public Long getId() {
        return id;
    }

    // 用户角色。
    public Role getRole() {
        return role;
    }

    // 正常身份把 ADMIN 转为 ROLE_ADMIN；待改密身份不授予业务权限。
    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return mustChangePassword ? List.of() : List.of(new SimpleGrantedAuthority("ROLE_" + role.name()));
    }

    // 密码哈希，只在认证流程里临时使用，不会写进会话。
    @Override
    public String getPassword() {
        return password;
    }

    // 登录名。
    @Override
    public String getUsername() {
        return username;
    }

    // 账号未过期：返回 true 表示不限制，账号始终可用。
    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    // 账号未被锁定：返回 true 表示不限制，账号始终可用。
    @Override
    public boolean isAccountNonLocked() {
        return true;
    }

    // 凭证未过期：返回 true 表示不限制，密码始终有效。
    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }

    // Spring Security 在密码验证前拒绝已禁用账号。
    @Override
    public boolean isEnabled() {
        return enabled;
    }

    // 返回本次凭证读取时的认证版本，不能用后来读取的版本替换。
    public long getAuthVersion() {
        return authVersion;
    }

    // 待改密用户可以验证密码，但不能获得正常业务权限。
    public boolean mustChangePassword() {
        return mustChangePassword;
    }
}
