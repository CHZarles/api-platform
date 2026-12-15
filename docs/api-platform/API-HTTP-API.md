<a id="api-配置管理-http-接口"></a>
# API 配置与目录 HTTP 接口

本页定义创建、查阅、[修改](#未发布草稿修改)、[首次发布](#首次发布)、[目录阅读](#目录阅读接口计划)及客户端恢复。草稿与配置版本的含义见[领域模型](API-DOMAIN-MODEL.md)。实际请求与响应由 HTTP 测试按 [ADR-0021](adr/0021-test-generated-api-docs.md) 生成，随 JAR 发布到 `/docs/`。

请求、响应、身份、CSRF、输入校验、写入结果未知、凭证保护及重试语义是两端共享的 API 契约。具体控件、路由、组件挂载、表单保留方式和页面自拟提示仅约束[后端自用验证客户端](DEVELOPMENT.md#后端自用验证客户端)，不决定正式前端实现。服务端返回的状态、错误码及消息仍以本页为准。

## 首次创建与查阅

全部操作共享同源会话和 `/api/admin/**` 的管理员授权。所有正常管理员均可读取全部草稿。响应使用 `application/json` 和 `Cache-Control: no-store`。写请求携带 `/api/auth/csrf` 返回的 `headerName` 和 `token`，读取无需 CSRF。会话及拒绝顺序见[公共身份契约](IDENTITY-HTTP-API.md#错误及处理顺序)。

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
| `method` | 接受 `GET`、`POST`、`PUT`、`PATCH`、`DELETE`。 |
| `upstreamBaseUrl` | 可选绝对 HTTP 或 HTTPS 原点，含主机，可含 1 至 65535 的显式端口及结尾 `/`。允许域名、IPv4 与方括号 IPv6。按 URI 语法解析，scheme 忽略大小写，保留原文。用户名密码、查询、片段和非根路径不属于原点。路径另填。允许本机、内网及云元数据地址，保存和读取都不解析 DNS、不探测目标。[ADR-0003](adr/0003-administrator-owned-upstream-review.md) |
| `upstreamPath` | 可选绝对路径或完整段占位模板，以 `/` 开头，不得以 `//` 开头。字面段接受 URI path 字符和合法百分号编码，拒绝原始空格、查询和片段。可单独填写 `/`。占位符使用 `{名称}`，名称不套用字面段限制，语法与发布关系见[PATH 规则](#path-与-delete-配置扩展)。 |
| `inputFields` | 可选数组，最多 100 项，保持顺序。每项是对象，只接受下表四个成员。保存时不要求补齐成员。`[]` 和缺项可区分。 |
| `upstreamAuth` | 接受 `NONE`、`BEARER`，凭据规则见[上游 Bearer 配置](#上游-bearer-配置设计)。 |
| `timeoutSeconds` | 可选 JSON 整数字面量，1 至 120（含边界）。不接受字符串、指数和小数表示。 |
| `requestExample`、`responseExample` | 分别传字符串，字符串内必须是一个完整严格 JSON 值。接受对象、数组和标量，拒绝重复成员和尾随值。按 JSON 词法验证，原文保存、原文读出，保留数字写法、成员顺序和空白。字符串 `"null"` 表示已填 JSON 空值示例。 |

可选字段缺省或 JSON `null` 表示未填，详情省略该字段。空字符串 `description` 等同未填。其他可选字符串传 `""` 属于格式错误。页面中未填写的控件省略对应字段。示例中的 JSON 空字符串应传入内容为两个引号的字符串。正文和示例各自的 JSON 容器最多嵌套 64 层，根容器计一层。正文结构超深属请求格式错误，示例超深定位到对应示例字段。

| `inputFields` 的成员 | 已填写时的格式 |
| --- | --- |
| `location` | `PATH`、`QUERY` 或 `BODY`。保存时不据位置决定方法或匹配路径。 |
| `name` | 字符串，1 至 128 个码点，至少一个非空白字符，保留原值。 |
| `type` | `STRING`、`NUMBER`、`BOOLEAN`、`ARRAY` 或 `OBJECT`。嵌套数据由完整示例表达。 |
| `required` | JSON 布尔值 `true` 或 `false`。 |

行内缺项或 `null` 均省略。显式添加的空行可保存为 `{}`。数组中的 `null` 不是对象。后端自用验证客户端以可增减的行编辑输入定义，以两个独立的文本框编辑示例。客户端不把示例先转为 JavaScript 数值再序列化。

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

`201` 和按编号读取的 `200` 均返回已保存的上述成员，并增加 `"status":"DRAFT"`。编辑修订通过下方专用端点获取，不增加到这些响应中。仅名称示例的详情如下。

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

`401 AUTHENTICATION_REQUIRED` 或 `SESSION_EXPIRED` 要求重新登录。`403 PASSWORD_CHANGE_REQUIRED` 恢复当前身份并进入改密，`403 ADMIN_REQUIRED` 关闭草稿界面并重新读取身份。身份失效、失权或切换用户时清除配置与内存输入，恢复管理员身份后重新读取，不恢复旧写请求。`403 CSRF_TOKEN_INVALID` 重新获取令牌后等待手动提交。公共过滤器返回的 `503 SESSION_READ_FAILED` 或 `ACCOUNT_STATUS_READ_FAILED` 表示尚未进入草稿写入。

创建请求的未识别错误、响应中断或无效成功回执均按结果未知处理。未知结果及编号冲突保留原编号，不重发创建。后端自用验证客户端只自动 GET 一次，后续由管理员手动重读。查到记录只说明该编号已有草稿；冲突不能报告本次创建成功，同名记录也不能证明创建成功。一次 `404` 不能证明原创建以后不会提交。读取失败不能解释为记录不存在，核对链接继续保留。确认未写入后，手动重提沿用原编号；主动另行新建则分配新编号。

## 上游 Bearer 配置设计

本节定义 [B-Q1、B-Q2](PRODUCT-SCOPE.md#凭据管理与传输) 的配置契约，[交付状态](API-CONTRACTS.md)单独记录。初始创建和两种草稿 PUT 在配置内接受只写 `upstreamToken`。初始请求放在根对象，工作来源放在 `configuration`。`upstreamAuth` 接受区分大小写的 `BEARER`。

| 提交的 `upstreamAuth` | `upstreamToken` | 保存结果 |
| --- | --- | --- |
| `BEARER` | 合法字符串 | 设置或替换，只影响本草稿。 |
| `BEARER` | 省略 | 保持本草稿已有 Token。新建或本草稿无 Token 时保存为未设置。 |
| `NONE` | 省略 | 明确无认证，清除本草稿 Token。 |
| 省略或 `null` | 省略 | 沿用整体替换，认证回到未选，清除本草稿 Token。 |
| `NONE` 或未选 | 合法字符串 | 拒绝，`upstreamToken / INVALID_FORMAT`。 |
| 任意 | 显式 `null` 或其他非字符串 | 拒绝，`upstreamToken / INVALID_TYPE`。 |
| 任意 | 空串或格式不符的字符串 | 拒绝，`upstreamToken / INVALID_FORMAT`。 |

仅在显式选择 `BEARER` 且省略 Token 时保留旧值。清除后再选 `BEARER` 不恢复先前值。字符串须整串匹配 [RFC 6750 §2.1](https://www.rfc-editor.org/rfc/rfc6750.html#section-2.1) 的 `[A-Za-z0-9._~+/-]+=*`，按原 ASCII 发送。禁止空白、换行和 `Bearer ` 前缀，不裁剪或解码。沿用整个请求 256 KiB 上限。

字段错误沿用 [400 VALIDATION_FAILED 与拒绝顺序](#拒绝顺序与恢复)。认证枚举未知报 `upstreamAuth / INVALID_FORMAT`，非空非字符串报 `INVALID_TYPE`。独立检查 Token 类型和格式，认证值非法时不再报组合错误。回传只读字段按未知成员处理，定位 `$` 或 `configuration`。工作来源字段错误加 `configuration.` 前缀。

创建、详情、编辑与保存回执在原配置位置只返回认证元数据。选中 Bearer 时必有 `"upstreamAuth":"BEARER","upstreamTokenConfigured":true`，未设置则布尔值为 `false`。未选或 `NONE` 省略该布尔值，原响应不变。`draft`、工作来源、发布回执和历史版本同样投影，绝不返回 Token、片段、掩码或密文。列表、管理状态和目录不增加字段。

两种发布仍只提交 `revision`。按原顺序处理权限、来源、历史结果、状态、开关和并发冲突。对新发布，在原 `422 DRAFT_NOT_PUBLISHABLE` 中合并以下字段错误。

- 未选报 `upstreamAuth / REQUIRED`。选择 `BEARER` 却未设置报 `upstreamToken / REQUIRED`。
- 缺原点报 `upstreamBaseUrl / REQUIRED`。Bearer 草稿可保存 HTTP，发布时 HTTP 报 `upstreamBaseUrl / INVALID_FORMAT`。HTTPS 按 scheme 忽略大小写。`NONE` 仍允许 HTTP 和 HTTPS。

配置读取仅报告是否保存了凭据，不证明可解密或上游仍接受。配置结构损坏沿用 `503 DRAFT_READ_FAILED`，版本读取用 `503 DRAFT_PUBLICATION_READ_FAILED`。结构完整但无法解密时，仍可读取元数据、重放历史回执、清除或用可用密钥明确替换。保持已设置的 Token、从版本新建工作来源、发布新版本都必须先能解密原凭据。需要加解密时发生故障，确认回滚后按操作返回 `503 DRAFT_CREATE_FAILED`、`DRAFT_UPDATE_FAILED`、`WORKING_DRAFT_CREATE_FAILED` 或 `DRAFT_PUBLISH_FAILED`。不把故障解释为未设置。提交结果不明仍用各命令原 `*_OUTCOME_UNKNOWN`。

结果未知时丢弃待提交 Token，只按原编号 GET 核对修订或来源回执。已设置标志不能证明保存的是哪次输入。不得自动重发秘密或发布命令。启用前须协调升级会读取或整体替换配置的管理客户端和脚本，避免旧客户端拒读新字段或漏交认证方式而清除 Token。

## 未发布草稿修改

修改沿用上述会话、CSRF、拒绝顺序、JSON 媒体类型、UTF-8、256 KiB 上限、嵌套深度、字段错误及 `Cache-Control: no-store`。过时保存遵循 [E-Q1](PRODUCT-SCOPE.md#未发布草稿修改的并发决定)。

| 操作 | 契约 |
| --- | --- |
| `GET /api/admin/api-drafts/{id}/edit` | 返回 `200 {"draft":{…},"revision":0}`，`draft` 为原完整详情形状。用于编辑加载及修改结果核对，读取不需 CSRF；不存在与故障沿用原详情错误。只允许正常管理员，路径与查询参数严格检查。 |
| `PUT /api/admin/api-drafts/{id}` | 整体替换已有草稿的配置，只有确认提交才返回 `200` 及相同编辑详情结构；不创建不存在的编号，不改变 ID，不发布。路径编号格式与原详情相同，不接受查询参数。 |
| 修订与兼容 | `revision` 为必有 JSON 整数，范围 0 至 9007199254740991。创建内部修订为 0，PUT 成功为提交修订加 1；原创建回执、GET 详情和列表均不增加字段，旧页面可继续创建和核对。 |

PUT 正文包含必填 `revision` 和必填 `name`，其余配置成员与[创建字段](#创建字段)相同。正文不接受 `id`、`status` 或其他成员。`revision` 只接受安全范围内的 JSON 整数字面量，不接受小数、指数、字符串、布尔值或 `null`。缺失使用字段错误 `REQUIRED`，类型错误使用 `INVALID_TYPE`，超界使用 `OUT_OF_RANGE`。服务端不信任客户端提供新修订号。

这是整体替换，不是合并 PATCH。省略或 `null` 的可选字段清除旧值，[只写 Token](#上游-bearer-配置设计)单独处理。空说明仍等同未填。示例空字符串在页面转为省略，非空文本保留原文，只有空白的示例会得到格式错误。JSON 文本 `"null"` 仍表示显式示例。输入定义缺省、`[]`、`[{}]` 保持可区分。不得在保存阶段应用发布默认值或完整性校验。

```json
{"revision":0,"name":"库存查询（修正）","description":"补齐后的说明","timeoutSeconds":5,"responseExample":"{\"count\":9007199254740993}"}
```

成功回执为 `{"draft":{"id":"路径中的编号","status":"DRAFT",…},"revision":1}`，`draft` 包含以上保存字段，旧的其他可选配置已清除。回执详情必须与本次输入及新修订一致，不能把不匹配的成功正文当成已确认保存。以下错误在格式校验和事务内权限复核后判定；身份错误仍优先于目标存在性。

| 情形 | 状态、错误码及恢复 |
| --- | --- |
| 编号不存在 | `404 DRAFT_NOT_FOUND`，不插入；提示原草稿未找到，只允许重读或返回列表。 |
| 来源已形成版本 | `409 DRAFT_ALREADY_PUBLISHED`，优先于修订冲突和上限；停止编辑，提供配置版本入口。 |
| 请求修订与当前修订不符 | `409 DRAFT_REVISION_CONFLICT`，文案“草稿已被修改，请重新读取后再保存。”不更新；保留当前输入供对照，禁止在旧修订上继续保存。重新读取不会自动套用本地输入或提交。 |
| 当前修订已达整数上限 | `409 DRAFT_REVISION_LIMIT`，提示无法继续修改，不更新；不当成格式错误或自动重试。 |
| 已确认回滚或事务未开启 | `503 DRAFT_UPDATE_FAILED`，提示本次修改未保存，保留输入，允许手动重提；期间若别人已修改，重提得到冲突。 |
| 提交结果不确定 | `503 DRAFT_UPDATE_OUTCOME_UNKNOWN`，提示暂时无法确认修改，只 GET 原编号核对，不重发 PUT。 |
| GET 核对失败 | 沿用 `503 DRAFT_READ_FAILED`，只提供重读。不能把失败或本次 404 解释为修改未发生。 |

收到真实 `200` 之前页面不能报告保存成功。`200` 正文无效、响应丢失、未知错误均按结果未知。只有明确的格式、字段、身份、CSRF、未找到、冲突及确认未保存错误按对应类别处理。CSRF 刷新成功后仍等用户主动保存；读取不依赖 CSRF 就绪。

结果核对只对编辑读取端点发 GET，并报告“当前保存内容”，即使读取修订和本地输入相同，也不证明某一次请求的历史结果。核对后管理员可以重新进入编辑，新编辑以刚读取的修订为基线。重新取得权限只允许读取，不恢复旧输入或写请求。新前端不能以旧 GET 详情缺失的修订推测为 0；后端编辑端点不可用时提示读取失败并禁止保存。

## 首次发布

路径中的 `id` 为来源草稿的规范 UUID v4。两个端点均拒绝查询参数，权限、正文和响应约定沿用上文。发布绑定已查看修订，遵循 [P-Q1](PRODUCT-SCOPE.md#首次发布的并发确认)。

| 操作 | 请求与成功结果 |
| --- | --- |
| `POST /api/admin/api-drafts/{id}/publication` | 需 CSRF。请求仅为 `{"revision":2}`，值为管理员查看的已保存修订，采用 PUT 相同的整数字面量和范围。拒绝客户端配置、API 编号或版本号。首次提交确认和重复请求均返回 `200` 和同一版本对象。 |
| `GET /api/admin/api-drafts/{id}/publication` | 无须 CSRF。按来源编号查询本次可见的已提交版本。命中返回 `200` 和与 POST 相同的对象，供结果页刷新、失去回执后核对和管理页判断来源是否已发布。 |

下例为修订 2、无输入、未填超时的来源。`apiId` 是服务端分配的规范 UUID v4，`versionNumber` 恒为 1，`sourceRevision` 来自实际形成版本的修订。`configuration` 必含下例所有成员，有值时另返回 `description`、`requestExample`、`responseExample`。示例是原始字符串。无调用地址、凭证或可公开访问的标记。

```json
{
  "apiId": "7f86a16c-4598-48bc-9762-28ec7fbd80e8",
  "versionNumber": 1,
  "sourceDraftId": "c7553ff1-950a-4649-88f9-c6ca58352157",
  "sourceRevision": 2,
  "configuration": {
    "name": "库存查询",
    "method": "GET",
    "upstreamBaseUrl": "http://127.0.0.1:18082",
    "upstreamPath": "/stock",
    "inputFields": [],
    "upstreamAuth": "NONE",
    "timeoutSeconds": 30,
    "timeoutDefaulted": true
  }
}
```

### 发布拒绝顺序与字段错误

1. 按[公共身份顺序](IDENTITY-HTTP-API.md#错误及处理顺序)处理会话、写请求 CSRF、待改密和管理员角色。再检查路径与查询。POST 依次检查 JSON 媒体类型与 UTF-8、256 KiB 上限、严格 JSON 对象及唯一允许成员 `revision`。沿用 `415 UNSUPPORTED_MEDIA_TYPE`、`413 DRAFT_BODY_TOO_LARGE`、`400 INVALID_REQUEST` 和 `400 VALIDATION_FAILED`。缺少 `revision` 为 `REQUIRED`，显式 `null` 或非整数为 `INVALID_TYPE`。含未知成员即使来源已发布也拒绝。
2. 发布事务复核权限后，优先返回已有版本，包括 `revision` 合法但过时的重复请求。没有版本才判断来源存在、修订匹配和已保存配置的完整性。
3. 校验已保存配置时沿用[创建字段](#创建字段)的格式和数值范围，并检查[发布门槛](API-DOMAIN-MODEL.md#发布门槛)。失败返回 `422 DRAFT_NOT_PUBLISHABLE` 和可独立判断的 `errors`。名称、方法、原点、路径、认证或输入定义缺失时，在对应顶层成员报 `REQUIRED`。`inputFields:[]` 合法。行内缺项定位到 `inputFields[i]` 下的具体成员，报 `REQUIRED`；`false` 表示已填写。GET/DELETE 允许 PATH、QUERY，POST/PUT/PATCH 允许 PATH、BODY，其他位置报 `UNSUPPORTED_LOCATION`。同位置名称从第二次出现起在 `.name` 报 `DUPLICATE_NAME`。

```json
{"code":"DRAFT_NOT_PUBLISHABLE","message":"请补齐草稿并保存后再发布。","request_id":"example-request","errors":[{"field":"inputFields[0].required","code":"REQUIRED","message":"请选择此查询字段是否必填。"}]}
```

| 条件 | HTTP 结果与恢复 |
| --- | --- |
| 来源不存在 | POST 或 GET `404 DRAFT_NOT_FOUND`。核对原编号或返回来源列表。 |
| 来源存在，本次读取尚未见版本 | 仅 GET `404 DRAFT_NOT_PUBLISHED`。未知结果核对页提示“本次尚未查到配置版本”，可再次读取。 |
| 尚无版本且来源已由别人更新 | `409 DRAFT_REVISION_CONFLICT`。提示“草稿已修改，请重新查看已保存内容后再发布”。页面清除旧发布依据，等待查看新修订和主动发布。 |
| 确认未开启事务或已回滚 | POST `503 DRAFT_PUBLISH_FAILED`。只说明本次未完成；可由管理员主动再次发布。 |
| 提交结果无法确认 | POST `503 DRAFT_PUBLISH_OUTCOME_UNKNOWN`。仅 GET 原来源对应的结果。中断或不合法的成功回执也按未知处理。 |
| 读取结果失败 | GET `503 DRAFT_PUBLICATION_READ_FAILED`。保留编号，手动重读。未知错误码、非契约 404 不能当作尚未发布。 |

### 客户端恢复

前端同时核对 HTTP 状态、错误码与正文结构，不能只凭正文中的 `code` 判断上述结果。仅结果 GET 的 `404` 与 `DRAFT_NOT_PUBLISHED` 组合表示本次未见版本。状态缺失、状态与错误码不匹配、正文无效或未知错误，GET 均按读取失败处理并禁止写入，POST 均按结果未知处理并只读取核对。例如 `503 DRAFT_NOT_PUBLISHED` 不能开放发布，`500 CSRF_TOKEN_INVALID` 不能作为确认未发布或自动进入重提流程。身份、CSRF 及字段拒绝也须匹配本页或公共身份契约规定的状态与错误码。

已发布来源仍出现在原列表。原创建回执、列表、普通详情和编辑 GET 的 JSON 形状及 `status:DRAFT` 保持不变。`/edit` 仍可查阅冻结来源修订。该状态值不能判定是否还可修改，也不能当作发布结果。

后端自用验证客户端的详情、编辑和发布检查页先读取来源，再读取该来源的发布结果。只有来源读取成功且结果明确为 `404 DRAFT_NOT_PUBLISHED`，才开放编辑或发布；写入还须有可用 CSRF。发布状态挂起、失败或后端缺少端点时保持只读，不猜测为未发布。任一读取被身份契约拒绝时，清除整页配置与输入，停止剩余读取。客户端不能从旧详情响应推测修订，也不能向缺少发布接口的旧后端发送发布。

字段拒绝后由管理员在原来源修正并保存，再主动发布。修订冲突清除旧发布依据，须重新查看新修订。确认回滚保留已读基线，只允许手动重提。会话或账号读取失败后须重新读取来源及发布状态。后端自用验证客户端在结果未知时只自动 GET 一次；读到版本即展示已有结果，未见版本或读取失败时保留原编号及手动重读入口。管理员可主动返回发布检查，重新查看已保存配置后发起新操作。刷新、浏览器返回、CSRF 恢复和一次 `404` 都不触发 POST 或 PUT。

错误均沿用 `code`、`message`、`request_id` 和 `X-Request-ID`。配置问题只返回字段路径与修正提示。日志只记请求号、路由模板、操作者及来源编号、结果与耗时，省略上游地址、示例、Cookie、令牌和配置正文。身份恢复或 CSRF 刷新不触发任何写入。

<a id="api-下架与状态读取计划"></a>
## API 下架与状态读取

管理员从首次发布回执取得 `apiId`。以下两个端点按该编号定位 API。管理侧仍可通过 `sourceDraftId` 读取来源和完整发布快照。发布 POST 及读取发布结果 GET 的回执都只表示该来源形成过版本；它们不能证明现在可调用，这里的方法是管理端点方法而非配置的上游方法。[已确认规则](API-DOMAIN-MODEL.md#下架规则已确认待实现)

| 端点 | 成功结果 |
| --- | --- |
| `GET /api/admin/apis/{apiId}` | 正常管理员凭会话读取当前状态。无需 CSRF。返回 `200` 和下表对象。 |
| `POST /api/admin/apis/{apiId}/unpublish` | 正常管理员凭会话和 CSRF 主动下架。首次及重复下架均在事务确认结束后返回 `200` 和同一形状的对象，`status` 为 `UNPUBLISHED`。 |

| 必返成员 | 含义 |
| --- | --- |
| `apiId`, `invocationPath` | 请求的 API 编号及原相对路径 `/api/invoke/{apiId}`。下架后保留该路径用于核对。 |
| `sourceDraftId`, `sourceRevision`, `versionNumber` | 当前发布版本的来源编号、来源修订和正整数版本号（1 至 2147483647）。按 `GET /api/admin/apis/{apiId}/publications/{sourceDraftId}` 查该来源的完整配置。初始来源的旧 publication 入口仍永久返回 V1。 |
| `status` | `PUBLISHED` 表示正在提供，`UNPUBLISHED` 表示已下架。草稿的 `status=DRAFT` 属于另一资源。`ARCHIVED` 及其下架限制见[归档契约](#api-归档契约)。 |

两端点只接受小写规范 UUID v4 路径、无查询参数、空正文。无需 `Content-Type`。先经过既有会话、写请求 CSRF、待改密及管理员检查，再检查请求格式。成功与失败沿用 `Cache-Control: no-store` 和 `X-Request-ID`，错误使用 `code`、`message`、`request_id`。凭证、配置正文和提交值不进入错误或日志。[公共身份及 CSRF 拒绝顺序](IDENTITY-HTTP-API.md#错误及处理顺序)

| 情况 | HTTP / code 与恢复 |
| --- | --- |
| 身份或权限拒绝 | 沿用 `401 AUTHENTICATION_REQUIRED` / `SESSION_EXPIRED`，`403 CSRF_TOKEN_INVALID` / `PASSWORD_CHANGE_REQUIRED` / `ADMIN_REQUIRED`。锁内失权或认证版本过期沿用 `401 AUTHENTICATION_REQUIRED`。会话或账号读取故障沿用原 `503`；身份或令牌恢复后只重读。 |
| 路径编号、参数或正文错误 | `400 INVALID_REQUEST`。 |
| 该编号没有已发布版本（包括仅存在同编号草稿） | 两端点均 `404 ADMIN_API_NOT_FOUND`。不以草稿编号代替 API 编号。 |
| 无法开启写事务或已确认回滚 | `503 API_UNPUBLISH_FAILED`。说明本次命令未完成，其他管理员仍可能下架该 API。 |
| 不能确认提交或回滚 | `503 API_UNPUBLISH_OUTCOME_UNKNOWN`。保留 `apiId`，只 GET 管理状态核对。断连、无效 `200`（含编号或状态不符）、未识别的写响应也按未知处理，不自动重发。 |
| 管理 GET 查询或事务失败 | `503 ADMIN_API_READ_FAILED`。只重读；不能由失败、无效成功正文或非契约 404 推断状态。GET 成功仅说明读取时的状态，不证明由哪次命令变更。 |

下架确认后，普通目录的新列表省略该编号，新详情与不存在时使用完全相同的 `404 CATALOG_API_NOT_FOUND` 文案和字段。管理状态只从管理端点返回。原调用地址的拒绝见[调用契约](INVOCATION-HTTP-API.md#下架后的调用计划)。

## API 归档契约

本接口扩展[下架与状态读取](#api-下架与状态读取计划)。仅当前具备权限的管理员可以归档。`POST /api/admin/apis/{apiId}/archive` 使用会话和请求头 CSRF 令牌。路径为小写规范 UUID v4，无查询参数，正文为空，无需 `Content-Type`。沿用下架的身份与请求检查顺序、`Cache-Control: no-store`、`X-Request-ID` 和错误结构。

首次归档和重复归档都在事务确认成功后返回 `200`。`GET /api/admin/apis/{apiId}` 返回相同结构。示例中的来源属于最后发布的 V2，即使另有未发布的工作草稿也不替换来源。

```json
{
  "apiId": "7f86a16c-4598-48bc-9762-28ec7fbd80e8",
  "invocationPath": "/api/invoke/7f86a16c-4598-48bc-9762-28ec7fbd80e8",
  "sourceDraftId": "8836246c-f58c-4c17-bd79-a3ab963c9383",
  "sourceRevision": 1,
  "versionNumber": 2,
  "status": "ARCHIVED"
}
```

| 操作前状态 | 请求下架 | 请求归档 |
| --- | --- | --- |
| `PUBLISHED` | `200 UNPUBLISHED` | `409 API_NOT_UNPUBLISHED`，请先下架 API。 |
| `UNPUBLISHED` | `200 UNPUBLISHED` | `200 ARCHIVED` |
| `ARCHIVED` | `409 API_ARCHIVED`，API 已归档。 | `200 ARCHIVED`，无新写入 |

成功列为 HTTP 状态码与 `status`，失败列为 HTTP 状态码、`code` 与 `message`。拒绝不改变状态。身份拒绝、格式错误 `400 INVALID_REQUEST`、未知 API 或仅有初始草稿 `404 ADMIN_API_NOT_FOUND` 与下架一致。

| 归档故障 | 返回与核对 |
| --- | --- |
| 无法开始事务或已确认回滚 | `503 API_ARCHIVE_FAILED`，本次未完成归档，请稍后核对。 |
| 无法确认提交或回滚 | `503 API_ARCHIVE_OUTCOME_UNKNOWN`，暂时无法确认归档结果，请读取管理状态核对。 |
| 管理状态读取失败 | `503 ADMIN_API_READ_FAILED`。保留未知状态，仅重读。 |

断连、成功响应的编号或状态不符、无法识别的写响应均按未知处理。用原 `apiId` 读取管理状态，不自动重发。`ARCHIVED` 证明目标已达成，不能据此认定是哪次请求完成。其他读取结果也不能证明原请求已回滚。

归档不改变普通用户的可见性。列表与分页继续忽略该编号，详情仍为 `404 CATALOG_API_NOT_FOUND`。[新调用](INVOCATION-HTTP-API.md#下架后的调用计划)与下架时相同。管理侧的[只读草稿与历史回执](API-WORKING-DRAFT-HTTP-API.md#归档后的工作来源)继续可读。

**兼容边界。** 管理状态新增 `ARCHIVED`，工作来源新增 `READ_ONLY`。字段集合不变。首次归档前须核对管理客户端及直接调用者能识别新值与 `409 API_ARCHIVED`，不能把未知状态视为在线或可编辑。旧客户端无法识别时先协调升级。归档与 `API_REPUBLICATION_ENABLED` 独立，关闭再次发布不能消除已归档状态。普通目录和调用无需识别新枚举。

<a id="post-配置与目录扩展计划"></a>
## POST 配置与目录扩展

本节定义 Issue #6 的 POST 配置与目录变化。现行 GET 契约继续适用；POST 调用输入及错误见[调用契约](INVOCATION-HTTP-API.md#post-json-调用契约计划)。验证范围由 Issue #6 记录。

- 创建、整体修改和工作草稿保存接受 GET、POST、PUT、PATCH、DELETE。`inputFields` 的行结构不变，BODY 使用 `location:"BODY"`。保存仍允许缺项及方法与位置暂不匹配，不在保存时执行发布完整性检查。
- 首次及再次发布按方法验证位置：GET/DELETE 允许 PATH、QUERY，POST/PUT/PATCH 允许 PATH、BODY。`inputFields:[]` 合法。不匹配位置返回 `422 DRAFT_NOT_PUBLISHABLE` 和 `UNSUPPORTED_LOCATION`。同位置重名、缺项、身份、CSRF、修订及结果未知规则不变。
- 发布回执和来源读取如实返回 `method:"POST"` 及 BODY 字段。路径、响应成员、版本编号、字段顺序、默认超时标记和示例原文不变，重复发布仍返回原来源回执。
- 目录列表仍只有 `apiId`、`name` 和原分页。详情包含当前版本的方法及字段定义，完整值域见[目录数据结构](#目录数据结构)，基础 `invocationPath` 为 `/api/invoke/{apiId}`。不公开上游地址、认证、超时配置或完整管理对象。目录只读不发起调用。
- 不支持的方法或损坏字段仍是读取失败。已发布快照中的方法与位置不匹配同样是读取失败，目录详情使用原 `503 CATALOG_READ_FAILED`，管理版本读取沿用原读取故障。未发布草稿只按保存格式读取，方法与位置不匹配的合法草稿仍可原样读回和修正，不提前套用发布门槛。不能补 QUERY 或忽略 BODY。

旧客户端读取已有 GET 对象时，响应形状和值不变。但只识别 GET/QUERY 的客户端不能据此宣称支持 POST。客户端应按本契约处理新的方法与字段位置，再接入 POST；未支持时明确报告不支持，不能猜测 GET 或自动提交 POST。此处只定义对外数据，不规定正式前端页面、角色或开发计划。

管理请求的成员结构、幂等键、发布路径及调用地址字段不变。数据库与启用条件见 [V14 设计](API-DATABASE-DESIGN.md#v14-post-方法设计计划)。

<a id="目录阅读接口计划"></a>
## 目录阅读接口

目录后端落实已确认的 [C-Q1、C-Q2](API-DOMAIN-MODEL.md#目录阅读规则计划)。目录使用同源登录会话，不使用 API Key，不要求 CSRF 就绪。所有正常会话可读取，包括正常管理员会话；这不赋予普通用户任何 `/api/admin/**` 权限，也不决定管理员创建 Key 或调用 API 的资格。

只新增以下 GET；HEAD 沿用 Spring MVC 的无正文读取行为。成功响应使用 `application/json`，成功与失败均沿用 `Cache-Control: no-store`、`X-Request-ID` 和公共错误结构。不注册目录写操作，不放宽公共匿名路径或待改密白名单。

| 方法和路径 | 契约 |
| --- | --- |
| `GET /api/catalog` | 返回 `200 {"items":[…],"nextAfter":null}`。每项只有 `apiId`、`name`；只列尚未下架的已提交版本，按 API UUID 升序，最多 50 项。还有数据时 `nextAfter` 是本页最后一项的 API 编号，下次用 `?after={apiId}`。空目录返回空数组。 |
| `GET /api/catalog/{apiId}` | 按平台 API 编号独立读取，返回下述详情，不依赖先读列表。不存在、已下架或仅有未发布草稿时统一返回 `404 CATALOG_API_NOT_FOUND`，不查询或区分草稿存在性。 |

`apiId` 与 `after` 均使用上文的小写规范 UUID v4 格式，但不是来源草稿编号。列表只接受一个非空 `after`，游标不要求对应记录存在；详情不接受查询参数。格式错误、多余或重复参数统一返回 `400 INVALID_REQUEST`。并发新增的 API 可能排在已读游标之前，用户可重新读取首页；各页不承诺跨请求的固定快照。

### 目录数据结构

列表示例如下。名称不唯一，页面同时显示完整 API 编号以区分同名条目。

```json
{"items":[{"apiId":"7f86a16c-4598-48bc-9762-28ec7fbd80e8","name":"库存查询"}],"nextAfter":null}
```

详情采用独立文档对象，不复用管理侧的 `PublishedVersion` 或完整 `configuration`。

```json
{
  "apiId": "7f86a16c-4598-48bc-9762-28ec7fbd80e8",
  "versionNumber": 1,
  "invocationPath": "/api/invoke/7f86a16c-4598-48bc-9762-28ec7fbd80e8",
  "name": "库存查询",
  "description": "按商品查询库存",
  "method": "GET",
  "inputFields": [{"location":"QUERY","name":"sku","type":"STRING","required":true}],
  "requestExample": "{\"sku\":\"A001\"}",
  "responseExample": " { \"count\":9007199254740993 } "
}
```

| 成员 | 返回约束 |
| --- | --- |
| `apiId`、`versionNumber` | 必有。`apiId` 与路径相同，`versionNumber` 是当前已提交配置的正整数版本（1 至 2147483647）。同一次详情的全部文档字段取自该版本。 |
| `invocationPath` | 必有。值为 `/api/invoke/{apiId}`，是相对于平台站点的基础调用路径；有 PATH 字段时须追加具名段。不包含 Key、上游地址或版本选择参数。 |
| `name`、`method` | 必有，取自同一版本；方法为 `GET`、`POST`、`PUT`、`PATCH`、`DELETE`。 |
| `description` | 已保存时返回原文，未保存时省略，不用空串补值。 |
| `inputFields` | 必有有序数组，可为 `[]`。每项恰有 `location`、`name`、`type`、`required`；GET/DELETE 允许 PATH、QUERY，POST/PUT/PATCH 允许 PATH、BODY。类型沿用发布契约，`required` 必为布尔值，PATH 必为 true。 |
| `requestExample`、`responseExample` | 已保存时返回原始字符串，未保存时省略。保留空白、顺序、大数和 JSON 标量；不解析后重新序列化。文本 `"null"` 不是未提供。 |

上述成员是当前返回白名单。目录不返回来源编号、来源修订、上游原点、上游路径、上游认证配置、超时来源或完整配置对象。调用路径用法见[调用目录接入](INVOCATION-HTTP-API.md#目录接入)。C-Q2 限制结构化管理字段，不扫描或重写管理员已发布的说明和示例文本。示例不构成真实调用请求或上游响应保证。

### 目录拒绝与客户端恢复

请求依次经过现有会话读取、固定期限、账号认证版本及待改密检查，再校验路径与查询参数，最后读取版本。不得先查目标存在性再鉴权。授权后才发生的身份撤销允许该次在途读完成；下一请求重新鉴权，沿用[既有读取语义](API-DATABASE-DESIGN.md#写入与读取)。

下表定义后端状态与错误码，以及目录网页的处理方式。

| 情况 | 结果与页面处理 |
| --- | --- |
| 无有效身份或已撤销 | `401 AUTHENTICATION_REQUIRED`，清除目录数据并回登录。 |
| 已到固定期限 | `401 SESSION_EXPIRED`，清除目录数据并提示重新登录。 |
| 有效待改密身份 | `403 PASSWORD_CHANGE_REQUIRED`，清除目录数据，恢复当前身份并进入现有改密流程。 |
| 会话或账号读取失败 | 沿用 `503 SESSION_READ_FAILED`、`503 ACCOUNT_STATUS_READ_FAILED`；显示读取失败，不当作退出或空目录。 |
| 参数错误 | `400 INVALID_REQUEST`，提示地址有误并提供目录入口。 |
| 本次查询未见 API 版本 | `404 CATALOG_API_NOT_FOUND`，文案“本次未查到此 API。”，提供重新读取和返回目录。仅用于详情。 |
| 版本查询、解码或只读事务失败 | `503 CATALOG_READ_FAILED`，文案“暂时无法读取 API 目录，请重试。”，不返回半页、空数组或不存在。 |

<a id="网页接入要求计划"></a>
<a id="网页恢复"></a>
### 客户端读取与恢复

本节是共享契约，只规定可观察行为。组件、路由和请求隔离机制由各端决定；后端自用客户端的具体做法见[页面、身份与请求状态](API-CONFIGURATION-IMPLEMENTATION.md#页面身份与请求状态)。

客户端同时核对实际 HTTP 状态、错误码与错误正文结构。仅详情的 `404 CATALOG_API_NOT_FOUND` 组合表示本次未查到；未知错误、错配状态、错误正文无效、无效成功数据或错误 API 编号均按读取失败处理。列表返回任何 `404` 都是读取失败，不能变为空目录。只有匹配本表的身份拒绝才触发身份恢复，不能让伪装成 `500 SESSION_EXPIRED` 的读取故障退出当前身份。

读取 `/api/auth/me` 失败时，只有 `401 AUTHENTICATION_REQUIRED` 或 `401 SESSION_EXPIRED` 表示需要重新登录；其他失败按身份读取故障处理，不能报告退出或继续展示受保护内容，允许手动重读。

目录读取和重试不发送管理写请求，不触发上游调用，也不要求先取得 CSRF 令牌。目录被明确身份拒绝时清除当前受保护内容；身份未确认时不展示旧身份的目录。切换身份或读取目标后，旧请求的成功或错误结果不能覆盖当前结果，也不能触发新身份的恢复。恢复有效身份后重新读取，不能恢复旧写请求。

## PATH 与 DELETE 配置扩展

本节定义具名 PATH 和 DELETE 的保存、发布及目录规则。认证、草稿修订、来源冻结、发布回执、结果未知恢复及目录白名单沿用现有规则。

### 保存与发布

D6-Q3 已确认。发布时拒绝名称含 `%` 或 `;` 的 PATH 定义，返回 `422 DRAFT_NOT_PUBLISHABLE`，定位 `inputFields[n].name / INVALID_FORMAT`；工作来源加 `configuration.` 前缀。草稿仍可保存以便继续编辑。不收紧 QUERY、BODY 名称或 PATH 实际值，不放宽入口安全规则。已发布存储出现这类 PATH 名称属于损坏配置，受理返回 `503 INVOCATION_READ_FAILED`，不上游。

`upstreamPath` 扩为绝对路径模板。固定路径保持原规则；占位符使用完整段 `{名称}`，不接受嵌套或未闭合大括号、空名称和部分段替换。百分号编码的大括号仍是静态路径数据，不解码为占位符。模板名称与 PATH 字段名称精确比较，名称不得包含路径分隔符、大括号或控制字符。保存只检查已填值的格式，不要求模板与字段当时已经匹配；部分行、缺项和 `[]` 继续可保存。

发布时 GET 允许 PATH、QUERY，POST/PUT/PATCH 允许 PATH、BODY，DELETE 允许 PATH、QUERY。其他组合使用现有 `inputFields[n].location / UNSUPPORTED_LOCATION`，字段消息为“此方法不支持该字段位置。”，替代原来不包含 PATH 的方法说明。HTTP 状态、错误码和字段路径不变。每个占位符必须有同名 PATH 定义，每个 PATH 定义必须被模板引用；同一占位符可重复引用。PATH 必须 `required:true`。同位置名称不得重复，不同位置可以同名。

模板与字段不匹配、不能用于模板的 PATH 名称在发布时返回 `422 DRAFT_NOT_PUBLISHABLE`。关系错误定位 `upstreamPath / INVALID_FORMAT`；PATH 不必填定位 `inputFields[n].required / INVALID_FORMAT`；名称重复沿用 `inputFields[n].name / DUPLICATE_NAME`。模板自身语法错误在保存时返回 `400 VALIDATION_FAILED`，定位 `upstreamPath / INVALID_FORMAT`。工作来源在上述字段路径前加 `configuration.`，不改变首次发布的字段路径。发布期间不访问上游。

### 目录与客户端

目录的 `method` 值域扩为 GET、POST、PUT、PATCH、DELETE，`inputFields` 按发布版本返回实际位置。PATH 必为必填。`invocationPath` 字符串仍为 `/api/invoke/{apiId}`；有 PATH 定义时，调用方须按[具名路径规则](INVOCATION-HTTP-API.md#路径参数与-delete-输入设计待确认)追加名称和值。没有 PATH 定义时，原路径仍可直接调用。不同版本引入 PATH 或改变字段时，调用方须重新读取并适配该版本；平台基础路径不变不代表输入永远不变。

不新增上游原点、上游模板、认证或管理来源字段。公开模板由平台基础路径和公开字段定义构成，不复制上游路径。旧严格客户端可能拒绝新的方法或 PATH 字段，应独立安排接入；后端不替正式前端确认支持。

## 多版本演进的契约边界

V11 基础切片为内部存储及事务兼容迁移，当时未增加字段、状态、路径或客户端依赖。以下矩阵保留该历史交付的复验范围。Issue #43 实现分支对当前版本值域和工作来源的变化见本节后半及[工作草稿契约](API-WORKING-DRAFT-HTTP-API.md)，不将 V11 的旧验收计作新功能通过。

### 基础切片兼容矩阵

| 现有接口 | 必须保持的成功、拒绝与恢复 |
| --- | --- |
| POST /api/admin/api-drafts | 原客户端 UUID、201/Location、原详情，编号冲突和确认失败/未知结果区分；不生成或返回 apiId。 |
| GET /api/admin/api-drafts 与 /{id} | 列表 items/nextAfter、最多 50 项、原字段及 status=DRAFT；详情直读、缺项省略、原始示例、404 和读取失败区分。 |
| GET /api/admin/api-drafts/{id}/edit 与 PUT /api/admin/api-drafts/{id} | 原 draft/revision 结构与整体替换、修订推进/上限、已发布来源优先拒绝、过时修订、原 503 分类；未知只读编辑详情。 |
| POST /api/admin/api-drafts/{id}/publication 与 GET 同路径 | 原 revision 请求、200 不可变来源回执、versionNumber 整数 1、原字段与校验问题；已有来源合法重放优先于旧修订，不因下架而改变。尚未发布、无来源、读取故障及未确认写入保持原错误。GET 按来源，不查询当前指针。 |
| GET /api/admin/apis/{apiId} 与 POST /api/admin/apis/{apiId}/unpublish | 原五个身份/版本字段及 status（PUBLISHED/UNPUBLISHED），重复下架 200，路径不变、来源修订不变；无 API 为原 404，已回滚与未知用原 503，后者只 GET 状态。 |
| GET /api/catalog 与 GET /api/catalog/{apiId} | 原列表仅 apiId/name、分页游标、详情白名单和必需 invocationPath、versionNumber=1；已下架与无 API 完全相同的 CATALOG_API_NOT_FOUND；读取故障不伪报不存在，零上游。 |
| GET /api/invoke/{apiId} | 原凭证、输入、可见性、拒绝顺序、来源及版本头，见[调用兼容边界](INVOCATION-HTTP-API.md#api-主实体迁移的兼容边界计划)。 |

身份、管理员、CSRF、待改密、锁内复核及格式检查沿用各接口现有顺序；比较原状态码、稳定 code、message、errors 字段（若契约有）、request_id、X-Request-ID、Cache-Control、Content-Type 及 Location 等适用头，不要求不同请求生成相同 request_id。验证严格旧客户端使用的字段形状、类型、枚举、可选成员省略、编号、修订、配置和原始示例，不依赖 JSON 对象键顺序。未知结果只按各原资源读取，不以非契约 404、错误成功正文或读故障推断写入未执行；不自动重发。基础切片须验证旧 Cookie、Key 和已保存调用地址在真实升级后可用，不需前端同步发布。后端版本可用性与旧应用混服是不同问题；旧 V10 服务端不得接回新结构，见[迁移设计](API-DATABASE-DESIGN.md#v10-升级与切换顺序)。

### 后续多版本的兼容风险与契约决策

旧 V11 契约只允许版本 1，现有严格客户端据此校验。原首次发布回执永久属于该来源的 V1，管理状态、下架、目录详情与调用响应则反映当前或实际受理版本。产生 V2 会扩大这些端点的可观察值域，须完成独立客户端验收并按部署授权启用。

[工作草稿 HTTP 契约](API-WORKING-DRAFT-HTTP-API.md)明确新资源、建立竞争、完整保存、再次发布、统一来源读取、拒绝顺序和结果未知恢复。W-Q1、W-Q2 已获用户确认；后端实现分支已加入相应端点与迁移，运行验收状态见 Issue #43 和 CHANGELOG，不代表生产或正式前端完成。

已确认的契约保持原初始草稿的全部字段形状和 V1 回执，将活动及冻结工作来源隔离到新端点。管理状态与下架响应保留原六个成员，版本范围为 1 至 2147483647，并使用当前来源。目录保持公开字段白名单及稳定调用路径。调用头报告实际受理版本。

采用协调升级客户端的方案，并默认关闭产生新版本的能力。已有 V2 后关闭开关不会恢复旧客户端兼容性。具体方案与启用条件只在[兼容章节](API-WORKING-DRAFT-HTTP-API.md#兼容方案与启用条件)维护，确认记录见[对外选择](API-WORKING-DRAFT-HTTP-API.md#对外选择)。后端与客户端按[契约变更规则](API-CONTRACTS.md#变更与不一致)分别实施及验收。原接口示例仍由通过断言的交互生成。

<a id="putpatch-配置与目录扩展计划"></a>
## PUT/PATCH 配置与目录扩展

PUT/PATCH 的输入字段允许 PATH、BODY，不支持 QUERY。保存可保留不完整配置，首次或再次发布时按位置验证，不支持的位置返回 `422 DRAFT_NOT_PUBLISHABLE`。错误路径沿用各端点的结构：首次发布为 `inputFields[n].location`，工作来源为 `configuration.inputFields[n].location`，不按方法添加前缀。空字段数组 `[]` 合法。编号、修订、权限、CSRF 和恢复规则不变。

初始草稿、工作来源、冻结来源、来源发布回执和目录详情读取均识别新方法。目录只扩大原 `method` 枚举，BODY 行结构和 `invocationPath` 保持原样，不暴露上游地址或认证。发布不请求上游，不修改历史版本或其他 API。方法改变只在明确发布新版本后生效，默认关闭的再次发布开关不变。

旧 GET/POST 合法配置继续可保存、发布和读取。正式前端须独立处理扩大的方法枚举；本契约不规定组件或页面。调用格式及错误顺序见[PUT/PATCH 调用契约](INVOCATION-HTTP-API.md#putpatch-json-调用契约计划)。
