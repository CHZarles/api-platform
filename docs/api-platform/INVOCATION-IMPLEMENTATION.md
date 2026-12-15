# API 调用实施设计

本页说明已实现的五方法调用、输入边界、版本受理和上游执行。对外规则由[调用 HTTP 契约](INVOCATION-HTTP-API.md)持有，持久化与升级由[API 数据库设计](API-DATABASE-DESIGN.md)持有。交付证据由 Issue #6、#76 和[开发日志](../../CHANGELOG.md)维护，不把后端验收等同于正式前端或生产部署。

## 设计选择与数据结构

`platform.api.invocation` 使用独立无会话安全链。请求先通过 HTTP 校验，再在主库短事务内验证 Key、账号和在线版本。网络调用在事务结束后执行，持有本次受理的不可变配置。

| 类型 | 字段与不变量 |
| --- | --- |
| `KeyDigest` | 32 字节 SHA-256，构造与访问均复制数组，诊断隐藏内容。不保存完整 Key。 |
| `ApiInputs.InvocationMethod` | GET、POST、PUT、PATCH、DELETE。GET/DELETE 无正文，POST/PUT/PATCH 使用 JSON 正文；所有方法允许 PATH。 |
| `ApiInputs.InputField` | 位置、名称、五种枚举类型、必填标记。位置与名称共同标识字段，发布、目录和受理共用读取规则。 |
| `PathTemplate` | 字面段、占位段及名称集合。保留字面 UTF-8 与已有百分号编码，不规范化 Unicode 或层级，只用已编码单段替换占位符。 |
| `PublishedInvocation` | API 编号、版本、方法、原点、模板、不可变字段列表和生效超时。读取时完整验证，模板与 PATH 定义对应。 |
| `InvocationPayload` | 已解析方法、分别冻结的 PATH 与 QUERY 映射、可选 `JsonBody`。解码先检测重复，不能让 Map 覆盖重复输入。 |
| `JsonBody` | 正文方法、原始 UTF-8 字节及顶层 token 索引。字节防御复制，诊断脱敏，不将数字转成 Java 数值。 |
| `AdmittedCall` | 内部 Key/用户编号、版本快照、最终 URI 和可选正文。正文存在性及方法与版本一致，无网页身份或完整平台 Key。 |
| `UpstreamResponse` | 已校验的状态和原始 JSON 字节，或 204 空正文。不携带未验证的网络流。 |
| `InvocationProblem` | 固定状态、错误码、可选字段错误与受限 Allow 集合。不拼接请求、响应原文或异常文本。 |

所有方法共用安全链、受理、输入校验和网络客户端。没有独立方法服务、插件注册表或通用代理框架。上游认证支持 NONE 和版本绑定的 Bearer，不使用网页登录资格替代 Key 调用资格。

## 组件与方法

| 组件 | 职责 |
| --- | --- |
| `InvocationSecurityConfig` | 为 `/api/invoke` 及子路径注册优先安全链。关闭会话、CSRF、请求缓存、表单和 Basic 登录，不加载 Cookie 身份。 |
| `ApiKeyHeaderFilter` | 先解析固定方法枚举，再验证唯一 Bearer 头并计算摘要，将类型化方法与摘要交给控制器。不重复注册为全局 Servlet 过滤器。 |
| `ApiInvocationController` | 先匹配原始 URI 和编号格式，再检查 Accept、解码具名段，随后按方法检查空正文或 JSON，调用唯一的 `admit` 和 `execute`。后备映射覆盖应用可见的不规范子路径，避免分派到网页认证。 |
| `ApiKeyVerifier` | 检查凭证格式、计算摘要；在调用者事务中查询有效 Key 与启用账号，不检查角色、待改密或网页认证版本。 |
| `InvocationAdmission` | 在短事务内取锁、复核资格、完整装载在线版本、比较方法并验证输入。事务正常结束后才交付受理快照。 |
| `InvocationInput` | PATH 与 QUERY 分别解码一次，按位置验证字段、展开模板并追加查询。无数据库或网络状态。 |
| `InvocationJson` | 有界读取 JSON 正文，严格检查 UTF-8、根对象、重复成员、尾随值和嵌套深度，保留原字节及顶层 token。 |
| `UpstreamClient` | 仅使用受理对象执行一次对应方法，管理总截止时间、取消、媒体及 JSON 检查，不访问数据库或重算配置。 |
| `InvocationProblem.write` | 写固定平台错误和来源头。平台 Key 401 使用 Bearer 挑战，405 的 Allow 只来自方法枚举或已验证版本。 |
| `WebConfig`、`SessionConfig` | 调用入口生成请求编号和 no-store，不解析或回写会话 Cookie；其他路由沿用网页行为。 |
| `ApiCatalogService` | 从同一已提交版本形成公开文档和基础调用路径，不泄露目标或上游认证，不请求上游。 |

