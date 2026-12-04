package platform.identity.bootstrap;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

// 这张表只有一行，记录首个管理员是否已在之前某次启动时创建过。
@Entity
@Table(name = "bootstrap_state")
public class BootstrapState {

    // 主键。迁移脚本强制它恒为 1，所以这张表只能包含 (1, completed) 这一行。
    @Id
    @Column(name = "id", nullable = false)
    private Integer id;

    // true = 首个管理员已存在，所以必须跳过初始化。
    @Column(name = "completed", nullable = false)
    private boolean completed;

    protected BootstrapState() {
    }

    public Integer getId() {
        return id;
    }

    // 布尔字段的 getter 命名惯例是 isCompleted，而不是 getCompleted。
    public boolean isCompleted() {
        return completed;
    }

    public void setCompleted(boolean completed) {
        this.completed = completed;
    }
}
