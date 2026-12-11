# API 调用 HTTP 接口

本页定义已实现的固定路径、无上游认证 GET 调用，依据[首次 GET 调用需求](PRODUCT-SCOPE.md#首个-get-api-调用的需求分析)。现有网页、账号、草稿与 Key 管理端点不改变认证方式。验证与部署状态见[开发日志](../../CHANGELOG.md)。

## 入口与凭证

`GET /api/invoke/{apiId}` 调用尚未下架的已发布版本。`apiId` 使用现有小写规范 UUID v4。调用地址不包含版本号；本片按编号选择已提交的版本 `1`，具体绑定点见[受理事务](INVOCATION-IMPLEMENTATION.md#受理事务与数据读取)。

请求必须携带一个 `Authorization: Bearer <完整 Key>`。认证方案名不区分大小写，方案与凭证间允许 HTTP 空格分隔；凭证本身不可带空白、逗号或多余材料。拒绝重复 Authorization 头、多个凭证和非规范 Key。凭证须符合[完整 Key 格式](API-KEY-HTTP-API.md#完整-key-格式)，包括 Base64url 解码与重新编码的一致性。公开编号不能代替秘密。

不从查询参数、Cookie、正文或其他头获取调用凭证，不接受网页登录身份作为替代。即使附带已过期、待改密或无法读取的网页登录 Cookie，也只依据 Key 与当前账号启用状态判断调用资格；不加载或撤销该网页会话，不签发会话 Cookie。管理员可用普通用户时期创建且未撤销的 Key 调用，个人 Key 管理端点仍保持原权限。

调用入口只支持 GET。HEAD、OPTIONS 和其他方法在受理前返回 `405 INVOCATION_METHOD_NOT_ALLOWED`，带 `Allow: GET`，不能经 MVC 隐式 HEAD 触发 GET 调用。它们不请求上游。此入口不新增跨源浏览器调用支持。

## 查询输入

原始查询串在调用边界严格解码一次。以 `&` 分项，以首个 `=` 分隔名称和值；没有 `=` 表示空字符串值。空查询串表示没有参数，非空串中的空项目拒绝。使用 UTF-8，`+` 解码为空格，`%HH` 按字节解码；畸形转义或无效 UTF-8 返回请求错误。名称精确比较，区分大小写，不去除空白。

- 仅接受版本定义的字段，每个字段最多一次。先解码再检测重复，包括不同编码形式产生的相同名称。
- 必填表示该名称必须出现，不表示字符串必须非空。可选字段可省略，平台不补默认值。
- STRING 的原值可以为空，或包含字符 `null`。其他类型用一个查询值表达一个完整 JSON 值，允许外围 JSON 空白，拒绝尾随值、重复对象成员及非标准数字。
- NUMBER 接受 JSON 数字语法，不转换为浮点数；BOOLEAN 只接受 JSON `true` 或 `false`；ARRAY 和 OBJECT 分别要求相应容器。JSON `null` 不能充当这四种类型。容器中的合法 JSON 内容保留，不新增嵌套字段模式。
- 按发布时的字段顺序构造上游查询。每个名称和值按 UTF-8 编码，再使用 RFC 3986 非保留字符集编码为一个查询组件。空格写 `%20`，字面加号写 `%2B`。已经解码的 `%` 写 `%25`，不做第二次解码。
- 类型检查不重写查询值。数字原文、空白、数组和对象文本均按解码后的原值编码转发，不把 `1.00` 变成 `1`，不重排对象成员。

非空 GET 请求体拒绝，不因缺少 Content-Length 而跳过检查；读取最多一个字节即可判断非空，不解析为表单或 JSON。Content-Type 不作为空正文 GET 的必填项。

## 返回与错误归属

平台完整读取并校验上游正文后才提交调用响应，不先向客户端流式发送一个后来无法撤回的上游成功状态。

| 响应 | 契约 |
| --- | --- |
| 上游终态 `200`–`599`，排除 `204` 与 `3xx` | 正文必须是 UTF-8 编码的单个合法 JSON 值。返回同一状态码及原正文 UTF-8 字节，不包业务信封、不重写数字或空白；客户端应读取 `X-API-Response-Source: upstream`。 |
| 上游 `204` | 返回 `204`、空正文及 `X-API-Response-Source: upstream`，不设置 JSON Content-Type。 |
| 上游 `3xx` | 不跟随，不转发 Location，返回平台重定向错误。 |
| 平台拒绝或调用故障 | 使用 `application/json`，沿用 `code`、`message`、`request_id`，并设置 `X-API-Response-Source: platform`。输入错误可以带既有 `errors` 数组。 |

需要 JSON 的上游响应只接受 `application/json` 或 `application/*+json`，charset 缺省或为 UTF-8。无媒体类型、其他字符集、空正文、多个 JSON 值、重复成员、无效 UTF-8 或畸形 JSON 均为格式错误。顶层 JSON 字符串、数字、布尔、数组、对象及 `null` 都合法。不根据保存的示例校验业务内容。

调用者不需要指定 Accept；存在时须允许 `application/json`，否则在受理前返回 `406 INVOCATION_NOT_ACCEPTABLE`。成功 JSON 返回规范 `Content-Type: application/json`。此检查不交给可能在上游执行后才失败的 MVC 内容协商。

所有应用生成的调用响应均带 `Cache-Control: no-store` 与平台生成的 `X-Request-ID`。本入口忽略外部提交的 X-Request-ID，防止将任意输入当作可信日志字段或回显秘密。上述响应来源头只由平台设置，绝不复制上游同名头。即使上游正文恰好长得像平台错误，客户端也按来源头区分。

受理成功后的响应，包括上游故障，带 `X-API-ID` 和 `X-API-Version`，对应这次受理的编号与版本。受理前的拒绝省略这两项。响应不返回上游地址、内部异常、Key 编号或用户编号。仅转发上游状态码和 JSON 正文，不转发 Cookie、认证挑战、缓存、跳转、Server 或其他上游头。

## 错误及执行顺序

| HTTP / code | 含义 |
| --- | --- |
| `405 INVOCATION_METHOD_NOT_ALLOWED` | 调用入口不支持此方法；未受理。 |
| `401 API_KEY_INVALID` | 缺少、畸形、不存在或已撤销的 Key，或归属账号未启用。统一响应，不泄露是哪一步不符合资格。带 `WWW-Authenticate: Bearer`，不带提交值。 |
| `400 INVALID_INVOCATION_REQUEST` | 路径编号、查询编码、重复或未知字段、非空正文有误。 |
| `406 INVOCATION_NOT_ACCEPTABLE` | Accept 不接受 JSON。 |
| `404 INVOCATION_API_NOT_FOUND` | 本次没有读到此编号的可用配置，不区分已下架、仅有草稿和不存在。 |
| `422 INVOCATION_INPUT_INVALID` | 已定义字段缺失或基本类型不符。字段错误引用公开字段名与稳定类别，不回显输入值。 |
| `503 INVOCATION_READ_FAILED` | 主库、受理锁、事务或版本解码失败。未受理，不请求上游。 |
| `502 UPSTREAM_CONNECTION_FAILED` | DNS、连接、TLS 或连接在完整响应前中断。无法承诺上游未处理。 |
| `504 UPSTREAM_TIMEOUT` | 本次上游调用超过发布版本中的生效超时。 |
| `502 UPSTREAM_RESPONSE_INVALID` | 上游正文或媒体类型不符合上述响应契约。 |
| `502 UPSTREAM_REDIRECT_REJECTED` | 上游返回 `3xx`，平台未跟随。 |
| `500 INVOCATION_FAILED` | 未预期的平台故障。返回固定消息和请求编号，不暴露异常或承诺上游未执行。 |

1. 先检查方法，再解析 Key 头及其格式。未通过时不读配置或调用上游。
2. 校验路径编号、Accept、查询编码和空正文。随后进入[受理事务](INVOCATION-IMPLEMENTATION.md#受理事务与数据读取)，锁内复核 Key 与账号，再读取版本并校验字段。
3. 事务确认结束后才执行上游调用。超时、连接失败或回执丢失不自动重试。平台错误与上游 JSON 错误按来源头区分，不仅依赖正文里的 `code`。

版本读取或受理结束失败优先于预备结果，不将连接中断或回调返回当作受理成功。无法匹配规范调用路径的子路径由调用范围的后备处理返回 `400 INVALID_INVOCATION_REQUEST`，避免错误分派到网页认证链。Servlet 容器或防火墙在应用处理前拒绝的畸形 HTTP，不承诺上述 JSON 响应结构，但不得触发上游请求。

此片没有调用结果查询或恢复端点；用户主动重发是新调用，不提供去重或恰好执行一次的承诺。

<a id="下架后的调用计划"></a>
## 下架后的调用

请求格式、凭证及前置检查沿用上述顺序。合法请求持有效 Key，若 API 在受理前已下架，使用与编号不存在完全相同的 `404 INVOCATION_API_NOT_FOUND` 消息及错误结构。来源头为 `platform`，省略 `X-API-ID` 与 `X-API-Version`，上游请求数不增加。数据库或事务故障仍为 `503 INVOCATION_READ_FAILED`。下架先后由[受理事务与下架](INVOCATION-IMPLEMENTATION.md#受理与下架的时序计划)决定。已受理调用仍返回实际结果和原绑定版本头。

## 目录接入

`GET /api/catalog/{apiId}` 的详情白名单包含字符串 `invocationPath`，值为 `/api/invoke/{apiId}`，由已读取的 API 编号确定，不依赖上游地址、Host 或代理头。不新增目录表，也不访问上游。

它是相对于平台站点的真实路径，客户端将其与部署站点地址组合，不把管理路径或上游地址当作调用地址。不存在、已下架或尚未提交的版本不返回目录详情。曾经读取到调用路径不保证 API 仍可用，每次调用须通过当前受理检查。

## API 主实体迁移的兼容边界（计划）

基础切片不改变本页任何对外行为。仍使用原相对调用地址、GET、Bearer Key、查询编码、输入校验和响应原文；受理成功（含之后的上游故障）仍携带实际 X-API-ID 与 X-API-Version: 1，受理前拒绝仍省略这两个头。已下架和不存在的拒绝一致，读取/受理失败不触发上游，不新增自动重试、缓存或 Cookie 依赖。目录返回的 invocationPath 不变。

后续多版本的头值域将需要明确契约变更：X-API-Version 表示本次实际受理版本，而非当前完成时版本，不能为兼容旧调用方将 V2 伪报为 1。旧调用方可能依赖当前唯一版本约定，兼容选择及开放条件见[多版本契约决策](API-HTTP-API.md#后续多版本的兼容风险与契约决策)。本阶段不允许新调用绑定 V2，也不承诺新的版本选择参数。
