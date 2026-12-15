<a id="api-草稿的实施设计"></a>
<a id="api-草稿与发布实施设计"></a>

# API 配置与目录实施设计

本页说明草稿创建、查阅、修改、首次发布、[目录阅读](#目录阅读设计计划)和[下架](#管理员下架计划)的组件职责、调用顺序与测试入口。业务规则见[领域模型](API-DOMAIN-MODEL.md)，字段及恢复见 [HTTP 契约](API-HTTP-API.md)，数据字典与提交边界见[数据库设计](API-DATABASE-DESIGN.md)。历史验证页面的操作见[后端验证客户端操作指南](USER-GUIDE.md)。

本页的页面流程、客户端组件、hash 路由和浏览器断言仅约束[后端自用验证客户端](DEVELOPMENT.md#后端自用验证客户端)，正式前端依据 [API 契约](API-CONTRACTS.md)独立实现。

<a id="记录与编号选择"></a>
## 数据与编号

`api_draft` 保存原始配置，字段定义编码为有序 JSON 文本，两个示例保留源文本。内部修订控制整体修改。`api_config_version` 保存不可变生效快照，来源唯一约束保证同一来源只有一个版本。V11 的 `platform_api` 持有稳定编号、当前版本指针及唯一生命周期状态；已合入的 #44 追加 V12 的永久来源归属和活动槽，独立端点负责工作来源与后续版本。原初始来源仍只形成一个新 API 和 V1。

浏览器用 `crypto.randomUUID()` 分配创建编号。发送前先保留该编号的核对地址，回执丢失后可直接读取，不需要另存操作号，也不依赖名称定位。服务端只插入该编号，不使用 JPA `merge` 覆盖已有记录。

## 组件接线

[IdentityApplication](../../backend/src/main/java/platform/identity/IdentityApplication.java) 扫描 `platform.identity`、`platform.api.draft` 和 `platform.api.catalog` 的组件。实体扫描仍仅包含身份与草稿包，目录没有新实体。草稿服务使用 `EntityManager` 和 `JdbcTemplate`，共用主数据源与事务管理器。

| 组件 | 职责 |
| --- | --- |
| [ApiDraftController](../../backend/src/main/java/platform/api/draft/ApiDraftController.java) | `create`、`list`、`detail`、`editable`、`update`、`publish`、`publication` 对应草稿管理端点。`apiState` 和 `unpublish` 见[管理员下架](#管理员下架计划)。检查路径、媒体类型、字节上限和严格 JSON，将服务结果映射为 HTTP 响应。 |
| [DraftValidation](../../backend/src/main/java/platform/api/draft/DraftValidation.java) | `validateCreate`、`validateUpdate`、`validatePublish` 解析命令。创建与修改共享 `validateContent`；`forPublication` 检查已保存内容并构造生效配置。示例只按 JSON 词法验证，保留大数、顺序和空白。 |
| [DraftModels](../../backend/src/main/java/platform/api/draft/DraftModels.java) | `DraftContent` 由创建、修改命令组合。`EditableDraftDetail` 在原详情外携带修订；`PublishedVersion` 携带来源与完整 `PublishableContent`，复制字段列表以保护快照。 |
| [ApiDraftService](../../backend/src/main/java/platform/api/draft/ApiDraftService.java) 与 [ApiDraft](../../backend/src/main/java/platform/api/draft/ApiDraft.java) | 服务管理创建、整体修改、发布和主库读取。实体映射草稿，修订由条件 UPDATE 管理。写回执在事务内用本次目标值构造，提交确认后返回，不另开查询拼接回执。 |
| [ManagementAuthority](../../backend/src/main/java/platform/identity/user/ManagementAuthority.java) | 管理写事务取得共享锁后复核期限、账号、角色、待改密状态和认证版本。`ManagementFailureHandler` 复用身份拒绝映射。 |
| [SecurityConfig](../../backend/src/main/java/platform/identity/config/SecurityConfig.java) 与错误处理器 | 沿用 `/api/admin/**` 会话与 CSRF 过滤器。`ErrorResponses` 提供请求编号和错误结构，`ApiAccessDeniedHandler` 提供草稿管理拒绝文案。 |
| [apiDrafts.ts](../../frontend/src/apiDrafts.ts) | 封装全部草稿请求并验证回执。修改回执须匹配提交配置且修订恰好加 1；发布回执须匹配来源，但已有版本的来源修订可以不同于本次请求。示例不转为 JavaScript 数值后再序列化。 |
| [ApiDraftManagement](../../frontend/src/ApiDraftManagement.tsx) | 管理列表、表单、来源与发布状态、冲突对照及结果核对。新建与编辑共用控件和序列化，输入只存组件内存。 |
| [App](../../frontend/src/App.tsx) 与 [auth.ts](../../frontend/src/auth.ts) | App 恢复身份后挂载管理员页面，独立加载 CSRF。`apiRequest` 保留实际 HTTP 状态，`AuthError` 供发布流程匹配状态与错误码。身份及令牌恢复绑定当前身份代次。 |

服务只依赖本地数据库，没有 HTTP 客户端、DNS 解析或上游后台任务。日志与错误省略配置正文、示例、Cookie 和令牌，沿用 [ADR-0017](adr/0017-structured-logging-errors.md) 与 [ADR-0020](adr/0020-configuration-secrets.md)。

## 上游 Bearer 配置实施设计

[配置契约](API-HTTP-API.md#上游-bearer-配置设计)定义写入组合、字段错误和恢复。[存储设计](API-DATABASE-DESIGN.md#密文格式与归属)定义加密格式，[交付状态](API-CONTRACTS.md)单独记录。沿用现有管理服务和事务，保存和发布都不请求上游。

| 组件 | 职责 |
| --- | --- |
| `DraftValidation`、`WorkingDraftValidation` | 扩展创建和两种保存白名单。先用 `has` 区分省略和显式 `null`，按契约解析一次。`CreateDraft`、`UpdateDraft`、`SaveWorkingDraft` 各增加 `Optional<UpstreamToken>` 表示是否替换。认证方式仍在 `DraftContent`。`forPublication` 用已保存的设置标志和原点检查门槛，工作来源复用 `configurationErrors`。 |
| `platform.api.UpstreamToken` | 不可变秘密值，`parse` 校验完整字符串，唯一的请求头构造方法 `authorizationValue()` 仅供[上游执行](INVOCATION-IMPLEMENTATION.md#上游-bearer-受理设计)。不提供可序列化的取值属性。 |
| `platform.api.UpstreamTokenCodec` | 在 `IdentityApplication` 注册单例 Bean，启动时加载[密钥文件](DEVELOPMENT.md#上游-bearer-升级准备)。`seal(binding, token)` 返回密文字节，`open(binding, bytes)` 在标签验证通过后才按严格 ASCII 和同一语法还原 Token。`binding` 只接受草稿编号或版本主键。每次操作独立创建 `Cipher`，密钥不可用或加解密失败统一抛固定的 `UpstreamTokenCodec.CredentialFailure`。 |
| `DraftCredentials` | 两种草稿共享保持、替换、清除规则；读取时只校验认证组合和密文格式，推导只读标志。 |
| `ApiDraft`、`DraftSnapshots` | JPA 和 JDBC 只映射密文。`StoredContent` 保留防御复制的字节，`WorkingDraftService.SNAPSHOT` 分别选来源和带 `p_` 前缀的版本列。存储内容重验时只构造原有可写字段的 JSON，不把密文或 `upstreamTokenConfigured` 放进 `valueToTree` 或命令校验；校验后再装配推导标志。密文不进入响应对象。 |
| `DraftModels`、`WorkingDraftModels` | `DraftContent`、`DraftDetail` 和 `PublishableContent` 仅增加可省略的 `Boolean upstreamTokenConfigured`。命令不从请求读取标志。按保存结果或读到的行计算标志，供 `EditableDraftDetail`、`WorkingDraftDetail` 与 `PublishedVersion` 嵌套返回。 |

`UpstreamTokenCodec.Binding` 只包含 `DraftBinding(UUID draftId)` 或 `VersionBinding(UUID apiId, int versionNumber)`，版本构造须为正整数。编解码器从该类型生成[固定 AAD](API-DATABASE-DESIGN.md#密文格式与归属)，调用者不拼接字符串，HTTP 不接受绑定参数。`CredentialFailure` 只携带固定类别，不向响应或日志传递原始异常消息。

初始详情、`DraftSnapshots.content/version`、`frozen` 和合法回执重放只检查认证组合、非空密文的格式字节与最小长度，以及已发布 Bearer 的 HTTPS。冻结关系仍比较来源与版本的非秘密配置和标志，不能比较随机密文。结构错误走原读取或写事务故障路径。标签损坏或密钥不匹配不影响结构完好的元数据读取，直到实际使用才会发现。列表、管理状态与 `ApiCatalogService` 不选密文，不调用解密。

```mermaid
sequenceDiagram
    participant Admin as 管理员
    participant Service as 草稿服务
    participant DB as PostgreSQL
    participant Codec as UpstreamTokenCodec
    Admin->>Service: 创建或整体保存
    Service->>DB: 管理锁内复核权限、编号、冻结及修订
    alt 保持已设置的 Token
        Service->>Codec: 按草稿编号解密验证，沿用密文
    else 新设或替换
        Service->>Codec: 以目标草稿绑定加密
    else 无凭据
        Service->>Service: 密文为空
    end
    Service->>DB: 同行写配置、密文或 NULL、修订并提交
    Service-->>Admin: 提交确认后返回配置元数据
    Admin->>Service: 按已保存修订发布
    Service->>DB: 锁内复核权限、来源和已有结果
    alt 已发布
        Service-->>Admin: 事务正常结束后返回原回执
    else 新发布通过全部门槛
        opt 已设置 Bearer
            Service->>Codec: 解密来源，按新版本绑定加密
        end
        Service->>DB: 同事务插入版本、设置当前引用、按需释放活动槽
        Service-->>Admin: 提交确认后返回版本元数据
    end
```

- `ApiDraftService.create` 先在锁内检查编号冲突，再加密并插入，保留主键冲突处理。`update` 和 `WorkingDraftService.save` 在原条件 UPDATE 同时写密文。显式替换或清除不解密旧值，保持已设置的凭据才解密。无 Token 的草稿不需要密钥。
- `WorkingDraftService.create` 仅在[新建来源](API-WORKING-DRAFT-HTTP-API.md#创建竞争与重复请求)时调用 `frozenCurrent`，从版本解密并为新来源加密。原 `INSERT … SELECT` 复制冻结来源的普通字段，密文用新参数。两个 `publish` 在完整性及版本上限检查后再处理凭据。
- 各管理写事务在原内部 `catch` 中增加 `CredentialFailure`，标记回滚并返回该操作的 `ROLLED_BACK`；不能让未捕获的加密异常变成 500。锁内复核失权异常仍走原身份处理。只有提交结果不明才返回原 `OUTCOME_UNKNOWN`，不把提交前的已知密钥故障归为未知。调用受理沿用其读取失败边界。禁止记录请求树、SQL 参数、认证头、密文、密钥和原异常消息。秘密值和持有秘密的命令、存储对象与调用对象使用脱敏 `toString`，不能交给响应序列化器。

## 页面与结果核对

| 地址 | 读取与页面用途 |
| --- | --- |
| `/#/drafts` | 游标列表，以名称和完整编号区分来源。 |
| `/#/drafts/new` | 新表单，生成创建编号。 |
| `/#/drafts/{id}` | 普通详情，再读取发布状态。 |
| `/#/drafts/check/{id}` | 创建结果核对，只按编号读取详情。 |
| `/#/drafts/{id}/edit` | 读取编辑基线及发布状态，再初始化编辑表单。 |
| `/#/drafts/{id}/check-update` | 修改结果核对，读取当前配置和修订，再读取发布状态。 |
| `/#/drafts/{id}/publish` | 读取编辑基线及发布状态，供管理员确认已保存修订。 |
| `/#/drafts/{id}/publication` | 只读首次配置版本，可复制、刷新或直接打开。 |

`hashchange` 处理普通导航、浏览器前进和返回。提交前用 `history.replaceState` 保留核对地址，同时更新页内状态。地址写入或核实失败时不发送写请求，不能依赖 `hashchange` 响应该替换。

`generation` 标识组件和页面代次，`request` 标识当前读取，`submitting` 同步阻止双击。换页、换编号、身份变化或卸载使旧回调失效。每次处理响应、进入异步身份或令牌恢复前后均核对代次，防止旧 `401` 退出新身份或旧响应恢复写入口。

身份确认与 CSRF 加载分开。只读请求不等待令牌，写按钮受令牌、页面状态和忙碌状态共同限制。超时控件保持原始字符串，在生成请求前校验十进制整数语法及范围；错误输入保留并定位，不发送请求。

创建的关键顺序如下。错误和手动恢复规则见 [HTTP 契约](API-HTTP-API.md#拒绝顺序与恢复)。

```mermaid
sequenceDiagram
    actor Admin as 管理员
    participant Page as 草稿页
    participant API as 管理接口
    participant DB as PostgreSQL
    Admin->>Page: 主动保存
    Page->>Page: 固定 UUID，保留核对地址并标记提交中
    Page->>API: POST 配置和 UUID
    API->>DB: 取得管理锁，复核权限并插入
    alt 已确认提交且回执有效
        DB-->>API: 提交确认
        API-->>Page: 201 和详情
        Page->>Page: 替换为详情地址并展示回执
    else 提交或响应未知
        Page->>API: GET 同一编号
        API-->>Page: 当前记录、本次未查到或读取失败
    end
    Admin->>Page: 刷新详情或核对页
    Page->>API: 恢复身份后只 GET 同一编号
```

## 未发布草稿修改

<a id="方案选择与数据结构"></a>
<a id="类与方法责任"></a>
### 编辑接线

`UpdateDraft` 组合读取时的修订和整份 `DraftContent`。页面分开保存 `baseline` 与表单输入，冲突重读得到的 `latest` 不覆盖本地输入。整体 PUT 复用创建字段解析，省略可选成员表示清除，不维护字段修改集合。

`findEditable` 在一次只读事务中取得内容和修订。`update` 在管理锁内检查来源、冻结状态、修订及上限，再执行条件 UPDATE。受管实体不作脏更新，避免 JPA flush 覆盖 JDBC 结果。SQL、事务结果分类与检查优先级见[修改事务](API-DATABASE-DESIGN.md#未发布草稿修改)。

<a id="页面交互与关键顺序"></a>
### 保存顺序

```mermaid
sequenceDiagram
    actor Admin as 管理员
    participant Page as 编辑页
    participant API as 草稿服务
    participant DB as PostgreSQL
    Admin->>Page: 打开编辑页
    Page->>API: GET 编辑基线，再 GET 发布状态
    API-->>Page: 已保存配置、修订 r、明确未发布
    Admin->>Page: 主动保存
    Page->>Page: 保留修改核对地址
    Page->>API: PUT 整份配置和修订 r
    API->>DB: 取得管理锁，复核权限及冻结状态
    API->>DB: 按编号与修订条件更新
    alt 修订过时
        API-->>Page: 409 冲突
        Page-->>Admin: 保留输入，提供重读与对照
    else 已确认提交且回执有效
        DB-->>API: 提交确认
        API-->>Page: 200 和修订 r+1
        Page->>Page: 替换为普通详情地址，展示回执
    else 提交或响应未知
        Page->>API: 只 GET 原编号核对当前内容
    end
```

成功回执后的地址替换若失败，页面保留修改核对地址并读取，不重发 PUT。冲突重读后的“按最新内容重新编辑”才采用新基线，并明确丢弃旧输入。未知结果撤下可提交表单；再次编辑须从读到的当前内容开始。恢复细则见[修改契约](API-HTTP-API.md#未发布草稿修改)。

## 首次发布

<a id="版本记录与组件职责"></a>
<a id="前端组件"></a>
### 发布接线

`publish` 在管理锁内先查已有版本，未命中才读取草稿、比较修订并调用 `forPublication`。通过后在同一事务插入主体和 V1 快照，各写入一行并检查延迟引用，使用同一组值构造 `PublishedVersion`。`findPublication` 用一次主库 LEFT JOIN 区分来源不存在、尚未见版本和已提交版本，只解码版本列，不重算默认值。写入次序与冻结保护见[发布事务](API-DATABASE-DESIGN.md#事务与可见性)。

前端 `publishDraft` 只发送基线修订。`getPublication` 用于页面状态、回执未知核对和结果页刷新。两者经同一快照解析器校验来源、版本号、完整配置及超时标记；写回执无效进入未知核对，读回执无效进入读取失败。

### 页面与后端事务顺序

来源与发布状态共用一次加载序号。先读来源，成功后再读发布结果，不为第二次 GET 分配新序号。整个加载结束前保持只读。只有契约内的明确未发布结果才能开放后续编辑或发布，不能凭来源 GET 或 CSRF 成功开放写入。身份拒绝清除整页数据并停止剩余加载。详见[客户端恢复](API-HTTP-API.md#客户端恢复)。

发布前保留结果地址并标记提交中。结果页直接显示来源编号、来源修订、API 编号、版本号、完整快照和超时来源。编辑表单中的未保存输入不会进入该流程。

```mermaid
sequenceDiagram
    actor Admin as 管理员
    participant Page as 管理页面
    participant API as 草稿服务
    participant DB as PostgreSQL
    Admin->>Page: 打开或刷新发布检查页
    Page->>API: GET 编辑基线
    API-->>Page: 已保存配置和修订
    Page->>API: GET 来源的发布结果
    API-->>Page: 404 DRAFT_NOT_PUBLISHED
    Note over Page: 两次读取共用加载序号，全部检查通过才启用发布
    Admin->>Page: 核对后主动发布
    Page->>Page: 保留结果地址并标记提交中
    Page->>API: POST 来源编号和已查看修订
    API->>DB: 取得管理锁，复核权限
    API->>DB: 按来源查询版本
    alt 已有版本
        DB-->>API: 原快照
    else 尚无版本
        API->>DB: 读取草稿配置和修订
        API->>API: 检查修订与发布门槛
        opt 检查通过
            API->>DB: 插入主体、唯一 V1 快照并检查复合引用
        end
    end
    API->>DB: 结束事务并释放锁
    alt 提交已确认且回执有效
        API-->>Page: 200 和同一版本
    else 提交或回执未知
        Page->>API: 只 GET 原来源的发布结果
        API-->>Page: 已提交版本、本次未见版本或读取失败
    else 明确拒绝或确认回滚
        API-->>Page: 拒绝原因或本次未完成
    end
```

<a id="目录阅读设计计划"></a>
## 目录阅读

目录后端已实现。验收条件见[目录需求与 C-A1 至 C-A9](PRODUCT-SCOPE.md#已发布-api-目录的需求分析计划)，协议见[目录契约](API-HTTP-API.md#目录阅读接口计划)，投影与可见性见[数据读取规则](API-DATABASE-DESIGN.md#目录读取计划)。以下页面设计用于后端自用验证。

### 方案与数据结构

目录按主体 PUBLISHED 和当前版本复合引用投影已提交配置，不维护副本。查询和响应均限制字段，避免泄露管理配置。

`platform.api.catalog` 承担目录读取，不依赖 `platform.api.draft` 的管理模型。后端数据类型如下。

| 类型 | 数据与职责 |
| --- | --- |
| `CatalogSummary` | `UUID apiId, String name`，只表示目录条目。 |
| `CatalogPage` | `List<CatalogSummary> items, UUID nextAfter`；复制列表，游标可空且序列化为显式 JSON `null`。 |
| `CatalogInputField` | `String location, String name, String type, boolean required`；在存储解码边界检查完整性与枚举，构造后内部不再重复验证。 |
| `CatalogDetail` | `UUID apiId, int versionNumber, String name, String description, String method, List<CatalogInputField> inputFields, String requestExample, String responseExample, String invocationPath`；复制字段列表，仅可选说明与示例为空并在 JSON 中省略。没有上游或来源管理字段。 |

[CatalogModels](../../backend/src/main/java/platform/api/catalog/CatalogModels.java) 持有上述包内 records。`DraftModels` 仍为包内可见，没有为复用几项字段而公开整个草稿模型，也没有目录实体、通用仓储或映射框架。

### 类与方法职责

| 组件 | 方法与边界 |
| --- | --- |
| [ApiCatalogController](../../backend/src/main/java/platform/api/catalog/ApiCatalogController.java) | `list(HttpServletRequest)`、`detail(String apiId, HttpServletRequest)` 校验路径与查询参数，调用服务，映射格式错误、未找到和读取失败。规范 UUID 的解析为本控制器私有辅助方法，不依赖 `DraftValidation`。 |
| [ApiCatalogService](../../backend/src/main/java/platform/api/catalog/ApiCatalogService.java) | `CatalogPage list(UUID after)`、`Optional<CatalogDetail> find(UUID apiId)`，以 `JdbcTemplate` 和只读 `TransactionTemplate` 查询主库。解码及投影私有方法只接触文档列；不依赖 `ApiDraftService`、`ManagementAuthority` 或任何 HTTP 客户端。 |
| `IdentityApplication` | 组件扫描包含 `platform.api.catalog`。没有新实体，`@EntityScan` 和其他包扫描范围不变。 |
| 现有安全过滤器与 `ErrorResponses` | 沿用正常会话、认证版本、固定期限、待改密拒绝、响应头与错误结构。`SecurityConfig` 的 `.anyRequest().authenticated()` 已覆盖新路径，无须新增匿名匹配或修改 `/api/admin/**`。 |
| [apiCatalogs.ts](../../frontend/src/apiCatalogs.ts) | 导出 `listCatalog(after?: string): Promise<CatalogPage>`、`getCatalogApi(apiId: string): Promise<CatalogDetail>` 和对应 TS 类型。复用 `apiRequest<unknown>`，要求实际 `200`，在网络边界验证数据后才返回。 |
| [ApiCatalog.tsx](../../frontend/src/ApiCatalog.tsx) | 管理目录子路由、列表与详情读取状态、分页、重试和失效回调。名称与示例只作文本渲染，不用 HTML 或 JSON 数值重建；不复用会展示上游信息的管理详情组件。 |
| [App](../../frontend/src/App.tsx) | 身份恢复成功后为正常普通用户挂载目录；空 hash 默认目录首屏，并提供 `#/catalog` 链接。管理员导航及管理页面保持原样。目录读取不等待 CSRF；身份拒绝复用现有登录恢复或身份重读，`restoreIdentity` 同时匹配实际状态与错误码。 |

目录端点只要求正常登录，正常管理员也可读取。页面导航不决定 Key 管理或调用资格。

```mermaid
classDiagram
    direction LR
    class ApiCatalogController {
        +list(request)
        +detail(apiId, request)
    }
    class ApiCatalogService {
        +list(UUID after) CatalogPage
        +find(UUID apiId) Optional~CatalogDetail~
    }
    class CatalogPage {
        List~CatalogSummary~ items
        UUID nextAfter
    }
    class CatalogDetail {
        UUID apiId
        int versionNumber
        String name
        String method
        List~CatalogInputField~ inputFields
    }
    ApiCatalogController --> ApiCatalogService
    ApiCatalogService --> CatalogPage
    ApiCatalogService --> CatalogDetail
    CatalogPage *-- CatalogSummary
    CatalogDetail *-- CatalogInputField
```

<a id="页面身份与请求状态"></a>
<a id="页面身份与请求状态计划"></a>
### 页面、身份与请求状态

| 页面地址 | 读取与展示 |
| --- | --- |
| `/#/catalog`，或正常普通用户的空 hash | 读取目录首页，显示名称、完整 API 编号、详情链接；确认为空才显示“暂无已发布 API”。 |
| `/#/catalog?after={apiId}` | 用同一游标读取下一页；“下一页”改变 hash，浏览器返回按原地址重新读取。不在内存累积全部页面。 |
| `/#/catalog/{apiId}` | 直接按 API 编号读目录详情，无须先请求列表或管理来源。展示版本号和文档字段，固定显示 C-Q1 的只读提示，无调用、编辑或发布按钮。 |
| 不合法的目录地址 | 显示地址错误及返回目录入口，不猜测编号，不请求管理端点。 |

`ApiCatalog` 是子路由与目录数据的唯一持有者。用 `CatalogView` 区分 `list`、`detail`、`invalid`、`revoked`；列表的结果为 `loading`、`ready` 或 `failed`，详情另有 `notFound`。空目录是 `ready` 中的空数组，不是错误状态。首次加载、换页、换 API 或重试时清除上一结果再进入 `loading`；失败只显示错误和读取重试，不把旧详情当成新编号的内容。

请求层验证响应成员白名单、必填字段、UUID、版本 `1`、GET 方法、完整字段行和示例字符串。列表至多 50 项，`nextAfter` 必为 `null` 或本页最后一项的有效编号，详情编号须匹配请求。无需再次解析示例或重新执行发布门槛。实际状态与错误码的匹配表由 HTTP 契约持有；普通读取失败不得调用退出或令牌恢复。

组件使用现有的代次做法。页面或请求代次在换路由、重试和卸载时失效；App 以身份代次和用户编号给目录组件设置 key。任何成功、失败和身份恢复回调执行前均核对页面请求代次，App 回调再核对身份代次。异步恢复返回后仍须复核。React StrictMode 的第一次挂载回调不得作用于第二次挂载。

明确的 `401` 先清空目录状态并交给 App 恢复登录；有效的 `403 PASSWORD_CHANGE_REQUIRED` 先撤下目录，再读当前身份进入改密。身份恢复或会话读取失败期间不挂载旧目录。保留详情 hash，不将配置内容写入 localStorage 或其他跨身份缓存。重新登录只重新 GET，不能恢复任何管理写操作。

自用验证客户端在刷新、前进返回和重试时，只 GET 当前目录页或详情，不主动刷新 CSRF。重新登录时保留详情地址，不保留旧目录内容。这些路由和组件安排不约束正式前端；共享行为见[客户端读取与恢复](API-HTTP-API.md#客户端读取与恢复)。

### 关键交互顺序

下图表示当前目录页面与后端的读取顺序。

```mermaid
sequenceDiagram
    actor Admin as 管理员
    actor User as 普通用户
    participant Page as App 与目录页
    participant Auth as 现有身份过滤器
    participant API as 目录控制器与服务
    participant DB as PostgreSQL
    Admin->>DB: 通过现有发布事务提交版本
    User->>Page: 登录后打开目录
    Page->>Auth: GET /api/catalog
    Auth->>Auth: 检查会话期限、账号版本与待改密状态
    Auth->>API: 通过后进入控制器
    API->>DB: 只读查询版本编号与名称
    DB-->>API: 版本编号与名称
    API-->>Page: 200 目录页
    User->>Page: 打开详情或刷新同一地址
    Page->>Auth: GET /api/catalog/{apiId}
    alt 身份有效
        Auth->>API: 通过后校验编号
        API->>DB: 按 API 编号只读文档列
        alt 读到已提交版本
            DB-->>API: 同一版本的文档投影
            API-->>Page: 200 目录详情
            Page-->>User: 文档及暂不支持平台调用的提示
        else 本次未见版本
            API-->>Page: 404 CATALOG_API_NOT_FOUND
        else 查询、解码或事务失败
            API-->>Page: 503 CATALOG_READ_FAILED
        end
    else 身份被拒绝
        Auth-->>Page: 401 或待改密 403
        Page->>Page: 清空目录，恢复登录或改密
    end
    Note over Page,DB: 所有读取均不请求上游，不触发保存或发布
```

<a id="验收数据与测试计划"></a>
### 验收数据与测试入口

下表是完整目录行为的验收目标，不是逐项执行报告。后端、前端模拟请求与真实服务测试入口见[测试入口](#测试入口)，实际运行范围由 Issue 和开发日志记录。发布可见性已有确定性交错测试，不以普通浏览通过代替事务边界验证。

普通数据通过现有管理 HTTP 创建与发布，记录来源编号与回执中的 API 编号，不假定二者相同。使用独立测试库，不写生产数据。准备一个管理员、两个正常普通用户和一个待改密用户；普通用户使用独立 Cookie。用可计数的模拟上游验证目录阅读后请求数为零，另以不可达地址证明上游离线不影响文档读取。

| 数据与场景 | 预期断言与需求 |
| --- | --- |
| P1“库存查询”，GET，`sku` 为必填 STRING、`includeEmpty` 为可选 BOOLEAN；说明与示例已填，响应示例含空白及 `9007199254740993`；管理配置含独有上游标记 | 两个普通用户均能从列表按 API 编号打开、直接访问及刷新同一版本。保留行序、`false` 和示例原文；目录响应白名单内外均不泄露管理标记。C-A1、C-A2、C-A9。 |
| P2 同名“库存查询”，输入为 `[]`，无说明和示例；另一个已发布版本的示例文本为 JSON 标量 `null` | 同名不串内容，不合并条目；缺项省略、空数组与文本 `null` 各自展示。重复发布 P1 不增目录项。C-A4、C-A5。 |
| D1 仅名称草稿、D2 完整未发布草稿、D3 发布被完整性检查拒绝；一个不存在的 API 编号 | 均不出现在列表。以各来源编号查询目录不返回草稿；详情统一未找到，不泄露草稿存在性。C-A3。 |
| 无版本的空库，以及累计 51 个已发布来源 | 空库返回成功空数组；排序后首页 50 项、下一页 1 项，每个 API 均可打开；错误游标和多余参数被拒绝。C-A1、C-A5。 |
| 发布事务在 INSERT 后暂停，随后分别提交或回滚 | 未提交时目录不可见，提交后重新读取可见，回滚后不可见；不增加同步表或后台任务。C-A3、C-A8。 |
| 匿名、固定期限到达、禁用后旧 Cookie、重置密码后旧 Cookie、角色变化后旧 Cookie、有效待改密 Cookie | 列表与详情逐一验证拒绝；正常普通用户仍被管理端点拒绝。鉴权先于无效编号及目标存在性。C-A6。 |
| 列表或详情 SQL 故障、字段 JSON 损坏、身份读取故障、页面读取中断 | 不是空目录或未找到，恢复后手动 GET 成功；旧内容被撤下，不出现管理写请求。C-A7、C-A8。 |
| 受控响应 `503 CATALOG_API_NOT_FOUND`、列表真实或模拟 404、`500 SESSION_EXPIRED`、无效 200、错误详情编号，以及旧页面或旧身份的迟到响应 | 均不能误报空目录、未找到、退出新身份或覆盖新页面。App 启动恢复和目录待改密后的 `/api/auth/me` 重读也须覆盖 `500 SESSION_EXPIRED` 与合法 `401` 的区别。另测 StrictMode 重挂载和 CSRF 挂起时仍能读取。C-A2、C-A7。 |
| 目录页与详情在真实服务中浏览、分页、刷新、重试、退出再登录 | 上游零请求；没有调用地址或调用按钮，不展示管理配置，普通用户不需要 Key。原管理员保存、修改、发布及会话回归通过。C-A8、C-A9。 |

目录后端测试使用独立 Cookie、真实 HTTP 与 PostgreSQL。发布可见性测试在真实版本 INSERT 完成后暂停，使用夹具捕获的同一 API 编号，从普通用户 HTTP 验证提交前不可见、提交后可读、回滚后仍不可见。复用已有 `Gate`，等待有超时，结束时释放并清理静态状态；不通过数据库计数代替用户可见断言。SQL 故障通过测试库临时改名表触发，损坏字段通过定点更新注入，结束后恢复；期限使用已有测试时钟，没有生产故障入口。通过断言的目录交互由 `AuthDocumentation.documentCatalog` 生成脱敏示例，再由 AsciiDoc 编入后端 JAR。

前端客户端、目录组件与 App 测试使用模拟 HTTP；真实服务网页流程由 Playwright 连接已打包后端及独立 PostgreSQL。浏览器响应中断与迟到响应由拦截器控制，不是自然网络或存储故障。目录没有改变数据库结构或会话序列化格式，不增加版本迁移基线。

<a id="验收入口"></a>
<a id="验收数据与测试入口"></a>
<a id="验收数据与测试入口-1"></a>
## 测试入口

运行环境和命令见[开发指南](DEVELOPMENT.md)，实际执行结果由原 Issue 和[开发日志](../../CHANGELOG.md)记录。

| 入口 | 断言范围 |
| --- | --- |
| [ApiDraftApiTests](../../backend/src/test/java/platform/identity/ApiDraftApiTests.java) | 随机端口 HTTP、独立 Cookie、PostgreSQL Testcontainers 和受控时钟。覆盖创建、修改、首次发布的字段、持久化、权限、并发、事务结果、读取故障及上游零请求。 |
| [ApiCatalogApiTests](../../backend/src/test/java/platform/identity/ApiCatalogApiTests.java) | 独立普通用户的目录与重复详情读取、发布提交或回滚前后的可见性、空目录与未发布来源、同名、可选文档、分页、严格参数、身份限制、HEAD、真实 SQL 故障恢复、损坏字段及上游零请求。 |
| [DraftValidationTests](../../backend/src/test/java/platform/api/draft/DraftValidationTests.java) | 直接构造保存入口不允许的配置，验证发布校验及快照列表复制。 |
| [apiDrafts.test.tsx](../../frontend/src/apiDrafts.test.tsx) | 传输字段、成功状态、修订、回执配置、默认超时标记与已有版本来源修订。 |
| [apiCatalogs.test.tsx](../../frontend/src/apiCatalogs.test.tsx) | 目录客户端的公共字段、成功状态、分页游标、详情编号和错误正文边界。 |
| [ApiCatalog.test.tsx](../../frontend/src/ApiCatalog.test.tsx) · [App.test.tsx](../../frontend/src/App.test.tsx) | 模拟 HTTP 下的目录列表、详情、空结果、重试、身份恢复、页面与身份代次隔离。 |
| [ApiDraftManagement.test.tsx](../../frontend/src/ApiDraftManagement.test.tsx) | 组件模拟请求。覆盖字段编辑、CSRF 手动恢复、未知结果只读核对、修订冲突、身份与旧回调隔离、发布成组加载及异常状态码组合。 |
| [api-drafts.spec.ts](../../frontend/e2e/api-drafts.spec.ts) | Playwright 连接真实前后端和独立 PostgreSQL。覆盖创建、修改、冲突、补齐后发布、冻结、丢失真实成功回执、刷新、CSRF 与撤权恢复。浏览器拦截响应的场景不等同于后端提交故障。 |
| [api-catalog.spec.ts](../../frontend/e2e/api-catalog.spec.ts) | 真实网页发布与独立用户阅读、分页、详情直达与刷新、上游离线、未找到、读取中断恢复、账号禁用与重置密码、旧详情迟到响应。 |
| [LegacySessionCompatibilityTests](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) | 冻结旧应用签发 Cookie 并写入测试数据后升级；验证旧 Cookie、旧草稿原文与修订，以及旧客户端依赖的 HTTP 响应格式，不运行旧浏览器页面。 |

[AccountStatusTestFaults](../../backend/src/test/java/platform/identity/AccountStatusTestFaults.java) 识别三个草稿管理事务，在锁前、写入后与提交边界注入故障或暂停，用于验证回滚、未知提交、失权交错及在途读取。[ApiDraftTestFaults](../../backend/src/test/java/platform/identity/ApiDraftTestFaults.java) 注入草稿 JPA SQL 故障。夹具只位于测试代码，不进入生产 JAR。

[AuthDocumentation](../../backend/src/test/java/platform/identity/AuthDocumentation.java) 从已断言的同一次 HTTP 交互生成请求与响应片段，生成前脱敏 Cookie、CSRF 和会话值。[AsciiDoc 首页](../../backend/src/docs/asciidoc/index.adoc)引用创建、修改、发布、目录及失败示例，[Maven 构建](../../backend/pom.xml)清理旧片段并在测试后编译 HTML，缺少引用时失败。[ADR-0021](adr/0021-test-generated-api-docs.md)

<a id="管理员下架计划"></a>
## 管理员下架

已归档 API 的下架拒绝和只读行为见[管理员归档](#管理员归档)。

管理端按 `apiId` 执行命令和核对结果。沿用现有 `platform.api.draft` 包及事务设施。状态的存储和目录谓词见[下架记录与可见性](API-DATABASE-DESIGN.md#下架记录与可见性计划)，字段和错误见[管理接口](API-HTTP-API.md#api-下架与状态读取计划)。

| 类型或方法 | 职责 |
| --- | --- |
| `DraftModels.AdminApiState(UUID apiId, String invocationPath, UUID sourceDraftId, long sourceRevision, int versionNumber, ApiStatus status)` | 表示一个已形成版本的 API。`ApiStatus` 取 `PUBLISHED` 或 `UNPUBLISHED`。相对路径从 API 编号派生。完整版本继续使用 `PublishedVersion`。 |
| `ApiDraftController.apiState(String id, HttpServletRequest request, SessionPrincipal actor)`、`unpublish(String id, HttpServletRequest request, SessionPrincipal actor)` | 映射管理 GET 和 POST，`validStateRequest` 复用 `DraftValidation.isId`，拒绝查询参数和非空正文，至多读取一个字节。控制器已在 `ManagementFailureHandler` 的适用范围内。`ApiAccessDeniedHandler` 为 `/api/admin/apis/**` 使用 API 管理文案，保留原 `ADMIN_REQUIRED` 码。`logApiState` 只记录请求号、路由模板、身份及 API 编号、结果和耗时。 |
| `ApiDraftService.findApiState(UUID id): Optional<AdminApiState>` | 在现有只读模板执行管理投影。私有 `findApiStateInTransaction(UUID id)` 也供写事务调用，使锁内读取参加该事务。只有查询成功且无版本才返回 empty。 |
| `ApiDraftService.unpublish(SessionPrincipal actor, Instant expiresAt, UUID id): UnpublishResult` | 负责锁内权限、读取、条件状态 UPDATE 和事务结束分类。`Unpublished(AdminApiState state)` 与 `UnpublishRejected(UnpublishFailure failure)` 表示结果，失败枚举为 `NOT_FOUND`、`ROLLED_BACK`、`OUTCOME_UNKNOWN`。权限拒绝沿用原异常处理器。 |
| `ApiCatalogService.list(UUID after)`、`find(UUID apiId)` 及 `InvocationAdmission.admit(KeyDigest, UUID, List<QueryValue>)` | 以同一主体状态及当前版本复合 join 读取，每个读取者保留原投影。调用端保持[受理与网络请求的顺序](INVOCATION-IMPLEMENTATION.md#受理与下架的时序计划)。 |

```mermaid
sequenceDiagram
    actor Admin as 管理员
    participant API as ApiDraftController
    participant Service as ApiDraftService
    participant DB as PostgreSQL
    Admin->>API: 以管理会话和 CSRF 请求下架
    API->>Service: unpublish(actor, expiresAt, apiId)
    Service->>DB: 开启事务，取得现有管理锁并复核权限
    Service->>DB: 按 API 编号读取主体状态及当前版本元数据
    opt 有版本且尚在提供
        Service->>DB: 条件更新主体为 UNPUBLISHED
    end
    Service->>DB: 结束事务
    alt 确认提交且读到版本
        Service-->>API: 已下架状态
        API-->>Admin: 200 及来源和版本编号
    else 无版本且事务正常结束
        API-->>Admin: 404 ADMIN_API_NOT_FOUND
    else 已确认回滚
        API-->>Admin: 503 API_UNPUBLISH_FAILED
    else 提交确认丢失
        API-->>Admin: 503 API_UNPUBLISH_OUTCOME_UNKNOWN
        Admin->>API: GET 原 API 编号核对当前状态
    end
```

<a id="下架验收夹具计划"></a>
### 下架验收夹具

[ApiUnpublicationApiTests](../../backend/src/test/java/platform/identity/ApiUnpublicationApiTests.java) 使用真实 HTTP、独立 Cookie 客户端和 Testcontainers PostgreSQL。各用例通过管理 HTTP 创建身份、发布配置和 Key。主流程准备两个同名“库存查询”API A/B，分别指向可计数模拟上游的 `/stock-a` 和 `/stock-b`，必填查询为 `sku`。A 在修订 1 发布，重复发布同时使用修订 1 和旧修订 0。无 Cookie 客户端持同一 Key 调用，按步骤核对路径和请求数。

| 验收与测试方法 | 断言范围 |
| --- | --- |
| D-A1 · `anotherAdministratorReadsUnpublishedStateAndOriginalVersion` | 比较下架前后的编号、路径、来源修订和版本号，第二位管理员读取相同状态，原完整快照不变。 |
| D-A2、D-A3、D-A9 · `unpublishingHidesCatalogAndInvocationWithoutChangingOtherApisOrHistory` | A 的目录及调用拒绝与不存在编号相同。B 保持可读可调，Key 不变。重复首次发布返回原快照，来源冻结且只有原版本，不能恢复 A。也覆盖下架回滚后可继续调用和版本读取故障不请求上游。 |
| D-A2 · `catalogPaginationCountsOnlyVisibleApisAfterUnpublish` | 通过 HTTP 发布 52 项，隐藏排序首项后首页仍有 50 个可见项，游标取末项，下一页只有 1 项。 |
| D-A4 · `admissionAndUnpublishSerializeAtTheManagementLock` | 分别暂停下架 UPDATE 后和受理提交前，确认竞争事务真实等锁。下架先提交时上游零请求；受理先结束时按原绑定版本完成一次调用。 |
| D-A5 · `unpublishCompletesWhileAnAdmittedUpstreamResponseIsPaused` | 上游已接收请求并暂停响应时，下架及状态 GET 仍完成，新调用拒绝。释放后原调用透传 `409`、原 JSON 和原版本头，上游总计一次。 |
| D-A6 · `concurrentUnpublishIsIdempotentAndRechecksTheWaitingAdministrator` | 两名管理员并发及重复下架返回同一对象，数据库仅一行。重复命令在取锁前失权仍被拒绝。 |
| D-A7 · `oldOrRestrictedAdministratorIdentitiesCannotChangeLifecycle` 及主流程、故障用例 | 覆盖匿名、普通用户、撤权及禁用旧会话、待改密管理员、缺失或错误形式 CSRF、非法请求和无目标编号。仅有草稿的编号仍未发布。 |
| D-A8 · `rollbackAndUnknownCommitRequireReadingCurrentState`、`readsCommittedStateAfterLosingTheHttpReceipt` | 真实 UPDATE 后故障回滚保留原状态。提交确认异常和客户端丢失回执后只 GET 核对；管理读取故障返回读取失败，不推断状态。 |

升级入口为 [LegacySessionCompatibilityTests](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) 的独立方法 `v9ApiAndKeySurviveUnpublicationMigrationAndRestart`，固定 V9 基线 `f458abff943c718d59ea2bb20a358a74aec0340f`。它构建真实旧应用，通过 HTTP 建立管理员和 Alice 会话、Key、已发布 API A/B 及未发布草稿 C，保存快照和目录回执并调用 A。停止旧应用后，在同一测试库启动新应用执行后续迁移（当前实现分支为 V10 至 V12）。原 Cookie、Key、草稿、快照及目录详情保持可用，管理状态为 `PUBLISHED`。下架 A 并重启新应用后，断言 A 的管理历史保留、目录与调用均拒绝，原 Key 仍能调用 B。原参数化旧 Cookie 基线测试保持独立，不把 V9 加入该测试的全部旧版场景。

[ApiUnpublicationTestFaults](../../backend/src/test/java/platform/identity/ApiUnpublicationTestFaults.java) 按单请求标记在真实状态 UPDATE 后、提交后确认及受理提交前暂停或抛错。`Gate` 保存持锁连接的 PostgreSQL PID，测试用 `pg_locks` 和 `pg_blocking_pids` 确认本用例的阻塞关系。等待有超时，夹具仅在测试类路径。丢失回执用例在真实提交后关闭客户端套接字，再 GET 状态，不重发 POST。

成功管理 GET/POST、管理读取故障、下架后的目录和调用拒绝由同一次断言过的 HTTP 交互生成脱敏 REST Docs。`AuthDocumentation` 生成管理和目录片段，`InvocationDocumentation.documentText` 生成调用片段，AsciiDoc 首页引用这些示例。历史 V10 交付的完整构建与独立 JAR 复验见[开发日志](../../CHANGELOG.md)；V11 交付证据单独记录，不沿用旧结果。这不代表生产部署已验收。

## API 主体与后续发布的实施边界（计划）

基础切片只改变内部数据表示，使现有接口在 [迁移](API-DATABASE-DESIGN.md#api-主实体与多版本迁移计划) 后保持原行为。保留现有控制器、校验器、响应对象及错误映射；不预先拆分所有领域类或增加公共抽象。以下是基础切片的实现及验收入口；后续多版本仍为计划，实际验证结果记录在 Issue #37。

### 事务与职责

| 组件 / 操作 | 基础切片变更 |
| --- | --- |
| ApiDraftService 创建、保存、来源读取 | 原 V6/V7 数据和修订检查不变；冻结判断、GET publication 及重复发布按来源唯一键读版本，不查询当前指针。 |
| ApiDraftService 首次发布 | 同一事务插入主体和 V1 快照；复合引用检查完成后构造原 PublishedVersion 回执。 |
| ApiDraftService 管理 GET / 下架 | 单条主体与当前版本 join 投影原 AdminApiState；下架只更新主体状态，不再 INSERT 旧下架表。 |
| ApiCatalogService | 列表与详情使用主体状态、精确当前版本 join，保留字段白名单和分页。 |
| InvocationAdmission | 受理锁内按主体当前版本与状态查询；见[调用实施](INVOCATION-IMPLEMENTATION.md#当前版本选择的演进计划)。 |

管理写入继续使用现有主数据源、事务管理器、READ_COMMITTED、5 秒事务超时及 `ManagementAuthority.lockAndCheck(actor, expiresAt)`。首先取得既有事务咨询锁 (348345, 1)，在同一物理事务复核期限、角色、启用、待改密和认证版本；之后才读来源/主体并写入。账户变化、Key 资格写入、发布、下架及调用受理沿用同一锁序，不引入另一把生命周期锁，不跨事务持有锁。不改变现有读请求授权与在途读语义。管理 GET、来源 GET 和目录各单条主库只读查询，不占用管理锁。

首次发布：HTTP 身份、CSRF 和语法校验保持现行顺序；锁内先按来源查原快照，命中返回该快照（即使旧修订、已下架），不分配 API、不恢复状态。否则查草稿、检查修订、校验完整配置、生成原 UUID v4 与生效 V1 快照；先 INSERT 主体（当前 1，PUBLISHED），再 INSERT 原版本列，确认两个写入各影响一行，随后检查延迟引用。草稿不递增修订，不修改其内容。来源唯一键及旧 PUT 条件仍以版本存在为冻结判据。锁内失败标记回滚，既不会留下主体空壳，也不会冻结无版本来源。两个竞争发布中，后取得锁的一方重新读到原来源版本，不创建第二 API。版本构造不请求上游。

下架：锁内复核后按 API 编号读取状态投影；不存在返回原未找到，UNPUBLISHED 直接返回同形状回执。PUBLISHED 执行 `UPDATE platform_api SET status='UNPUBLISHED' WHERE api_id=? AND status='PUBLISHED' AND current_version_number=?`，预期影响一行，指针不改。若已在锁内读到存在的 PUBLISHED 却未更新一行，视为不变量或存储故障并回滚，而非伪报已下架。构造同一来源、版本、路径的预备回执。重复下架仍复核权限；读故障不能转成不存在。

事务回调结果（包括预备拒绝）在 execute 正常完成前均不对 HTTP 层确认。复用现有已证实回滚、无法开启事务及事务结束结果未知的分类；延迟约束显式检查故障在回调内处理，实际提交/回滚不可确认时不得仅凭异常类推断成功或回滚。身份拒绝沿原规则传播；事务结束未知优先于预备回执。下架/发布异常通过原 503 code 及原编号 GET 核对，禁止自动重发。原 HTTP 契约与兼容断言见[契约边界](API-HTTP-API.md#多版本演进的契约边界)。

### 基础切片验收计划

在独立实施 Issue 中先写真实 HTTP 断言，记录在 V10 实现上的实际 RED 或已有 GREEN；结构断言用于证明内部变更，不能把旧 HTTP 回归失败误当作必要 RED。验证使用 Java 21、PostgreSQL 16 Testcontainers、完整 Git 历史、真实服务端口、独立 Cookie 客户端及可计数模拟上游。现有测试入口见[测试入口](#测试入口)；基础切片新增 `LegacySessionCompatibilityTests.v10ApiIdentitySurvivesMigrationAndRestart`，并扩充既有首次发布故障断言。

| 范围 | 计划断言 / 证据 |
| --- | --- |
| L-A1、L-A2：真实 V10 升级 | 用已确认且最高迁移为 V10 的固定提交 54cbed146ed114b9935c9e78d3937742c994b6b0 构建旧 JAR（复用 LegacySessionCompatibilityTests 的 git archive 构建方式）；旧应用通过 HTTP 建立管理员、普通用户、原 Cookie、至少两个独立 Key、同名 A/B、C 仅名称草稿、D 非零修订草稿。A 为已发布可调，B 在旧应用中实际下架；A/B 保存发布前后原回执、来源、状态、目录与调用证据。保留缺省与显式 30 秒、空值、示例原文及字段顺序的区别。 |
| 升级与重启 | 旧应用完全停止，同库新 JAR 迁移。比较迁移前后草稿、版本、用户及 Key 完整行摘要，使用原 Cookie 实际验证会话；结构查询验证主体与版本一对一、B 状态、未发布 C/D 无主体、旧表不再存在且 Flyway 历史合法。使用原 Cookie 和 Key 复验 A 可见/可调、B 不可见/新调用零上游、原管理状态与历史回执等价。编辑 D 后发布仍只形成 V1；新下架后再次重启验证状态、Key 和全部历史保留。覆盖全新空库启动。 |
| 约束和迁移失败 | 在隔离测试库分别验证无主体版本、提交时缺失/跨 API 指针、非法状态、重复来源及 V2 均被拒绝；正常首次发布的双 INSERT 和原始快照均提交成功。在隔离 V10 库用测试专属 sql_drop 事件触发器使实际 V11 最后一步失败，核对旧状态、版本、草稿、用户、Key、会话及 Flyway 历史摘要和表/外键回滚；移除测试触发器再由新应用迁移。用真实 SQLSTATE 与具名外键验证约束；此故障验证不改已执行脚本、不在生产运行。 |
| L-A8、L-A11：首次发布与修订 | 两管理员并发首次发布、旧修订、无来源、缺项、冻结 PUT、已下架旧来源重放；比较真实 HTTP 状态及完整回执。分别在主体 INSERT 后、版本 INSERT 后和引用检查后注入回滚；验证主体与版本均未形成、草稿不冻结，目录与调用不可见。真实提交后丢 HTTP 回执或事务确认异常，按来源 GET 核对，禁止自动重发。 |
| D-A1–D-A9、L-A10 兼容部分 | 复用 ApiUnpublicationApiTests 的权限、重复下架、读取失败、真实 UPDATE 后回滚、提交确认异常及回执丢失。断言主体行、原版本未变；保留所有旧 HTTP 断言。测试夹具改为拦截主体 UPDATE 和当前版本 join，结构断言读取主体状态；互相引用的表在隔离测试库中一起 TRUNCATE；不得删除旧行为断言或将未触发故障测试视为通过。 |
| L-A12、L-A13 兼容部分 | ApiDraftApiTests、ApiCatalogApiTests、ApiInvocationApiTests、ApiInvocationBoundaryTests 及既有身份/Key 回归。多身份、撤权/禁用/待改密/CSRF、有效及无效 Key、目录 52 项隐藏首项的 50+1 分页、独立详情、上游/秘密白名单、原调用路径、实际版本头 V1、原错误优先级。管理操作及拒绝的上游请求数为零。 |
| 真实交错与最终 JAR | [调用交错计划](INVOCATION-IMPLEMENTATION.md#当前版本选择的演进计划)；使用现有 Gate、实际数据库 PID、pg_blocking_pids/pg_locks 核对等待，不用 sleep、请求发送顺序或最终状态代替同步证据。通过断言的原 HTTP 交互生成脱敏 REST Docs；完整执行 cd backend && ./mvnw clean verify，另以最终 JAR、独立 PostgreSQL、可计数模拟上游复验。记录命令、版本、真实结果与限制。正式前端无需因内部结构变化修改；跨端验收由各自任务决定。 |

测试注入仅位于后端测试类路径；不得改变生产校验、身份、超时或事务规则来让测试通过。旧 Cookie/Key 真实升级、全量回归与独立 JAR 检查分别记录。基础切片不勾选后续 L-A3–L-A7、L-A9 及 L-A10 中的新功能。没有新增 HTTP 形状，现有 REST Docs 契约样例继续来源于通过断言的交互。测试入口已编写；实际执行、统计及尚未验证部分见 Issue #37 和 CHANGELOG，不以测试存在代替通过。

### 后续发布的事务演进

详细方案见下方[工作草稿实施设计](#工作草稿与再次发布的实施提案)。它与[存储设计](API-DATABASE-DESIGN.md#工作来源的存储提案)共同支持[工作草稿 HTTP 契约](API-WORKING-DRAFT-HTTP-API.md)。W-Q1、W-Q2 已获用户确认；精确测试基线 `18ad9b4` 的 Backend CI #48916605169 已运行 324 项测试，14 项新 HTTP 断言 RED，原 310 项通过且 errors/skips 均为 0。实现分支已加入代码，完整运行及独立审查以 Issue #43 的当前提交为准，不将基础切片的旧回归计作新功能验收。

## 工作草稿与再次发布的实施提案

本节保留既有标题锚点，描述 Issue #43 实现分支。基准 `72381bc0706d4b38cfd13ec38f5bc030475b0418` 没有工作归属限定且调用解码只接受 1；新实现同时限定全部初始来源入口，并使 `InvocationAdmission` 接受正整数版本。管理、目录和调用继续精确关联当前指针。新增 V12、端点和可执行测试不代表已经通过完整运行验收或部署。

### 类型与职责

| 组件 | 实现职责 |
| --- | --- |
| 现有 `DraftContent`、`PublishableContent` | 分别表示原始保存值与生效快照。复制来源使用前者，发布校验后生成后者。 |
| `WorkingDraftModels`、`WorkingDraftValidation` | 详情持有 `id`、`apiId`、`baseVersionNumber`、`revision`、`state` 和原始配置；解析独立建立/保存命令及嵌套错误。EDITABLE 与 FROZEN 按活动槽及来源版本投影，不新增发布状态列。 |
| `WorkingDraftController` | 在 `platform.api.draft` 内负责新端点、请求解析、字段错误前缀和 HTTP 映射。不持有跨请求可变来源状态。 |
| `WorkingDraftService` | 负责建立、保存、再次发布、稳定来源读取与统一历史回执。以明确结果类型区分未找到、归属错误、尚未发布、字段问题、回滚与未知。 |
| `ApiDraftService` | 原来源列表、详情、编辑、PUT 和 GET/POST publication 均限定初始来源。初始创建只能写空归属，不能接收新归属字段。 |
| `DraftValidation`、`DraftSnapshots` | 新旧流程共用原始字段校验、严格 JSON 解析与不可变版本解码。保留两种命令不同的身份和幂等边界，不增加通用命令框架。 |
| `ApiCatalogService`、`InvocationAdmission` | 继续使用各自投影与精确当前版本 join。调用解码接受合法正整数，受理后持有不可变版本，不再查询草稿或当前指针。 |

新控制器已加入 `ManagementFailureHandler.assignableTypes`，保留锁等待期间权限失效的原 `401` 与 code。`SecurityConfig.resolveCsrfTokenValue` 为新 POST、PUT 限定 CSRF 请求头，缺失头时不通过表单参数查找令牌。原 Key、下架和身份路径的规则保持不变。

### 事务与读取

管理写入复用主数据源、READ_COMMITTED、5 秒事务上限及 `ManagementAuthority.lockAndCheck`。继续使用 `(348345, 1)` 管理锁，与账号资格、Key、下架和调用受理一致。新写事务分别具名为 `api-working-draft-create`、`api-working-draft-update`、`api-working-draft-publish`，便于故障夹具准确选择。

建立操作按 HTTP 契约的[竞争顺序](API-WORKING-DRAFT-HTTP-API.md#创建竞争与重复请求)读取 API、原请求编号和活动槽。真正建立时，从当前版本指向的冻结来源复制原始配置列。核对来源修订与版本来源修订一致，保留字段序列与 JSON 示例字符串，不从生效超时反推输入。来源、永久归属和槽同事务插入，各写入须影响一行。事务确认后返回 201 或既有来源的 200，不通过提交后另一次读取构造命令回执。

保存只更新原始配置与修订。条件同时包含来源 ID、owner、原修订、匹配活动槽及不存在来源版本。预先核对通过后，实际更新不为一行应回滚，不把它补成成功。冻结来源、下架状态及基线的对外处理只以[HTTP 顺序](API-WORKING-DRAFT-HTTP-API.md#保存与发布顺序)为准。

新发布按同一事务执行以下写入。

1. 检查版本上限后计算当前版本加一，插入完整快照及来源修订。
2. 按 API 编号、原当前版本和 `PUBLISHED` 条件更新当前引用。
3. 按 API 和来源编号删除匹配活动槽，保留来源行和永久基准。
4. 三次写入各核对一行，显式检查当前引用的延迟外键。事务正常结束后返回版本回执。

任何已确认失败回滚全部写入，原工作来源继续可编辑，线上版本不变。事务结束未知优先于预备结果。历史重放只依赖来源唯一版本，复核权限和归属后返回该原版本，不取当前指针。命中历史版本时仍须确认该来源未错误占据活动槽；另一个新的活动来源不影响历史重放。

管理、工作来源及历史回执读取使用主库只读事务，不取得管理锁。来源详情的归属、修订、配置、活动位置和发布存在性从同一 SQL 快照构造。统一历史读取对初始来源按其版本归属判断，对工作来源按永久 owner 判断，再区分无来源与尚无版本。损坏关系或解码失败单独报故障，不伪报缺失，也不自动修复。

下架与发布仍按管理锁顺序决定结果。受理先结束的调用继续使用旧配置，发布不等待其网络请求。发布先提交的下一次受理选择新版本。目录每次读取只投影一个当前版本，不承诺多个 HTTP 请求之间的固定快照。启用配置只参与尚无历史结果的新发布，不参与当前版本的读取或受理选择。

### 可执行验收设计

下表是完整断言范围，不是通过记录。对外方案已确认，新增真实 HTTP 断言的实际 RED 已在精确基线运行后记录。测试使用 Java 21、PostgreSQL 16 Testcontainers、独立 Cookie 客户端与可计数模拟上游。普通准备数据通过 HTTP 建立，结构查询用于补充证明约束和原子性。

| 需求 | 正常、失败与交错断言 |
| --- | --- |
| L-A1、L-A2 | 构建固定 V11 基准的真实旧 JAR，建立仅名称与非零修订草稿、同名已发布 A 和已下架 B、原 Cookie 及两个 Key。完全停止旧进程，同库升级、重启后比较旧字段、回执、路径及状态，并实际使用原 Cookie 和 Key。通过原入口补齐旧初始草稿后首次发布及重复回放，仍只形成一个新 API 和 V1。随后通过新 HTTP 为 A 发布 V2，再重启验证历史和下架事实。保留现有 V10 升级证据。 |
| L-A3 | 两管理员以不同 ID、相同基准并发建立，用数据库 PID 和锁等待证明顺序。得到一份 201、一份 200、同一实际来源和 Location。另测同 ID 重放、冻结后重放、ID 占用、过时基准，以及竞争期间先发布后旧基准请求的拒绝。GET 不创建。 |
| L-A4 | 两份 revision 0 保存只有一份成功为 1，另一份冲突，内容不混合。相同内容 PUT 仍加一。保留缺项、空数组、空行、false 与示例原文；缺省超时与显式 30 分别核对。 |
| L-A5 | 工作来源修改名称、输入、上游和超时后，目录与实际调用仍为 V1。完整性失败返回 422，线上版本和当前引用不变。所有管理读写上游零请求。 |
| L-A6 | 发布 V2 后 API、路径和目录条目数不变，当前文档与调用切换。旧初始回执仍为 V1，统一来源读取分别返回 V1 和 V2，V2 原始来源冻结。 |
| L-A7、L-A8 | 同内容新来源形成下一版本；同来源并发发布只增加一个版本。当前已到 V3、下架或关闭开关后，旧来源合法重放仍返回原 V2。未发布旧修订冲突，非法正文及错误归属仍先拒绝。 |
| L-A9 | 分别证明发布先与受理先的锁顺序。暂停已受理 V1 的真实上游响应，发布 V2 后新调用命中新目标，头为 2；释放旧调用仍命中旧目标，头为 1。发布不等待旧网络响应。 |
| L-A10 | 下架先提交时新发布拒绝且无新版本；发布先完成则下架新的当前版本。下架后建立、保存和读取仍成功，目录与调用继续隐藏，历史重放不恢复。 |
| L-A11 | 在来源 INSERT、槽 INSERT、新版本 INSERT、指针 UPDATE、槽 DELETE 和引用检查后分别注入故障，证明实际写入曾发生且整体回滚。真实提交后丢确认或断开客户端，再按原来源读取。提交前 404、读取故障和无效成功回执不能导致自动重发。 |
| L-A12 | 对每个新入口覆盖匿名、USER、过期、撤权、禁用、待改密与 CSRF。锁等待期间失权返回原身份错误而非 500。跨 API 混用来源不能读写或得到历史结果。旧入口对活动及冻结工作来源均拒绝，不误建新 API。 |
| L-A13 | 一个 API 多版本仍只有一个目录条目，详情字段来自同一版本。保留 50+1 分页、下架、原始示例、字段顺序、目录白名单与版本头。坏数据及读取异常失败，不回退到 V1 或最大历史版本。 |

组合错误必须有明确断言。例如已冻结来源的合法旧修订成功；已冻结来源的非法正文拒绝；下架且旧修订的新发布先拒绝状态；冻结来源的 PUT 先拒绝冻结；错误归属即使有历史结果也拒绝。修订上限禁止保存但允许合法发布，版本上限禁止新增但不妨碍历史重放。数值上限使用明确标记的隔离数据库夹具，不假称已构造完整数十亿版本历史。

新增安全断言覆盖仅在正文或查询中的 CSRF 令牌、缺头的表单请求、有效头下错误媒体类型、GET 非空正文、查询串、重复 JSON 成员和不匹配的成功编号。HTTP 断言同时核对适用的状态、code、message、errors、Content-Type、Cache-Control、X-Request-ID 和 Location。后端自用客户端只读核对未知结果，其通过不代表正式前端已验收。

### 迁移、夹具与最终产物

现有测试有三个需要随模型变化同步调整的前提，不能删除相应行为断言。

- `LegacySessionCompatibilityTests.verifyIdentityConstraints` 已将旧版禁止 V2 的断言改为拒绝非正版本，保留其余身份约束；`ApiWorkingDraftPackagedIT` 验证合法 V2、来源唯一、owner、活动槽和当前引用。真实旧 JAR 继续验证原 V1 行为。
- 旧数据指纹使用 `row_to_json` 全行。新增来源列后，对新旧库比较显式的旧列投影，并另断言旧来源新增两列均为空、活动表为空。不得通过丢弃其他旧字段规避数据保留检查。
- `ApiDraftApiTests`、`ApiCatalogApiTests`、`ApiUnpublicationApiTests` 的显式 TRUNCATE 集合须包含新增引用表。故障夹具须识别新事务名和实际 SQL，记录注入点确实触发；未触发故障不算通过。

新迁移在真实旧 V11 库执行，并在实际 DDL 的末端设置受控测试故障，验证结构、旧数据及 Flyway 历史整体回滚；撤销故障后重新迁移。保持 V1 至 V11 文件逐字节一致。现有测试在测试 JVM 启动新应用的升级证据，与最终 JAR 的独立进程验证分别记录。

默认关闭与显式开启新发布开关分别验证。关闭且没有 V2 时保留原严格客户端场景；已有 V2 后关闭仍正确读取和调用 V2。最低兼容客户端须由对应独立任务给出，后端不能通过修改正式前端测试宣布兼容。

完整执行 `cd backend && ./mvnw clean verify`，Surefire 中的 `ApiWorkingDraftApiTests` 和 `ApiWorkingDraftDisabledApiTests` 从已断言安全交互生成脱敏 REST Docs，随后打包。Failsafe 在 package 后执行 `ApiWorkingDraftPackagedIT`，以独立 PostgreSQL、固定 V11 旧 JAR 和本次实际 `target/identity-0.1.0.jar` 验证迁移、开关环境映射、发布切换、历史读取、下架、重启和实际服务的 `/docs/`。旧 `LegacySessionCompatibilityTests` 的历史升级回归仍独立保留。所有故障夹具留在测试类路径，生产 JAR 不包含故障入口。命令、环境、提交、实际结果和未验证部分记录在本端 Issue，完整交付与生产部署分别判断。

## 管理员归档

V13 和归档后端已实现，本地验收通过，待评审合并，尚未部署。归档只改变主体状态，保留工作来源、发布回执及原调用地址。

依据 [A-Q1、A-Q2](API-DOMAIN-MODEL.md#归档规则) 和 [A1 至 A8](PRODUCT-SCOPE.md#api-归档)。[状态转换与错误](API-HTTP-API.md#api-归档契约)、[只读来源](API-WORKING-DRAFT-HTTP-API.md#归档后的工作来源)和 [V13 数据约束](API-DATABASE-DESIGN.md#v13-归档设计)分别由对应文档维护。

2026-12-13 的最终 `clean verify` 通过 423 条测试及两条实际 JAR 升级重启测试，无失败、错误或跳过。Surefire 仍报告测试 JVM 在 `System.exit(0)` 后退出超时，Maven 最终为 `BUILD SUCCESS`。首轮构建的一条旧会话兼容性测试收到非项目格式的认证错误；清除代理环境变量后完整重跑通过。最终产物和迁移证据见下表，构建摘要见英文 CHANGELOG。

| 测试类与方法 | 已验证行为 |
| --- | --- |
| `ApiWorkingDraftApiTests.archiveRejectsOnlineMissingMalformedAndUnauthorizedRequests` | 在线、未知或初始草稿编号、请求格式、匿名、普通用户及非请求头 CSRF 被拒绝，原状态保留。 |
| `ApiWorkingDraftApiTests.archivedSourcesReplayTheirOwnDetailsAndPublicationReceipts` | V1/V2 回执和冻结来源重放、只读来源建立重放，禁止新来源、保存、新发布和再次下架，核对错误优先级。 |
| `ApiWorkingDraftDisabledApiTests` | 关闭再次发布后仍可归档，归档拒绝先于开关和旧修订。 |
| `ApiUnpublicationApiTests.concurrentAndRepeatedArchivesShareOneUpdate` | 两名管理员并发成功，顺序重放成功，三个请求只执行一次真实状态 UPDATE。 |
| `ApiWorkingDraftConcurrencyApiTests` 的归档用例 | 由 PostgreSQL 锁等待证明建立、保存、下架与归档的两种先后；保存内容与原版本保留；等待期间撤权后拒绝归档。 |
| `ApiUnpublicationApiTests` 的归档故障及受限身份用例 | 真实更新后回滚、提交后丢失确认、提交后断开 HTTP、管理读取故障均按契约返回并独立读取核对；撤权、禁用和待改密身份被拒绝。 |
| `ApiUnpublicationApiTests` 的目录和调用用例 | 归档目标不出现在普通目录、完整分页编号序列或详情中；原 Key 调用被平台拒绝且不增加目标上游请求，同一 Key 仍可调用同名在线 API。 |
| `ApiUnpublicationApiTests.unpublishCompletesWhileAnAdmittedUpstreamResponseIsPaused` | 暂停 V2 上游响应，下架与归档均在放行前完成；原请求保留上游状态码、JSON、版本头和路径，上游只收到一次请求。 |
| `ApiArchivePackagedIT.archiveAfterV12UpgradeSurvivesRestart` | 从 `2a46ced` 构建 V12 JAR，经 HTTP 建立账号、Key、V1/V2 和未发布修订。停旧后同库迁移，首次 V13 HTTP 请求前核对原业务行、Flyway 历史和 V1 至 V12 迁移原文。归档及重启后核对只读草稿、原回执、目录隐藏、调用拒绝和在线对照，发布开关保持关闭。 |

同步远程主分支后的后端提交 `dd142c6` 再次通过上述完整构建。实际被测 JAR 的 SHA-256 为 `35af5355c07d8f755179088ddfe0744e06081143baf1ea96663f228d19328ca5`。本地 `backend/target/archive-package-fixture/verification.txt` 记录基线和产物摘要，`working-draft-package-fixture` 保留原 V11 升级验收。后续交付状态更新仅修改 Markdown，不改变被测后端。Issue #5 保持打开，待评审合并。

### 组件职责

| 组件 | 归档职责 |
| --- | --- |
| `SecurityConfig` | `/api/admin/**` 沿用管理员授权。将归档 POST 纳入与下架相同的仅请求头 CSRF 规则，避免解析表单消耗正文。 |
| `ApiDraftController` | 增加 `archive`，复用 `validStateRequest`、身份与过期时间、错误响应及 `logApiState`。按命令映射错误，日志只含原有安全字段。下架增加已归档拒绝。 |
| `DraftModels`、`ApiDraftService` | `ApiStatus` 增加 `ARCHIVED`，复用 `AdminApiState`。`findApiStateInTransaction` 直接投影 `a.status` 并严格解析枚举，移除二值推断。无法识别的状态作为读取故障。 |
| `ApiDraftService` | `archive` 与 `unpublish` 共享私有状态变更流程，以两个明确命令区分合法转换。将原 `UnpublishResult` 改为两个命令共用的 `LifecycleResult`，成功携带 `AdminApiState`，失败区分不存在、须先下架、已归档、确认失败和结果未知。保留原 `api-unpublish` 事务名及错误码。 |
| `WorkingDraftModels`、`WorkingDraftService` | `SourceState` 增加 `READ_ONLY`。`detail` 对已发布来源继续调用 `frozen`。将 `editable` 的数据校验职责命名为 `unpublishedSource`，验证通过后再由主体状态决定可写性。`active` 允许只读来源，仍拒绝占槽的已发布来源。指定读取和历史查询沿用同一份快照。 |
| `WorkingDraftController` | 将建立、保存、新发布的归档拒绝映射为 `409 API_ARCHIVED`。保留已有来源重放及归属错误的处理。 |

`WorkingDraftService.create` 在原编号重放与编号冲突之后、检查新基准和共享槽之前拒绝归档。`save` 在校验来源和排除已发布来源后、比较修订前拒绝只读。`publish` 先核实历史回执，再校验未发布来源，随后先判归档再判下架、开关和修订。所有写入口都依赖锁内的主体状态，不能信任客户端上次读到的 `state`。`ApiCatalogService` 和 `InvocationAdmission` 已按已发布状态筛选，只需回归验证。

### 归档事务

沿用主数据源、`READ_COMMITTED`、5 秒超时和事务级管理锁 `(348345, 1)`。归档事务命名 `api-archive`。等待者获得锁后复核身份，再以新语句读取当前版本和状态。读取管理状态、工作来源和历史回执仍用各自的单语句快照，不持管理锁。

```mermaid
sequenceDiagram
    participant A as 管理员
    participant C as ApiDraftController
    participant S as ApiDraftService
    participant M as ManagementAuthority
    participant DB as PostgreSQL
    A->>C: POST archive（通过身份和 CSRF 检查）
    C->>S: 校验空请求并传入管理员、期限和 API 编号
    S->>M: 开始事务后调用 lockAndCheck
    M->>DB: 取得管理锁并复核账号和权限
    alt 复核失败
        M-->>S: 沿用身份错误，结束事务
        S-->>C: 拒绝，不执行状态写入
    else 复核通过
        S->>DB: 联查主体和当前版本
        alt 已下架
            S->>DB: 条件更新为 ARCHIVED，核对一行
        else 已归档
            S->>S: 保留当前结果，不写入
        else 在线或不存在
            S->>S: 准备冲突或未找到结果
        end
        S->>DB: 结束事务并释放管理锁
        S-->>C: 确认提交后返回结果，事务故障单独分类
    end
    C-->>A: 管理状态或错误
```

锁内数据库故障标记回滚。仅在无法开启事务或已确认回滚时返回确定失败。提交或回滚结果不明时返回未知，不能把预先构造的成功结果发出。权限异常保持原有身份响应。状态写入不访问上游。

### 并发顺序

```mermaid
sequenceDiagram
    participant U as 调用者
    participant I as 调用服务
    participant T as 管理事务
    participant W as 草稿管理员
    participant A as 归档管理员
    participant P as 模拟上游
    U->>I: 使用有效 Key 调用
    I->>T: 完成受理检查并绑定 V2
    T-->>I: 受理提交，释放管理锁
    I->>P: 按 V2 请求，暂停响应
    A->>T: 下架并提交
    alt 保存先取得管理锁
        W->>T: 保存修订并提交
        A->>T: 归档，保留新修订
    else 归档先取得管理锁
        A->>T: 归档并提交
        W->>T: 重新读取状态后拒绝保存
    end
    U->>I: 再次调用
    I-->>U: 404，不请求上游
    P-->>I: 释放原响应
    I-->>U: 原结果和 V2 版本头
```

建立来源与保存遵守同一先后规则。在线时归档先取得锁则拒绝，之后的下架只会得到已下架状态。下架先提交则归档可以成功。归档后晚到的下架不能覆盖归档状态。发布先完成再下架时，保留的是下架时的最后版本。

### 验收数据与顺序

复用 `WorkingDraftHttpTestSupport`、下架测试的独立管理员会话和计数上游。准备两名管理员、普通用户及有效 Key。通过 HTTP 建立同名但编号不同的 API，保留一个在线对照。目标分别覆盖仅 V1 无草稿、V2 带未发布修订的场景。另备未首次发布草稿。仅在隔离测试中显式开启再次发布以建立 V2，关闭后仍须能归档。

| 先后 | 验收项 | 可复验的断言 |
| --- | --- | --- |
| 1 | A1、A6 | 首条真实 HTTP 契约先在 V12 验证缺少归档行为。下架、保存草稿、归档，另一管理员独立 GET 核对状态及两种来源读取。比较原字段、修订、版本数和回执，确认无新版本。 |
| 2 | A2、A3、A7 | 覆盖状态表、错误编号、非空正文、无效 CSRF、受限身份、等待期间被撤权。两名管理员并发归档，验证两次成功且只一次 UPDATE。重放建立和发布，核对只读详情及原回执。 |
| 3 | A4、A5 | 验证列表分页、旧详情、原 Key 新调用拒绝和同名对照可用。用上游接收信号与放行闩锁证明原调用未结束时下架和归档均已返回。分开计数，原请求只到达一次。 |
| 4 | A6、A7 | 复用管理锁同步点，观察另一个事务确实等待后再放行。分别交换归档与建立、保存、下架的先后，断言双方响应和最终内容，不依赖睡眠。 |
| 5 | A8 | 扩展 `ApiUnpublicationTestFaults`，按事务名隔离故障。分别在更新后回滚、实际提交后丢失确认、丢失 HTTP 回执和管理读取故障时验证错误及独立读取结果。 |
| 6 | A1 至 A8 回归 | `cd backend && ./mvnw clean verify`。保留 V11 升级回归，另用 `2a46ced` 构建的 V12 JAR 写入样本，同库升级最终 JAR 并重启。核对只读草稿、历史回执、原 Key、目录和拒绝结果。并发和受控故障仅在测试环境注入。 |

首条契约 `ApiWorkingDraftApiTests.archivingUnpublishedApiPreservesReadOnlyDraftAndOriginalPublication` 生成归档成功和只读来源的脱敏 REST Docs。重复归档、在线归档拒绝及归档后下架拒绝示例由本轮 HTTP 断言生成。打包后须核对最终 JAR 中的 `/docs/`。
