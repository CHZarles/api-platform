# API 配置管理 HTTP 接口

## 首次创建与查阅

本页定义当前接口契约。通过 HTTP 测试断言的实际请求与响应按 [ADR-0021](adr/0021-test-generated-api-docs.md) 生成，并随 JAR 发布到 `/docs/`。

以下三个操作共享同源会话和 `/api/admin/**` 的管理员授权。所有正常管理员均可读取全部草稿。响应使用 `application/json` 和 `Cache-Control: no-store`。写请求携带 `/api/auth/csrf` 返回的 `headerName` 和 `token`，读取无需 CSRF。会话及拒绝顺序见[公共身份契约](IDENTITY-HTTP-API.md#错误及处理顺序)。

| 方法和路径 | 成功响应 |
| --- | --- |
| `POST /api/admin/api-drafts` | 首次创建。提交确认后返回 `201`、`Location: /api/admin/api-drafts/{id}` 及详情对象。已有编号返回冲突，绝不覆盖。 |
| `GET /api/admin/api-drafts` | 返回 `200` 和列表页 `{"items":[…],"nextAfter":null}`。每项仅含 `id`、`name`、`status`。按 UUID 升序，最多 50 项。若还有数据，`nextAfter` 为本页最后一项 ID，下次用 `?after={id}` 读后续项。空库返回 `items: []`。分别读取各页时有新草稿写入，可重新从首页查看。 |
| `GET /api/admin/api-drafts/{id}` | 返回 `200` 及详情，或 `404 DRAFT_NOT_FOUND` 表示本次读取未见该编号。详情直接按编号读取，独立于列表及其分页。 |

`id` 是调用方在新建时分配的小写规范 UUID v4，格式为 `xxxxxxxx-xxxx-4xxx-[89ab]xxx-xxxxxxxxxxxx`，`x` 为小写十六进制位。路径、游标和正文使用同一格式。`after` 只能出现一次，值非空，不要求对应行存在。三个操作仅列表接受此查询参数。多余、重复或无效查询参数及无效详情编号返回 `400 INVALID_REQUEST`。

### 创建字段

正文是 UTF-8 的单个 JSON 对象，最多 256 KiB，按实际收到的字节数计。拒绝空正文、尾随值、重复成员（含嵌套对象）及非标准 JSON。仅接受表内字段。禁止隐式类型转换。字符串须可在 PostgreSQL UTF-8 文本中保存，即无 U+0000 或孤立代理码元。字符串长度按 Unicode 码点计。名称、说明和地址按原值保存，不截断。

| 字段 | 接受的值 |
| --- | --- |
| `id` | 必填，由客户端生成，与业务名称无关。 |
| `name` | 必填字符串，1 至 128 个码点，至少一个非空白字符。空白按 Unicode `White_Space` 判定。 |
| `description` | 可选字符串，最多 4,096 个码点。保留换行。 |
| `method` | 本步提供 `GET`。 |
| `upstreamBaseUrl` | 可选绝对 HTTP 或 HTTPS 原点，含主机，可含 1 至 65535 的显式端口及结尾 `/`。允许域名、IPv4 与方括号 IPv6。按 URI 语法解析，scheme 忽略大小写，保留原文。用户名密码、查询、片段和非根路径不属于原点。路径另填。允许本机、内网及云元数据地址，保存和读取都不解析 DNS、不探测目标。[ADR-0003](adr/0003-administrator-owned-upstream-review.md) |
| `upstreamPath` | 可选固定绝对路径，以 `/` 开头。接受 URI 的 path 字符和合法百分号编码，拒绝原始空格、查询、片段、`{`、`}` 和以 `//` 开头的网络路径引用。可单独填写 `/`。 |
| `inputFields` | 可选数组，最多 100 项，保持顺序。每项是对象，只接受下表四个成员。保存时不要求补齐成员。`[]` 和缺项可区分。 |
| `upstreamAuth` | 本步提供 `NONE`。没有凭证输入项，也没有凭证字段进入存储或响应。 |
| `timeoutSeconds` | 可选 JSON 整数字面量，1 至 120（含边界）。不接受字符串、指数和小数表示。 |
| `requestExample`、`responseExample` | 分别传字符串，字符串内必须是一个完整严格 JSON 值。接受对象、数组和标量，拒绝重复成员和尾随值。按 JSON 词法验证，原文保存、原文读出，保留数字写法、成员顺序和空白。字符串 `"null"` 表示已填 JSON 空值示例。 |

可选字段缺省或 JSON `null` 表示未填，详情省略该字段。空字符串 `description` 等同未填。其他可选字符串传 `""` 属于格式错误。页面中未填写的控件省略对应字段。示例中的 JSON 空字符串应传入内容为两个引号的字符串。正文和示例各自的 JSON 容器最多嵌套 64 层，根容器计一层。正文结构超深属请求格式错误，示例超深定位到对应示例字段。

| `inputFields` 的成员 | 已填写时的格式 |
| --- | --- |
| `location` | `PATH`、`QUERY` 或 `BODY`。保存时不据位置决定方法或匹配路径。 |
| `name` | 字符串，1 至 128 个码点，至少一个非空白字符，保留原值。 |
| `type` | `STRING`、`NUMBER`、`BOOLEAN`、`ARRAY` 或 `OBJECT`。嵌套数据由完整示例表达。 |
| `required` | JSON 布尔值 `true` 或 `false`。 |

行内缺项或 `null` 均省略。显式添加的空行可保存为 `{}`。数组中的 `null` 不是对象。页面以可增减的行编辑输入定义，以两个独立的文本框编辑示例。客户端不把示例先转为 JavaScript 数值再序列化。

### 契约示例

仅名称的请求如下。页面自动提供 `id`。

```json
{"id":"8836246c-f58c-4c17-bd79-a3ab963c9383","name":"库存查询"}
```

另一份同名草稿的创建请求如下。

```json
{
  "id": "c7553ff1-950a-4649-88f9-c6ca58352157",
  "name": "库存查询",
  "description": "按仓库查库存",
  "method": "GET",
  "upstreamBaseUrl": "http://127.0.0.1:18082",
  "upstreamPath": "/stock",
  "inputFields": [{"location":"QUERY","name":"warehouse","type":"STRING","required":false}],
  "upstreamAuth": "NONE",
  "timeoutSeconds": 5,
  "requestExample": "{\"warehouse\":\"A\"}",
  "responseExample": "{\"count\":9007199254740993}"
}
```

`201` 和按编号读取的 `200` 均返回已保存的上述成员，并增加 `"status":"DRAFT"`。仅名称示例的详情如下。

```json
{"id":"8836246c-f58c-4c17-bd79-a3ab963c9383","name":"库存查询","status":"DRAFT"}
```

```json
{"items":[{"id":"8836246c-f58c-4c17-bd79-a3ab963c9383","name":"库存查询","status":"DRAFT"},{"id":"c7553ff1-950a-4649-88f9-c6ca58352157","name":"库存查询","status":"DRAFT"}],"nextAfter":null}
```

### 拒绝顺序与恢复

1. 先查会话、期限和账号认证版本，再对写请求检查 CSRF，然后处理待改密限制和管理员角色。仅在通过这些检查后解析路由参数、媒体类型和正文。锁内权限复查见[数据库事务](API-DATABASE-DESIGN.md#写入与读取)。普通用户以有效会话和有效 CSRF 直接保存会得到 `403 ADMIN_REQUIRED`，直接读取同样得到 `403`，编号是否存在不影响响应。
2. 检查路径及查询参数。创建只接受 `application/json`（可带 UTF-8 charset），媒体类型或字符集不符返回 `415 UNSUPPORTED_MEDIA_TYPE`。实际读入超过字节上限返回 `413 DRAFT_BODY_TOO_LARGE`。外层正文解析失败、顶层非对象、任意嵌套对象有重复成员，均返回 `400 INVALID_REQUEST`。示例字符串的内容留到字段检查，内部有重复成员时返回该示例字段的 `INVALID_FORMAT`。
3. 检查允许的成员及各成员的格式。一并返回可独立判定的问题，`400 VALIDATION_FAILED`。缺少、`null` 或全空白名称用 `REQUIRED`，类型不符用 `INVALID_TYPE`，长度、数量、取值范围超限用 `OUT_OF_RANGE`，枚举、UUID、URI 及示例语法不符用 `INVALID_FORMAT`，未知成员用 `UNEXPECTED_FIELD`。必填 `id` 缺少或 `null` 用 `REQUIRED`。错误定位到字段或数组项，例如 `inputFields[0].required`。未知成员统一定位其所属对象（根写 `$`），避免将任意提交内容回显。
4. 创建进入事务后，已有 ID 返回 `409 DRAFT_ID_EXISTS`。已知未写入或回滚返回 `503 DRAFT_CREATE_FAILED`。提交结果不能确定返回 `503 DRAFT_CREATE_OUTCOME_UNKNOWN`。列表、详情数据库读取失败均返回 `503 DRAFT_READ_FAILED`。读取失败、详情未找到、成功读取空列表为三种不同响应。

错误沿用 `code`、`message`、`request_id`，请求编号与 `X-Request-ID` 相同。仅字段校验增加 `errors`。示例、凭证、Cookie、令牌及提交值不进入诊断日志或错误消息。[ADR-0017](adr/0017-structured-logging-errors.md) · [ADR-0020](adr/0020-configuration-secrets.md)

```json
{"code":"VALIDATION_FAILED","message":"请检查草稿字段。","request_id":"example-request","errors":[{"field":"upstreamBaseUrl","code":"INVALID_FORMAT","message":"请输入含主机的 HTTP 或 HTTPS 上游地址。"}]}
```

`401 AUTHENTICATION_REQUIRED` 或 `SESSION_EXPIRED` 要求重新登录。`403 PASSWORD_CHANGE_REQUIRED` 恢复当前身份并进入改密，`403 ADMIN_REQUIRED` 关闭草稿界面并重新读取身份。`403 CSRF_TOKEN_INVALID` 重新获取令牌后等待手动提交。公共过滤器返回的 `503 SESSION_READ_FAILED` 或 `ACCOUNT_STATUS_READ_FAILED` 表示尚未进入草稿写入。未识别的错误、响应中断或无法解析成功回执均按结果未知处理。[页面恢复与核对](ISSUE-4-DRAFT-DESIGN.md#页面与结果核对)
