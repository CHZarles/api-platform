# 内部账号 HTTP 接口

本文描述内部账号接口契约。#2 的验收结果见 [Issue #2](https://github.com/CHZarles/api-platform/issues/2)，事务与持久化见[数据库设计](IDENTITY-DATABASE-DESIGN.md)。网页和 HTTP 测试客户端使用同源路径，保存服务器签发的会话 Cookie。

本文包含 #3 切片 1 的账号列表与状态接口，以及相应的页面交互约定。HTTP、网页和部署的验收进度见 [Issue #3](https://github.com/CHZarles/api-platform/issues/3)。业务行为见[账号管理规则](IDENTITY-DOMAIN-MODEL.md#账号管理规则)，本地复验见 [README](../../README.md#http-禁用与重新启用复验)。

本文同时定义[切片 2](#切片-2重置密码与强制改密)的密码接口和待改密身份。请求响应示例由 HTTP 测试生成并发布在应用 `/docs/`，交付状态由 Issue 记录。

[切片 3](#切片-3授予和撤销管理员角色)定义角色变更接口，脱敏请求响应示例由 HTTP 测试生成。

## 公共响应

本文接口的成功和失败响应均带 `Cache-Control: no-store` 和 `X-Request-ID`。有响应正文时使用 `application/json`。错误正文的 `request_id` 与本次响应头的值相同。客户端按稳定的 `code` 判断如何处理，向用户展示 `message`。字段错误通过 `errors` 定位，见 [ADR-0017](adr/0017-structured-logging-errors.md)。

## 用户名校验

后端对登录和创建账号解码后的原值校验 `username`。长度为 1～64 个 Unicode 码点，区分大小写。首个或末个码点具有 Unicode 二元属性 `White_Space` 时拒绝输入；任意位置出现 Unicode 通用类别 `Cc` 的控制字符也拒绝输入。保留合法的中间普通空格（`U+0020`）。例如，`alice bob` 是合法用户名，首尾含不换行空格（`U+00A0`）的用户名返回字段错误 `username/INVALID_FORMAT`。网页检查必填后按原值提交，并展示服务端字段错误。

## 第一步：登录、读取身份、退出

当前身份响应由 [`CurrentUserResponse`](../../backend/src/main/java/platform/identity/auth/CurrentUserResponse.java) 定义；待改密访问范围见[切片 2](#切片-2重置密码与强制改密)。

| 方法和路径 | 请求 | 成功响应 |
| --- | --- | --- |
| `GET /api/auth/csrf` | 匿名或已登录均可，无请求体 | `200`，返回两个字符串 `{"token":"<令牌>","headerName":"X-CSRF-TOKEN"}`。保存响应 Cookie。 |
| `POST /api/auth/login` | `application/x-www-form-urlencoded` 正文，`username`、`password` 各一次，携带 Cookie 和 CSRF 头 | `200`，见下方身份响应。接受新的会话 Cookie，再获取当前会话的 CSRF 令牌。 |
| `GET /api/auth/me` | 携带会话 Cookie，无请求体 | `200`，返回与登录成功相同的身份结构和固定截止时间。 |
| `POST /api/auth/logout` | 携带当前认证会话 Cookie 和 CSRF 头，无请求体 | `204 No Content`，响应体为空。服务端撤销当前会话，通过 `Set-Cookie` 按原名称、域范围及 `Path=/api` 清除会话 Cookie，其他独立会话继续有效。 |

```json
{"user":{"id":"42","username":"alice","role":"ADMIN"},"expiresAt":"2026-12-04T00:00:00Z","mustChangePassword":false}
```

`id` 为字符串，`role` 取 `ADMIN` 或 `USER`。`expiresAt` 是登录时间加 12 小时的 UTC 时间。匿名和已认证会话 Cookie 均使用 `Path=/api` 和 `HttpOnly`，生产 HTTPS 环境同时设置 `Secure`。浏览器向 `/api/auth` 和 `/api/admin` 下的请求自动携带适用的 Cookie。

匿名 Cookie 不设置 `Max-Age` 或 `Expires`。登录成功后签发持久 Cookie，按响应的 `expiresAt` 计算剩余整秒作为 `Max-Age`。重新签发时沿用原截止时间。在截止前关闭并重新打开同一浏览器，只要 Cookie 和服务端会话仍有效，`GET /api/auth/me` 就返回 `200`。服务端按 `expiresAt` 的原精度判断会话是否到期，达到截止时间即返回 `401`。

登录通过 CSRF 检查后，先按[用户名校验](#用户名校验)检查原值，再验证凭证。提交 `" alice"` 返回 `400 VALIDATION_FAILED`，`errors` 中该项的 `field` 为 `username`、`code` 为 `INVALID_FORMAT`。登录表单缺少 `password` 或提交空字符串 `password=` 时返回 `400 VALIDATION_FAILED`，字段错误为 `password/REQUIRED`。非空密码按原值验证，包含空格的密码也保留原值。用户名格式合法且密码非空时，未知账号和密码错误均返回 `401 INVALID_CREDENTIALS`，省略 `errors`。

登录表单按原值编码用户名和密码，字面加号编码为 `%2B`。查询串中的凭证和重复凭证参数返回 `400 INVALID_REQUEST`。本文的 POST 和 PUT 接口使用令牌响应的 `headerName` 作为请求头名，头值使用 `token`。登录使用匿名会话取得的令牌。退出后返回登录页时重新获取匿名令牌。已退出后再次调用退出接口按无有效会话处理。

## 第二步：创建同事账号

`POST /api/admin/users` 使用 `application/json`，携带管理员会话 Cookie 和 CSRF 头。只接受 `username` 和 `password` 两个必填字符串，各出现一次。解析顶层对象时，遇到重复的 `username` 或 `password` 即按请求格式错误处理，即使两次的值相同。此检查在字段绑定和账号写入前完成。用户名按[用户名校验](#用户名校验)检查。密码至少 12 个 Unicode 码点，保留空格，允许单一字符类型。

事务提交后返回 `201 Created`，响应只有 `id`、`username` 和 `role`，例如 `{"id":"43","username":"bob","role":"USER"}`。同事使用独立浏览器会话调用登录接口。

**开户请求已发出但浏览器未收到响应。** 页面保留原用户名，提示“未收到开户结果，请先核对原账号。”这条提示由页面生成。

浏览器未收到响应，或收到 `ACCOUNT_CREATE_OUTCOME_UNKNOWN` 时，均按原用户名核对结果。开户 POST 仅由管理员手动重试。可请同事在独立会话使用原用户名和预期密码登录，以确认账号可用。重试原用户名收到 `409` 时，服务端仍返回“用户名已存在”。页面结合上次结果未知的状态提示“该用户名已存在，请先核对原账号。”仅凭此次重名响应无法判断账号由哪次请求创建。

## 切片 1：查看和改变账号状态

两个接口都要求有效的管理员会话；`PUT` 还要求当前会话的 CSRF 头。列表按用户 ID 升序返回全部账号，首版不分页、不提供密码摘要。管理员可以查看自己，但不能禁用自己。列表和状态写入的响应字段一致：`id` 为十进制字符串，`username` 和 `role` 沿用开户定义，`enabled` 为布尔值。

| 方法和路径 | 请求 | 成功响应 |
| --- | --- | --- |
| `GET /api/admin/users` | 无请求体 | `200`，`{"users":[{"id":"42","username":"alice","role":"ADMIN","enabled":true}]}`；没有记录时 `users` 为空数组。 |
| `PUT /api/admin/users/{id}/enabled` | `application/json`，仅接受一个布尔字段 `enabled`，例如 `{"enabled":false}` | `200`，返回目标账号的 `id`、`username`、`role`、`enabled`。提交后才返回成功。 |

`id` 是十进制正整数，不接受符号、小数或前导零。无效或超出 `BIGINT` 范围返回 `400 INVALID_USER_ID`，合法但不存在的账号返回 `404 USER_NOT_FOUND`。非法 JSON、重复字段、非对象、缺失字段、额外字段或非布尔值返回 `400 INVALID_REQUEST`。媒体类型错误返回 `415 UNSUPPORTED_MEDIA_TYPE`。有效管理员禁用自己返回 `409 SELF_DISABLE_FORBIDDEN`，包括平台仅剩自己一名有效管理员的情况。自禁被拒绝后原状态和会话保持有效。其他账号被禁用时，操作人仍计入有效管理员，切片 1 无需为管理员下限单独定义可达的 HTTP 错误。

请求执行时，状态已等于请求值则返回当前账号，且不增加认证版本、不撤销会话。对已禁用账号重新启用不会恢复旧会话。如果账号状态在两次请求之间被其他操作改变，后到达的请求按执行时的当前状态处理。例如，禁用后账号被重新启用并登录，迟到的禁用请求仍会再次禁用账号，撤销该新会话。

状态写入事务确认回滚返回 `503 ACCOUNT_STATUS_UPDATE_FAILED`；提交后结果无法确认返回 `503 ACCOUNT_STATUS_OUTCOME_UNKNOWN`。收到后者或网络断开时，页面提示结果未知并重新读取列表，不自动重发；列表显示的状态是读取时的当前状态，不能证明是哪一次请求产生的，也不能证明之前未发生禁用。只有用户查看结果后才能手动重试。

**页面交互约定。** 管理员页面展示用户名、角色和启用状态，禁用自己按钮不可操作；其他行按当前状态显示禁用或重新启用命令。状态写入期间防止同一行重复提交。成功后更新该行；失败显示服务端提示。列表加载失败时可重试，状态结果未知时刷新列表；核对读取失败时先禁止再次写入，读取成功后才能由用户决定下一次操作。会话失效、CSRF 错误和令牌恢复沿用本页错误处理规则；普通用户不显示管理界面，直接调用仍由后端拒绝。实际交付与验收状态见原 Issue。

受保护请求先检查会话，再对写操作检查 CSRF，接着检查管理员权限和输入。缺少或失效的 CSRF 令牌返回 `403 CSRF_TOKEN_INVALID`。`HEAD /api/admin/users` 与 `GET` 使用相同权限和状态码，响应体为空。禁用账号登录返回 `401 INVALID_CREDENTIALS`，与错误密码一致。登录最后一次检查账号状态和认证版本时，如果禁用已提交则不建立认证会话并返回 `401 INVALID_CREDENTIALS`。检查先完成、禁用后提交时，登录可返回 `200`，但禁用提交后的首次受保护请求必须返回 `401 AUTHENTICATION_REQUIRED`。会话保存失败仍返回 `503 SESSION_SAVE_FAILED`。

下表列出各阶段的错误优先级。受保护请求中，发现账号不存在、被禁用或版本不匹配时，服务端拒绝访问，即便清理会话失败也不能放行。

| 阶段 | 检查结果 | HTTP 和错误码 |
| --- | --- | --- |
| 登录凭证读取或最终复查 | 数据库读取失败，本次身份未写入会话 | `503 CREDENTIAL_READ_FAILED` |
| 受保护请求进入过滤器 | 会话存储读取失败 | `503 SESSION_READ_FAILED` |
| 读取到有效结构的会话 | 先检查固定期限，到期即结束请求 | `401 SESSION_EXPIRED` |
| 受保护请求读取当前账号，或管理员读取用户列表 | 数据库读取失败，保留 Cookie 供重试 | `503 ACCOUNT_STATUS_READ_FAILED` |
| 受保护请求读取当前账号 | 账号不存在、被禁用或版本不匹配 | `401 AUTHENTICATION_REQUIRED` |
| 状态写入或开户已取得事务锁 | 先复核截止时间，锁等待期间到期 | `401 SESSION_EXPIRED`，不写入 |
| 锁内期限有效，重新读取操作人 | 账号、角色或版本已失效 | `401 AUTHENTICATION_REQUIRED`，不写入 |
| 管理写入未能开始、锁等待超时、锁内读取或更新失败且确认未提交 | 状态修改或开户均可由管理员手动重试 | 状态修改 `503 ACCOUNT_STATUS_UPDATE_FAILED`，开户 `503 ACCOUNT_CREATE_FAILED` |
| 数据库已收到提交请求，其结果无法确认 | 核对目标账号，写请求不自动重发 | 状态修改 `503 ACCOUNT_STATUS_OUTCOME_UNKNOWN`，开户 `503 ACCOUNT_CREATE_OUTCOME_UNKNOWN` |

普通用户访问列表或修改状态返回 `403 ADMIN_REQUIRED`。这些新接口的错误响应沿用公共错误结构，且不包含字段值或凭证。状态写入返回 `ACCOUNT_STATUS_UPDATE_FAILED` 时，页面保留当前列表并提示“本次操作未完成，请稍后重试。”；返回 `ACCOUNT_STATUS_OUTCOME_UNKNOWN` 时提示“暂时无法确认操作结果，请先核对账号状态。”；状态读取故障提示“暂时无法读取账号状态，请重试。”。自我禁用提示“不能禁用自己的账号。”，其他错误显示对应的服务端消息。服务端为进入状态事务的操作记录请求 ID、操作人 ID、目标 ID、结果和耗时，不记录密码、Cookie、令牌或密码摘要。

## 切片 2：重置密码与强制改密

`POST /api/auth/login` 和 `GET /api/auth/me` 的成功响应都在顶层包含必填布尔值 `mustChangePassword`，与 `user`、`expiresAt` 并列。普通会话返回 `false`，待改密会话返回 `true`。真实角色仍在 `user.role` 中，截止时间仍从本次登录起算。开户、账号列表和启用状态接口沿用切片 1 的响应字段。

待改密身份的响应结构示例：

```json
{"user":{"id":"43","username":"bob","role":"USER"},"expiresAt":"2026-12-07T00:00:00Z","mustChangePassword":true}
```

| 方法和路径 | 谁可以提交 | JSON 正文 | 提交确认后的响应 |
| --- | --- | --- | --- |
| `POST /api/admin/users/{id}/reset-password` | 正常管理员会话，目标是其他账号 | 仅 `temporaryPassword`，字符串 | `204`，空正文。目标保持原启用状态和角色，全部旧会话失效。 |
| `POST /api/auth/change-password` | 待改密会话，目标由当前会话确定 | 仅 `newPassword`，字符串 | `204`，空正文。全部待改密会话失效，调用方须重新登录。 |

两个请求都使用当前会话 Cookie、CSRF 头和 `Content-Type: application/json`。密码只从正文读取。带查询串的这两个 POST 返回 `400 INVALID_REQUEST`。每次接受一个完整 JSON 对象，指定字段恰好出现一次。空正文、非对象、非法 JSON、缺少或重复字段、多余字段、`null`、非字符串及尾随 JSON 值均返回 `400 INVALID_REQUEST`。合法字符串按[密码规则](IDENTITY-DOMAIN-MODEL.md#不变量与业务规则)校验，少于 12 个 Unicode 码点（含空串）返回 `400 VALIDATION_FAILED`，`errors` 指向对应字段，字段码 `TOO_SHORT`。重置时临时密码与目标当前密码相同、或改密时新密码与当前临时密码相同，均返回同一结构，字段码 `MUST_DIFFER`。密码不裁剪、不规范化。响应和错误不含提交值。

有效待改密会话仅可使用 `GET/HEAD /api/auth/me`、`GET/HEAD /api/auth/csrf`、`POST /api/auth/change-password` 和 `POST /api/auth/logout`。任何其他 API（包括开户、列表、状态修改、重置、在同一待改密会话再次提交登录）返回 `403 PASSWORD_CHANGE_REQUIRED`。其中写请求仍先校验 CSRF。公共静态文档与匿名获取令牌继续可用。退出后可从匿名登录入口重新认证。正常会话调用强制改密返回 `403 PASSWORD_CHANGE_NOT_REQUIRED`。

### 密码请求的判断顺序

下表自上而下执行。沿用[公共响应](#公共响应)、[会话检查错误](#切片-1查看和改变账号状态)和既有登录错误文案。

| 阶段 | 条件与结果 |
| --- | --- |
| 登录入口携带待改密身份 | `POST /api/auth/login` 先于 CSRF 和密码认证检查该身份的期限及主库版本。到期优先返回 `401 SESSION_EXPIRED`；未到期但账号消失、禁用或版本过时返回 `401 AUTHENTICATION_REQUIRED`。这两类响应清理原会话和 Cookie，不继续校验所提交的密码。仍有效的待改密身份先检查 CSRF，令牌通过后返回 `403 PASSWORD_CHANGE_REQUIRED`。匿名登录和普通会话登录沿用原入口。 |
| 受保护请求恢复会话 | 读取故障 `503 SESSION_READ_FAILED`。无有效身份 `401 AUTHENTICATION_REQUIRED`。有效身份到期优先返回 `401 SESSION_EXPIRED`。账号读取故障 `503 ACCOUNT_STATUS_READ_FAILED`。账号消失、禁用或版本过时 `401 AUTHENTICATION_REQUIRED`。 |
| CSRF 与权限 | 写请求先查令牌，失败 `403 CSRF_TOKEN_INVALID`。再判待改密访问范围或强制改密资格，最后判管理角色。正常普通用户提交重置返回 `403 ADMIN_REQUIRED`。 |
| HTTP 输入 | 重置先检查路径 ID，沿用状态接口的 `400 INVALID_USER_ID`。两个 POST 随后检查媒体类型（`415 UNSUPPORTED_MEDIA_TYPE`）、查询串和 JSON 结构，最后检查密码长度。 |
| 事务内复核 | 等待期间到期 `401 SESSION_EXPIRED`。操作人的启用状态、角色资格或认证版本已变化 `401 AUTHENTICATION_REQUIRED`。重置时再检查目标存在（`404 USER_NOT_FOUND`）、自我重置（`409 SELF_RESET_FORBIDDEN`），之后才比较目标密码。禁用账号可被重置，重新启用前任何密码均不能登录。 |
| 写入与提交 | 确认未提交或已回滚分别返回 `503 PASSWORD_RESET_FAILED`、`503 PASSWORD_CHANGE_FAILED`。提交确认丢失分别返回 `503 PASSWORD_RESET_OUTCOME_UNKNOWN`、`503 PASSWORD_CHANGE_OUTCOME_UNKNOWN`。服务端只有在提交确认后才返回 `204`。 |

重置是一次新操作。再次设置另一个临时密码会撤销期间新建的待改密会话。立即重复同一值按 `MUST_DIFFER` 处理，已有会话仍按原状态生效。若期间目标已完成改密，再次设置先前的临时值仍是一次新的重置。密码接口不提供自动重试。

### 密码页面与结果核对

| 页面与结果 | 用户可以做什么 |
| --- | --- |
| 管理员选择目标 | 在用户管理行打开重置表单，显示目标用户名，输入临时密码并确认。自己的重置按钮禁用。提交期间停用表单和列表写入。成功后清空临时值，提示目标用户用临时密码登录。 |
| 临时密码登录或刷新 | 直接显示当前身份、设置新密码和退出。包括管理员在内，进入此页时不挂载控制台、开户或用户管理组件，也不请求管理列表。令牌失败时可单独重取。改密成功后清空输入和前端身份，显示登录页并重新获取匿名 CSRF，等待手动登录。 |
| 登录返回 `PASSWORD_CHANGE_REQUIRED` | 清空登录密码，通过 `/api/auth/me` 恢复真实身份并获取当前 CSRF，按身份进入改密页；身份或令牌读取失败沿用对应的手动重试入口，不自动重发登录。 |
| 改密成功后残留原待改密 Cookie | 当前会话清理失败不改变改密成功的 `204`。若随后直接提交登录得到上述 `401`，登录页清空密码、按错误码提示登录失效或到期，重新获取匿名 CSRF，等待用户重新输入并手动登录，不自动重发登录请求。 |
| 明确失败 | 字段错误定位到密码输入。确认回滚后提示本次未完成，允许手动提交。令牌失效保留当前表单输入并按[令牌恢复](#错误及处理顺序)手动重提。会话失效或到期回登录页。 |
| 管理员未收到结果或收到 `PASSWORD_RESET_OUTCOME_UNKNOWN` | 提示“暂时无法确认重置结果”，清空密码。只重读账号列表核对目标和启用状态，读取失败可重试，成功读取前停用列表写入。即使列表读取成功，也保留未知提示。目标用户可在独立会话手动使用预期临时密码登录并核对身份及待改密状态，确认该凭证此刻可用。禁用或其他操作可能使核对无法完成。需要重新指定凭证时，由管理员选择目标、输入新的临时值并确认一次新重置。 |
| 用户未收到结果或收到 `PASSWORD_CHANGE_OUTCOME_UNKNOWN` | 清空密码，提示结果未知，只用原 Cookie 读 `/api/auth/me`。读取故障时保留待核对状态，只允许重试读取。仍返回本人的待改密身份，可手动重新输入、提交。`401` 回登录页，提示用户手动用预期新密码登录核对。只有新凭证成功登录并返回本人正常身份才能确认它此刻可用。单独一次 `401` 也可能由到期、禁用或另一笔重置产生。 |

密码只留在当前输入表单内存中。切换目标、成功、结果未知或离开表单时清空；核对过程不代替用户试密码，也不自动重发写请求。当前列表、登录和身份读取都只说明读取时的状态，不能归因到某一次历史提交。

## 切片 3：授予和撤销管理员角色

业务规则见[管理员角色变更](IDENTITY-DOMAIN-MODEL.md#管理员角色变更)和[有效管理员](IDENTITY-DOMAIN-MODEL.md#有效管理员)。组件、调用顺序及验收数据见[切片 3 实施设计](ISSUE-3-SLICE-3-DESIGN.md)。

### 角色请求与响应

| 方法和路径 | 请求 | 成功响应 |
| --- | --- | --- |
| `PUT /api/admin/users/{id}/role` | 正常管理员会话 Cookie、当前 CSRF 头、`Content-Type: application/json`；正文仅接受字符串字段 `role` | `200`，返回目标账号的 `id`、`username`、`role`、`enabled`，与现有列表单项及状态接口一致。实际变更只有在事务提交确认后才返回成功。 |

授予管理员角色：

```json
{"role":"ADMIN"}
```

撤销管理员角色，将目标改为普通用户：

```json
{"role":"USER"}
```

例如，对账号 `43` 授权成功的正文为：

```json
{"id":"43","username":"bob","role":"ADMIN","enabled":true}
```

`id` 沿用[状态接口](#切片-1查看和改变账号状态)的十进制正整数及 `BIGINT` 范围规则。请求不接受查询串。正文须是一个完整 JSON 对象，且 `role` 恰好出现一次，只接受大小写完全相同的 `"ADMIN"` 或 `"USER"`。空正文、非法 JSON、非对象、缺失字段、重复字段（即使值相同）、额外字段、`null`、非字符串、其他角色值、小写值及尾随 JSON 值均返回 `400 INVALID_REQUEST`，不做类型转换或大小写修正。

目标不存在返回 `404 USER_NOT_FOUND`。修改自己返回 `409 SELF_ROLE_CHANGE_FORBIDDEN`，包括提交与自己当前角色相同的值。其他目标的相同角色请求是无变更成功，返回执行时的当前账号，不改版本、会话或角色变更记录。判断依据是锁内读到的当前角色；两次请求之间若角色已变化，后来的请求会按新状态执行，不能假定它仍是无变更操作。

目标被禁用或待改密不阻止角色变更。成功响应中的 `enabled` 保持原值，密码及待改密状态不变；授权本身不能使该目标立即拥有正常管理会话。实际角色变更后，所有原会话下次访问受保护资源均被拒绝：已到期的返回 `401 SESSION_EXPIRED`，未到期但版本过时的返回 `401 AUTHENTICATION_REQUIRED`。重新登录才使用新角色；若仍待改密，先遵守[待改密访问范围](#切片-2重置密码与强制改密)。并发登录的旧角色快照同样受[认证版本检查](IDENTITY-DOMAIN-MODEL.md#会话失效)约束。

### 角色请求的判断顺序与失败

请求自上而下处理。公共响应、会话存储故障及 Cookie 行为沿用本页既有规则；请求格式与业务拒绝省略 `errors`，响应不包含提交的字段值。

| 阶段 | 条件与结果 |
| --- | --- |
| 恢复并检查会话 | 沿用[密码请求的会话顺序](#密码请求的判断顺序)：读取故障 `503 SESSION_READ_FAILED`；无有效身份 `401 AUTHENTICATION_REQUIRED`；到期优先 `401 SESSION_EXPIRED`；账号读取故障 `503 ACCOUNT_STATUS_READ_FAILED`；账号消失、禁用或版本过时 `401 AUTHENTICATION_REQUIRED`。 |
| CSRF 与权限 | 先检查 CSRF，失败 `403 CSRF_TOKEN_INVALID`。再限制待改密身份，返回 `403 PASSWORD_CHANGE_REQUIRED`；正常普通用户返回 `403 ADMIN_REQUIRED`。权限拒绝先于路径和正文校验。 |
| HTTP 输入 | 依次检查路径 ID（`400 INVALID_USER_ID`）、媒体类型（`415 UNSUPPORTED_MEDIA_TYPE`）、查询串和完整 JSON（`400 INVALID_REQUEST`）。 |
| 取得管理事务锁后 | 先复核截止时间，锁等待期间到期返回 `401 SESSION_EXPIRED`；再复核操作人，账号、正常管理员资格或认证版本已变化返回 `401 AUTHENTICATION_REQUIRED`。通过后检查目标存在、自我修改，再判断角色是否实际变化。 |
| 写入与提交 | 未能开始事务、锁等待超时、锁内读取或写入失败且确认未提交，返回 `503 ROLE_UPDATE_FAILED`；数据库已收到提交请求但结果无法确认，返回 `503 ROLE_UPDATE_OUTCOME_UNKNOWN`。 |

并发互相撤权时，先提交的操作使另一人的版本失效。后取得锁的请求返回 `401 AUTHENTICATION_REQUIRED`。与禁用、重置交错时也按锁内复核结果决定。维持有效管理员下限的依据见[数据库事务设计](IDENTITY-DATABASE-DESIGN.md#切片-3-角色变更记录与事务)。

角色变更记录写入失败并确认回滚时同样返回 `503 ROLE_UPDATE_FAILED`。本期不提供变更记录查询接口。记录字段与原子提交见[数据库设计](IDENTITY-DATABASE-DESIGN.md#切片-3-角色变更记录与事务)。

| 错误码 | 响应 `message` |
| --- | --- |
| `SELF_ROLE_CHANGE_FORBIDDEN` | `不能修改自己的角色。` |
| `ROLE_UPDATE_FAILED` | `本次角色修改未完成，请稍后重试。` |
| `ROLE_UPDATE_OUTCOME_UNKNOWN` | `暂时无法确认角色修改结果，请先核对账号角色。` |

### 角色页面与结果核对

用户管理行展示当前角色，对其他账号提供授予或撤销管理员角色的命令。确认操作时显示目标用户名、当前角色和拟设角色，管理员明确确认后才提交。自己的角色命令不可操作。提交期间停用管理写入，成功后用响应更新该行；明确回滚后保留当前列表并显示错误，允许用户手动发起新操作。

收到 `ROLE_UPDATE_OUTCOME_UNKNOWN` 或请求已发出却未收到响应时，提示结果未知，只重读 `GET /api/admin/users`。核对读取失败时可重试读取，但继续停用管理写入；读取成功后展示当前角色，保留未知结果说明，由管理员核对后手动确认下一次操作。不得自动重发角色 PUT，也不能因列表角色恰好等于预期就断言某一次历史请求成功。若期间其他管理员再次改了角色，新提交仍按执行时状态处理。读取时失去身份或权限按对应错误处理，不能绕过权限进行核对。

CSRF 恢复、会话失效及普通用户隐藏管理界面沿用[现有处理规则](#错误及处理顺序)。验收与交付记录归属 [Issue #3](https://github.com/CHZarles/api-platform/issues/3)。

## 错误及处理顺序

本节定义现有基础接口的共同处理规则；切片 2 的新增错误及受限会话判断顺序见[密码请求的判断顺序](#密码请求的判断顺序)，角色接口见[角色请求的判断顺序与失败](#角色请求的判断顺序与失败)。

受保护接口先检查认证会话。写请求随后检查 CSRF，创建账号接口再检查管理员权限，最后校验输入。匿名登录入口先检查 CSRF，再处理凭证。因此普通用户携有效令牌提交过短密码仍收到权限错误，已到期会话携旧令牌访问受保护资源仍返回 `401`。

服务端错误正文使用 `code`、`message` 和 `request_id`。字段问题另带 `errors`，每项包含 `field`、`code` 和 `message`。客户端按错误码分支。表中 `message` 列里用行内代码排印的文案可逐字验收，其余为可调整的修正提示示例。

| 接口及触发条件 | HTTP / `code` | 响应 `message` | 页面或调用方动作 |
| --- | --- | --- | --- |
| 登录参数重复或来自查询串，开户 JSON 无法解析或含重复的 `username` 或 `password` | 400 `INVALID_REQUEST` | 请求格式有误，请检查提交内容。 | 调用方修正请求结构。 |
| 开户 JSON 顶层为数组、`null` 或其他非对象值 | 400 `INVALID_REQUEST` | 请求正文应为 JSON 对象。 | 改为对象再提交。响应省略 `errors`。空对象 `{}` 进入字段校验，一次返回 `username/REQUIRED` 和 `password/REQUIRED`。 |
| 登录或开户字段校验失败 | 400 `VALIDATION_FAILED` | 请检查账号信息。 | 按 `errors[].field` 显示各项修正提示。 |
| 登录时账号未知、密码错误或账号已禁用 | 401 `INVALID_CREDENTIALS` | `无法登录，请检查用户名、密码或联系管理员` | 留在登录页，省略字段错误。 |
| 当前身份、退出或开户时读到已过期会话 | 401 `SESSION_EXPIRED` | 登录已过期，请重新登录。 | 返回登录页，提示“登录已过期，请重新登录”。 |
| 当前身份、退出或开户时无可用认证会话。认证数据无法反序列化，或身份可读取但 `expiresAt` 缺失或类型错误时，服务端使该会话失效并清除 Cookie | 401 `AUTHENTICATION_REQUIRED` | 请先登录。 | 首次加载直接显示登录页。此前已登录的页面提示“登录已失效，请重新登录”。 |
| 写请求的 CSRF 令牌缺失或失效 | 403 `CSRF_TOKEN_INVALID` | 页面验证信息已失效。 | 按下文的令牌恢复流程处理。 |
| 普通用户请求开户 | 403 `ADMIN_REQUIRED` | `只有管理员可以创建账号，请联系管理员。` | 显示权限提示，省略 `errors`。 |
| 开户时用户名唯一冲突 | 409 `USERNAME_ALREADY_EXISTS` | `用户名已存在` | 首次提交重名时按 `username/ALREADY_EXISTS` 提示更换用户名。若上次提交结果未知，优先展示上文的核对提示。 |
| 登录或开户的请求体媒体类型错误 | 415 `UNSUPPORTED_MEDIA_TYPE` | 请求内容类型有误，请检查 Content-Type。 | 登录使用表单编码，开户使用 JSON。 |
| 开户暂时无法开启事务，或后端确认本次事务已回滚 | 503 `ACCOUNT_CREATE_FAILED` | `本次开户未完成，请稍后重试。` | 保留原用户名，显示响应提示，由管理员手动重试。 |
| 开户已请求提交，但后端无法确认提交结果 | 503 `ACCOUNT_CREATE_OUTCOME_UNKNOWN` | `暂时无法确认开户结果，请先核对原账号。` | 保留原用户名，显示响应提示，按上文核对原账号。 |
| 读取当前身份、退出或开户时，在认证检查阶段暂时无法读取会话存储 | 503 `SESSION_READ_FAILED` | 暂时无法读取登录状态，请重试。 | 保留 Cookie，允许重试。退出或开户收到此响应时，该次请求尚未执行撤销或创建操作，页面提示“本次操作尚未执行，请重试。”，由用户手动重发。 |
| 退出时暂时无法确认会话已撤销 | 503 `SESSION_REVOCATION_FAILED` | 暂时无法确认已退出，请重试。 | 保留 Cookie，显示退出待确认，允许用户重试退出。只有确认撤销才返回 `204` 并清除 Cookie。若重试得到 `401`，按该错误码处理当前会话。 |
| 获取令牌时服务暂时无法生成或保存令牌 | 503 `CSRF_TOKEN_UNAVAILABLE` | 暂时无法获取页面验证信息，请重试。 | 允许重新获取令牌，按下文的登录阶段恢复页面。 |
| 登录时按用户名查询账号遇到临时存储故障 | 503 `CREDENTIAL_READ_FAILED` | `暂时无法完成登录，请稍后重试。` | 本次请求不建立认证会话。页面停留在登录页，允许用户稍后重试。 |
| 登录凭证正确但必须升级的密码摘要暂时无法写入 | 503 `CREDENTIAL_UPDATE_FAILED` | `暂时无法完成登录，请稍后重试。` | 保持未登录状态。数据库恢复后可用原密码重试。 |
| 登录凭证正确但认证会话写入失败 | 503 `SESSION_SAVE_FAILED` | `暂时无法完成登录，请稍后重试。` | 停留在登录页。从全新会话登录时，恢复写入后直接请求 `/api/auth/me` 仍返回 `401 AUTHENTICATION_REQUIRED`，再次成功登录才返回 `200`。 |

**令牌恢复。** 页面收到 `CSRF_TOKEN_INVALID` 后保留当前输入，并调用 `GET /api/auth/csrf`。成功取得新令牌后，提示“页面验证信息已更新，请重新提交”，等待用户手动提交。获取失败时显示本次获取请求的错误消息。如网络中断、没有收到 HTTP 响应，页面提示“未能获取页面验证信息，请检查连接后重试”。用户可重试获取令牌，原写请求始终由用户手动重发。

**登录成功后获取令牌失败。** 登录已返回 `200` 时，进入受保护页面并保留认证身份。页面可以读取 `/api/auth/me`，暂时停用需要 CSRF 令牌的写操作，提示“已登录，暂时无法提交操作，请重试获取验证信息。”重试只发送 `GET /api/auth/csrf`，取得令牌后恢复写操作。期间若受保护接口返回 `401`，按相应的会话错误处理。

### 字段修正提示

| 字段与场景 | 字段 `code` | 字段 `message` 示例 |
| --- | --- | --- |
| 缺少用户名 | `REQUIRED` | 请输入用户名。 |
| 缺少密码，或登录时提供空密码 | `REQUIRED` | 请输入密码。 |
| 开户字段类型错误 | `INVALID_TYPE` | 用户名必须是字符串。 / 密码必须是字符串。 |
| 开户含多余字段，如 `role` | `UNEXPECTED_FIELD` | 请移除此字段。 |
| 用户名为空字符串 | `TOO_SHORT` | 用户名至少需要 1 个字符。 |
| 用户名超过 64 个码点 | `TOO_LONG` | 用户名最多允许 64 个字符。 |
| 用户名首尾有空白或包含控制字符 | `INVALID_FORMAT` | 请移除用户名首尾的空白和其中的控制字符。 |
| 开户密码少于 12 个码点 | `TOO_SHORT` | 密码至少需要 12 个字符。 |
| 开户用户名重名 | `ALREADY_EXISTS` | 此用户名已被使用。 |

例如管理员提交 `{"password":"x","role":"ADMIN"}` 时，响应为 `400`。客户端按字段定位，一次展示可独立判断的三项错误。响应只包含修正信息，省略提交的值。

```json
{
  "code": "VALIDATION_FAILED",
  "message": "请检查账号信息。",
  "request_id": "req-7c31",
  "errors": [
    {"field": "username", "code": "REQUIRED", "message": "请输入用户名。"},
    {"field": "password", "code": "TOO_SHORT", "message": "密码至少需要 12 个字符。"},
    {"field": "role", "code": "UNEXPECTED_FIELD", "message": "请移除此字段。"}
  ]
}
```