网页路由的 404/405/406 由 `HttpRoutingErrors` 处理，私有 Session 挑战由网页错误输出路径负责，不能覆盖调用入口的 Bearer。规则见[契约入口](API-CONTRACTS.md#路由与方法错误)和[身份接口](IDENTITY-HTTP-API.md#公共响应)。

## 受理事务与数据读取

`invocation-admit` 使用现有主数据源、TransactionTemplate、READ_COMMITTED 和 5 秒事务超时。事务先取 `pg_advisory_xact_lock(348345, 1)`，与账号状态、Key 撤销、发布、下架和归档使用同一顺序。不是只读事务，锁不跨越网络等待。

```sql
SELECT k.id, k.owner_id
FROM api_key k JOIN platform_user u ON u.id = k.owner_id
WHERE k.secret_digest = ? AND k.revoked_at IS NULL AND u.enabled;

SELECT a.api_id, v.version_number, v.method, v.upstream_base_url, v.upstream_path,
       v.input_fields_json, v.upstream_auth, v.timeout_seconds, v.timeout_defaulted
FROM platform_api a JOIN api_config_version v
  ON v.api_id=a.api_id AND v.version_number=a.current_version_number
WHERE a.api_id = ? AND a.status='PUBLISHED';
```

凭证查询只绑定提交 Key 的摘要。无行与数据库故障分开处理，不把查询故障当无效 Key。版本由主体当前引用和状态选择，不硬编码 1、不用 MAX、不在调用完成后重新读取。新发布开关不参与读取，关闭开关也不会使已有 V2 回退。

受理顺序如下。

1. 取锁，复核 Key 和账号启用状态。
2. 读取并完整解码当前在线版本，检查方法、NONE 认证、原点、模板、字段关系和超时。标记为默认的超时必须为 30 秒。损坏快照返回读取失败，不补默认值或换版本。
3. 比较请求方法，再检查未知字段及已定义字段，构造最终 URI 和正文快照。
4. 事务正常结束后交付拒绝或 `AdmittedCall`。事务结束异常覆盖预备结果，返回 `503 INVOCATION_READ_FAILED`，零上游请求。
5. 释放锁与连接后才开始网络请求。后续撤销、禁用、下架或归档不取消已受理调用。

## 上游 Bearer 受理设计

以下是[调用契约](INVOCATION-HTTP-API.md#上游-bearer-调用设计)的实施顺序。保持 `invocation-admit` 的锁、事务时限和版本选择。查询只增加同一行的 `v.upstream_token_ciphertext`，不读取草稿或历史版本。

```mermaid
sequenceDiagram
    participant Client as Key 客户端
    participant Admission as InvocationAdmission
    participant DB as PostgreSQL
    participant Codec as UpstreamTokenCodec
    participant HTTP as UpstreamClient
    participant Target as HTTPS 上游
    Client->>Admission: 通过入口检查的请求
    Admission->>DB: 取锁、复核 Key 与账号、读取在线版本
    Admission->>Codec: 确认 HTTPS 后按 API 编号和版本号解密
    alt 版本解码失败
        Admission->>DB: 结束事务并释放锁
        Admission-->>Client: 503，无版本头，零上游请求
    else 解码成功
        Admission->>Admission: 比较方法、校验字段并构造 AdmittedCall
        Admission->>DB: 结束事务并释放锁
        opt 受理成功且事务结束已确认
            Admission-->>HTTP: 由控制器交付已绑定的调用
            HTTP->>Target: 附带一个 Authorization
            Target-->>HTTP: 本次上游响应
            HTTP-->>Client: 原响应规则和受理版本头
        end
    end
```

`InvocationAdmission.published` 先校验版本标识和目标。`NONE` 要求密文为空。`BEARER` 要求 HTTPS 和密文，调用[同一编解码器](API-CONFIGURATION-IMPLEMENTATION.md#上游-bearer-配置实施设计)的 `open`。未知方式、非法组合、密钥或解密故障都按版本读取失败退出，不继续比较方法或处理字段。

`PublishedInvocation` 增加 `Optional<UpstreamToken>`，空值只表示已验证的 `NONE`。`AdmittedCall` 持有该快照。`UpstreamClient.execute` 在五种方法构造完请求后、提交执行器前，从本次快照设置一次 Authorization。继续禁用自动认证、重定向和重试。凭据只供本次请求，用完或失败后不缓存，不进入响应模型、共享客户端默认头或日志。不保证 JVM 立即擦除内存。

<a id="当前版本选择的演进计划"></a>
## 当前版本与管理操作交错

发布、撤销、禁用和生命周期变化的先后由同一数据库锁决定，不由请求送达时间或墙上时间决定。版本可见性关系见[数据库读取](API-DATABASE-DESIGN.md#当前版本读取与可见性)。

| 先后 | 结果 |
| --- | --- |
| 发布事务尚未提交 | 调用等待锁，不读取半发布版本。提交后可调用；回滚后保持原版本或不可见，零新版本上游请求。 |
| 撤销、禁用、下架或归档先提交 | 新调用复核后拒绝，零上游请求。 |
| 受理先正常结束，随后管理状态变化 | 原调用使用绑定版本正常结束。管理事务不等上游，新调用重新检查。 |
| V1 已受理，随后发布 V2 | 新调用使用 V2，原调用仍用 V1 的方法、模板、字段和超时。V2 回滚时新调用仍选择 V1。 |

<a id="受理与下架的时序计划"></a>
## 受理与下架的时序

```mermaid
sequenceDiagram
    participant Call as 调用受理
    participant DB as PostgreSQL 管理锁
    participant Admin as 管理员
    participant Upstream as 上游
    alt 下架先提交
        Admin->>DB: 取锁、复核、下架并提交
        Call->>DB: 取锁、查在线版本
        DB-->>Call: 无可用版本
        Note over Call: 404，零上游请求
    else 受理先结束
        Call->>DB: 取锁、复核、绑定版本并结束
        Call->>Upstream: 发出一次请求，等待响应
        Admin->>DB: 取锁、下架并提交
        Upstream-->>Call: 原绑定版本的结果
        Note over Call: 后续新调用重新复核
    end
```

撤销、禁用和归档沿用同一受理边界。重置密码、待改密和角色变化只影响网页会话，不暂停已有 Key。

<a id="post-json-调用设计计划"></a>
## POST JSON 调用设计

POST 与 PUT/PATCH 共用 `JsonBody`、严格解析和原字节转发，不执行资源合并。HTTP 边界按契约检查 256 KiB、64 层和媒体类型，受理边界再验证顶层字段。词法与字段校验不重写数字、成员顺序或空白。无字段样本使用 `{}`。

JSON 正文不写数据库，版本只保存字段定义、目标和超时。POST 的 V14 迁移只扩大方法约束，升级与历史回归见[数据库设计](API-DATABASE-DESIGN.md#v14-post-方法设计计划)。

<a id="putpatch-json-调用设计"></a>
## PUT/PATCH JSON 调用设计

PUT/PATCH 复用 POST 的输入、受理及网络执行，只在受限枚举和请求构造分支区分方法。不声称支持 JSON Patch 或 Merge Patch。V15 扩大方法约束，保留原 GET/POST 配置和调用。对外语义见[正文契约](INVOCATION-HTTP-API.md#putpatch-json-调用契约计划)。

<a id="路径参数与-delete-实施设计待确认"></a>
## 路径参数与 DELETE 实施设计

`PathTemplate` 使用现有 `upstream_path`，字段继续保存于 `input_fields_json`。模板名称与 PATH 定义在发布和存储读取时匹配。草稿可不完整，发布才要求每个占位符对应必填 PATH 字段。名称含 `%` 或 `;` 可存草稿但不能发布，损坏已发布快照返回读取失败。

原始 URI 先分段，再严格执行一次 UTF-8/百分号解码。PATH 的 `+` 保持加号，QUERY 使用其原解码规则。路径名称与值分开验证，拒绝空、点层级、斜杠、反斜杠和控制字符。五种类型保持原词法值，字段与错误定位按位置区分同名项。入口防火墙不放宽。

GET/DELETE 允许 PATH+QUERY，正文必须为空；POST/PUT/PATCH 允许 PATH+BODY，继续拒绝非空 QUERY。JSON 正文与路径均由同一受理版本验证。模板静态段不做 Unicode NFC 规范化，值按单段编码后替换，查询单独追加。

关闭 MVC FormContentFilter，防止 DELETE 的非空表单正文在控制器验证前被消费。网页登录继续由容器解析 POST 表单，不引入方法覆盖机制。V16 只替换两表的方法 CHECK，停旧实例和升级要求见[数据库设计](API-DATABASE-DESIGN.md#path-与-v16-delete-方法设计)。

## 上游请求与截止时间

使用 Spring Boot 管理的 Apache HttpClient 5，不单独覆盖版本。共享连接池和 Java 21 虚拟线程执行器由 Spring 管理生命周期，关闭时释放。默认 TLS 证书与主机名验证保持开启。

- 按绑定方法构造 `HttpGet`、`HttpPost`、`HttpPut`、`HttpPatch` 或 `HttpDelete`。关闭自动重试、跳转、Cookie、解压和认证缓存，RequestConfig 禁用自动认证。不配置外部代理或凭证提供器。
- 平台设置 Accept JSON 和 Accept-Encoding identity。三种正文方法附原字节实体及 JSON Content-Type。调用者的 Key、Cookie、Host、CSRF 和自定义头不转发。
- 目标由验证后的原点、原始模板及编码字段形成，不使用相对 resolve、二次编码或 normalize，不接收目标覆盖参数。
- DNS、连接池等待、建连、TLS、正文读取和 JSON 校验共用单调时钟截止时间，取发布版本的超时。数据库受理耗时不计入上游超时。
- 调用线程以剩余时间等待 Future，超时同时取消 request 和 future，交付成功前再次检查截止时间。释放连接不表示上游回滚，DNS 或系统调用也不保证立即中断。
- 完整读取后严格检查媒体、UTF-8 和 JSON，保留原始字节。204 空正文，3xx 返回重定向错误；401/405/206 在正文检查前返回 `502 UPSTREAM_RESPONSE_INVALID`，不转发其头或正文。规则由[调用契约](INVOCATION-HTTP-API.md#返回与错误归属)定义。

一次受理最多发出一次上游 HTTP 请求，不因连接关闭、5xx、JSON 错误或回执丢失重发。当前没有结果查询或去重。响应大小与流式保护属于后续平台保护任务，不宣称容量验收完成。

日志只包含固定路由、生成请求编号、状态、结果类别和耗时。不记录原始 URL、输入、正文、Authorization 或异常消息，不启用 wire/header 调试日志。

## 验收数据与测试入口

测试以真实管理 HTTP 准备配置、发布版本和 Key，使用独立 Cookie 客户端、Testcontainers PostgreSQL 和可计数模拟上游。调用客户端不携带 Cookie。同步点与实际数据库锁等待验证先后，最终状态或 sleep 不能替代顺序证据。

| 入口 | 覆盖范围 |
| --- | --- |
| `ApiInvocationApiTests` | GET 及三种 JSON 方法的发布、独立目录读取、Key 调用、原字节和凭证隔离。 |
| `ApiInvocationBoundaryTests` | 五方法、PATH、传输与类型边界、方法 Allow、存储损坏、超时及断连、无重试、发布提交/回滚、换版和在途管理操作。 |
| `InvocationInputTests` | 位置区分、严格解码、字段验证与编码纯函数。 |
| `HttpMethodApiTests`、`AccountRoleApiTests` | 网页路由 404/405/406、HEAD/OPTIONS、Session 挑战、锁内失权或到期。 |
| `ApiPostInvocationPackagedIT` | 真实 V13 写入样本，升级 V14、约束失败回滚、重试及重启。 |
| `ApiPutPatchInvocationPackagedIT` | 真实 V14 升级 V15，旧 GET/POST 与新方法重启回归。 |
| `ApiPathDeletePackagedIT` | 真实 V15 升级 V16，原四方法、部分 PATH 草稿、历史回执、新 PATH/DELETE 和旧会话/Key。 |
| `ApiBearerPackagedIT` | 真实 V16 升级 V17，列与约束失败回滚、同库重试、密钥配置、原五方法与 Bearer 重启。 |

打包测试共用 `PackagedInvocationTestSupport`，停止旧 JAR 后同库升级。V1 至历史版本迁移原文保持不变，约束之间故障必须整体回滚。最终 JAR 不含测试夹具，HTTP 示例从通过断言的交互生成并脱敏。复验命令见[开发指南](DEVELOPMENT.md#http-复验)。正式前端按契约独立验收，不沿用后端内部页面断言。

### 上游 Bearer 验收计划

首条 [HTTPS Bearer 契约](../../backend/src/test/java/platform/identity/ApiInvocationApiTests.java)已先红后绿。保存、重读、发布、独立目录读取及 Key 调用通过，管理操作零上游请求，调用只发送一次、注入版本 Token 并返回原 JSON 与 V1 头；原有 NONE GET 回归通过。

[凭据管理 HTTP 测试](../../backend/src/test/java/platform/identity/ApiBearerCredentialsApiTests.java)覆盖两种来源的保持、替换、NONE/漏交/null 清除、清除后不恢复、非法 PUT 不改修订，以及缺凭据与 HTTP 原点的两种发布错误路径。真实 Key 调用核对 A/B，工作草稿替换后线上 V1 仍用 A，发布 V2 后才用 B。读取与回执逐字段核对，不返回秘密或掩码。

[凭据故障 HTTP 测试](../../backend/src/test/java/platform/identity/ApiBearerFaultApiTests.java)覆盖标签、截断、封装格式、跨草稿/API/版本密文，以及同库独立应用加载缺钥或错钥。调用返回 `503 INVOCATION_READ_FAILED`，来源为 platform，无版本头且零上游请求。保持、复制与发布返回对应操作的确定失败，四张 API 业务表逐行不变。结构完好的元数据和历史重放仍可读；清除不需要密钥，显式替换使用当前可用密钥。NONE 和故障恢复后的真实调用作为成功对照。管理响应、平台错误及捕获日志检查秘密输出，命令、存储对象和调用对象另有脱敏 `toString` 单元测试。

[换版并发 HTTP 测试](../../backend/src/test/java/platform/identity/ApiBearerConcurrencyApiTests.java)验证三种交错。发布暂停在真实版本 INSERT 之后，通过 `pg_locks` 和 `pg_blocking_pids` 确认调用正在等待该发布事务，释放前零上游请求。提交后仅调用 V2/B，回滚后仅调用 V1/A，四张 API 业务表保持不变。已受理的 V1/A 暂停上游回包时，V2 发布和新调用先完成；放行后旧调用仍返回 V1/A 的结果。各次调用核对私有路径、唯一 Authorization、状态码、原始 JSON 字节和版本头，每次仅一条上游请求，不以 sleep 推测先后。

[传输 HTTP 测试](../../backend/src/test/java/platform/identity/ApiBearerTransportApiTests.java)覆盖五方法的具名 PATH、GET/DELETE 查询及 POST/PUT/PATCH 原始 JSON。调用端显式提交会话 Cookie、CSRF 和私有头，上游仅收到版本 Bearer，不收到这些调用端材料。另有 HTTP NONE、无效 Key、缺必填字段、证书不受信、主机名错误、重定向、上游 401 和合法 JSON 回显 Token 的对照。TLS 两类负例均有先前成功握手，保持默认信任与主机名校验。受理后故障保留版本头，不重试；重定向不跟随，合法回显保留原字节，不生成公开秘密示例。

[管理 HTTP 测试](../../backend/src/test/java/platform/identity/ApiBearerManagementApiTests.java)补充两种来源的普通用户、错误 CSRF、真实锁等待后撤权、过时修订及加密写入后回滚。每次拒绝比较四张 API 业务表，后续发布和调用确认未换成被拒绝的 Token。初始与工作来源的创建、保存及发布遇到提交确认丢失或 TCP 断连后，测试只 GET 原编号核对修订和回执，不重发秘密；核对三条写请求日志、业务行数及最终 B 调用。还验证未填超时在版本中生效为 30 秒但复制后仍未填、显式 30 的默认标志为 false、归档保留只读密文，以及默认关闭再次发布时可复制和暂存 B，但仍只能调用 V1/A。测试中的只读恢复流程不代表正式前端已实现同一流程。

[打包测试](../../backend/src/test/java/platform/identity/ApiBearerPackagedIT.java)使用真实 V16 JAR 建立旧样本，停机后验证 V17 迁移失败时列、约束、业务行、会话及 Flyway 历史整体回滚，同库重试后旧五方法仍可调用。新增密文列均为空，旧字段逐列保持。配置固定密钥后保存、发布 Bearer，实际 JAR 重启后仍使用原版本凭据；原会话、Key、来源与历史回执保留。启动错误、错钥调用拒绝、打包文档脱敏及已退出进程的日志均有断言。实际命令及结果由 [CHANGELOG](../../CHANGELOG.md) 和 Issue #6 记录，不代表正式前端验收或生产部署。

复用真实 HTTP、两名独立管理员、普通用户与无 Cookie 存储的 Key 客户端。计数上游使用 `HttpsServer`，证书 SAN 按夹具匹配 `127.0.0.1` 或 `localhost`，测试进程独立信任测试 CA。传输测试先验证两张独立证书各自可握手，再只信任其中一张；访问受信 DNS 证书的 IP 地址验证主机名错误，访问另一张证书的正确 IP 验证不受信。保留默认 TLS 和主机名校验。A、B 代表两份不同的临时合法 Token，均与平台 Key 不同。

| 顺序与夹具 | 可观察结果 |
| --- | --- |
| 1. `ApiInvocationApiTests` 先在 V16 跑 GET 契约 | 管理员创建 HTTPS `/stock/{sku}`，必填 STRING PATH `sku`、可选 QUERY `q`，`BEARER` 配 A。首条断言要求 `201` 和已设置元数据，旧实现预期 `400`。实现后重读、发布、普通用户读目录，均零上游请求。用 Key 调用 `sku=42`、`q=a b`，上游只收到一次 `/stock/42?q=a%20b` 和唯一的 A 认证头。返回原 JSON 和 V1 头。 |
| 2. `ApiBearerCredentialsApiTests`、`ApiBearerFaultApiTests`、`ApiBearerManagementApiTests` | 已验证凭据写入与发布错误、故障下历史重放、加解密及 SQL 写入后的确定回滚、原始超时复制、归档只读、修订冲突、锁内失权、普通用户拒绝、CSRF，以及提交结果未知和丢失回执后的只读核对。断言覆盖密文、修订、活动槽、当前指针及历史，不以已设置标志代替实际 A/B 调用。 |
| 3. `ApiBearerTransportApiTests` | 已验证五方法 PATH、QUERY 或原 JSON 字节、唯一版本 Bearer、HTTP NONE 无认证头，以及显式提交的 Cookie、CSRF 和自定义头不转发。无效 Key、缺必填字段不上游。证书不受信或主机名错误按连接失败结束。重定向不跟随，401 只请求一次并返回平台 502。合法 JSON 回显 Token 逐字节相等。 |
| 4. `ApiBearerConcurrencyApiTests`、`ApiBearerManagementDisabledApiTests` 与数据库等待点 | 已验证 V1 使用 A，建立工作来源后保持 A 再替换 B。隔离开启再次发布后，调用等待发布锁，回滚仍用 V1/A，提交才用 V2/B。上游闩锁暂停在途 V1 时，V2 发布及新调用先完成，旧响应放行后仍属 V1。核对配置、头、字节及各自一次上游请求。默认关闭新发布开关的上下文可复制和保存 B，发布返回 `API_REPUBLICATION_DISABLED`，V1/A、来源和历史不变。 |
| 5. `ApiBearerFaultApiTests`、`BearerDraftRedactionTests`、`BearerInvocationRedactionTests` | 已验证同值重新加密的字节不同、数据库无 Token 明文、非法组合被约束拒绝，以及截断、跨行互换、标签损坏、缺钥和错钥的故障边界。区分[元数据读取与实际使用](API-CONFIGURATION-IMPLEMENTATION.md#上游-bearer-配置实施设计)。保持、复制、发布失败无部分写入；受理失败无版本头且零上游，目录仍按投影读取。管理与历史响应、平台错误、捕获日志及脱敏 `toString` 均有断言。 |
| 6. `ApiBearerPackagedIT` | 从 `2bdb8f659de81c824616e78e94f23a96ea484599` 构建真实 V16 JAR，经 HTTP 写入未选草稿、五方法 NONE、工作来源、历史回执、会话与 Key。停旧进程，在两表约束替换之间注入失败，比较列、约束、业务行及迁移历史。移除故障后同库升级，先无密钥复验旧行为，再带固定密钥发布 Bearer 并重启，复验旧数据和新调用。 |

打包验收区分密钥配置故障。显式空路径、不可读文件、非规范 Base64 或解码长度错误均启动失败，只输出固定配置错误。未设置变量仍可启动；格式合法的错钥可以启动和读取历史回执，但调用返回固定 503 且零新增上游请求。

在 `backend` 执行 `./mvnw --batch-mode clean verify`。从通过断言的创建、读取、发布、调用和拒绝样本生成 REST Docs，在写片段前替换测试秘密。核对最终 JAR 的 `/docs/`、服务响应和构建日志。上游回显用例只断言原字节，不作为公开示例。
