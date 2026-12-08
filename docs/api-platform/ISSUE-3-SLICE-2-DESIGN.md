# Issue #3 切片 2 实施设计

密码重置与强制改密复用账号状态管理的认证版本和事务锁。本页说明从临时密码登录、限制访问到重新登录的组件接线和并发边界。

| 查什么 | 权威入口 |
| --- | --- |
| 目标用户、待改密会话、有效管理员 | [账号管理规则](IDENTITY-DOMAIN-MODEL.md#账号管理规则) |
| 请求与响应、错误顺序、网页恢复 | [密码 HTTP 契约](IDENTITY-HTTP-API.md#切片-2重置密码与强制改密) |
| V4 迁移、凭证替换及并发摘要升级 | [数据库设计](IDENTITY-DATABASE-DESIGN.md#切片-2-迁移和事务设计) |
| 已有登录、会话和管理写入 | [登录流程](ISSUE-2-IMPLEMENTATION.md#登录流程) · [状态管理组件](ISSUE-3-SLICE-1-DESIGN.md#组件职责) |

## 组件接线

密码入口与服务位于 `platform.identity.user`，受限访问过滤器位于 `platform.identity.auth.web`。

| 入口 | 当前职责与接线 |
| --- | --- |
| [PlatformUser](../../backend/src/main/java/platform/identity/user/PlatformUser.java)、[PlatformUserDetailsService](../../backend/src/main/java/platform/identity/auth/PlatformUserDetailsService.java) | 从同一账号记录读取 `boolean mustChangePassword` 与凭证、角色和版本。摘要条件更新与冲突重读按数据库设计使用首次认证版本。 |
| [PasswordUpgradeAuthenticationProvider](../../backend/src/main/java/platform/identity/auth/PasswordUpgradeAuthenticationProvider.java)、[PlatformUserPrincipal](../../backend/src/main/java/platform/identity/auth/PlatformUserPrincipal.java) | `recheckCredentials` 在接受新摘要前先比较首次版本。`isAuthenticationCurrent` 继续在成功路径最后按原 ID、启用状态、原版本复查。待改密凭证可以通过密码认证，`getAuthorities()` 对其返回空权限集合。 |
| [AuthSuccessHandler](../../backend/src/main/java/platform/identity/auth/web/AuthSuccessHandler.java)、[SessionPrincipal](../../backend/src/main/java/platform/identity/auth/SessionPrincipal.java)、[SessionService](../../backend/src/main/java/platform/identity/auth/SessionService.java) | 用凭证快照构造带 `boolean mustChangePassword` 的精简身份，供安全上下文、持久会话和响应共用。沿用原构造器（标志默认 `false`）和会话 ID 轮换、保存失败处理。 |
| [CurrentUserResponse](../../backend/src/main/java/platform/identity/auth/CurrentUserResponse.java)、[AuthController](../../backend/src/main/java/platform/identity/auth/web/AuthController.java) | `CurrentUserResponse(UserResponse user, Instant expiresAt, boolean mustChangePassword)` 供登录与 `me` 从同一会话快照构造响应。`UserResponse` 继续供开户复用。 |
| [SecurityConfig](../../backend/src/main/java/platform/identity/config/SecurityConfig.java)、[SessionValidationFilter](../../backend/src/main/java/platform/identity/auth/web/SessionValidationFilter.java)、[PasswordChangeRequiredFilter](../../backend/src/main/java/platform/identity/auth/web/PasswordChangeRequiredFilter.java) | CSRF 前检查会话、期限及主库版本；受限过滤器位于 CSRF 后、登录和角色授权前。按方法和完整路径匹配契约的四项许可，其余 API 返回 `PASSWORD_CHANGE_REQUIRED`，包括 `permitAll` 的登录入口。正常身份请求强制改密返回 `PASSWORD_CHANGE_NOT_REQUIRED`。读取 `SessionPrincipal` 判断，只在 API 上执行；匿名登录、令牌和公共文档沿原入口处理。 |
| [PasswordController](../../backend/src/main/java/platform/identity/user/PasswordController.java) | 两个 POST 入口均从安全上下文取 `SessionPrincipal`、从请求属性取 `Instant expiresAt`。重置另取路径 `long targetId`。沿用[状态控制器](../../backend/src/main/java/platform/identity/user/AccountStatusController.java)的 Jackson 流式读取方式，检查字段名、字符串类型、对象结束和输入结束后才将原始 `String temporaryPassword` 或 `String newPassword` 传给服务。长度校验用 [IdentityValidation.isValidPassword](../../backend/src/main/java/platform/identity/validation/IdentityValidation.java)。错误使用 `ErrorResponses` 记录和 `ManagementFailureHandler`，日志仅记录请求 ID、操作者与目标 ID、结果、耗时。 |
| [PasswordChangeService](../../backend/src/main/java/platform/identity/user/PasswordChangeService.java)、[ManagementAuthority](../../backend/src/main/java/platform/identity/user/ManagementAuthority.java) | `reset(actor, expiresAt, targetId, temporaryPassword)`、`change(actor, expiresAt, newPassword)` 共用包内锁入口。`lockAndCheckExpiry(expiresAt)` 取锁并检查期限，管理调用再校验有效管理员；自助改密单独校验本人的受限身份。沿用[状态服务](../../backend/src/main/java/platform/identity/user/AccountStatusService.java)的 `TransactionTemplate` 提交边界与异常分类，只有事务确认成功才响应成功。凭证替换使用参数化 JDBC。 |
| [auth.ts](../../frontend/src/auth.ts) | `Identity` 增加顶层 `mustChangePassword: boolean`，`Field` 增加 `temporaryPassword`、`newPassword`。`resetPassword(id, temporaryPassword, csrf)` 和 `changePassword(newPassword, csrf)` 都返回 `Promise<void>`，沿用 `apiRequest` 的 `204`、`AuthError` 和令牌处理。 |
| [App](../../frontend/src/App.tsx)、[UserManagement](../../frontend/src/UserManagement.tsx) | `App` 对登录响应和 `restoreIdentity` 采用同一判断，先分流待改密页面，再按角色显示控制台。改密表单直接放在 `App` 的待改密分支，使用独立的密码状态，退出或 `204` 后走 `returnToLogin`。`UserManagement` 使用所选行 ID 和临时密码表单，沿用 `busy`、`loading`、`needsCheck`、`refreshToken` 和 `recoverSession`，留存结果未知的操作提示。两类表单均用已有 `Input` 和 `Button`。 |

`PasswordChangeService` 两个方法都返回包内 `record Result(Failure failure, Throwable cause)`。`failure == null` 表示提交成功，`Failure` 枚举取 `SAME_PASSWORD`、`NOT_FOUND`、`SELF_RESET`、`ROLLED_BACK`、`OUTCOME_UNKNOWN`。前两种密码操作共用 `SAME_PASSWORD`，控制器按当前操作标注字段。`NOT_FOUND` 和 `SELF_RESET` 仅用于重置。`cause` 只供内部故障分类，控制器仅返回[公共错误结构](IDENTITY-HTTP-API.md#公共响应)。锁内发现操作人已过期或失权时沿用 `ManagementAuthority.Rejected` 和现有异常处理器。

改密事务确认后清除当前请求的安全上下文，尝试使当前 `HttpSession` 失效，由 Spring Session 清除当前 Cookie。清理失败只记录脱敏告警，账号版本已经撤销全部待改密会话，仍返回 `204`。浏览器接到 `204` 即回登录页并获取令牌。为了处理尚留在浏览器中的失效 Cookie，`SessionValidationFilter` 在登录路径增加一个分支，只在已有 `SessionPrincipal` 且标记待改密时才核对期限及主库版本。过期或陈旧的受限会话返回对应的 `401`，清理该 Cookie；登录页据此重新取匿名令牌并等待手动登录。仍有效的受限会话在 CSRF 通过后由 `PasswordChangeRequiredFilter` 返回 `403`。首次登录、普通会话登录和无需身份的令牌读取沿用现有入口。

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

## 验收数据与断言

[PasswordApiTests](../../backend/src/test/java/platform/identity/PasswordApiTests.java) 在真实 HTTP 端口与 PostgreSQL 16 上验证旧密码和多份会话撤销、受限登录、禁用账号重置、自我重置拒绝及 Unicode 密码边界。并发测试在[测试同步点](../../backend/src/test/java/platform/identity/AccountStatusTestFaults.java)安排请求顺序，并观察数据库中的锁等待。

| 维护场景 | 回归入口 |
| --- | --- |
| 两次改密，或改密与重置、禁用交错 | [两份受限会话竞争](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L273) · [改密与管理写入的两种顺序](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L350) |
| 管理员互相重置或禁用，等待中的操作人失权或到期 | [有效管理员下限](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L305) · [锁内复核操作人](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L385) · [锁内复核期限](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L464) |
| 凭证替换与登录、摘要升级交错 | [最终认证复查前后](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L415) · [摘要升级保留首次版本](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L438) |
| 回滚、提交确认丢失、断线或残留 Cookie | [事务故障分类](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L228) · [客户端断线](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L552) · [清理失败后直接登录](../../backend/src/test/java/platform/identity/PasswordApiTests.java#L252) |
| 旧版本 Cookie 升级，保留身份与期限 | [固定版本迁移测试](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) · [基线与构建命令](../../README.md#文档构建) |

[组件测试](../../frontend/src/PasswordChange.test.tsx)通过模拟 HTTP 验证待改密页面分流、CSRF 恢复、结果未知时只读核对及密码清理。[浏览器测试](../../frontend/e2e/password-reset.spec.ts)使用独立会话走通重置到重新登录的流程。残留 Cookie 故障的运行方式见 [README](../../README.md#网页重置密码与强制改密)。
