<a id="issue-3-切片-2-实施设计"></a>

<a id="密码重置与强制改密设计"></a>

# 密码重置与强制改密实施设计

密码重置与强制改密共用账号状态管理的认证版本和事务锁。本页说明临时密码登录、受限访问和重新登录的组件边界及并发顺序。

本页的页面流程、客户端组件和浏览器断言仅约束[后端自用验证客户端](DEVELOPMENT.md#后端自用验证客户端)，正式前端依据 [API 契约](API-CONTRACTS.md)独立实现。

| 查什么 | 权威入口 |
| --- | --- |
| 目标用户、待改密会话、有效管理员 | [账号管理规则](IDENTITY-DOMAIN-MODEL.md#账号管理规则) |
| 请求与响应、错误顺序、网页恢复 | [密码 HTTP 契约](IDENTITY-HTTP-API.md#重置密码与强制改密) |
| V4 迁移、凭证替换及并发摘要升级 | [数据库设计](IDENTITY-DATABASE-DESIGN.md#密码写入事务与待改密迁移) |
| 已有登录、会话和管理写入 | [登录流程](IDENTITY-IMPLEMENTATION.md#登录流程) · [状态管理组件](ACCOUNT-STATUS-IMPLEMENTATION.md#组件职责) |

## 组件接线

密码入口与服务位于 `platform.identity.user`，受限访问过滤器位于 `platform.identity.auth.web`。

| 入口 | 当前职责与接线 |
| --- | --- |
| [认证与会话](IDENTITY-IMPLEMENTATION.md#登录流程) | 从同一账号记录读取凭证、角色、版本及 `mustChangePassword`，将精简身份供安全上下文、会话和响应共用。[PlatformUserPrincipal](../../backend/src/main/java/platform/identity/auth/PlatformUserPrincipal.java) 对待改密身份返回空权限集合，身份响应仍保留真实角色。 |
| [SessionValidationFilter](../../backend/src/main/java/platform/identity/auth/web/SessionValidationFilter.java)、[PasswordChangeRequiredFilter](../../backend/src/main/java/platform/identity/auth/web/PasswordChangeRequiredFilter.java) | CSRF 前检查会话、期限及主库版本。受限过滤器位于 CSRF 后、登录和角色授权前，按方法和完整路径匹配[待改密许可范围](IDENTITY-HTTP-API.md#重置密码与强制改密)，不能用 `permitAll` 绕过。仅限制 API，不影响公共文档。 |
| [PasswordController](../../backend/src/main/java/platform/identity/user/PasswordController.java) | 从安全上下文和请求属性取身份与期限，校验路径、完整 JSON 及原值密码后传入服务。流式读取会检查对象与输入均已结束。日志只记录请求 ID、操作人与目标 ID、结果和耗时。 |
| [PasswordChangeService](../../backend/src/main/java/platform/identity/user/PasswordChangeService.java)、[ManagementAuthority](../../backend/src/main/java/platform/identity/user/ManagementAuthority.java) | 共用管理事务锁。重置复核有效管理员，强制改密复核本人的受限身份。凭证替换使用参数化 JDBC，只有事务提交确认后才返回成功。事务及故障分类见[数据库设计](IDENTITY-DATABASE-DESIGN.md#密码写入事务与待改密迁移)。 |
| [auth.ts](../../frontend/src/auth.ts)、[App](../../frontend/src/App.tsx)、[UserManagement](../../frontend/src/UserManagement.tsx) | 客户端发送密码请求。`App` 对登录及身份恢复统一分流，先显示待改密页，再按角色显示控制台。`UserManagement` 持有所选行的临时密码表单；两类表单分别保管输入，处理令牌恢复、会话失效和结果未知。页面行为见 [HTTP 契约](IDENTITY-HTTP-API.md#密码页面与结果核对)。 |

服务区分密码相同、目标不存在、自我重置、确认回滚和提交结果未知。控制器按当前操作标注密码字段，内部异常原因不进入[公共错误结构](IDENTITY-HTTP-API.md#公共响应)。锁内发现操作人已过期或失权时，由 `ManagementFailureHandler` 转换认证错误。

改密事务确认后，控制器清除安全上下文，并尝试使当前 `HttpSession` 失效，由 Spring Session 清除 Cookie。清理失败只记录脱敏告警，仍返回 `204`，因为认证版本已经撤销全部待改密会话。对携带待改密身份的登录请求，`SessionValidationFilter` 在 CSRF 前核对期限及主库版本，避免残留 Cookie 阻止重新登录。有效的待改密身份仍由 `PasswordChangeRequiredFilter` 限制。具体响应与页面恢复见[密码请求顺序](IDENTITY-HTTP-API.md#密码请求的判断顺序)。

## 从重置到重新登录

```mermaid
sequenceDiagram
    actor A as 管理员
    actor B as 目标用户
    participant S as 认证与会话
    participant W as 密码写入服务
    participant D as PostgreSQL
    A->>S: 提交重置目标账号和临时密码
    S->>W: 传入管理员身份、期限和目标
    W->>D: 取管理锁，复核管理员，提交临时摘要和版本 v+1
    W-->>A: 204
    B->>S: 两份旧 Cookie 各读当前身份
    S-->>B: 401，旧版本均已撤销
    B->>S: 两个独立会话分别用临时密码登录
    S->>D: 验证凭证快照并最终复查版本
    S-->>B: 两份待改密身份，版本均为 v+1
    B->>S: 第一个会话提交新密码
    S->>W: 传入受限身份及其期限
    W->>D: 取同一锁，复核待改密版本，提交新摘要和版本 v+2
    W-->>B: 204，回登录页
    opt 另一待改密会话已通过过滤器，正在等锁
        W->>D: 获锁后复查原版本 v+1
        W-->>B: 401，无法覆盖先提交的新密码
    end
    B->>S: 用新密码重新登录
    S->>D: 验证新凭证并保存正常会话
    S-->>B: 200，进入与角色对应的控制台
```

数据库提交决定旧版本何时失效。登录的最后一次复查在提交之后读到新版本时返回 `401 INVALID_CREDENTIALS`。若先通过复查、后保存会话，允许返回 `200`，但该旧快照访问任一受保护接口都被拒绝。已开始的管理写入和受限改密在获得锁后另行复核；它们不能沿用过滤器先前的判断。

<a id="验收数据与断言"></a>

## 测试入口

[PasswordApiTests](../../backend/src/test/java/platform/identity/PasswordApiTests.java) 在真实 HTTP 端口与 PostgreSQL 16 上验证旧密码和多份会话撤销、受限登录、禁用账号重置、自我重置拒绝及 Unicode 密码边界。并发测试在[测试同步点](../../backend/src/test/java/platform/identity/AccountStatusTestFaults.java)安排请求顺序，并观察数据库中的锁等待。

| 维护场景 | 回归入口 |
| --- | --- |
| 两次改密，或改密与重置、禁用交错 | [两份受限会话竞争](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L273) · [改密与管理写入的两种顺序](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L350) |
| 管理员互相重置或禁用，等待中的操作人失权或到期 | [有效管理员下限](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L305) · [锁内复核操作人](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L385) · [锁内复核期限](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L464) |
| 凭证替换与登录、摘要升级交错 | [最终认证复查前后](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L415) · [摘要升级保留首次版本](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L438) |
| 回滚、提交确认丢失、断线或残留 Cookie | [事务故障分类](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L228) · [客户端断线](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L552) · [清理失败后直接登录](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L252) |
| 旧版本 Cookie 升级，保留身份与期限 | [固定版本迁移测试](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) · [构建与测试](DEVELOPMENT.md#构建与测试) |

[组件测试](../../frontend/src/PasswordChange.test.tsx)通过模拟 HTTP 验证待改密页面分流、CSRF 恢复、结果未知时只读核对及密码清理。[浏览器测试](../../frontend/e2e/password-reset.spec.ts)使用真实后端、PostgreSQL 和独立会话验证重置到重新登录。残留 Cookie 故障的运行方式见[开发指南](DEVELOPMENT.md)。
