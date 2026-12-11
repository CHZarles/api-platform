<a id="issue-3-切片-1-实施设计"></a>

<a id="账号状态与会话撤销设计"></a>

# 账号状态与会话撤销实施设计

本页说明账号列表、禁用和重新启用的组件边界及并发顺序。业务规则见[领域模型](IDENTITY-DOMAIN-MODEL.md#账号管理规则)，请求与响应见 [HTTP 契约](IDENTITY-HTTP-API.md#查看和改变账号状态)，迁移和事务见[数据库设计](IDENTITY-DATABASE-DESIGN.md#管理写入事务与账号状态迁移)。本地复验见[开发指南](DEVELOPMENT.md)。

本页的页面流程、客户端组件和浏览器断言仅约束[后端自用验证客户端](DEVELOPMENT.md#后端自用验证客户端)，正式前端依据 [API 契约](API-CONTRACTS.md)独立实现。

[密码写入](ACCOUNT-PASSWORD-IMPLEMENTATION.md#组件接线)和[角色变更](ACCOUNT-ROLE-IMPLEMENTATION.md#组件接线)复用账号状态管理的事务锁、身份校验和 `UserManagement` 组件。

## 组件职责

| 类或组件 | 输入、职责和输出 |
| --- | --- |
| [认证组件](IDENTITY-IMPLEMENTATION.md#登录流程) | 从主库加载启用状态和认证版本，验证凭证后最终复查，将同一版本写入会话。受保护请求先核对期限，再核对主库状态及版本。账号禁用或版本不符时拒绝访问。 |
| [`AccountStatusController`](../../backend/src/main/java/platform/identity/user/AccountStatusController.java)、[`AccountStatusService`](../../backend/src/main/java/platform/identity/user/AccountStatusService.java) | 控制器校验输入并包装列表响应。服务使用 JDBC 投影查询与状态更新。状态写入从服务端已验证的会话取操作人 ID、会话版本和截止时间，与目标 ID、请求值一起传给服务。服务在锁内复核并写入，只在提交确认后返回目标账号字段。 |
| [`ManagementAuthority`](../../backend/src/main/java/platform/identity/user/ManagementAuthority.java) | 在当前管理事务中取得共用 PostgreSQL 事务锁，再按主库当前状态复核操作人和期限。开户、状态、密码及角色写入共用此锁。`ManagementFailureHandler` 转换锁内拒绝响应。 |
| [`App`](../../frontend/src/App.tsx)、[`UserManagement`](../../frontend/src/UserManagement.tsx) | `App` 保持身份与 CSRF 的现有恢复逻辑，只为管理员挂载管理区域。`UserManagement` 持有列表、加载、写入、待核对、错误及提示状态，成功写入后按返回 ID 更新当前行。新建账号后由用户手动刷新列表。 |
| [认证客户端](../../frontend/src/auth.ts) | `Account` 复用身份用户字段并增加 `enabled`。`listAccounts` 读取列表，`changeAccountStatus` 发送明确的目标状态与当前 CSRF 令牌；共用现有响应解析及 `AuthError`。 |

[`SecurityConfig`](../../backend/src/main/java/platform/identity/config/SecurityConfig.java) 用同一匿名路径集合配置授权与过滤器范围，其余路由都执行账号状态校验。管理写入在事务内再次复核固定期限与权限，响应规则见 [HTTP 契约的阶段表](IDENTITY-HTTP-API.md#查看和改变账号状态)。

### 网页接线与恢复

`UserManagement` 用加载、写入和待核对状态阻止请求交错。CSRF 恢复交给 `App.loadToken`，会话失效交给 `App.recoverSession`。交互、提示和重试条件见 [HTTP 契约](IDENTITY-HTTP-API.md#查看和改变账号状态)。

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

1. 用户凭账号状态、密码摘要及首次认证版本 `v` 完成凭证检查。摘要升级冲突时须以同一版本重读并重新验证密码。认证提供者返回成功前再次读取状态与版本。账号已禁用、版本不等于 `v` 或账号消失时拒绝登录。读取故障按凭证读取失败处理，此时不能将新身份写入持久会话。
2. 管理员获得管理写入锁后复核自己的身份与期限，检查目标存在并拒绝自我禁用，再在一个事务中将目标设为禁用、将版本变为 `v + 1`，提交后响应成功。仍有效的操作人保证至少保留一名有效管理员，无需额外统计管理员数量。
3. 若第 1 步最后读取发生在第 2 步提交前，登录响应可晚于提交且仍返回 `200`。该会话携带 `v`；禁用提交后的受保护请求读取到 `v + 1`，返回 `401`。若最后读取发生在提交后，则登录返回 `401 INVALID_CREDENTIALS`。

只保证禁用提交后开始的受保护请求被拒绝。已经完成账号状态检查并开始执行的非管理请求可以完成；管理写入还须在锁内复核，以免禁用先提交后仍使用旧管理员权限写入。请求读取数据库的事务快照不能早于请求开始，且不得使用可能延迟的只读副本或缓存。

最终复查位于认证提供者返回成功之前。之后 Spring Security 才执行成功路径上的会话策略和安全上下文写入，`AuthSuccessHandler` 才轮换、保存精简身份。复查失败时本次身份不能在请求结束时被持久化。此要求不规定失败后原有会话必须继续有效。

### 管理员相互禁用

两个事务竞争同一把锁。先取得锁者复核操作人，拒绝自我禁用后执行目标状态写入；后取得锁者重新读取操作人，如已被禁用或版本变化则拒绝。若先行事务回滚，后者可继续。相同协议覆盖开户、重置和角色变更，防止请求通过过滤器后仍用过时权限写入。提交结果不明时，调用方重新读取列表。完整协议见[数据库事务设计](IDENTITY-DATABASE-DESIGN.md#管理写入事务与账号状态迁移)。

<a id="验收矩阵"></a>

## 测试入口

HTTP 测试使用 Testcontainers PostgreSQL 16、真实应用端口和独立 Cookie。并发测试控制交错并观察真实数据库锁等待，期限场景使用测试时钟。注入的存储及提交故障不代替真实故障恢复演练。

账号和会话夹具由 [AccountStatusApiTests](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java) 创建。[LegacySessionCompatibilityTests](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) 构建固定旧版本，用旧应用写入真实会话，再由新应用访问同一测试库。固定提交、完整 Git 历史要求及构建入口见[构建与测试](DEVELOPMENT.md#构建与测试)。旧程序跳过测试与 API 文档的构建仅用于生成夹具。

| 回归范围 | 测试入口 |
| --- | --- |
| 列表、状态、权限、输入、并发与故障 | [AccountStatusApiTests](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java)；交错与故障控制集中在仅供测试的 [AccountStatusTestFaults](../../backend/src/test/java/platform/identity/AccountStatusTestFaults.java) |
| 登录与禁用的最终检查边界 | [`concurrentDisableRejectsLoginOrItsLateSession`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L254) · [`finalAuthenticationReadFailureNeverPersistsNewIdentity`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L227) |
| 管理锁、失权和等待期间到期 | [`concurrentAdministratorsCannotDisableEachOtherSuccessfully`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L278) · [`managementWritesRecheckActorAfterFilter`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L316) · [`waitingManagementRequestExpiresBeforeItCanWrite`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L377) |
| 旧 Cookie 迁移与共享认证回归 | [LegacySessionCompatibilityTests](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) · [认证测试入口](IDENTITY-IMPLEMENTATION.md#测试入口) |

<a id="网页与部署验收"></a>

### 网页与部署验证

[`UserManagement.test.tsx`](../../frontend/src/UserManagement.test.tsx) 通过实际 `App` 和模拟 HTTP 验证页面及恢复分支。[`account-status.spec.ts`](../../frontend/e2e/account-status.spec.ts) 使用真实后端、PostgreSQL 和独立浏览器会话验证状态管理；[auth.spec.ts](../../frontend/e2e/auth.spec.ts) 覆盖登录与开户回归。执行前提及命令见[开发指南](DEVELOPMENT.md)。

部署演练需要覆盖停止旧实例、迁移和旧 Cookie 恢复。本地新旧程序兼容测试不代替部署验收。V3 前的应用不支持账号禁用，回退限制见[数据库设计](IDENTITY-DATABASE-DESIGN.md#管理写入事务与账号状态迁移)。

## 发布 API 示例

[主路径](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L84)与[重新启用](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L128)测试通过 [AuthDocumentation](../../backend/src/test/java/platform/identity/AuthDocumentation.java) 生成脱敏交互，由 [index.adoc](../../backend/src/docs/asciidoc/index.adoc) 引入。生成与访问入口见[构建与测试](DEVELOPMENT.md#构建与测试)，缺失示例与脱敏的构建门禁见 [ADR-0021](adr/0021-test-generated-api-docs.md)。
