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

    // 用查库得到的用户信息构造当前用户对象，认证流程后续会使用这些数据。
    public PlatformUserPrincipal(Long id, String username, String password, Role role) {
        this.id = id;
        this.username = username;
        this.password = password;
        this.role = role;
    }

    // 用户 ID（数据库主键）。
    public Long getId() {
        return id;
    }

    // 用户角色。
    public Role getRole() {
        return role;
    }

    // 权限列表：角色 ADMIN 会变成权限 ROLE_ADMIN。
    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_" + role.name()));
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

    // 账号已启用：返回 true 表示不限制，账号始终可用。
    @Override
    public boolean isEnabled() {
        return true;
    }
}
