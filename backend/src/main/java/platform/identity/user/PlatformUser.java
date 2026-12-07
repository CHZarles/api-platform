package platform.identity.user;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

// @Entity 表示：这个类会被保存到数据库表里。
// @Table(name = "platform_user") 指定它属于哪张表。
@Entity
@Table(name = "platform_user")
public class PlatformUser {

    // @Id 标记表的主键。
    // IDENTITY 表示：插入一行时由数据库自动分配 id。
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // 把这个字段映射到 "username" 列。
    // unique = true 表示两个用户不能使用相同的用户名。
    @Column(name = "username", nullable = false, length = 64, unique = true)
    private String username;

    // 存放哈希后的密码，绝不存放真实密码。
    @Column(name = "password_hash", nullable = false, length = 512)
    private String passwordHash;

    // @Enumerated(EnumType.STRING) 把角色以文本保存，例如 "ADMIN"。
    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 16)
    private Role role;

    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    @Column(name = "auth_version", nullable = false)
    private long authVersion;

    @Column(name = "must_change_password", nullable = false)
    private boolean mustChangePassword;

    // JPA 需要这个无参构造器；用 protected 修饰，只让 JPA 使用它。
    protected PlatformUser() {
    }

    // 我们自己代码创建用户时使用的普通构造器。
    public PlatformUser(String username, String passwordHash, Role role) {
        this.username = username;
        this.passwordHash = passwordHash;
        this.role = role;
    }

    // 常规 getter。id 没有 setter，因为它由数据库生成。
    public Long getId() {
        return id;
    }

    public String getUsername() {
        return username;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public Role getRole() {
        return role;
    }

    // 返回账号当前是否允许登录。
    public boolean isEnabled() {
        return enabled;
    }

    // 返回账号安全状态版本，供登录和旧会话核对。
    public long getAuthVersion() {
        return authVersion;
    }

    // 返回账号是否必须先更换管理员设置的密码。
    public boolean mustChangePassword() {
        return mustChangePassword;
    }
}
