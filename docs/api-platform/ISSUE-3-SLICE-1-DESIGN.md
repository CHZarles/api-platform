# Issue #3 切片 1 实施设计

本文说明管理员查看用户、禁用和重新启用账号的组件接线、关键顺序与测试入口。业务不变量见[领域模型](IDENTITY-DOMAIN-MODEL.md#账号管理规则)，路径和响应见 [HTTP 契约](IDENTITY-HTTP-API.md#切片-1查看和改变账号状态)，迁移和事务见[数据库设计](IDENTITY-DATABASE-DESIGN.md#切片-1-迁移和事务设计)。工作分支、HTTP 与网页交付进度、验证结果见 [Issue #3](https://github.com/CHZarles/api-platform/issues/3)，手动复验见 README 的[网页步骤](../../README.md#网页禁用与重新启用)和 [HTTP 步骤](../../README.md#http-禁用与重新启用复验)。

## 组件职责

切片通过用户列表查询、禁用和重新启用接口实现旧会话失效。管理员通过列表取得目标 ID，修改状态，并在结果未知时用同一查询核对当前状态。状态接口同时支持 `enabled=false` 和 `enabled=true`。下表给出 HTTP 和网页的数据流。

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

事务提交是撤销生效的时点。无需在禁用事务中遍历 Spring Session 表，尚未发出请求的旧 Cookie 也已失去访问资格。

### 禁用与登录交错

1. 用户凭账号状态、密码摘要及版本 `v` 完成凭证检查。写入本次认证身份、轮换或保存认证会话前，再读取状态与版本；已禁用、版本不等于 `v` 或账号消失时，拒绝登录。读取故障按凭证读取故障处理，本次身份不得写入持久会话。
2. 管理员获得管理写入锁后复核自己的身份与期限，检查目标存在并拒绝自我禁用，再在一个事务中将目标设为禁用、将版本变为 `v + 1`，提交后响应成功。当前切片由仍有效的操作人保留管理员下限，无需额外统计管理员数量。
3. 若第 1 步最后读取发生在第 2 步提交前，登录响应可晚于提交且仍返回 `200`。该会话携带 `v`；禁用提交后的受保护请求读取到 `v + 1`，返回 `401`。若最后读取发生在提交后，则登录返回 `401 INVALID_CREDENTIALS`。

只保证禁用提交后开始的受保护请求被拒绝。已经完成账号状态检查并开始执行的非管理请求可以完成；管理写入还须在锁内复核，以免禁用先提交后仍使用旧管理员权限写入。请求读取数据库的事务快照不能早于请求开始，且不得使用可能延迟的只读副本或缓存。

最终复查位于认证提供者返回成功之前。之后 Spring Security 才执行成功路径上的会话策略和安全上下文写入，`AuthSuccessHandler` 才轮换、保存精简身份。复查失败时本次身份不能在请求结束时被持久化。此要求不规定失败后原有会话必须继续有效。

### 管理员相互禁用

两个事务竞争同一把锁。先取得锁者复核操作人，拒绝自我禁用后执行目标状态写入；后取得锁者重新读取操作人，如已被禁用或版本变化则拒绝。若先行事务回滚，后者可继续。相同协议覆盖开户，防止管理员在请求通过过滤器后失权仍能创建账号。锁内判断和写入一起提交；提交结果不明时调用方重新读取列表。切片 2、3 对管理员下限的扩展约束见[数据库事务设计](IDENTITY-DATABASE-DESIGN.md#切片-1-迁移和事务设计)。

## 验收矩阵

HTTP 自动化使用 Testcontainers PostgreSQL 16、真实应用端口和独立 Cookie。并发测试用同步点控制交错，并观察真实 PostgreSQL 锁等待。测试时钟可替换，期限断言不依赖真实等待 12 小时。旧版兼容测试由 #2 的旧应用写入会话，再启动迁移后的新应用读取。下表是验收断言与测试入口，不记录另一份通过状态；执行结果和未验收范围以原 Issue 为准。

### 首条行为的测试数据

在独立 PostgreSQL 16 测试库运行 `AccountStatusApiTests`。用初始化管理员登录，通过已有开户接口创建两个使用本次测试唯一用户名的普通账号，两个响应分别提供目标 ID 和对照 ID。每次登录使用独立的 `HttpClient` Cookie 容器，先获取自身匿名 CSRF 令牌，再提交有效测试凭证。管理员写请求使用登录后重新取得的 CSRF 令牌。

| 初始账号 | 独立会话 | 提交前记录 | 禁用提交后的断言 |
| --- | --- | --- | --- |
| 管理员 `ADMIN`，已启用 | A | 当前身份和认证后的 CSRF 令牌 | A 对目标 ID 发送 `PUT`，返回 `200`，目标账号 `enabled=false`。 |
| 目标 `USER`，已启用 | B1、B2 | 同一用户分别登录两次，两份 Cookie 均可访问 `GET /api/auth/me` | 在原截止时间之前，B1、B2 各自首次请求 `/api/auth/me` 均返回 `401 AUTHENTICATION_REQUIRED`。新客户端使用原凭证登录返回 `401 INVALID_CREDENTIALS`。 |
| 对照 `USER`，已启用 | C | 登录响应中的 `user` 和 `expiresAt` | C 请求 `/api/auth/me` 仍返回 `200`，两个字段与禁用前相同。 |

主路径通过 HTTP 创建全部会话，无需手工写入序列化数据。并发互禁另由夹具预置两名启用的管理员，临时停用初始化管理员，使两人互禁时确实只剩两名有效管理员；测试结束后恢复初始化管理员并清理夹具。迁移场景另用旧版应用产生的 Cookie，使用同库中的真实序列化数据验证兼容性。

`LegacySessionCompatibilityTests` 从固定 #2 提交 `98b1144a3e97f5a6cbcbee4b9699858bf3c8d361` 导出并构建旧程序，两个版本先后访问同一独立测试库。测试要求本机 Git 历史包含该提交；CI 使用完整检出。旧程序构建只用于旧会话夹具，跳过其测试与 API 文档，不代替当前版本的完整验证。

管理员 A 用列表查询核对目标 ID 和初始状态。重新启用场景另外保留目标用户的一份旧 Cookie，在禁用后不使用它，直到重新启用后才请求当前身份；该请求仍应被拒绝，随后用全新客户端登录成功。结果未知场景分别注入提交确认丢失和客户端未收到响应，恢复读取后由 A 调用列表核对目标当前状态，不自动重发状态写入。

### 可观察结果

以下方法除旧会话迁移外均位于 `AccountStatusApiTests`，链接直接定位断言入口。

| 场景 | 可观察断言 | 测试入口 |
| --- | --- | --- |
| 用户列表与成功禁用 | 列表按 ID 排序，不暴露摘要或版本；目标两份旧 Cookie 和禁用期间的新登录均被拒绝；无关会话身份和期限不变。 | [`administratorListsAndDisablesUserWithTwoSessions`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L84) |
| 重新启用与迟到禁用 | 重新启用后未使用过的旧 Cookie 仍无效，新登录可用；重复启用不撤销新会话；迟到的禁用按当前状态再次生效。 | [`reenableRequiresFreshLoginAndRepeatedStatePreservesNewSession`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L128) |
| 同值并发 | 两个请求在数据库锁上重叠；无其他状态操作插入时，两次成功响应只对应一次版本递增。 | [`overlappingIdenticalStateChangesIncrementVersionOnlyOnce`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L348) |
| 权限与自我禁用 | 普通用户 `403`、匿名 `401`；GET 和 HEAD 权限一致；缺 CSRF 被拒绝；唯一有效管理员自禁返回 `409`，账号与会话仍可用。 | [`protectsGetHeadAndStatusWritesAndRejectsSelfDisable`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L149) |
| 输入 | 非法 ID、缺失目标、无效 JSON、重复字段及错误媒体类型按契约拒绝。 | [`rejectsInvalidIdsAndRequestShapes`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L176) |
| 旧会话迁移 | 旧应用写入真实会话；迁移后原 Cookie 保留身份与期限，禁用后失效。 | [`cookiesWrittenByIssueTwoSurviveMigrationUntilUserIsDisabled`](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java#L38) |
| 并发登录 | 禁用发生在最终复查前，登录被拒绝；发生在复查后、会话保存前，登录可成功但该会话无法访问受保护资源。 | [`concurrentDisableRejectsLoginOrItsLateSession`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L254) |
| 登录最终读取失败 | 从匿名或已登录 A 的会话登录 B，故障返回 `503`，响应 Cookie 与原 Cookie 均不能取得 B 的身份。 | [`finalAuthenticationReadFailureNeverPersistsNewIdentity`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L227) |
| 管理员互禁 | 两事务确实发生锁等待，最多一个禁用成功，最终仍有一个账号可以管理。 | [`concurrentAdministratorsCannotDisableEachOtherSuccessfully`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L278) |
| 过滤器检查后失权 | 暂停开户或状态写入，先禁用操作人再恢复；锁内拒绝且不写入，状态操作记录拒绝日志。 | [`managementWritesRecheckActorAfterFilter`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L316) |
| 等待期间到期与锁超时 | 观察真实锁等待后推进时钟，到期不写入；数据库锁等待超时按确认回滚处理。 | [`waitingManagementRequestExpiresBeforeItCanWrite`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L377) · [`lockTimeoutIsConfirmedRollback`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L399) |
| 读取失败与清理失败 | 状态或列表读取故障保留 Cookie 与期限；清理旧会话失败也不能放行已禁用账号。 | [`stateReadFailureAndListFailurePreserveCookie`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L211) · [`disabledSessionIsRejectedEvenWhenSessionCleanupFails`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L440) |
| 回滚、提交未知与响应丢失 | 注入事务开始、更新、锁内读取和提交确认故障，区分未提交与结果未知；提交后断开客户端连接，列表仍能核对当前状态。 | [`distinguishesConfirmedRollbackFromUnknownCommit`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L196) · [`lostHttpResponseCanBeResolvedThroughUserList`](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L415) |
| #2 回归 | 初始化、开户、登录退出、摘要升级、固定期限、保存失败及重启恢复沿用既有断言。 | [#2 验证索引](ISSUE-2-IMPLEMENTATION.md#验证索引) |

[`AccountStatusTestFaults`](../../backend/src/test/java/platform/identity/AccountStatusTestFaults.java) 只注册在测试应用中，用于控制交错、读取及事务故障。现有会话存储故障的断言入口见 [#2 验证索引](ISSUE-2-IMPLEMENTATION.md#验证索引)。完整后端构建与环境前提见 [README 文档构建](../../README.md#文档构建)。

### 网页与部署验收

[`UserManagement.test.tsx`](../../frontend/src/UserManagement.test.tsx) 通过实际 `App` 和模拟 HTTP 边界验证列表、状态切换、自禁不可操作、普通用户界面、读取失败、CSRF 手动重提、确认回滚、网络断开与结果未知核对、核对失败后禁止写入和会话恢复。

[`account-status.spec.ts`](../../frontend/e2e/account-status.spec.ts) 在真实后端与 PostgreSQL 上通过网页创建用户、禁用及重新启用，并用独立浏览器上下文验证普通用户无管理界面、已访问和未访问的旧会话均失效、新登录成功。[既有登录与开户回归](../../frontend/e2e/auth.spec.ts)继续覆盖原有行为。执行前提及命令见 [README](../../README.md#本地登录验证)。

部署演练需要覆盖停止旧实例、迁移和旧 Cookie 恢复；本地新旧程序兼容测试不代替部署验收。旧版本不支持账号禁用，回退后的限制见[数据库设计](IDENTITY-DATABASE-DESIGN.md#切片-1-迁移和事务设计)。网页、用户复验和部署的实际状态统一记录在 [Issue #3](https://github.com/CHZarles/api-platform/issues/3)。

## 发布 API 示例

HTTP 测试在断言状态码、响应字段、`Cache-Control` 与 `X-Request-ID` 后，用同一交互生成以下四组示例，每组包含 `http-request.adoc` 和 `http-response.adoc`。

| 片段名 | 交互与生成入口 |
| --- | --- |
| `list-users` | 管理员查询列表；[主路径测试](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L84) |
| `disable-user` | 禁用成功；[主路径测试](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L84) |
| `enable-user` | 重新启用成功；[重新启用测试](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L128) |
| `me-disabled-session` | 旧会话请求当前身份被拒绝；[主路径测试](../../backend/src/test/java/platform/identity/AccountStatusApiTests.java#L84) |

[`AuthDocumentation.documentStatus`](../../backend/src/test/java/platform/identity/AuthDocumentation.java#L61) 只记录布尔值状态请求，列表和旧会话使用 `document`。它们复用请求与响应脱敏逻辑，Cookie、CSRF 令牌和 `Set-Cookie` 中的会话标识只写占位符；`documentJson` 继续校验开户密码脱敏。

[`index.adoc`](../../backend/src/docs/asciidoc/index.adoc) 通过 `include` 引入四组必需片段，说明列表核对与状态变更后的会话行为。生成和访问方式见 [README 文档构建](../../README.md#文档构建)。缺少任一必需片段时文档转换必须失败，构建门禁见 [ADR-0021](adr/0021-test-generated-api-docs.md)。
