<a id="issue-3-切片-3-实施设计"></a>

<a id="管理员角色变更设计"></a>

# 管理员角色变更实施设计

本页说明授予和撤销管理员角色的组件边界、事务时序和测试入口。业务规则见[领域模型](IDENTITY-DOMAIN-MODEL.md#管理员角色变更)，接口与页面恢复见 [HTTP 契约](IDENTITY-HTTP-API.md#授予和撤销管理员角色)，表结构与提交边界见[数据库设计](IDENTITY-DATABASE-DESIGN.md#角色变更记录与事务)。

本页的页面流程、客户端组件和浏览器断言仅约束[后端自用验证客户端](DEVELOPMENT.md#后端自用验证客户端)，正式前端依据 [API 契约](API-CONTRACTS.md)独立实现。

## 组件接线

| 入口 | 当前职责与复用点 |
| --- | --- |
| [SecurityConfig](../../backend/src/main/java/platform/identity/config/SecurityConfig.java) | `/api/admin/**` 的 `ADMIN` 规则覆盖角色接口。沿用会话版本、CSRF、待改密和角色检查的既有顺序。 |
| [AccountRoleController](../../backend/src/main/java/platform/identity/user/AccountRoleController.java) | 从认证身份与请求属性取得操作人和期限。按[状态控制器](../../backend/src/main/java/platform/identity/user/AccountStatusController.java)的流式读取方式检查查询串和完整正文，将合法值映射为 [Role](../../backend/src/main/java/platform/identity/user/Role.java)。`ManagementFailureHandler` 统一处理锁内拒绝。 |
| [AccountRoleService](../../backend/src/main/java/platform/identity/user/AccountRoleService.java) | 沿用[状态服务](../../backend/src/main/java/platform/identity/user/AccountStatusService.java)的 `TransactionTemplate` 和提交异常分类，通过 [ManagementAuthority.lockAndCheck](../../backend/src/main/java/platform/identity/user/ManagementAuthority.java) 复核操作人。用参数化 JDBC 更新账号和插入变更记录，成功返回 `AccountStatusService.Account` 投影。 |
| [认证客户端](../../frontend/src/auth.ts) | `changeAccountRole(id, role, csrf)` 按确认时指定的 `Account['role']` 发送请求，使用现有 `apiRequest<Account>`、令牌头和 `AuthError`。 |
| [UserManagement](../../frontend/src/UserManagement.tsx) 与 [App](../../frontend/src/App.tsx) | 列表行展示确认或取消，保留选定的目标和拟设角色。沿用行更新、`loadUsers`、令牌刷新与会话恢复。角色请求进行中或结果待核对时，把写入禁用状态传给 `App` 的开户表单，同时阻止列表中的其他管理写入。成功核对后清除旧确认，下一次更改须重新确认。 |

`UserManagement` 为挂载效果记录代次。列表、状态、重置和角色请求完成时核对代次；卸载或 StrictMode 重挂载后，旧响应不再更新页面、恢复身份、刷新令牌或发起结果核对，避免干扰重新登录后的身份。

## 关键顺序

```mermaid
sequenceDiagram
    actor Admin as 操作人
    participant Web as 安全过滤器与角色接口
    participant Service as 角色服务
    participant DB as PostgreSQL
    Admin->>Web: 确认目标与拟设角色，提交 PUT
    Web->>Service: 传入已验证身份、截止时间、目标 ID 与角色
    Service->>DB: 开始事务，取得共用管理锁
    Service->>DB: 按锁内当前时间和账号状态复核操作人，再读目标
    alt 其他账号已是所请求角色
        Service->>DB: 结束只读操作
        Service-->>Web: 当前目标投影
    else 实际变化
        Service->>DB: 更新角色与版本，取得响应投影
        Service->>DB: 插入本次角色变更记录
        alt 插入失败且确认回滚
            Service->>DB: 回滚账号更新
            Service-->>Web: ROLE_UPDATE_FAILED
        else 写入成功
            Service->>DB: 提交
            alt 确认提交
                DB-->>Service: 提交成功
                Service-->>Web: 更新后的目标投影
            else 提交确认丢失
                Service-->>Web: ROLE_UPDATE_OUTCOME_UNKNOWN
            end
        end
    end
    Web-->>Admin: 返回投影或相应错误
```

提交决定旧身份失效的时点。已通过过滤器的其他管理写入仍须等锁并复核。登录与提交交错沿用[登录最终复查](ACCOUNT-STATUS-IMPLEMENTATION.md#禁用与登录交错)。接口提交结果未知或浏览器丢失响应时，页面进入[只读核对流程](IDENTITY-HTTP-API.md#角色页面与结果核对)。

<a id="验收数据与断言"></a>

## 测试入口

[AccountRoleApiTests](../../backend/src/test/java/platform/identity/AccountRoleApiTests.java) 在真实 HTTP 端口与 PostgreSQL 16 上检查角色、认证版本和变更记录。测试用独立 Cookie 区分操作人、目标的两份会话与对照用户。

| 维护场景 | 回归入口 |
| --- | --- |
| 旧会话撤销、相同角色请求及禁用或待改密目标 | [撤权与变更记录](../../backend/src/test/java/platform/identity/AccountRoleApiTests.java#L72) · [授权与相同角色](../../backend/src/test/java/platform/identity/AccountRoleApiTests.java#L114) · [保留目标状态](../../backend/src/test/java/platform/identity/AccountRoleApiTests.java#L193) |
| 两名管理员相互撤权，或撤权与禁用、重置交错 | [真实锁等待与有效管理员下限](../../backend/src/test/java/platform/identity/AccountRoleApiTests.java#L285) · [等锁期间会话到期](../../backend/src/test/java/platform/identity/AccountRoleApiTests.java#L360) · [登录与撤权交错](../../backend/src/test/java/platform/identity/AccountRoleApiTests.java#L335) |
| 记录插入失败、回滚与提交结果未知 | [数据库触发器拒绝插入](../../backend/src/test/java/platform/identity/AccountRoleApiTests.java#L226) · [提交确认丢失](../../backend/src/test/java/platform/identity/AccountRoleApiTests.java#L259) · [客户端断开连接](../../backend/src/test/java/platform/identity/AccountRoleApiTests.java#L421) |
| V4 账号与 Cookie 升级到 V5 | [固定版本迁移测试](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) · [构建与测试](DEVELOPMENT.md#构建与测试) |

[组件测试](../../frontend/src/UserManagement.test.tsx)用模拟 HTTP 验证确认、取消、只读核对、手动重提，以及退出再登录后忽略旧管理请求的响应。[浏览器测试](../../frontend/e2e/account-role.spec.ts)使用真实后端、PostgreSQL 和独立上下文，检查授权、撤权后两份旧会话失效，以及重新登录后管理入口随角色变化。
