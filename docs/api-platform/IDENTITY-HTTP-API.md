# 内部账号 HTTP 接口

Issue #2 接口契约已核定，运行验收待执行。网页和 HTTP 测试客户端使用同源路径，保存服务器签发的会话 Cookie。事务和会话存储见[实施设计](ISSUE-2-IMPLEMENTATION.md)。

## 公共响应

五个接口的成功和失败响应均带 `Cache-Control: no-store` 和 `X-Request-ID`。有响应正文时使用 `application/json`。错误正文的 `request_id` 与本次响应头的值相同。客户端按稳定的 `code` 判断如何处理，向用户展示 `message`。字段错误通过 `errors` 定位，见 [ADR-0017](adr/0017-structured-logging-errors.md)。

## 用户名校验

登录和创建账号均按解码后的原值校验 `username`。长度为 1～64 个 Unicode 码点，区分大小写。首个或末个码点具有 Unicode 二元属性 `White_Space` 时拒绝输入；任意位置出现 Unicode 通用类别 `Cc` 的控制字符也拒绝输入。网页与后端使用同一判定规则，保留合法的中间普通空格（`U+0020`）。例如，`alice bob` 是合法用户名，首尾含不换行空格（`U+00A0`）的用户名返回字段错误 `username/INVALID_FORMAT`。

## 第一步：登录、读取身份、退出

| 方法和路径 | 请求 | 成功响应 |
| --- | --- | --- |
| `GET /api/auth/csrf` | 匿名或已登录均可，无请求体 | `200`，返回两个字符串 `{"token":"<令牌>","headerName":"X-CSRF-TOKEN"}`。保存响应 Cookie。 |
| `POST /api/auth/login` | `application/x-www-form-urlencoded` 正文，`username`、`password` 各一次，携带 Cookie 和 CSRF 头 | `200`，见下方身份响应。接受新的会话 Cookie，再获取当前会话的 CSRF 令牌。 |
| `GET /api/auth/me` | 携带会话 Cookie，无请求体 | `200`，返回与登录成功相同的身份结构和固定截止时间。 |
| `POST /api/auth/logout` | 携带当前认证会话 Cookie 和 CSRF 头，无请求体 | `204 No Content`，响应体为空。服务端撤销当前会话，通过 `Set-Cookie` 按原名称、域范围及 `Path=/api` 清除会话 Cookie，其他独立会话继续有效。 |

```json
{"user":{"id":"42","username":"alice","role":"ADMIN"},"expiresAt":"2026-12-04T00:00:00Z"}
```

`id` 为字符串，`role` 取 `ADMIN` 或 `USER`。`expiresAt` 是登录时间加 12 小时的 UTC 时间。匿名和已认证会话 Cookie 均使用 `Path=/api` 和 `HttpOnly`，生产 HTTPS 环境同时设置 `Secure`。浏览器向 `/api/auth` 和 `/api/admin` 下的请求自动携带适用的 Cookie。

登录成功后签发持久 Cookie，其到期时刻与响应的 `expiresAt` 一致。在截止前关闭并重新打开同一浏览器，只要 Cookie 仍在，`GET /api/auth/me` 仍返回 `200`。后续请求即使重新下发 Cookie，也沿用原截止时刻。服务端在每个受保护请求前独立检查截止时间，达到 `expiresAt` 即返回 `401`。

登录通过 CSRF 检查后，先按[用户名校验](#用户名校验)检查原值，再验证凭证。提交 `" alice"` 返回 `400 VALIDATION_FAILED`，`errors` 中该项的 `field` 为 `username`、`code` 为 `INVALID_FORMAT`。用户名格式合法时，未知账号和密码错误均返回 `401 INVALID_CREDENTIALS`，省略 `errors`。

登录表单按原值编码用户名和密码，字面加号编码为 `%2B`。查询串中的凭证和重复凭证参数返回 `400 INVALID_REQUEST`。三个 POST 接口使用令牌响应的 `headerName` 作为请求头名，头值使用 `token`。登录使用匿名会话取得的令牌。退出后返回登录页时重新获取匿名令牌。已退出后再次调用退出接口按无有效会话处理。

## 第二步：创建同事账号

`POST /api/admin/users` 使用 `application/json`，携带管理员会话 Cookie 和 CSRF 头。只接受 `username` 和 `password` 两个必填字符串。用户名按[用户名校验](#用户名校验)检查。密码至少 12 个 Unicode 码点，保留空格，允许单一字符类型。

事务提交后返回 `201 Created`，响应只有 `id`、`username` 和 `role`，例如 `{"id":"43","username":"bob","role":"USER"}`。同事使用独立浏览器会话调用登录接口。

## 错误及处理顺序

受保护接口先检查认证会话。写请求随后检查 CSRF，创建账号接口再检查管理员权限，最后校验输入。匿名登录入口先检查 CSRF，再处理凭证。因此普通用户携有效令牌提交过短密码仍收到权限错误，已到期会话携旧令牌访问受保护资源仍返回 `401`。

| HTTP | `code` | 触发条件及客户端行为 |
| --- | --- | --- |
| 400 | `INVALID_REQUEST` | 请求无法解析为所需结构，如损坏的 JSON、查询串携带登录凭证或表单凭证重复。 |
| 400 | `VALIDATION_FAILED` | 能定位到字段的输入错误。一次列出可独立判断的问题。 |
| 401 | `INVALID_CREDENTIALS` | 用户名不存在或密码错误，统一提示“用户名或密码错误”。 |
| 401 | `SESSION_EXPIRED` | 后端读取到已达固定截止时间的会话。提示重新登录。 |
| 401 | `AUTHENTICATION_REQUIRED` | 受保护接口收到匿名请求、已退出会话或已清理的会话。首次加载无法恢复身份时直接显示登录页。此前已登录的页面收到此错误时，返回登录页并提示“登录已失效，请重新登录”。 |
| 403 | `CSRF_TOKEN_INVALID` | CSRF 令牌缺失、错误或已失效。重新获取令牌，提示用户手动提交。 |
| 403 | `ADMIN_REQUIRED` | 普通用户请求创建账号。提示“只有管理员可以创建账号，请联系管理员。”省略 `errors`。 |
| 409 | `USERNAME_ALREADY_EXISTS` | 创建账号遇到用户名唯一冲突。提示“用户名已存在”，以 `errors` 标记 `username`，字段码为 `ALREADY_EXISTS`。 |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | 登录或创建账号的请求体媒体类型与接口约定不符。 |
| 503 | `SESSION_SAVE_FAILED` | 凭证正确但认证会话暂时无法保存。停留在登录页，提示“暂时无法完成登录，请稍后重试。”此次请求未建立可用的认证会话。从全新会话发起登录时，恢复写入后同一浏览器直接访问 `/api/auth/me` 应返回 `401 AUTHENTICATION_REQUIRED`，重新成功登录后才返回 `200`。 |

字段错误码为 `REQUIRED`（缺失）、`INVALID_TYPE`（类型错误）、`UNEXPECTED_FIELD`（多余字段）、`TOO_SHORT`、`TOO_LONG`（长度越界）、`INVALID_FORMAT`（用户名首尾空白或包含控制字符）和 `ALREADY_EXISTS`（用户名重名）。每项只返回字段名、错误码及修正提示，省略提交的值。下面是 11 个字符的开户密码对应的响应正文示例。

```json
{"code":"VALIDATION_FAILED","message":"请检查账号信息。","request_id":"req-7c31","errors":[{"field":"password","code":"TOO_SHORT","message":"密码至少需要 12 个字符。"}]}
```
