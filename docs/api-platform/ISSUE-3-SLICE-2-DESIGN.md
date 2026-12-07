# Issue #3 切片 2 实施设计

本页说明密码重置与强制改密的组件接线。管理员重置其他账号密码后，目标用户用临时密码进入改密页，设置新密码并重新登录。实现复用切片 1 的认证版本和管理事务锁。验收进度由 [Issue #3](https://github.com/CHZarles/api-platform/issues/3) 记录。

| 查什么 | 权威入口 |
| --- | --- |
| 目标用户、待改密会话、有效管理员 | [账号管理规则](IDENTITY-DOMAIN-MODEL.md#账号管理规则) |
| 请求与响应、错误顺序、网页恢复 | [密码 HTTP 契约](IDENTITY-HTTP-API.md#切片-2重置密码与强制改密) |
| V4 迁移、凭证替换及并发摘要升级 | [数据库设计](IDENTITY-DATABASE-DESIGN.md#切片-2-迁移和事务设计) |
| 已有登录、会话和管理写入 | [登录流程](ISSUE-2-IMPLEMENTATION.md#登录流程) · [状态管理组件](ISSUE-3-SLICE-1-DESIGN.md#组件职责) |

下表链接指向当前组件；验收数据与测试入口集中在本文末尾。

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

[PasswordApiTests](../../backend/src/test/java/platform/identity/PasswordApiTests.java) 在独立 PostgreSQL 16、真实应用端口和真实 Spring Session 上通过 HTTP 断言。用初始化管理员 A 创建目标普通用户 B 和对照普通用户 C。各用唯一测试用户名。B 的原密码、临时密码和新密码分别记作 P、T、N，各取不同的合规字符串。每次登录使用独立 Cookie 容器，取匿名 CSRF，登录后再取得该容器的 CSRF。保留 A、C 的身份和截止时间。

| 账户、会话或交错 | 操作与预期断言 |
| --- | --- |
| A、两份原会话 B1/B2、对照 C | A 重置得到 `204`；B1/B2 首次读身份均 `401`，P 登录 `401 INVALID_CREDENTIALS`。A 仍可管理，C 的 `user` 和 `expiresAt` 不变。 |
| B 用 T 登录两次，得到 R1/R2 | 两个登录与各自 `/me` 均为 `mustChangePassword=true`，同一会话固定截止时间一致。`/csrf` 可用；R1/R2 的列表、开户、启用、重置及再次登录均被拦截。带 CSRF 请求一个未获准的业务路径也应在进入处理器前 `403 PASSWORD_CHANGE_REQUIRED`。另开 R3 验证退出 `204` 且 R1/R2 继续可用。 |
| R1 改密，保留 R2 的原 Cookie | 同 T 的新密码返回 `400`，两份会话仍有效。提交 N 后 `204`，R1/R2 原 Cookie 均 `401`，P/T 均不能登录。用 N 建立正常身份 `mustChangePassword=false`，同一正常会话再次调用改密为 `403`。 |
| 禁用 B，A 为其重置 | 目标仍为禁用，P/T 均不能登录。A 重新启用后，P 无效，T 只得到待改密身份。 |
| 重复重置 | A 提交 T 并建立 R1，再提交 T 得字段 `MUST_DIFFER`，R1 仍可用。用不同临时值再次重置成功，R1 和 T 均失效，只能使用新临时值。普通状态下候选临时值等于 P 同样失败。 |
| 权限与输入 | 匿名重置/改密 `401`，有效会话缺令牌 `403 CSRF_TOKEN_INVALID`，普通用户带令牌重置 `403 ADMIN_REQUIRED`。A 在另有有效管理员时自我重置 `409`，原密码和会话仍可管理、候选密码无效。覆盖非法 ID、目标缺失、媒体类型、严格 JSON、查询串、11/12 个补充平面码点及保留首尾空格的密码。 |
| 仅 A 和另一名有效管理员 D | 用测试夹具把 HTTP 创建的 D 设为 `ADMIN`，再登录 D。新库只保留 A/D 两名有效管理员。分别使 A/D 同时互相重置、A 重置 D 与 D 禁用 A 并发。观察锁等待，先提交者成功，后取得锁者因操作人失权 `401`。最终至少一人能用正常会话管理；待改密管理员不能管理，完成改密后用新密码重新登录可管理。每种顺序用独立初始数据。 |
| 已通过过滤器的管理写入 | 暂停 D 的开户、禁用或重置，A 先重置 D 后恢复，各写入在锁内得到 `401`，再用 A 查询或目标凭证验证无副作用。等待锁时推进测试时钟至截止时刻，管理重置和本人改密都返回 `401 SESSION_EXPIRED`。 |
| R1/R2 并发设置不同的 N1/N2 | 两请求均通过过滤器，确认一个在锁上等待，只有先提交者 `204`，另一方 `401`。只有胜出的新密码能建立普通会话。 |
| R1 改密与 A 再次重置或禁用 | 各强制两种取锁顺序。管理操作先提交时，R1 `401`；改密先提交时正常完成，后续有效管理员操作按当时状态生效。经最终重置只能用最后一个临时密码进入改密页，经最终禁用则任何登录均被拒绝。 |
| P 登录与重置交错 | 在最终复查前、复查后但保存前分别暂停并提交重置，断言前者 `401`，后者即使 `200`，其 Cookie 也取不到身份。对 T 登录与改密提交重跑同一边界。 |
| 旧参数摘要与重置交错 | 沿用 [AuthApiTests](../../backend/src/test/java/platform/identity/AuthApiTests.java) 的旧参数摘要夹具，分别安排条件升级先写、重置先写。重置提交后 P 不能获得可用会话，T 可取得受限会话，最终摘要校验 T。安排两次重置使密码回到首次输入值，旧升级仍因首次版本已变化而被拒绝。 |
| 读取、写入故障 | 用带标记请求注入会话读取、账号读取、登录最终读取、摘要升级、会话保存失败，断言各自既有 `503` 与 Cookie 恢复边界。分别令两种密码事务开始、锁内读取、更新或锁等待失败，确认回滚后旧凭证与全部旧会话按原状态可用。 |
| 改密成功后清理失败与直接重登 | 仅在 R1 改密提交成功后注入一次当前会话清理失败，随后恢复存储。仍返回 `204`，保留浏览器残留的原 Cookie；不刷新页面、不先调用 `/me` 或其他会清理 Cookie 的请求。按页面流程取令牌后直接用 N 提交登录，断言先于 CSRF 和密码认证返回 `401 AUTHENTICATION_REQUIRED` 并清除原 Cookie。页面清空密码、重新获取匿名 CSRF，不自动重发登录；用户重新输入 N 并手动提交后成功，`mustChangePassword=false`。另以 R2 验证原会话已失效；HTTP 测试补充仍可读取的待改密身份已到期且版本过时时优先 `401 SESSION_EXPIRED`，同样清理 Cookie。 |
| 两种写入的结果未知 | 各注入提交后确认丢失与客户端断连。另模拟请求未到达后端。按[页面恢复](IDENTITY-HTTP-API.md#密码页面与结果核对)验证只有只读核对、没有自动重提；核对失败可重读。用独立会话分别验证实际已提交和未提交两种状态，列表值或 `401` 均不被页面标作成功。 |
| 迁移与回归 | 用切片 1 基线 `43220fe` 运行旧应用产生正常 Cookie（含非零版本账号），保留同库迁移 V4，登录前身份、截止时间相同且 `mustChangePassword=false`。首次重置后旧 Cookie 失效。保留 [#2 兼容、固定期限、开户与摘要测试](ISSUE-2-IMPLEMENTATION.md#验证索引)和[切片 1 回归](ISSUE-3-SLICE-1-DESIGN.md#验收矩阵)。 |

并发测试沿用[现有测试同步点和故障注入](../../backend/src/test/java/platform/identity/AccountStatusTestFaults.java)，用数据库锁等待确认请求实际重叠。临时暂停、时钟、第二管理员赋角、旧参数摘要及断线只用于测试。业务断言通过 HTTP，数据库断言补充摘要、版本、锁等待和迁移结果。

[PasswordChange 组件测试](../../frontend/src/PasswordChange.test.tsx) 在模拟 HTTP 边界检查分流、刷新恢复、CSRF 手动重提、网络断开、未知结果只读核对、敏感输入清理，以及待改密管理员不请求管理列表。[浏览器测试](../../frontend/e2e/password-reset.spec.ts) 用独立上下文跑完整主路径；会话清理故障的测试启动方式见 [README](../../README.md#网页重置密码与强制改密)。[旧 Cookie 迁移测试](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) 覆盖 #2 和切片 1 基线。[AuthDocumentation](../../backend/src/test/java/platform/identity/AuthDocumentation.java) 对三种密码字段脱敏，从通过断言的重置、受限登录、受限访问、改密和重新登录交互生成 REST Docs；[index.adoc](../../backend/src/docs/asciidoc/index.adoc) 引入对应必需片段。日志、片段及网页持久存储均不得保留密码、摘要或令牌值。
