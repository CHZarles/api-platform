# API 调用实施设计

本页说明调用边界、版本受理和上游执行。[D6-Q2](#路径参数与-delete-实施设计待确认)扩展 PATH 与 DELETE，已确认、尚未完成最终验收。GET 业务范围与 G-A1 至 G-A9 见[需求分析](PRODUCT-SCOPE.md#首个-get-api-调用的需求分析)，请求与错误见[调用 HTTP 契约](INVOCATION-HTTP-API.md)。失败、并发及真实升级验收分别记录，不能从首条正常流程推断全部完成。交付状态由 Issue #6 和[开发日志](../../CHANGELOG.md)维护。

## 设计选择与数据结构

`platform.api.invocation` 使用独立的无会话安全链，避免将机器调用绑定到网页身份。Key 管理保持原行为；调用受理从主库检查 Key、账号与版本可见性，网络请求在受理事务结束后执行。

边界间使用以下数据，不把 Servlet、实体、`SessionPrincipal` 或秘密放入受理结果。

| 类型 | 字段与不变量 |
| --- | --- |
| `KeyDigest` | 32 字节 SHA-256；构造和访问均复制数组，诊断字符串隐藏内容。不保存完整 Key。 |
| `ApiInputs.InputField` | 显式位置、名称、五种枚举类型、必填标记。位置与名称共同标识字段；发布、目录及受理读取共用方法与位置规则。 |
| `PathTemplate` | 解析后的字面段、占位段及不同名称集合。字面段保持原始 UTF-8 含义与已有百分号编码，不规范化 Unicode 或路径层级。只以已编码单段替换占位符。 |
| `PublishedInvocation` | `apiId`、`versionNumber`、受限方法枚举、原点、模板、字段列表和 `timeoutSeconds`。存储边界完整验证，模板与 PATH 定义对应；字段列表不可变。 |
| `InvocationPayload` | 已解析方法、独立冻结的 PATH 与 QUERY 映射，以及可选 `JsonBody`。解码时先检测重复，不能让 Map 覆盖重复输入。 |
| `JsonBody` | 已验证的正文方法、原始 UTF-8 字节及顶层 token 索引。构造时复制字节，访问时再次复制；诊断隐藏材料。 |
| `AdmittedCall` | `keyId`、`ownerId`、`PublishedInvocation`、最终上游 URI及可选 JSON 正文。只存一次受理使用的快照，无凭证、角色、密码状态或会话认证版本。Key 和用户编号仅供内部关联，不放响应。 |
| `UpstreamResponse` | 终态状态码、原始 JSON 字节或 204 空正文。已通过媒体和 JSON 检查，不能容纳未验证的网络流。 |
| `InvocationProblem` | HTTP 状态、稳定错误码、可选字段错误；消息不拼接原始请求、上游正文或异常文本。 |

拒绝通过明确的调用异常交给调用范围内的异常处理器。不要引入通用 Result 框架、仓储接口、网关插件或额外认证状态表。手写方法和组件使用中文用途注释，遵循项目约定。

## 组件与方法

调用组件位于 [platform.api.invocation](../../backend/src/main/java/platform/api/invocation)，凭证验证位于 [platform.api.key](../../backend/src/main/java/platform/api/key)。

| 组件 | 方法及职责 |
| --- | --- |
| `InvocationSecurityConfig` | `invocationChain(HttpSecurity)` 注册优先于网页链的调用专用链。`/api/invoke` 及其子路径只进入此链；无请求缓存、表单或 Basic 登录、CSRF、会话认证持久化。使用无会话 SecurityContextRepository，授权放行到唯一的受理入口。 |
| `ApiKeyHeaderFilter` | `doFilterInternal` 从固定方法枚举解析请求方法，再解析唯一 Bearer 头，将方法和 `KeyDigest` 存入请求属性；不访问网页登录上下文。过滤器只注册于调用链，不作为 Servlet 全局过滤器重复执行。 |
| `ApiInvocationController` | `invoke(HttpServletRequest, HttpServletResponse)` 从原始 URI 检查编号和具名段、Accept，再按方法构造分位置输入；调用 `admit`，再调用 `execute`，最后写响应。同一后备映射处理应用可见的不规范子路径。调用范围的异常处理器映射边界、数据库、网络及未预期异常；不改变其他控制器的异常处理。入口设施更早拒绝的请求不承诺应用错误结构。 |
| `ApiKeyVerifier` | `digest(String secret)` 做规范格式检查并计算 SHA-256。`findActiveOwner(KeyDigest)` 在调用者的事务内按摘要查询 Key 与已启用账号，返回内部标识或统一凭证拒绝。不复用带 USER、mustChangePassword 或 authVersion 检查的 PersonalKeyAuthority。 |
| `InvocationAdmission` | `admit(KeyDigest, UUID, InvocationPayload)` 拥有受理短事务，取得现有锁、复核 Key、装载完整版本、比较方法、调用纯输入校验并返回快照；只有事务模板正常结束后才交付 AdmittedCall。 |
| `InvocationInput` | `decodePath` 与 `decode` 分别按路径和查询规则解码一次；`validateAndEncode` 按位置检查字段，汇总错误，展开模板并单独追加查询。无数据库、HTTP 客户端或可变全局状态。存储解码与传输解码分别留在各自边界。 |
| `UpstreamClient` | `execute(AdmittedCall)` 按绑定版本执行一次对应方法，处理截止时间、媒体和 JSON 校验，返回原字节；不访问数据库，不记录正文，不重试。客户端及执行器由 Spring 管理生命周期并在关闭时释放。 |
| 既有 `WebConfig` | 保留所有原路由行为，仅为调用路径生成服务端 request_id，并预设平台来源头和 no-store。它仍先于安全过滤器执行；上游结果只在完成检查后切换来源头。 |
| 既有 `SessionConfig` | `httpSessionIdResolver(CookieSerializer)` 对调用路径返回空会话编号且不回写 Cookie，其余路径委托原 CookieHttpSessionIdResolver。隔离 MVC 事件和 FlashMap 等框架的隐式 getSession(false)，无需全局关闭这些网页行为。 |
| 既有目录详情 | `CatalogDetail` 新增 `invocationPath`；`ApiCatalogService.find` 用读出的 apiId 形成路径。现有列表投影、字段顺序、示例原文和权限不变。 |

`ApiKeyVerifier` 放在 `platform.api.key`，仅公开摘要值类型和上述调用所需方法，内部继续隐藏 Key 实体与创建秘密。ApiKeyMaterial 的生成流程保持不变，验证过程按同一公开凭证格式计算摘要。不要把 ApiKeyService 整体改成可跨模块访问。

`InvocationAdmission` 直接复用主数据源 JdbcTemplate 和事务管理器，不增加身份模块的公共管理锁 API。现有网页安全链显式排在调用链之后，避免 Bean 注册顺序决定身份行为。不得将调用路径加进网页链的 publicRequests 后继续执行原 PasswordChangeRequiredFilter。

## 受理事务与数据读取

调用模块不单独写入持久化对象。受理查询使用 V11 的 API 主体状态及当前版本，结构及升级见[下架记录与可见性](API-DATABASE-DESIGN.md#下架记录与可见性计划)。旧下架事实回填至主体，Key 摘要和会话序列化保持不变。依赖索引及读取关系如下。

| 数据关系 | 读取与用途 |
| --- | --- |
| `api_key.owner_id -> platform_user.id` | 用现有摘要唯一索引定位 Key，再检查 `revoked_at IS NULL` 和账号 `enabled`。不检查 role、must_change_password、auth_version 或网页登录期限。 |
| `api_config_version(api_id, version_number)` | 用主体当前引用和现有复合主键读取所选版本的目标原点、路径、字段定义、生效超时和固定方法、认证方式；V12 约束与调用解码接受正整数版本。无需读取来源草稿、说明或示例。 |
| `platform_api(api_id, current_version_number, status)` | 用主键定位主体，仅允许 PUBLISHED，并以复合引用选择配置，不改变已发布快照。完整可见性条件见[数据库设计](API-DATABASE-DESIGN.md#下架记录与可见性计划)。 |
| `AdmittedCall` | 只存在本次请求内，绑定 Key、用户和实际配置版本，供本次响应及未来调用记录集成。后续任务不能改为根据结束时的配置反推版本。 |

受理使用具名 `invocation-admit` 的 TransactionTemplate，READ_COMMITTED、5 秒超时，参加现有主数据源事务管理器。它取得 `pg_advisory_xact_lock(348345, 1)`，与当前禁用、启用、Key 撤销、发布和下架使用相同顺序。事务不是只读模式，避免只读事务与数据库咨询锁的兼容问题。

```sql
SELECT k.id, k.owner_id
FROM api_key k
JOIN platform_user u ON u.id = k.owner_id
WHERE k.secret_digest = ? AND k.revoked_at IS NULL AND u.enabled;

SELECT a.api_id, v.version_number, v.method, v.upstream_base_url, v.upstream_path,
       v.input_fields_json, v.upstream_auth, v.timeout_seconds
FROM platform_api a JOIN api_config_version v
  ON v.api_id=a.api_id AND v.version_number=a.current_version_number
WHERE a.api_id = ? AND a.status='PUBLISHED';
```

第一条只绑定本请求完整 Key 的 SHA-256 字节，查到即证明提交凭证的摘要与唯一验证材料一致。没有行即统一凭证拒绝；数据库异常不能当成没有行。不将摘要读取出来再做字符串比较，不用公开 Key 编号查询调用资格。

受理顺序如下。

1. 获取事务锁。等待超时或数据库故障返回读取失败，无上游请求。
2. 在锁内查询有效 Key 与启用账号，再查询尚未下架的已提交版本。校验方法与位置组合、NONE、原点、模板与字段对应、超时范围、字段类型及同位置名称唯一性；不补缺失默认值，不把坏快照当成未发布。
3. 按版本字段校验本请求输入。合法时构造不可变 AdmittedCall；任何拒绝都在本事务结束后返回。
4. TransactionTemplate 正常返回后记为已受理。结束异常一律不启动上游，即使没有业务写入也不把回调里的预备成功当成最终受理。
5. 释放锁和数据库连接后才开始网络请求。之后不重新检查网页身份或角色，也不因随后撤销、禁用而取消本次已受理调用。

因此禁用或撤销先提交时受理拒绝；受理先通过锁内检查并正常结束时，后续变化不取消该请求。两者由数据库顺序决定，不用墙上时间猜测。发布先提交才能读到版本；未提交、回滚或没有发布结果时均不请求上游。

此方案复用一把已有短事务锁，接受受理与管理写入的短暂串行化。锁绝不跨越 DNS、连接、上游等待或响应读取，不在本片新增逐用户锁协议。未来性能任务若更换协议，必须同时迁移相关写入方并保留先后测试。

## 上游请求与截止时间

选用 Spring Boot 4.0.10 管理的 Apache HttpClient 5.5.2，`org.apache.httpcomponents.client5:httpclient5` 依赖不单独指定版本。采用其可明确禁用重试和跳转的客户端，不依赖 JDK HTTP 客户端在连接重置时的隐式恢复行为。默认 TLS 证书与主机名验证保持开启，不新增信任全部证书或生产凭证。

- 共享客户端显式关闭 automatic retries、redirect handling、cookie management、content compression 和 auth caching。RequestConfig 设置 authenticationEnabled=false、hardCancellationEnabled=true；不配置凭证提供器或外部代理。每次按受理版本创建独立 GET、POST、PUT 或 PATCH 请求。
- 上游请求头由平台构造，发送 `Accept: application/json`、`Accept-Encoding: identity`，POST 另发 `Content-Type: application/json`，加客户端传输必需头。客户端不接收 CookieStore、网页登录头、调用 Authorization、调用者 Host 或任意自定义头。上游试图通过挑战触发认证时也不提供凭证。
- 目标由已验证原点的 scheme、rawAuthority 与已保存 rawPath 组合，保留原路径转义及斜杠，不对路径做相对 resolve、二次编码或 normalize。查询由已确认编码规则单独追加。调用者不能提供目标覆盖字段。
- DNS、连接池等待、建连、TLS、接收完整正文及 JSON 校验共用本次调用的截止时间，从准备启动上游任务时按 `System.nanoTime` 计算。超时秒数只取发布版本，不由客户端覆盖。数据库受理耗时不计入上游超时。
- 使用一个 Spring 管理的 Java 21 virtual-thread executor 执行客户端和正文校验，调用线程通过带剩余时间的 Future.get 等待。连接池、建连及 socket 读取上限均不大于该版本超时；最终以总截止时间为准，不能只设置读取空闲超时而允许滴流无限延长。
- 超时调用 request.cancel 和 future.cancel，并关闭本次响应资源；交付成功前再次核对总截止时间，已超时结果不得再返回成功。正常完成、异常和客户端断开时也释放连接。JVM DNS 或操作系统调用不保证能被立即中断，所以只承诺调用者的截止结果及尽力终止 I/O，不宣称上游回滚或没有执行。
- 在内存中完整校验后返回原字节。JSON 词法检查使用严格 UTF-8 与 token 流，拒绝重复成员和尾随值，不把数字转成 double，不重建 JSON。错误不附原文。此片沿用运行容器与解析器的技术约束，不新增产品配额或响应大小规则；流式与大响应保护由后续保护任务处理，不声称已通过容量验收。
- `204` 不读取业务 JSON，`3xx` 不跟随；`401`、`405`、`206` 在正文校验前返回 `502 UPSTREAM_RESPONSE_INVALID`，避免透传缺少强制头的状态。其他响应检查媒体类型及完整 JSON。响应源头标记和错误优先级见 HTTP 契约。上游发送非 identity Content-Encoding 时返回响应格式错误，不向调用者泄露压缩原文。

超时、连接失败与响应完成在同一结果等待边界处理，每次客户端主动请求最多发出一条上游 HTTP 请求。不得因连接关闭、上游 5xx、JSON 错误或发送回执失败重建并重发。不同 IP 的连接尝试不等同于新的 HTTP 请求，验收按模拟上游收到的请求计数。

不启用 HTTP 客户端 wire/header 调试日志。调用日志只取安全路径模板、生成的请求编号、必要内部标识、状态和错误类别，不使用原始 URL、Authorization、查询值、异常消息或响应正文。请求及含查询的计划对象不使用自动生成的明文 toString 输出诊断。

## 正常调用时序

```mermaid
sequenceDiagram
    actor User as HTTP 调用者
    participant Edge as 调用安全链与控制器
    participant Admit as InvocationAdmission
    participant DB as PostgreSQL
    participant Client as UpstreamClient
    participant Upstream as 模拟上游
    User->>Edge: GET 调用路径，Bearer Key，查询输入
    Edge->>Edge: 方法、凭证格式、HTTP 输入检查
    Edge->>Admit: 摘要、apiId、解码查询
    Admit->>DB: 开启短事务，取得现有管理锁
    Admit->>DB: 检查 Key 与 enabled，读取当前版本
    Admit->>Admit: 校验字段，构造版本绑定快照
    Admit->>DB: 结束事务并释放锁
    Admit-->>Edge: AdmittedCall
    Edge->>Client: 执行一次 GET
    Client->>Upstream: 已保存路径与查询，无平台 Key
    Upstream-->>Client: 状态码与 JSON
    Client->>Client: 截止时间内读取并校验原字节
    Client-->>Edge: UpstreamResponse
    Edge-->>User: 同一状态码和 JSON，来源与版本头
```

## 受理与撤销的时序

```mermaid
sequenceDiagram
    participant Call as 调用受理
    participant Revoke as 已有 Key 撤销
    participant DB as PostgreSQL 管理锁
    participant Upstream as 模拟上游
    alt 撤销先提交
        Revoke->>DB: 取锁，写 revoked_at，提交并释放
        Call->>DB: 取锁，查询有效 Key
        DB-->>Call: 无有效 Key
        Call-->>Call: 返回 API_KEY_INVALID，不请求上游
    else 受理先完成
        Call->>DB: 取锁，检查 Key 和版本，结束并释放
        Call->>Upstream: 发出唯一 GET，暂停上游响应
        Revoke->>DB: 取锁，撤销并提交，不等上游
        Upstream-->>Call: 返回 JSON，本次调用完成
        Call->>DB: 后续独立请求重新检查
        DB-->>Call: 已撤销，后续请求拒绝
    end
```

禁用账号使用相同顺序。重置密码和角色变化仍撤销原网页会话，但不会让上述 Key 检查失败，不为它们增加调用暂停或恢复状态。

<a id="受理与下架的时序计划"></a>
## 受理与下架的时序

`InvocationAdmission.admit` 取现有事务咨询锁 `(348345, 1)` 并验证 Key 与账号，再按[版本可见性条件](API-DATABASE-DESIGN.md#下架记录与可见性计划)读取当前已发布版本。SQL 异常和事务结束异常沿用 `503 INVOCATION_READ_FAILED`。只有取得版本、通过输入校验且事务正常结束才交付 `AdmittedCall`。`UpstreamClient.execute` 仅使用该对象里的配置。

```mermaid
sequenceDiagram
    participant Admin as 下架事务
    participant DB as PostgreSQL
    participant Call as 调用受理
    participant Net as 上游
    alt 下架先取得锁并提交
        Admin->>DB: 复核权限，条件更新主体状态
        Call->>DB: 等同一把事务锁
        Admin->>DB: 提交，释放锁
        DB-->>Call: 获锁，验证 Key，版本查询无可用行
        Call->>DB: 结束事务
        Note over Call: 返回原有 404，上游零请求
    else 受理先取得锁且正常结束
        Call->>DB: 复核 Key 和账号，取得可用版本 1
        Call->>Call: 校验输入并绑定目标、超时与版本
        Call->>DB: 正常结束，释放锁
        Call->>Net: 发出已绑定的 GET
        Admin->>DB: 取锁并下架，正常提交
        Net-->>Call: 返回实际状态码与 JSON
        Note over Call: 按本次绑定版本完成响应
    end
```

第二种顺序也适用于下架恰好在受理完成与发送 GET 之间提交的情况。网络等待期间可以完成下架，之后到达的调用另开受理事务。同步点和上游计数见[下架验收夹具](API-CONFIGURATION-IMPLEMENTATION.md#下架验收夹具计划)。

## 验收数据与测试入口

真实 HTTP [ApiInvocationApiTests](../../backend/src/test/java/platform/identity/ApiInvocationApiTests.java) 使用真实应用时钟、独立 Cookie 客户端和 Testcontainers PostgreSQL。发布与 Key 由现有 HTTP 接口准备，调用客户端不携带 Cookie；断言实际上游收到一次请求，并返回相同状态和原 JSON 字节。

异常与并发入口为 [ApiInvocationBoundaryTests](../../backend/src/test/java/platform/identity/ApiInvocationBoundaryTests.java)，输入纯函数入口为 [InvocationInputTests](../../backend/src/test/java/platform/api/invocation/InvocationInputTests.java)。模拟上游使用本机 HTTP 服务，记录路径、凭证头存在性、原始查询和请求数，并能暂停响应或主动断开。受理读取和事务结束故障只按单请求标记注入，正常数据仍来自真实主库。

Cookie 隔离测试先用现有网页请求校准 `SESSION_READ_FAILED`，再要求相同标记的 Key 调用不读会话、正常返回且不签发 Cookie。测试同时覆盖重置密码、待改密和角色变化后 Key 继续可用，并保留原管理端点限制。通过断言的成功、无效 Key 和超时交互生成脱敏 REST Docs，不把失败或未执行的交互作为示例。

| 夹具 | 数据与断言 |
| --- | --- |
| 正常身份 | 管理员准备数据；Alice、Bob 为独立普通用户。Alice 有两个不同 Key，Bob 有自己的 Key；公开编号与完整秘密分别保存，诊断不输出秘密。 |
| 配置 | “库存查询”定义必填 `sku:STRING`；第二个同名 API 指向另一条路径；另有未发布草稿。发布均通过真实管理 HTTP，不直接伪造已发布行。 |
| 查询类型 | 可选与必填、空字符串、`1.00`、大整数、布尔、数组、对象、JSON null、重复或未知字段；空格、加号、百分号、中文、`&`、`=`、不同转义形成的同名字段，以及保存的转义路径。 |
| 上游结果 | 200 对象、顶层标量与大数；404、500 的 JSON；204；302 带 Location；无类型、HTML、压缩、无效 UTF-8、重复 JSON 成员、尾随值、空正文和完整回执前断开。 |
| 超时 | 发布 1 秒超时版本，分别暂停首字节和持续滴流正文；断言客户端看到超时、上游只收到一次，不靠提升测试超时让错误通过。测试环境须为取消与清理预留有限等待。 |
| 资格变化 | 禁用与恢复；永久撤销且另一 Key 不受影响；退出及会话到期；重置密码后待改密、完成改密；授予与撤销管理员角色。均验证已有 Key 按已确认规则调用，原会话和管理端点仍受原限制。 |
| 发布交错 | 真实版本插入后暂停发布事务，通过 PostgreSQL 锁等待确认并发调用尚未受理，此时上游为零。发布提交后，同一调用返回版本 1，上游一次；发布回滚后返回 `404 INVOCATION_API_NOT_FOUND`，上游仍为零。 |
| 存储故障 | 凭证查询、版本查询和事务结束失败；上游计数为零，返回读取失败而非凭证无效或未发布。通过测试库 SQL 损坏已发布快照，覆盖 JSON 格式、结构、重复字段、缺失属性及非法上游地址；均返回 `503 INVOCATION_READ_FAILED` 且上游为零。恢复原快照后，同一编号与 Key 可正常调用。 |

并发测试通过同步点及数据库锁等待确认顺序。禁用或撤销先提交时拒绝；受理先完成时继续，上游暂停不阻塞管理事务。最终状态或 `sleep` 不能代替顺序证据。

打包验收使用最终 JAR、独立 PostgreSQL 与可计数模拟上游，通过 HTTP 完成发布、创建 Key、读取调用路径、成功调用及必要失败流程。完整构建保留旧 Cookie、V1 至 V11 迁移、目录字段及权限回归；JAR 不含测试夹具，生成示例须脱敏。命令见[开发指南](DEVELOPMENT.md#http-复验)，历史执行结果及限制见[开发日志](../../CHANGELOG.md)。调用记录、性能、平台级保护及生产部署另行验收。

后端若需要页面或浏览器断言，适用[后端自用验证客户端范围](DEVELOPMENT.md#后端自用验证客户端)。正式前端依据 [API 契约](API-CONTRACTS.md)独立接入与验收。

## 当前版本选择的演进（计划）

基础切片改变 `InvocationAdmission` 的版本选择查询，不改变 G-Q2、调用接口或上游执行。按[存储投影](API-DATABASE-DESIGN.md#当前版本读取与可见性)由 platform_api 连接复合主键，以 API 编号及 PUBLISHED 过滤，并读取原受理白名单。不可硬编码版本 1 作为选择条件、按 MAX 取版本、或脱离状态查询后另查快照。Issue #43 的实现分支依据已确认契约使数据库和解码器接受 1 至 2147483647；新发布开关不参与版本读取或调用选择。配置数据损坏仍为读取失败，不以默认值或另一版本继续。

保留 invocation-admit 短事务，主数据源、READ_COMMITTED、5 秒超时，先取 `pg_advisory_xact_lock(348345, 1)`，复核 Key 与归属账号资格，再用上述单条查询选状态和快照，再按已选字段进行输入校验。事务正常结束才交付不可变 AdmittedCall（实际 apiId、versionNumber、目标、查询编码、超时等），之后执行原上游逻辑。拒绝、锁/读取/解码故障或事务结束失败均不请求上游；响应及日志沿用原契约，不改鉴权或错误顺序。不得在上游等待时持有连接或管理锁、或在调用完成时再取当前版本。版本头来自实际受理对象。

| 确定交错 | 验收断言 |
| --- | --- |
| 首次发布双 INSERT 后暂停、调用尝试受理 | 用实际 PostgreSQL 锁等待证实调用尚未受理；发布提交后可读 V1，回滚后拒绝且零上游，不见半成品。 |
| 下架 UPDATE 后暂停、调用尝试受理 | 锁等待后下架提交则新调用原 404 且零上游；下架回滚则可按 V1 完成。 |
| 受理锁内已构造快照，暂停事务结束，下架等待 | 证明下架等待同一锁；正常受理结束后允许下架提交，原调用仍按受理结果执行一次。受理结束故障时上游为零。 |
| 模拟上游已收到已受理请求并暂停响应，随后下架、再次调用 | 下架和管理 GET 在上游暂停期间完成；新调用 404，释放原请求后返回原上游状态、正文及版本 1 头。 |
| Key 撤销/账号禁用与受理竞争 | 原 G-Q2 拒绝或已受理继续完成的证据保持；身份变化不修改 API 状态。 |

复用既有测试同步点、真实阻塞 PID、计数上游及 HTTP 断言；具体实施测试不得通过模拟数据库结果代替真实 join 或真实提交。测试接线及完整验收见[基础切片验收计划](API-CONFIGURATION-IMPLEMENTATION.md#基础切片验收计划)。

工作草稿契约已获批准，Issue #43 实现分支放宽版本解码边界并保留同一锁序。受理与发布的提交先后决定 V1 或 V2，已受理的输入校验和上游目标绑定同一快照；在暂停 V1 上游时发布 V2、发新请求验证 V2，再释放 V1 验证其原状态/字节/版本头。若 V2 事务回滚，新调用仍使用 V1。发布后下架和下架后新发布的事务顺序由同一管理锁决定，不用请求送达时间推断。未来调用记录若实现应引用实际受理版本，不读取完成时指针。实际断言结果由 Issue #43 和 CHANGELOG 记录，本页不表示已部署或客户端验收完成。

<a id="post-json-调用设计计划"></a>
## POST JSON 调用设计

本节保留 POST 基线的设计依据。D6-Q2 已调整输入与模板结构，最新类型以[数据结构](#设计选择与数据结构)和[PATH 扩展](#路径参数与-delete-实施设计待确认)为准，不重新引入下面的旧输入类型。

需求与 P-A1 至 P-A6 见[产品范围](PRODUCT-SCOPE.md#post-json-api-调用需求)。HTTP 可见行为由 [POST 调用契约](INVOCATION-HTTP-API.md#post-json-调用契约计划)及[配置与目录契约](API-HTTP-API.md#post-配置与目录扩展计划)持有，迁移由 [V14 设计](API-DATABASE-DESIGN.md#v14-post-方法设计计划)持有。本节说明实现职责及完整验收要求，实际通过范围由 Issue #6 记录。

### 结构选择

| 方案 | 影响 |
| --- | --- |
| 扩展现有调用链，按方法区分输入和请求构造 | 复用安全链、受理事务、快照绑定、网络截止时间及响应校验。仅两种输入有差异，采用此方案。 |
| 单独建立 POST 控制器、受理服务和客户端 | 重复鉴权、版本读取和事务结束处理，增加行为分歧，不采用。 |

不引入代理插件、可配置方法处理器注册表、通用验证框架或独立 POST 数据表。现有调用包拥有请求内数据和网络执行，草稿包拥有配置保存与发布，目录包只做公开投影。

### 数据结构

以下类型位于 `InvocationModels`，均为包内值类型。表中正文结构已纳入 U-Q1 扩展，实际验收范围由 Issue #6 记录。

| 类型 | 字段与不变量 |
| --- | --- |
| `InvocationMethod` | GET、POST、PUT、PATCH。存储边界先验证方法，再按 GET/QUERY、正文方法/BODY 校验字段位置。 |
| `PublishedInvocation` | 包含 `InvocationMethod method`、编号、版本、固定目标、不可变字段列表和超时。`InputField` 保存名称、类型与必填结构，位置由已验证的方法决定。 |
| `InvocationPayload` | 封闭的两种输入 `GetQuery`、`JsonBody`，查询固定为 GET，正文显式携带受限方法，避免同时携带查询和正文。 |
| `GetQuery` | 不可变 `List<QueryValue>`，使用现有严格查询解码。 |
| `JsonBody` | 受限 `InvocationMethod`、私有原始 UTF-8 `byte[]` 和不可变顶层 `Map<String, JsonToken>`。拒绝 GET，构造及取字节时防御性复制。仅保留已严格校验的 JSON，`VALUE_NULL` 保留以供字段类型拒绝，数字不解析成 Java 数值。诊断字符串脱敏。 |
| `AdmittedCall` | 内部 Key/用户编号、`PublishedInvocation`、最终目标 URI及 `Optional<JsonBody> body`。GET 无正文，正文方法必有正文且与快照方法相同。网络层不接收未受理的原始输入；GET 查询已经进入最终 URI，正文目标没有查询。 |
| `InvocationProblem` | 保留原错误结构，增加可选的受限 `Allow` 方法集合。只有 405 写该头，取值只能来自入口方法集合或已验证版本，禁止使用调用者原始头。 |

`JsonBody` 的字段索引用于按版本检查顶层字段，正文原字节用于网络发送，二者不写数据库。它与 `AdmittedCall` 均不允许自动输出敏感内容。`UpstreamResponse` 保持不变。

### 组件及方法变化

| 组件 | 设计 |
| --- | --- |
| `DraftValidation.validateContent` | 识别 GET、POST、PUT、PATCH，保留保存不完整配置的行为。 |
| `DraftValidation.forPublication` | 按方法选择唯一允许位置，统一处理首次和再次发布。修正只提查询的 `UNSUPPORTED_LOCATION` 文案，保留错误码及位置。 |
| `DraftSnapshots.content/version` | 继续复用上述配置解码与发布校验，使初始、工作、冻结来源及历史回执都能读取 POST。无需新的快照解码器。 |
| `ApiCatalogService.detail` | 先校验方法，包含空字段情况，再按该方法校验每行位置、名称、五种类型、必填布尔值、唯一性及现有字段上限。严格检查存储 JSON 和行结构；不默认 QUERY、不跳过坏行。只扩大原白名单内的枚举。 |
| `ApiKeyHeaderFilter.doFilterInternal` | 只开放受限方法枚举，其他方法先返回固定 405，继续复用唯一 Bearer Key 格式检查。 |
| `ApiInvocationController.invoke` | 路径、Accept 后按已解析方法构造 `GetQuery` 或读取有界正文并构造 `JsonBody`，再调用唯一 `admit` 和 `execute`。现有后备映射不变。 |
| `InvocationJson.readBody(InvocationMethod, byte[])` | 共用有界严格解析器。严格 UTF-8 解码后，用 token 流完整扫描根对象，记录顶层名称与首 token，递归检查重复及尾随。不创建数值树或重序列化正文。 |
| `InvocationInput.validateBody(PublishedInvocation, JsonBody)` | 纯字段校验，先未知字段，再按发布顺序汇总 REQUIRED、INVALID_TYPE。不解释字符串内容，不增加嵌套模式。GET 校验与编码保持独立。 |
| `InvocationAdmission.admit(KeyDigest, UUID, InvocationPayload)` | 沿用现有短事务和锁序。锁内完整解码在线版本，再比较方法并校验对应输入，构造最终目标及正文。正常结束后才返回已受理对象或预备拒绝。 |
| `UpstreamClient.execute`、`read` | 从绑定方法构造 `HttpGet`、`HttpPost`、`HttpPut` 或 `HttpPatch`，共同使用 `HttpUriRequestBase`。正文方法附原字节实体，固定 JSON Content-Type，保留 raw path；不接收任意头或重算配置。原总截止时间、取消、无重试及响应规则共用。 |
| `InvocationProblem.write` | 写出确定的 Allow，不再硬编码 GET。扩展固定 413、415 错误，沿用请求编号、no-store、来源头和错误日志策略。 |

POST 解析器采用契约规定的 256 KiB、64 层边界，数字、字符串和名称长度上限与正文一致。不得修改现有 GET 和上游响应使用的解析器限制。传输与词法检查在 HTTP 边界完成，数据库快照完整性在存储边界检查，字段语义在受理时检查一次。

### 请求与事务时序

```mermaid
sequenceDiagram
    actor User as HTTP 调用者
    participant Edge as 调用安全链与控制器
    participant Admit as InvocationAdmission
    participant DB as PostgreSQL
    participant Client as UpstreamClient
    participant Upstream as 模拟上游
    User->>Edge: POST 调用路径、Bearer Key、JSON
    Edge->>Edge: 方法、Key 格式、路径、Accept、传输与严格 JSON
    Edge->>Admit: 摘要、apiId、JsonBody(POST)
    Admit->>DB: 开启原短事务并取得管理锁
    Admit->>DB: 复核 Key 与 enabled，读取当前在线版本
    Admit->>Admit: 完整解码，再比较方法、校验 BODY 字段
    alt 预备拒绝
        Admit->>DB: 正常结束事务并释放锁
        Admit-->>Edge: 401、404、405 或输入拒绝
        Edge-->>User: 平台错误，无受理版本头
    else 输入合法
        Admit->>DB: 正常结束事务并释放锁
        Admit-->>Edge: 绑定版本的 AdmittedCall
        Edge->>Client: execute，网络等待不持锁
        Client->>Upstream: 一次 POST，原 JSON 字节，无平台 Key
        Upstream-->>Client: 201 与 JSON
        Client->>Client: 截止时间内检查完整响应
        Client-->>Edge: 原状态与字节
        Edge-->>User: 201、JSON、来源与受理版本头
    end
```

任一路径的存储解码或事务结束失败，改为 `503 INVOCATION_READ_FAILED` 且零上游，不交付回调内的预备对象。POST 不写业务表，但仍须确认受理事务正常结束。版本方法不匹配属于预备拒绝，不能抛入受理外层后被错误改成读取失败。

发布、禁用、撤销、下架和归档仍与受理使用同一把既有事务锁。输入必须在该版本下通过校验，不能在事务外另读最新方法。GET V1 受理后发布 POST V2，原 GET 按 V1 完成；新调用以 V2 为准，旧 GET 方法被拒绝。此行为不取消原请求，也不向旧版本回落。

### 验收数据与推进顺序

| 数据或同步点 | 断言与依据 |
| --- | --- |
| 独立管理员、Alice 和 Alice 的 Key，POST `/orders`；原 GET 对照 API | 通过真实管理 HTTP 保存、发布并读目录，再用无会话 HTTP 客户端调用。收到上游 `201`、同一 JSON 与正确来源和版本头；上游方法、目标、字节、次数及无平台 Key 均可核对。P-A1、P-A3。 |
| 初始及工作来源保存 POST/QUERY | 保存与独立读回成功；发布定位到错误行并报 `422 DRAFT_NOT_PUBLISHABLE`，不形成新版本。将位置改为 BODY、保存并按新修订发布后成功；原 GET 对照不变。P-A1、P-A6。 |
| `sku:STRING`、`quantity:NUMBER`、`gift:BOOLEAN`、`tags:ARRAY`、`attributes:OBJECT`，另有 `inputFields:[]` 的 POST | 覆盖必填、可选省略、五种类型、显式 null、嵌套 null、未知字段、转义重名、嵌套重复、尾随值、根类型、空正文和 `{}`。所有拒绝均为零上游。P-A2。 |
| 含 `9007199254740993`、长小数、`1e400`、Unicode、空白、转义的原正文 | token 校验不取浮点数，模拟上游核对原字节及 JSON 类型。长度在正文范围内，不能因数字精度或解析器默认数字长度额外拒绝。P-A3。 |
| 256 KiB 与上限加一、缺省及错误媒体类型、非 UTF-8、压缩、分块、64 与 65 层 | 覆盖 HTTP 技术边界及稳定 400、413、415；实际计数而非仅 Content-Length，零上游。P-A2。 |
| GET 调 POST、POST 调 GET、HEAD/OPTIONS；无效 Key、不存在/下架/归档 API、坏快照、事务结束故障 | 核对错误优先级、Allow、受理版本头省略和零上游。格式合法但撤销 Key 不泄露方法，坏快照仍为读取故障。P-A2、P-A5。 |
| 201/422/500 JSON、204、重定向、HTML、连接失败、暂停首字节或滴流、上游已收正文后断连 | 原响应及错误边界不变，至多一次上游请求，超时或断连不重发 POST。P-A4。 |
| 发布双写后暂停；暂停已受理的 POST 上游，再下架、归档或撤销 | 用现有数据库同步点与实际锁等待证明提交后才可调用，回滚仍不可调用；已受理调用按原版本结束，管理事务不等上游。P-A5。 |
| 已受理 GET V1 暂停，发布 POST V2，再读目录并用新 POST 调用 | 原 GET 返回 V1，新调用返回 V2，错误方法拒绝；保留既有受理版本绑定。仅测试显式开启再次发布，默认设置不变。P-A5、P-A6。 |
| 真实 V13 样本、V14 升级及重启 | 保留旧 GET、草稿、修订、Key、Cookie、来源回执及归档；新 POST 可保存、发布、读取和调用。正文不持久化。P-A6 及迁移验收。 |

推进顺序如下，每步结束均须有可复验结果。

1. 在既有真实 HTTP 夹具中增加首条 P-A1 契约，确认当前应用在 POST 配置保存处失败。断言必须覆盖最终上游交互，不能只测保存接受 POST。
2. 新增 V14 并扩展配置保存、发布及目录读取，复验 GET 与 POST 的快照和公开投影。随后扩展输入值类型、受理及共享上游客户端，使首条契约通过。
3. 补齐上表失败、方法、精度、无重试和提交先后测试，复用现有同步点和计数上游。再执行完整后端构建、实际 V13 升级重启验收及生成脱敏 POST REST Docs。

正常流程契约位于 `ApiInvocationApiTests.ordinaryUserInvokesPublishedJsonWithOnlyApiKeyAndReceivesOriginalUpstreamBytes`，保留 POST 并参数化扩展 PUT/PATCH。`ApiInvocationBoundaryTests` 复用夹具覆盖正文、字段、媒体、超时、断连、存储故障、发布提交或回滚、下架归档及方法换版。`InvocationTestFaults` 和 PostgreSQL 实际锁等待固定交错顺序，`InvocationDocumentation` 从已断言交互生成脱敏示例。新方法的实际通过范围由 #6 记录。

`ApiPostInvocationPackagedIT.postSurvivesFailedMigrationUpgradeAndRestartFromV13` 从固定提交 `c8400acb744839e82d021f5867358b5bbc7394ff` 构建真实 V13 JAR，写样本后完全停止旧进程，再验证 V14 双约束之间的失败回滚、重新升级和重启。旧 Cookie、Key、GET、草稿、归档只读来源和历史回执保持，新 POST 在升级与重启后按原字节调用。证据输出到 `backend/target/post-invocation-package-fixture/verification.txt`，包含实际 JAR 摘要。`checkoutHead` 只是构建时所在提交，工作区未提交变更须结合实际 JAR 和 Issue 记录判断。

测试专用同步点、代理和样本继续留在后端测试范围，不要求正式前端采用自用客户端。执行进度与结果由 Issue #6 和 CHANGELOG 维护，不代表生产部署或正式前端已验收。

<a id="路径参数与-delete-实施设计待确认"></a>
## 路径参数与 DELETE 实施设计

本节解释已确认 [D6-Q2 输入规则](INVOCATION-HTTP-API.md#路径参数与-delete-输入设计待确认)对后端的影响。用户于 2026-12-14 接受具名路径、编码限制和 DELETE 空正文；本节不是实现完成记录。

### 结构选择与数据

不为 DELETE 建立另一条受理或执行管线。路径参数先接入现有四方法，再在同一模型开放 DELETE。不能只给方法枚举添加 DELETE，否则现有 `GetQuery` 仍会把空正文查询输入固定为 GET。

| 结构 | 计划职责 |
| --- | --- |
| 输入字段 | 在 `name`、类型、必填之外保留 `location`。以位置和名称共同标识字段，避免 PATH 与 BODY 同名时覆盖。 |
| 路径模板 | 保存已校验的字面段和占位符，不先构造成含 `{}` 的 URI。由发布检查和受理读取共用一个纯解析器。 |
| 来访材料 | 分别持有 PATH、QUERY 和 BODY 材料。请求方法显式绑定；JSON 方法保留原始正文字节。敏感值不进入自动诊断字符串。 |
| 已发布配置 | 绑定原点、路径模板、位置明确的字段、生效超时和版本。不允许调用者替换原点或静态模板。 |
| `AdmittedCall` | 在同一受理事务内完成字段校验和目标构造，固定最终 URI、方法、正文及实际版本。上游客户端不再根据当前配置重新展开路径。 |

PATH 使用现有 `upstream_path` 和 `input_fields_json` 文本列，不需要新表或新列。DELETE 随后需要新迁移扩大草稿与版本表的两个方法 CHECK；V1 至 V15 不变。PATH 虽然不改表，旧实例仍不能读取新模板或发布字段，升级必须先停旧实例，不能以没有迁移为由声称可混服。

### 类职责与保存边界

- `DraftValidation` 检查所填模板语法，继续允许部分草稿。模板与字段暂不匹配不阻止保存，在发布时检查完整性、位置组合、名称对应及 PATH 必填。首次发布和工作来源保留各自现有字段错误前缀。
- `DraftSnapshots`、工作来源验证和受理快照读取复用完整规则。损坏已发布配置返回读取失败，不补字段、降为固定路径或当作未发布。
- `ApiCatalogService` 读取公开的 PATH 字段，但保持现有投影白名单，不为生成平台路径读取或暴露上游模板。目录中 `invocationPath` 对 PATH API 表示稳定基础路径，已由 D6-Q2 确认。
- `ApiInvocationController` 和调用安全链处理原始平台路径，保留 Key 及 HTTP 格式检查顺序，避免 MVC 隐式解码丢失路径边界。路径解码与 QUERY 解码分开，不能错误地把 `+` 当空格。
- `spring.mvc.formcontent.filter.enabled=false` 禁止 MVC 的表单预读取，否则 DELETE 表单正文会在空正文检查前被消费。原生 POST 登录表单保持支持；账号、Key 和调用的 JSON 或空正文校验通过实际请求回归，不使用 Content-Length 推断正文为空。
- `InvocationInput` 分位置校验材料，再把路径值编码为单个段。静态路径转义保持原文，查询单独构造，不对展开后 URI 做相对解析或规范化。
- `PathTemplate` 的静态段只把非 ASCII 原文转为 UTF-8 百分号字节，保留已有转义和连续斜杠。不能对完整非 ASCII URI 使用会执行 NFC 规范化的 `toASCIIString`，否则分解形式的资源路径可能改变。
- `InvocationAdmission` 继续在现有短事务锁内复核 Key、启用账号及当前在线版本，完整校验快照，比较方法并绑定目标。事务结束失败仍优先于预备拒绝或成功；网络请求在事务外。
- `UpstreamClient` 使用已受理目标。后续 DELETE 使用无 entity 的实际 DELETE 请求，保留总截止时间、204、JSON 错误、凭证隔离和不重试。

### 时序与可验证单位

```mermaid
sequenceDiagram
    actor Caller as Key 调用者
    participant Edge as 调用边界
    participant Admit as InvocationAdmission
    participant DB as PostgreSQL
    participant Client as UpstreamClient
    participant Upstream as 模拟上游
    Caller->>Edge: 平台路径中的具名值，按方法提交其他输入
    Edge->>Edge: 方法、Key 格式、原始路径及传输格式检查
    Edge->>Admit: 摘要、apiId、分位置材料
    Admit->>DB: 现有管理锁，复核资格，读取在线版本
    Admit->>Admit: 校验完整模板和字段，绑定本次最终目标
    Admit->>DB: 正常结束短事务
    Admit-->>Edge: 不可变 AdmittedCall
    Edge->>Client: 使用已绑定目标，不重新读取版本
    Client->>Upstream: 一次实际方法请求
    Upstream-->>Client: 状态及 JSON 或 204
    Client-->>Edge: 截止时间内完整校验的结果
    Edge-->>Caller: 原状态与正文，来源及绑定版本头
```

1. D6-Q2 已确认。先用真实 Servlet 和安全链验证原始路径、UTF-8、百分号和拒绝路径的行为，并同步管理、调用、目录、领域及数据库权威文档。字段错误和拒绝顺序见调用契约。
2. 建立 GET 模板的真实 HTTP 契约，确认现有实现在模板保存或发布处失败。实现保存、发布、独立目录重读及 Key 调用，断言实际资源路径、原查询值、一次上游和凭证隔离。
3. 验证 PATH 与 POST/PUT/PATCH 正文共存、五种类型、具名顺序无关、重复及未知字段、缺失、空值、特殊字符、坏快照。拒绝路径为零上游，原固定路径及原正文字节保持。
4. 建立 DELETE 红测，再开放方法和新迁移。首条完整行为不带查询或正文；另测已定义可选查询。检查上游实际 DELETE、204、JSON 4xx/5xx、故障及无重试。
5. 复用锁同步点验证发布提交与回滚、模板换版、撤销、禁用、下架和归档。已受理调用按原模板结束；暂停上游不占用管理锁。
6. 用真实旧 JAR 写入既有四方法、部分 PATH 定义草稿及来源历史，再停机升级，验证新模板、DELETE 方法约束、迁移失败重试与重启。生成脱敏 HTTP 示例，正式前端及生产部署另行交付。

## PUT/PATCH JSON 调用设计

本节记录 PUT/PATCH 基线扩展。D6-Q2 的统一输入模型替代下表的 `GetQuery` 结构，其余正文语义、原字节与不重试规则继续有效。

[U-Q1 与 U-A1 至 U-A6](PRODUCT-SCOPE.md#putpatch-json-api-调用需求) 已确认并完成本地后端验收。对外行为分别由[调用契约](INVOCATION-HTTP-API.md#putpatch-json-调用契约计划)、[配置契约](API-HTTP-API.md#putpatch-配置与目录扩展计划)和 [V15 设计](API-DATABASE-DESIGN.md#v15-putpatch-方法设计计划)持有。实际交付和部署状态由 #6 记录。

### 结构与类职责

采用“一个携带方法的 JSON 正文值”，不为 PUT/PATCH 各建正文类型或复制解析器。三者的数据、边界及字段规则相同，重复类型会增加迁移和测试分支。GET 查询继续单独建模，不建立插件注册表或通用代理框架。

| 类型或组件 | 变化 |
| --- | --- |
| `InvocationMethod` | GET、POST、PUT、PATCH；用穷尽分支判断是否有 JSON 正文。GET 为否，其余三者为是，未来增加方法必须重新选择。 |
| `InvocationPayload` | 只有 `GetQuery` 和 `JsonBody(InvocationMethod method, byte[] bytes, Map<String, JsonToken> fields)` 两种形状，正文构造拒绝 GET，保留不可变字段、字节防御复制及诊断脱敏。 |
| `PublishedInvocation`、`AdmittedCall` | 版本快照结构不变。正文改为 `Optional<JsonBody>`，约束存在性与版本方法一致，正文方法等于版本方法，正文目标没有查询。GET 仍通过最终 URI 携带查询。 |
| `InvocationJson`、`InvocationInput` | 将 POST 专用方法改为共享 `readBody(method, bytes)`、`validateBody(version, body)`，完整迁移全部调用者，无旧名包装。仍只保留顶层 token 与原字节，不增加数值树或重新序列化。 |
| 安全链与控制器 | 固定入口集合扩为四方法。安全链解析受限方法并与摘要一起放入请求属性，控制器使用该类型化结果。GET 走原查询路径，其余使用同一媒体和正文检查；无动态目标或调用者头注入。 |
| `InvocationAdmission` | 锁序和事务不变。完整解码四种存储方法，GET 对应 QUERY，其余对应 BODY；方法比较先于字段校验。事务结束成功后才交付绑定快照。 |
| `UpstreamClient` | 从快照方法穷尽构造 `HttpGet`、`HttpPost`、`HttpPut`、`HttpPatch`。正文分支共同附原字节与固定 application/json，继续共用截止时间、取消、无重试及响应检查。 |
| 草稿、发布、来源与目录 | 只扩大方法白名单和方法对应位置。仍从现有保存、发布和存储读取边界验证，不新增服务、表或来源类型。 |
| `InvocationProblem` | 入口 405 Allow 扩为固定四方法，版本不匹配只返回已验证版本方法，其他错误不变。 |

### 交互时序

```mermaid
sequenceDiagram
    actor User as Key 调用者
    participant Edge as 原安全链与控制器
    participant Admit as 原受理服务
    participant DB as PostgreSQL
    participant Upstream as 模拟上游
    User->>Edge: PUT 或 PATCH、Key、JSON
    Edge->>Edge: 方法、凭证格式、路径、Accept、严格正文
    Edge->>Admit: apiId、摘要、携带方法的 JsonBody
    Admit->>DB: 原管理锁内复核身份并读取完整在线版本
    Admit->>Admit: 比较方法并校验该版本字段
    alt 存储或事务结束失败
        Admit-->>Edge: 503，无已受理对象
        Edge-->>User: 平台错误，零上游
    else 事务正常结束
        Admit->>DB: 结束事务并释放锁
        Admit-->>Edge: 预备拒绝或绑定版本的 AdmittedCall
        opt 已受理
            Edge->>Upstream: 一次绑定方法及原正文，不携平台凭证
            Upstream-->>Edge: 原状态及完整 JSON
            Edge-->>User: 状态、JSON、受理版本及来源头
        end
    end
```

### 数据与验证顺序

沿用 POST 的账号、Key、五种字段、大数、媒体、256 KiB、64 层、上游故障与事务同步点。优先参数化现有真实 HTTP 测试，使 PUT/PATCH 分别运行；不复制安全链或建立第二套模拟平台。无字段样本 `{}` 和现有 GET/POST 是必要正向对照，所有拒绝均断言零上游。

1. 将首条 POST 真实 HTTP 契约扩为三种 JSON 方法，保留独立发布、重读目录、Key 调用和原字节断言。新增 PUT/PATCH 在现有实现保存草稿处失败，先记录红阶段。
2. 实现 V15 及上述类型与方法扩展，定向验证配置、目录、GET/POST 和新方法，使首条契约转绿。
3. 复用故障、方法错误和同步夹具，覆盖 U-A2 至 U-A5，包括发布提交/回滚、方法换版、已受理请求与管理操作。新增真实 V14 升级/回滚/重试/重启测试，保留旧 V13 验收。
4. 串行执行完整构建、核对真实 JAR、既有迁移和生成示例，再独立评审与交付。运行结果只记入 #6 和 CHANGELOG，不把设计表格当作已通过验收。

可执行入口为 `ApiInvocationApiTests` 的三方法 JSON 契约、`ApiInvocationBoundaryTests` 的参数化边界及 `ApiPutPatchInvocationPackagedIT.putAndPatchSurviveFailedMigrationUpgradeAndRestartFromV14`。打包测试共用 `PackagedInvocationTestSupport`，不继承其他测试类，保留独立的 V13 验收。证据位于 `backend/target/put-patch-invocation-package-fixture/verification.txt`，固定旧基线和实际 JAR 摘要均记录于此；提交前构建的制品须以摘要识别，不能仅凭记录的 HEAD 重建。
