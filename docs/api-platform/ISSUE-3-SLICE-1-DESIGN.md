# Issue #3 切片 1 实施设计

本文说明管理员查看用户、禁用和重新启用账号的组件接线、关键顺序与测试入口。业务不变量见[领域模型](IDENTITY-DOMAIN-MODEL.md#账号管理规则)，路径和响应见 [HTTP 契约](IDENTITY-HTTP-API.md#切片-1查看和改变账号状态)，迁移和事务见[数据库设计](IDENTITY-DATABASE-DESIGN.md#切片-1-迁移和事务设计)。工作分支、HTTP 与网页交付进度、验证结果见 [Issue #3](https://github.com/CHZarles/api-platform/issues/3)，手动复验见 README 的[网页步骤](../../README.md#网页禁用与重新启用)和 [HTTP 步骤](../../README.md#http-禁用与重新启用复验)。

[切片 2](ISSUE-3-SLICE-2-DESIGN.md#组件接线)计划扩展管理锁、身份校验与 `UserManagement`，尚未实现。

## 组件职责

| 类或组件 | 输入、职责和输出 |
| --- | --- |
| [`PlatformUser`](../../backend/src/main/java/platform/identity/user/PlatformUser.java)、[`PlatformUserDetailsService`](../../backend/src/main/java/platform/identity/auth/PlatformUserDetailsService.java) | 实体映射 `enabled`、`auth_version`。按用户名读凭证时把启用状态和当时的版本传给 `PlatformUserPrincipal`；最终认证复查按用户 ID、启用状态和版本查询是否仍匹配。 |
| `PasswordUpgradeAuthenticationProvider`、`AuthFailureHandler` | 密码和可选的摘要升级成功后，两条路径都在认证提供者返回成功前按 ID 复查。比较凭证验证时的版本。账号禁用、消失或版本变化按凭证无效处理，读取异常按凭证读取失败处理。禁用导致的 Spring `DisabledException` 也映射到凭证无效。 |
| `AuthSuccessHandler`、`SessionPrincipal`、`SessionService` | 复查通过才进入成功流程。将已验证的版本随 `userId`、`username`、`role` 放入精简身份，安全上下文和会话身份使用同一对象。会话沿用 `authenticatedAt`、`expiresAt`、固定期限和保存失败处理。 |
| `SecurityConfig`、`SessionValidationFilter`、`ApiAccessDeniedHandler` | 受保护请求按 Cookie 恢复会话、核对期限，再按 `SessionPrincipal.userId` 读当前账号。禁用或版本不符时拒绝访问。状态写请求继续经过 CSRF 和管理员授权检查。新增管理路由使用适合该操作的权限提示。 |
| [`AccountStatusController`](../../backend/src/main/java/platform/identity/user/AccountStatusController.java)、[`AccountStatusService`](../../backend/src/main/java/platform/identity/user/AccountStatusService.java) | 控制器校验输入并包装列表响应。服务使用 JDBC 投影查询与状态更新。状态写入从服务端已验证的会话取操作人 ID、会话版本和截止时间，与目标 ID、请求值一起传给服务。服务在锁内复核并写入，只在提交确认后返回目标账号字段。 |
| `AccountCreationController`、`AccountCreationService` | 开户也从已验证会话传入操作人和期限。开户与状态修改使用同一事务锁和操作人复核逻辑，再分别执行各自的写入。 |
| [`ManagementAuthority`](../../backend/src/main/java/platform/identity/user/ManagementAuthority.java) | 在当前管理事务中取得同一 PostgreSQL 事务锁，再按主库当前状态复核操作人和期限。控制器文件中的 `ManagementFailureHandler` 为开户与状态写入统一转换锁内拒绝响应。 |
| [`App`](../../frontend/src/App.tsx)、[`UserManagement`](../../frontend/src/UserManagement.tsx) | `App` 保持身份与 CSRF 的现有恢复逻辑，只为管理员挂载管理区域。`UserManagement` 持有列表、加载、写入、待核对、错误及提示状态，成功写入后按返回 ID 更新当前行。新建账号后由用户手动刷新列表。 |
| [认证客户端](../../frontend/src/auth.ts) | `Account` 复用身份用户字段并增加 `enabled`。`listAccounts` 读取列表，`changeAccountStatus` 发送明确的目标状态与当前 CSRF 令牌；共用现有响应解析及 `AuthError`。 |

[`SecurityConfig`](../../backend/src/main/java/platform/identity/config/SecurityConfig.java) 用同一匿名路径集合配置授权与过滤器范围，其余路由都执行账号状态校验。允许匿名访问的路由保持现有行为。共享登录、会话期限和开户接线见 [#2 实施设计](ISSUE-2-IMPLEMENTATION.md)。管理写入在事务内再次复核固定期限与权限，响应规则见 [HTTP 契约的阶段表](IDENTITY-HTTP-API.md#切片-1查看和改变账号状态)。

### 网页接线与恢复

管理组件挂载时读取列表；加载或写入期间禁止状态操作，写入期间同时禁止刷新，避免读写响应交错覆盖当前行。状态结果未知后只重读列表，读取失败时保留待核对状态，成功读取后才允许用户再次操作。CSRF 错误调用 `App.loadToken`，令牌恢复后等待手动提交；下一次操作清除上次的令牌恢复提示。会话失效交给 `App.recoverSession`，回到登录页并重新取得匿名令牌。账号状态读取故障保留页面供用户重试。具体提示与权限行为以 HTTP 契约为准。

## 关键顺序

### 禁用后访问已登录会话

```mermaid
sequenceDiagram
    actor Admin as 管理员
    participant Security as 安全过滤器链
    participant Accounts as 状态接口与事务服务
    participant DB as PostgreSQL
    actor Target as 目标用户
    Admin->>Security: PUT 状态为禁用，携带管理员 Cookie 和 CSRF 令牌
    Security->>Accounts: 会话、令牌和角色通过，传入操作人与目标
    Accounts->>DB: 开启事务，取得管理写入锁
    Accounts->>DB: 复核操作人，读取目标账号
    Accounts->>DB: 写入禁用状态，认证版本加一，提交
    DB-->>Accounts: 提交确认
    Accounts-->>Admin: 200，enabled 为 false
    loop 两个独立浏览器分别使用自己的旧 Cookie
        Target->>Security: GET /api/auth/me
        Security->>DB: 恢复会话，按目标 ID 读取当前账号
        DB-->>Security: 账号已禁用，版本已变化
        Security-->>Target: 401 AUTHENTICATION_REQUIRED
    end
```

事务提交是撤销生效的时点。无需在禁用事务中遍历 Spring Session 表，尚未发出请求的旧 Cookie 也已失去访问资格。重新启用不会恢复旧版本会话，用户须重新登录。

### 禁用与登录交错

1. 用户凭账号状态、密码摘要及版本 `v` 完成凭证检查。摘要升级冲突时会重读并重新验证密码，此处 `v` 指该次成功验证的账号快照版本。写入本次认证身份、轮换或保存认证会话前，再读取状态与版本；已禁用、版本不等于 `v` 或账号消失时，拒绝登录。读取故障按凭证读取故障处理，本次身份不得写入持久会话。
2. 管理员获得管理写入锁后复核自己的身份与期限，检查目标存在并拒绝自我禁用，再在一个事务中将目标设为禁用、将版本变为 `v + 1`，提交后响应成功。当前切片由仍有效的操作人保留管理员下限，无需额外统计管理员数量。
3. 若第 1 步最后读取发生在第 2 步提交前，登录响应可晚于提交且仍返回 `200`。该会话携带 `v`；禁用提交后的受保护请求读取到 `v + 1`，返回 `401`。若最后读取发生在提交后，则登录返回 `401 INVALID_CREDENTIALS`。

只保证禁用提交后开始的受保护请求被拒绝。已经完成账号状态检查并开始执行的非管理请求可以完成；管理写入还须在锁内复核，以免禁用先提交后仍使用旧管理员权限写入。请求读取数据库的事务快照不能早于请求开始，且不得使用可能延迟的只读副本或缓存。

最终复查位于认证提供者返回成功之前。之后 Spring Security 才执行成功路径上的会话策略和安全上下文写入，`AuthSuccessHandler` 才轮换、保存精简身份。复查失败时本次身份不能在请求结束时被持久化。此要求不规定失败后原有会话必须继续有效。

### 管理员相互禁用

两个事务竞争同一把锁。先取得锁者复核操作人，拒绝自我禁用后执行目标状态写入；后取得锁者重新读取操作人，如已被禁用或版本变化则拒绝。若先行事务回滚，后者可继续。相同协议覆盖开户，防止管理员在请求通过过滤器后失权仍能创建账号。锁内判断和写入一起提交；提交结果不明时调用方重新读取列表。切片 2、3 对管理员下限的扩展约束见[数据库事务设计](IDENTITY-DATABASE-DESIGN.md#切片-1-迁移和事务设计)。

## 验收矩阵

本节提供回归测试入口，执行结果以原 Issue 为准。HTTP 测试使用 Testcontainers PostgreSQL 16、真实应用端口和独立 Cookie；并发测试控制交错并观察真实数据库锁等待，期限场景使用测试时钟。注入的存储及提交故障不代替真实故障恢复演练。

账号和会话夹具由 [AccountStatusApiTests](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java) 创建。[LegacySessionCompatibilityTests](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) 则构建固定 #2 基线，用旧应用写入真实会话，再由新应用访问同一测试库。固定提交、完整 Git 历史要求及构建入口见 [README](../../README.md#文档构建)；旧程序跳过测试与 API 文档的构建仅用于生成夹具。

| 回归范围 | 测试入口 |
| --- | --- |
| 列表、状态、权限、输入、并发与故障 | [AccountStatusApiTests](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java)；交错与故障控制集中在仅供测试的 [AccountStatusTestFaults](../../backend/src/test/java/platform/identity/AccountStatusTestFaults.java) |
| 登录与禁用的最终检查边界 | [`concurrentDisableRejectsLoginOrItsLateSession`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L254) · [`finalAuthenticationReadFailureNeverPersistsNewIdentity`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L227) |
| 管理锁、失权和等待期间到期 | [`concurrentAdministratorsCannotDisableEachOtherSuccessfully`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L278) · [`managementWritesRecheckActorAfterFilter`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L316) · [`waitingManagementRequestExpiresBeforeItCanWrite`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L377) |
| 旧 Cookie 迁移与共享认证回归 | [LegacySessionCompatibilityTests](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) · [#2 验证索引](ISSUE-2-IMPLEMENTATION.md#验证索引) |

### 网页与部署验收

[`UserManagement.test.tsx`](../../frontend/src/UserManagement.test.tsx) 通过实际 `App` 和模拟 HTTP 验证页面及恢复分支。[`account-status.spec.ts`](../../frontend/e2e/account-status.spec.ts) 使用真实后端、PostgreSQL 和独立浏览器会话验证状态管理；[auth.spec.ts](../../frontend/e2e/auth.spec.ts) 覆盖登录与开户回归。执行前提及命令见 [README](../../README.md#本地登录验证)。

部署演练需要覆盖停止旧实例、迁移和旧 Cookie 恢复；本地新旧程序兼容测试不代替部署验收。旧版本不支持账号禁用，回退后的限制见[数据库设计](IDENTITY-DATABASE-DESIGN.md#切片-1-迁移和事务设计)。网页、用户复验和部署的实际状态统一记录在 [Issue #3](https://github.com/CHZarles/api-platform/issues/3)。

## 发布 API 示例

[主路径](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L84)与[重新启用](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L128)测试通过 [AuthDocumentation](../../backend/src/test/java/platform/identity/AuthDocumentation.java) 生成脱敏交互，由 [index.adoc](../../backend/src/docs/asciidoc/index.adoc) 引入。生成与访问入口见 [README](../../README.md#文档构建)，缺失示例与脱敏的构建门禁见 [ADR-0021](adr/0021-test-generated-api-docs.md)。
