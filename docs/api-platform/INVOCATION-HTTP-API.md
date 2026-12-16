# API 调用 HTTP 接口

本页定义 GET、POST、PUT、PATCH、DELETE 调用，包含固定路径、具名 PATH 及 NONE/Bearer 上游认证。业务范围见[产品范围](PRODUCT-SCOPE.md#调用行为)，交付证据见 Issue #6 和[开发日志](../../CHANGELOG.md)。网页会话和个人 Key 使用独立认证边界。

## 入口与凭证

使用 GET、POST、PUT、PATCH 或 DELETE 请求 `/api/invoke/{apiId}`，调用当前已提交且在线的版本。含 PATH 定义时按[具名路径规则](#路径参数与-delete-输入设计待确认)追加字段。方法须与版本一致，`apiId` 为小写规范 UUID v4。地址不含版本号；受理按主体当前引用选择正整数版本（1 至 2147483647），见[受理事务](INVOCATION-IMPLEMENTATION.md#受理事务与数据读取)。

请求必须携带一个 `Authorization: Bearer <完整 Key>`。认证方案名不区分大小写，方案与凭证间允许 HTTP 空格分隔；凭证本身不可带空白、逗号或多余材料。拒绝重复 Authorization 头、多个凭证和非规范 Key。凭证须符合[完整 Key 格式](API-KEY-HTTP-API.md#完整-key-格式)，包括 Base64url 解码与重新编码的一致性。公开编号不能代替秘密。

不从查询参数、Cookie、正文或其他头获取调用凭证，不接受网页登录身份作为替代。即使附带已过期、待改密或无法读取的网页登录 Cookie，也只依据 Key 与当前账号启用状态判断调用资格；不加载或撤销该网页会话，不签发会话 Cookie。管理员可用普通用户时期创建且未撤销的 Key 调用，个人 Key 管理端点仍保持原权限。

调用入口支持 GET、POST、PUT、PATCH、DELETE。HEAD、OPTIONS 和其他方法在凭证解析前返回 `405 INVOCATION_METHOD_NOT_ALLOWED`，带 `Allow: GET, POST, PUT, PATCH, DELETE`，不能经 MVC 隐式 HEAD 触发 GET 调用。已支持的方法若与实际版本不符，按[方法与错误顺序](#方法与错误顺序)返回该版本的 Allow。拒绝不请求上游。此入口不新增跨源浏览器调用支持。

## 上游 Bearer 调用设计

[上游 Bearer](PRODUCT-SCOPE.md#发布版本与调用)的[交付状态](API-CONTRACTS.md)单独记录。五种方法沿用个人 Key、目录、调用路径与业务输入。调用者没有上游认证参数。`NONE` 不发 Authorization。`BEARER` 只向受理版本的 HTTPS 目标发送一个 `Authorization: Bearer <该版本 Token>`。平台 Key、Cookie、CSRF 和自定义头不转发。

锁内先复核 Key 和账号，再读在线版本。完整解码包括认证方式、HTTPS、凭据及其解密，先于方法匹配和业务字段检查。配置损坏或凭据不可用返回 `503 INVOCATION_READ_FAILED`，来源 `platform`，无版本头，不请求上游，不降级或换版。

受理后即使发布换版，原请求仍只用原 Token。TLS 失败、重定向、上游 `401` 等沿用[返回与错误归属](#返回与错误归属)，保留受理版本头，不刷新、不重试。符合原规则的 JSON 即使回显 Token 也按原字节返回。

## 查询输入

原始查询串在调用边界严格解码一次。以 `&` 分项，以首个 `=` 分隔名称和值；没有 `=` 表示空字符串值。空查询串表示没有参数，非空串中的空项目拒绝。使用 UTF-8，`+` 解码为空格，`%HH` 按字节解码；畸形转义或无效 UTF-8 返回请求错误。名称精确比较，区分大小写，不去除空白。

- 仅接受版本定义的字段，每个字段最多一次。先解码再检测重复，包括不同编码形式产生的相同名称。
- 必填表示该名称必须出现，不表示字符串必须非空。可选字段可省略，平台不补默认值。
- STRING 的原值可以为空，或包含字符 `null`。其他类型用一个查询值表达一个完整 JSON 值，允许外围 JSON 空白，拒绝尾随值、重复对象成员及非标准数字。
- NUMBER 接受 JSON 数字语法，不转换为浮点数；BOOLEAN 只接受 JSON `true` 或 `false`；ARRAY 和 OBJECT 分别要求相应容器。JSON `null` 不能充当这四种类型。容器中的合法 JSON 内容保留，不新增嵌套字段模式。
- 按发布时的字段顺序构造上游查询。每个名称和值按 UTF-8 编码，再使用 RFC 3986 非保留字符集编码为一个查询组件。空格写 `%20`，字面加号写 `%2B`。已经解码的 `%` 写 `%25`，不做第二次解码。
- 类型检查不重写查询值。数字原文、空白、数组和对象文本均按解码后的原值编码转发，不把 `1.00` 变成 `1`，不重排对象成员。

GET/DELETE 的非空请求体拒绝，不因缺少 Content-Length 而跳过检查；读取最多一个字节即可判断非空，不解析为表单或 JSON。Content-Type 不作为空正文的必填项。

## 返回与错误归属

平台完整读取并校验上游正文后才提交调用响应，不先向客户端流式发送一个后来无法撤回的上游成功状态。

| 响应 | 契约 |
| --- | --- |
| 上游终态 `200`–`599`，排除 `204`、`3xx`、`401`、`405` 与 `206` | 正文必须是 UTF-8 编码的单个合法 JSON 值。返回同一状态码及原正文 UTF-8 字节，不包业务信封、不重写数字或空白；客户端应读取 `X-API-Response-Source: upstream`。 |
| 上游 `204` | 返回 `204`、空正文及 `X-API-Response-Source: upstream`，不设置 JSON Content-Type。 |
| 上游 `3xx` | 不跟随，不转发 Location，返回平台重定向错误。 |
| 上游 `401`、`405`、`206` | 返回 `502 UPSTREAM_RESPONSE_INVALID`，来源为 `platform`；不复制上游挑战、Allow、Content-Range 或正文。保留本次已受理版本头，只请求一次上游。 |
| 平台拒绝或调用故障 | 使用 `application/json`，沿用 `code`、`message`、`request_id`，并设置 `X-API-Response-Source: platform`。输入错误可以带既有 `errors` 数组。 |

需要 JSON 的上游响应只接受 `application/json` 或 `application/*+json`，charset 缺省或为 UTF-8。Content-Encoding 只能缺省或为 identity，平台不自动解压。非 identity 编码、无媒体类型、其他字符集、空正文、多个 JSON 值、重复成员、无效 UTF-8 或畸形 JSON 均返回 `502 UPSTREAM_RESPONSE_INVALID`。顶层 JSON 字符串、数字、布尔、数组、对象及 `null` 都合法。不根据保存的示例校验业务内容。

符合上述状态、媒体和 JSON 规则的上游正文按原字节转发，不扫描凭据文本，不因正文包含 Token 而新增拒绝、脱敏或改写。平台自身不得把保存的配置秘密加入目录、管理响应、平台生成的调用响应或日志。此边界也适用于上游 Bearer，见[已确认的需求](PRODUCT-SCOPE.md#响应保密边界)。

状态限制由用户在 HTTP 方法审计中确认：平台不提供上游认证挑战、方法能力或范围请求协议，继续禁止复制上游头。因此不能透传依赖这些强制头的 `401`、`405`、单段 `206`。此规则收窄旧契约的状态透传范围；旧客户端若依赖这些状态，应改按 `502 UPSTREAM_RESPONSE_INVALID` 处理，不把它解释为平台 Key 失效或方法不匹配，也不自动重发。合法空 `205` 仍按现有非 JSON 错误处理，本次不新增其支持。

调用者不需要指定 Accept；存在时须允许 `application/json`，否则在受理前返回 `406 INVOCATION_NOT_ACCEPTABLE`。成功 JSON 返回规范 `Content-Type: application/json`。此检查不交给可能在上游执行后才失败的 MVC 内容协商。

所有应用生成的调用响应均带 `Cache-Control: no-store` 与平台生成的 `X-Request-ID`。本入口忽略外部提交的 X-Request-ID，防止将任意输入当作可信日志字段或回显秘密。上述响应来源头只由平台设置，绝不复制上游同名头。即使上游正文恰好长得像平台错误，客户端也按来源头区分。

受理成功后的响应，包括上游故障，带 `X-API-ID` 和 `X-API-Version`，对应这次受理的编号与版本。受理前的拒绝省略这两项。响应不返回上游地址、内部异常、Key 编号或用户编号。仅转发上游状态码和 JSON 正文，不转发 Cookie、认证挑战、缓存、跳转、Server 或其他上游头。

## 错误及执行顺序

| HTTP / code | 含义 |
| --- | --- |
| `405 INVOCATION_METHOD_NOT_ALLOWED` | 入口不支持此方法，或方法不匹配当前版本；未受理。Allow 按[方法与错误顺序](#方法与错误顺序)返回。 |
| `401 API_KEY_INVALID` | 缺少、畸形、不存在或已撤销的 Key，或归属账号未启用。统一响应，不泄露是哪一步不符合资格。带 `WWW-Authenticate: Bearer`，不带提交值。 |
| `400 INVALID_INVOCATION_REQUEST` | 路径编号、查询编码、重复或未知字段、非空正文有误。 |
| `406 INVOCATION_NOT_ACCEPTABLE` | Accept 不接受 JSON。 |
| `404 INVOCATION_API_NOT_FOUND` | 本次没有读到此编号的可用配置，不区分已下架、仅有草稿和不存在。 |
| `422 INVOCATION_INPUT_INVALID` | 已定义字段缺失或基本类型不符。字段错误引用公开字段名与稳定类别，不回显输入值。 |
| `503 INVOCATION_READ_FAILED` | 主库、受理锁、事务或版本解码失败。未受理，不请求上游。 |
| `502 UPSTREAM_CONNECTION_FAILED` | DNS、连接、TLS 或连接在完整响应前中断。无法承诺上游未处理。 |
| `504 UPSTREAM_TIMEOUT` | 本次上游调用超过发布版本中的生效超时。 |
| `502 UPSTREAM_RESPONSE_INVALID` | 上游状态、正文或媒体类型不符合上述响应契约，包括上游 `401`、`405`、`206`。 |
| `502 UPSTREAM_REDIRECT_REJECTED` | 上游返回 `3xx`，平台未跟随。 |
| `500 INVOCATION_FAILED` | 未预期的平台故障。返回固定消息和请求编号，不暴露异常或承诺上游未执行。 |

1. 先检查方法，再解析 Key 头及其格式。未通过时不读配置或调用上游。
2. 先匹配调用路径及编号格式，再检查 Accept，最后解码具名段。GET/DELETE 随后检查查询编码和空正文，JSON 正文方法按[正文契约](#post-正文)检查传输及 JSON。随后进入[受理事务](INVOCATION-IMPLEMENTATION.md#受理事务与数据读取)，锁内复核 Key 与账号、完整读取版本，再比较方法并校验字段。
3. 事务确认结束后才执行上游调用。超时、连接失败或回执丢失不自动重试。平台错误与上游 JSON 错误按来源头区分，不仅依赖正文里的 `code`。

版本读取或受理结束失败优先于预备结果，不将连接中断或回调返回当作受理成功。无法匹配规范调用路径的子路径由调用范围的后备处理返回 `400 INVALID_INVOCATION_REQUEST`，避免错误分派到网页认证链。Servlet 容器或防火墙在应用处理前拒绝的畸形 HTTP，不承诺上述 JSON 响应结构，但不得触发上游请求。

下述记录查询提供调用元数据，不恢复原报文或执行调用。用户主动重发是新调用，不提供去重或恰好执行一次的承诺。

<a id="调用记录契约计划"></a>
## 调用记录契约

记录写入和本人查询已实现，管理员筛选查询为后续计划。业务依据是 [R-Q1、R-Q2](PRODUCT-SCOPE.md#记录范围与故障决定)。运行环境须完成 V18 升级才能使用这些能力；验证状态见[开发日志](../../CHANGELOG.md)。构建后的 `/docs/` 包含已断言的本人查询示例。下列 JSON 是设计示意，不替代生成示例。

### 查询身份与请求

记录查询使用正常登录会话，不用 API Key 认证。沿用网页会话、固定到期、账号认证版本及强制改密检查；GET 不要求 CSRF。匿名请求即使提交有效 Key 也不能查询记录。所有应用响应保留 `Cache-Control: no-store` 和本次查询的 `X-Request-ID`，JSON 使用 `application/json`。

| 方法与路径 | 权限与范围 | 查询参数 |
| --- | --- | --- |
| `GET /api/invocation-records` | 仅正常 USER，始终查询本人记录。 | 可选成对游标 `beforeTime`、`beforeId`，拒绝其他参数，包括 `userId`。 |
| `GET /api/admin/invocation-records`，计划，尚未实现 | 仅正常 ADMIN，查询全部记录。 | 同一游标；可选 `userId`、`apiId`、`status`、`from`、`to`，条件取交集。 |

不新增按编号读取、删除、修改或重放记录的端点。HEAD 沿用 MVC 的 GET 语义及相同权限，不返回正文。其他方法与不兼容 Accept 沿用[网页路由规则](API-CONTRACTS.md#路由与方法错误)。非空请求正文返回 `400 INVALID_REQUEST`，不访问上游。

每个参数最多出现一次且非空。严格解码一次，拒绝无效 UTF-8、畸形转义、重复名称、未知参数及不完整游标，不回显提交值。

- `beforeId`、`apiId` 为小写规范 UUID v4。游标不要求实际记录存在，不按游标编号查询其他用户。
- `beforeTime`、`from`、`to` 为有效 UTC ISO-8601 时间，使用 `Z`，小数秒最多六位；不接受时区偏移、闰秒或静默截断。`from` 包含，`to` 不包含；两者都提供时要求 `from < to`。
- `userId` 为规范正十进制字符串，范围 1 至 9223372036854775807，无正号或前导零，与现有账号字符串编号一致。
- `status` 为 200 至 599 的三位十进制 HTTP 状态。只匹配已确认结果，不将未确认记录按失败筛选。

列表按 `startedAt` 降序，同一时间按 `id` 降序，每页最多 50 项。第一页不传游标。后续请求保持筛选条件，将 `nextBefore.startedAt` 作为 `beforeTime`、`nextBefore.id` 作为 `beforeId`；返回严格早于该二元组的记录。没有跨页快照，刷新从第一页重读。并发写入或完成可能改变后续查询，不能把缺项或旧状态作为调用未执行的证据。

### 返回字段与未确认结果

成功返回 `200`，形状为 `{"items":[],"nextBefore":null}`。有下一页时，`nextBefore` 恰有本页最后一条的 `startedAt` 和 `id`。空结果、无对应用户或 API 的管理员筛选都返回空列表，不查询目标当前是否在线，不请求上游。

每条记录只返回以下字段，两种列表使用同一白名单。

| 字段 | 公开含义 |
| --- | --- |
| `id` | 原调用由平台生成的 UUID，与原调用的 `X-Request-ID` 相同；不是本次查询的请求编号。 |
| `startedAt` | 控制器进入时的 UTC 时间，微秒精度。 |
| `userId` | 原调用 Key 持有人的字符串编号，不是查询者编号。 |
| `apiId`、`versionNumber` | 原调用校验所依据的 API 与正整数历史版本。即使方法或字段拒绝也保存该版本，不表示已受理，不因此新增调用版本响应头。 |
| `state` | `UNCONFIRMED` 或 `COMPLETED`。完成包括成功和失败。 |
| `httpStatus`、`responseSource` | 平台形成的 HTTP 结果及来源 `platform` 或 `upstream`。 |
| `durationMs` | 非负整数毫秒。从控制器进入到结果形成的单调时间差，包括受理等待；不含最终结果落库和响应发送。 |
| `errorCode` | 下表中的固定错误类别；成功为 null，不读取上游业务正文中的 `code`。 |
| `upstreamAttempted` | false 表示受理阶段拒绝且未进入网络执行；true 表示进入网络客户端，不保证请求已到达上游。 |

`UNCONFIRMED` 的 `httpStatus`、`responseSource`、`durationMs`、`errorCode`、`upstreamAttempted` 全部为 null。它可能是在途、进程中断或数据库写入未确认，不能显示为成功、失败或“未调用”。只有 `COMPLETED` 才有确定结果；它也不证明客户端已收到响应或上游业务已完成。

```json
{
	"items": [{
		"id": "d8f1fd83-e82e-4c65-86d2-6c341649f5e0",
		"startedAt": "2026-12-16T02:00:00.123456Z",
		"userId": "42",
		"apiId": "8836246c-f58c-4c17-bd79-a3ab963c9383",
		"versionNumber": 1,
		"state": "COMPLETED",
		"httpStatus": 200,
		"responseSource": "upstream",
		"durationMs": 12,
		"errorCode": null,
		"upstreamAttempted": true
	}],
	"nextBefore": null
}
```

### 记录的结果分类

| 平台形成的结果 | `responseSource` | `errorCode` | `upstreamAttempted` |
| --- | --- | --- | --- |
| 合法上游 2xx，包括空 204 | `upstream` | null | true |
| 合法上游 4xx 或 5xx | `upstream` | `UPSTREAM_HTTP_ERROR` | true |
| 版本方法不匹配，405 | `platform` | `INVOCATION_METHOD_NOT_ALLOWED` | false |
| 读取完整版本后的未知业务字段等拒绝，400 | `platform` | `INVALID_INVOCATION_REQUEST` | false |
| 缺失或类型错误，422 | `platform` | `INVOCATION_INPUT_INVALID` | false |
| 连接、DNS、TLS 或完整响应前断连，502 | `platform` | `UPSTREAM_CONNECTION_FAILED` | true |
| 超时，504 | `platform` | `UPSTREAM_TIMEOUT` | true |
| 上游状态、媒体或正文非法，502 | `platform` | `UPSTREAM_RESPONSE_INVALID` | true |
| 上游重定向，502 | `platform` | `UPSTREAM_REDIRECT_REJECTED` | true |
| 网络执行阶段未预期的平台故障，500 | `platform` | `INVOCATION_FAILED` | true |

合法上游范围仍以[返回规则](#返回与错误归属)为准。上游 401、405、206 归平台 502，不能记作平台 Key 401、方法 405 或上游成功。错误类别不含上游地址、输入、正文、异常原文、Key、摘要、Token 或秘密片段。

### 对调用入口的影响

原入口检查、错误优先级、状态码、Allow、来源及版本头不变。新记录从完整在线版本读取成功后开始，不能只凭有效格式的 Key 或 API 路径创建。入口格式拒绝、无效/撤销 Key、禁用账号、不可用 API 和快照故障不产生普通记录。

初始记录的写入或受理提交不能确认时，仍返回 `503 INVOCATION_READ_FAILED`，无版本头且不访问上游。可能存在一条未确认记录，不能把预备的方法或字段拒绝记成已确定的响应。

受理事务正常结束后，方法与字段拒绝也完成记录；原 400、405、422 和版本头省略规则保持不变。正常执行形成结果后再完成记录。最终结果写入失败仅报告平台记录故障，不改变原调用状态、来源、正文或版本头，也不重试上游。查询可能看到未确认记录，或已提交但写入确认丢失的完成记录。无新增调用成功信封或记录状态响应头。

记录按原 Key 归属和绑定版本保留，不随撤销、重置密码、角色变化、下架、归档或再次发布重写。查询仍按本次登录资格控制。记录只用于核对与排查，不是调用幂等键，也不能恢复原请求或响应正文。

### 查询错误

会话、到期、失效、待改密和权限错误沿用[身份契约](IDENTITY-HTTP-API.md)。校验身份与角色后才解析参数和访问记录。

| HTTP / code | 含义与恢复 |
| --- | --- |
| `403 FORBIDDEN` | 不具备该查询端点要求的角色。固定消息“无权查看此范围的调用记录。”，不查询目标用户或记录存在性。 |
| `400 INVALID_REQUEST` | 参数或正文有误。不得将过滤失败转换成不带条件的全量查询。 |
| `503 INVOCATION_RECORD_READ_FAILED` | 主库读取、投影或只读事务失败。固定消息“暂时无法读取调用记录，请稍后重试。”，使用现有错误信封。不能返回空列表或部分结果，不因此使会话失效。 |

只读请求失败可重新读取，不能因此自动重发原 API 调用。本节不约束正式前端页面、组件或路由。

<a id="下架后的调用计划"></a>
## 下架后的调用

[归档](API-HTTP-API.md#api-归档契约)沿用下架后的全部调用行为。归档不会改变已受理调用的版本、响应或上游请求次数，也不向调用者暴露归档状态。

请求格式、凭证及前置检查沿用上述顺序。合法请求持有效 Key，若 API 在受理前已下架，使用与编号不存在完全相同的 `404 INVOCATION_API_NOT_FOUND` 消息及错误结构。来源头为 `platform`，省略 `X-API-ID` 与 `X-API-Version`，上游请求数不增加。数据库或事务故障仍为 `503 INVOCATION_READ_FAILED`。下架先后由[受理事务与下架](INVOCATION-IMPLEMENTATION.md#受理与下架的时序计划)决定。已受理调用仍返回实际结果和原绑定版本头。

<a id="post-json-调用契约计划"></a>
## POST JSON 调用契约

本节基于已确认的 [P-Q1、P-Q2](PRODUCT-SCOPE.md#post-json-api-调用需求)。POST 使用 `POST /api/invoke/{apiId}`，可按[PATH 规则](#路径参数与-delete-输入设计待确认)追加具名段。上游认证支持 NONE 和[版本绑定 Bearer](#上游-bearer-调用设计)，凭证、会话隔离、Accept、响应来源、版本头及响应规则沿用本页。

以下是设计示例，不是已执行的 REST Docs。假设该 API 已发布 POST 配置，定义必填 `sku:STRING`、`quantity:NUMBER`。

```http
POST /api/invoke/7f86a16c-4598-48bc-9762-28ec7fbd80e8 HTTP/1.1
Authorization: Bearer <完整 Key>
Content-Type: application/json

{"sku":"A-100","quantity":2}
```

上游返回 `201` 和 `{"orderId":"O-100"}` 时，平台返回相同状态与正文，附带 `X-API-Response-Source: upstream`、`X-API-ID` 和本次绑定的 `X-API-Version`。响应头的其他约束见[返回与错误归属](#返回与错误归属)。

### POST 正文

- 不接受非空查询串。正文必须存在，且为 UTF-8 的单个严格 JSON 对象。拒绝数组、标量、根 `null`、重复成员、尾随值及畸形 JSON。无输入字段时提交 `{}`，仅可选字段时也可提交 `{}`。
- 必须提供一个有效的 `Content-Type`，仅接受 `application/json` 或 `application/*+json`，charset 缺省或为 UTF-8。`Content-Encoding` 缺省或为 `identity`，不接受压缩正文。平台给上游设置 `Content-Type: application/json`，不转发调用者的该头或其他任意头。
- 正文最多 256 KiB，按实际读取字节计。读取至上限加一即拒绝，不信任 Content-Length，也不绕过分块传输。JSON 容器最多嵌套 64 层，根对象计一层；数字、名称和字符串长度不得受比正文上限更小的隐含解析器限制。
- 字段名解码后精确匹配发布定义，区分大小写，不去除空白。未知顶层字段属于请求格式错误。重复检测覆盖嵌套对象，也覆盖转义后相同的名称。
- STRING 接受 JSON 字符串，包括 `""` 和 `"null"`；NUMBER 接受 JSON 数字，不接受数字字符串；BOOLEAN 接受 `true`、`false`；ARRAY、OBJECT 分别接受对应容器。已定义字段显式 `null` 属于类型错误。可选字段省略时不补值。
- 对象和数组内部只要求合法严格 JSON，不逐层执行顶层字段白名单或基本类型模式。嵌套合法 `null` 可以保留。
- 校验后转发原始 UTF-8 正文字节，保留大整数、小数写法、空白、成员顺序和转义。不会因解析而改变值，不将正文或其索引写入日志、错误或持久化记录。此实现选择比需求中的 JSON 值等价要求更严格。

### 方法与错误顺序

方法来自当前受理版本，调用者的方法必须与之相同。任一已开放方法调用其他方法的配置，返回 `405 INVOCATION_METHOD_NOT_ALLOWED`，`Allow` 为该版本的单个方法。HEAD、OPTIONS 及其他未开放方法在凭证解析前拒绝，`Allow: GET, POST, PUT, PATCH, DELETE`，不能经 MVC 隐式 HEAD 触发执行。

执行顺序如下，所有拒绝都不请求上游。

1. 检查入口方法是否属于 GET、POST、PUT、PATCH、DELETE，再解析唯一 Key 头及凭证格式。
2. 先匹配调用路径及编号格式，再检查 Accept，最后解码具名段。GET/DELETE 随后检查查询解码和空正文；JSON 正文方法依次检查无非空查询串、媒体类型与编码、实际字节上限、严格 UTF-8 及 JSON 结构。
3. 进入原受理短事务。锁内复核 Key 和启用账号，读取在线版本并完整校验存储配置。不存在或已下架、归档仍返回原 404；快照或事务故障仍返回原 503。
4. 比较请求方法与版本方法，再按该版本的字段校验输入。事务正常结束后才返回拒绝或已受理快照。事务结束异常优先于预备的 405、422 或成功，返回读取失败。
5. 已受理快照交给上游客户端。只执行一次对应方法，原始 JSON 正文在同一总截止时间内发送并读取完整响应。

格式正确但凭证已撤销时，锁内先返回 `401 API_KEY_INVALID`，不泄露配置的方法。正文格式故障发生在资格查询前，可能先返回格式错误；这与 GET 的前置格式检查一致。方法匹配失败不算受理成功，不返回 `X-API-ID`、`X-API-Version`。

| 新增或扩展结果 | 含义 |
| --- | --- |
| `415 INVOCATION_UNSUPPORTED_MEDIA_TYPE` | JSON 正文媒体类型、charset 或 Content-Encoding 不支持。 |
| `413 INVOCATION_BODY_TOO_LARGE` | JSON 实际正文超过 262144 字节。 |
| `400 INVALID_INVOCATION_REQUEST` | JSON 正文方法的非空查询、空正文、错误根类型、无效 UTF-8、严格 JSON 错误、超深或未知顶层字段。 |
| `422 INVOCATION_INPUT_INVALID` | 已定义字段缺失或类型错误。`errors` 仍只引用公开字段名和 `REQUIRED`、`INVALID_TYPE`，不回显值。 |
| `405 INVOCATION_METHOD_NOT_ALLOWED` | 扩展为入口方法未开放或当前版本方法不匹配，`Allow` 按上述规则产生。 |

其他错误、消息、来源头和版本头沿用现行契约。JSON 结构检查先于字段语义检查，未知字段先于已定义字段的缺失或类型汇总。POST 超时或连接中断不证明上游没有执行，调用者主动重发属于新的业务请求。平台不自动重试，不新增幂等或结果查询接口。

GET API 的现有 GET 行为不变；对 GET API 发 POST 将经过 POST 格式与 Key 校验后返回版本方法 405，属于新增 POST 支持造成的错误顺序变化。旧调用方如发送错误方法，应按 HTTP 状态及 `Allow` 处理，不能依赖旧 `Allow: GET` 判定整个平台只支持 GET。

<a id="putpatch-json-调用契约计划"></a>
## PUT/PATCH JSON 调用契约

PUT/PATCH 使用已确认的 [U-Q1](PRODUCT-SCOPE.md#putpatch-json-api-调用需求) 正文规则，与 POST 共用输入和响应边界。

新增 `PUT /api/invoke/{apiId}`、`PATCH /api/invoke/{apiId}`，请求方法须与当前已提交且在线的发布版本相同。两者使用与 POST 相同的[正文规则](#post-正文)：具体 JSON 媒体类型、仅 UTF-8 和 identity 编码、实际 262144 字节上限、64 层、严格根对象及字段校验。无字段定义提交 `{}`，不接受空正文、根数组或非空查询串。不新增 JSON Patch 或 JSON Merge Patch 媒体协议，也不由平台执行补丁语义。

入口方法为 GET、POST、PUT、PATCH、DELETE。HEAD、OPTIONS 和其他方法在凭证解析前返回 `405 INVOCATION_METHOD_NOT_ALLOWED`，`Allow: GET, POST, PUT, PATCH, DELETE`。已开放但不匹配版本的方法，在输入格式检查、Key 资格及完整快照解码后，返回同一 405 和该版本单个方法的 Allow。快照或受理事务失败优先返回 `503 INVOCATION_READ_FAILED`，不上游。

PUT/PATCH 复用 POST 的格式检查顺序、字段错误、受理事务、原字节发送、总超时、上游响应与版本头。受理前拒绝无 API/版本头；受理后故障保留绑定版本。平台 Key、Cookie 和 CSRF 不转发。不因 PUT 的幂等语义重试，不提供补丁执行、结果查询或业务幂等机制。

例如发布方法 PUT、字段 `sku:STRING` 和 `quantity:NUMBER` 后，提交 `{"sku":"A-100","quantity":3}`，上游收到一次 PUT 和同一正文。PATCH 使用相同字段规则但转发 PATCH。上游返回 `200` 或 JSON `422` 时保留对应状态和 JSON；媒体、格式、缺失、类型及未知字段错误沿用 POST 的 415、413、400、422 边界。

旧 GET/POST 的合法调用不变。此前不支持的 PUT/PATCH 改为上述解析与资格检查；旧调用方不能继续依赖它们无条件返回入口 405，或依赖固定的旧入口 Allow 值。目录接入只扩大方法枚举，正式前端独立安排支持。

<a id="路径参数与-delete-输入设计待确认"></a>
## 路径参数与 DELETE 输入设计

所有已支持方法均允许具名 PATH。DELETE 使用空正文，可按发布定义附加 QUERY。现有固定路径调用保持兼容。

### 平台路径与上游路径

PATH 字段通过平台调用地址后的具名路径段传入。每两个段表达一个字段名和值，不依赖字段定义的顺序。上游静态路径不进入目录，仍满足 C-Q2。

例如管理员配置私有上游模板 `/warehouses/{warehouse}/items/{sku}`，定义两个必填 PATH 字符串 `warehouse`、`sku` 和可选 QUERY 布尔值 `force`。以下只展示设计中的客户端请求，省略实际 UUID。

```http
DELETE /api/invoke/<apiId>/warehouse/W1/sku/A-100
Authorization: Bearer <完整 Key>
```

上游收到一次 `DELETE /warehouses/W1/items/A-100`。如果配置定义了 `force`，调用方可以附加 `?force=true`，上游也收到该查询参数。没有 QUERY 定义时不需要查询输入，也不接受未知查询字段。DELETE 使用空正文；不把 U-Q1 的 JSON 对象要求套用到 DELETE。

**已确认的契约变化。** 含 PATH 字段的 API 把 `invocationPath` 作为稳定基础路径，调用方按公开字段定义追加具名段。现有固定路径 API 不变；同一 API 后续版本新增 PATH 字段时，调用方需要调整请求。API 编号与基础路径不变，不等于完整资源 URL 永远不变。

不使用专用头或查询串代替 PATH 输入，也不公开上游模板。

### 输入规则

- 模板先支持完整路径段占位符，如 `/items/{sku}`，不支持 `/item-{sku}.json`。PATH 定义与不同占位符名称一一对应，同一占位符重复出现时使用同一个值。PATH 字段必须必填，不通过省略参数删除路径段。
- 名称区分大小写，按名称绑定而非顺序绑定。字段身份是 `(location, name)`；不同位置的同名字段不能互相覆盖。具名段中的重复或未知名称拒绝，缺失已定义字段返回字段错误。
- 路径先按原始 `/` 分段，再严格按 UTF-8 解码一次。路径中的 `+` 是加号，不沿用 QUERY 的空格解释。畸形转义和无效 UTF-8 拒绝。
- STRING 使用解码后的原文。NUMBER、BOOLEAN、ARRAY、OBJECT 沿用查询字段的单个严格 JSON 值表达，保留数字和 JSON 文本，不展开对象或拆分数组，不接受根 `null`。D6-Q2 明确确认该 PATH 编码，不把 G-Q3 的查询规则当作自动授权。
- 每个值只占一个路径段。拒绝空值、完整 `.` 或 `..`、解码后的斜杠、反斜杠及控制字符；不把这些值自动改写成另一个资源。该限制同样适用于数组或对象的原文。编码仅保留 RFC 3986 非保留字符，空格为 `%20`、加号为 `%2B`、字面百分号为 `%25`，不再次解释值中的转义文本。
- GET 支持 PATH 与既有 QUERY；POST/PUT/PATCH 支持 PATH 与既有 JSON BODY，暂不改变它们拒绝非空查询串的已确认契约；DELETE 支持 PATH、按定义选用的 QUERY 及空正文。固定路径且无 PATH 字段的配置继续允许，不强制每个 DELETE 都有资源编号。

实际 Servlet、安全链及代理可能在应用前拒绝编码路径。实现前先用真实 HTTP 验证选定表示，不为放行路径值而全局关闭防火墙，也不承诺绕过入口设施拒绝的请求。

2026-12-14 的本地真实 Servlet 与安全链探针中，原始加号、UTF-8 中文、编码后的数组、对象和空格到达 Key 过滤器；`%25`、`%252F`、`%2E`、`%3B` 在此前被拒绝，返回非 `API_KEY_INVALID` 的 401。编码的斜杠、反斜杠和无效 UTF-8 返回 400。这是入口兼容证据，不是成功受理或上游执行证据。不能由支持五种类型推出该类型的所有值均可穿过部署入口。用户已确认 D6-Q3，发布时拒绝含 `%` 或 `;` 的 PATH 字段名称；草稿仍可暂存这些值，实际 PATH 值的编码规则不变。

依据为 [RFC 3986 的路径定义](https://www.rfc-editor.org/rfc/rfc3986#section-3.3)和 [RFC 9110 的 DELETE 语义](https://www.rfc-editor.org/rfc/rfc9110#section-9.3.5)。RFC 不替本平台选择具名段格式或五种类型的序列化方式。

### 错误与执行顺序

入口方法、Key 格式、apiId、Accept 和传输检查仍先于受理事务。原始 PATH 解码、具名段结构错误或解码后重复名称返回 `400 INVALID_INVOCATION_REQUEST`。完整配置读取后先比较方法，再检查未知字段，未知字段同样返回该 400；随后汇总已定义字段缺失或类型错误，返回 `422 INVOCATION_INPUT_INVALID`。请求方法不匹配时返回该版本的单个方法 Allow。所有拒绝零上游；坏模板、字段关系或事务结束失败仍返回 `503 INVOCATION_READ_FAILED`，不能改为 404 或输入错误。

对包含 PATH 定义的版本，字段错误增加 `location`，值为 `PATH`、`QUERY` 或 `BODY`。PATH 字段的 `field` 使用 `path.` 加公开名称；QUERY、BODY 维持公开名称。以 `location` 和 `field` 一起定位，同名跨位置字段互不混淆。不含 PATH 定义的既有版本维持原错误结构。错误只引用版本定义的公开字段，不回显未知名称、输入值或展开后的目标。

结构和验证顺序见[路径参数实施设计](INVOCATION-IMPLEMENTATION.md#路径参数与-delete-实施设计待确认)。

## 目录接入

`GET /api/catalog/{apiId}` 的详情白名单包含字符串 `invocationPath`，值为 `/api/invoke/{apiId}`，由已读取的 API 编号确定，不依赖上游地址、Host 或代理头。不新增目录表，也不访问上游。

它是相对于平台站点的基础调用路径。无 PATH 字段时可直接组合部署站点地址使用；有 PATH 字段时，先按[具名路径规则](#路径参数与-delete-输入设计待确认)追加名称和值。不能把管理路径或上游地址当作调用地址。不存在、已下架或尚未提交的版本不返回目录详情。曾经读取到调用路径不保证 API 仍可用，每次调用须通过当前受理检查。

<a id="api-主实体迁移的兼容边界计划"></a>
## API 主实体迁移的兼容边界

V11 基础切片保留原相对调用地址、GET、Bearer Key、查询编码、输入校验和响应原文，当时受理后的版本头为 1。已合入的 #44 保留这些行为，扩大实际版本头的正整数值域。受理成功（含之后的上游故障）携带实际 X-API-ID 与 X-API-Version，受理前拒绝省略这两个头。已下架和不存在的拒绝一致，读取/受理失败不触发上游，不新增自动重试、缓存或 Cookie 依赖。目录返回的 invocationPath 不变。

X-API-Version 表示本次实际受理版本，不随请求完成时的当前版本改变。旧调用方可能依赖唯一版本约定，兼容选择及开放条件见[多版本契约决策](API-HTTP-API.md#后续多版本的兼容风险与契约决策)。不提供历史版本选择参数。

[已确认的工作草稿契约](API-WORKING-DRAFT-HTTP-API.md#兼容方案与启用条件)规定协调升级客户端后启用新发布，本头为 1 至 2147483647 的十进制正整数。调用路径、Bearer Key、输入规则和上游返回规则继续保持。关闭新发布开关只阻止新版本形成，已经存在的当前 V2 仍正常受理并如实返回版本头。后端实现与运行验收见 Issue #43，不代表已部署或正式客户端完成。
