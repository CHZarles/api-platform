<a id="api-草稿的实施设计"></a>

# API 草稿与发布实施设计

本页说明草稿创建、查阅、修改和首次发布的组件职责、调用顺序与测试入口。业务规则见[领域模型](API-DOMAIN-MODEL.md)，字段及恢复见 [HTTP 契约](API-HTTP-API.md)，数据字典与提交边界见[数据库设计](API-DATABASE-DESIGN.md)。操作步骤见[使用指南](USER-GUIDE.md)。

<a id="记录与编号选择"></a>
## 数据与编号

`api_draft` 保存一份完整草稿，字段定义编码为有序 JSON 文本，两个示例保留源文本。内部修订控制整体修改。`api_config_version` 保存首次发布的不可变快照，来源唯一约束保证同一来源只有一个首次版本。当前没有 API 主表或生效版本指针。

浏览器用 `crypto.randomUUID()` 分配创建编号。发送前先保留该编号的核对地址，回执丢失后可直接读取，不需要另存操作号，也不依赖名称定位。服务端只插入该编号，不使用 JPA `merge` 覆盖已有记录。

## 组件接线

[IdentityApplication](../../backend/src/main/java/platform/identity/IdentityApplication.java) 扫描 `platform.identity` 和 `platform.api.draft` 的组件及实体。草稿服务使用 `EntityManager` 和 `JdbcTemplate`，共用主数据源与事务管理器。

| 组件 | 职责 |
| --- | --- |
| [ApiDraftController](../../backend/src/main/java/platform/api/draft/ApiDraftController.java) | `create`、`list`、`detail`、`editable`、`update`、`publish`、`publication` 对应管理端点。检查路径、媒体类型、字节上限和严格 JSON，将服务结果映射为 HTTP 响应。 |
| [DraftValidation](../../backend/src/main/java/platform/api/draft/DraftValidation.java) | `validateCreate`、`validateUpdate`、`validatePublish` 解析命令。创建与修改共享 `validateContent`；`forPublication` 检查已保存内容并构造生效配置。示例只按 JSON 词法验证，保留大数、顺序和空白。 |
| [DraftModels](../../backend/src/main/java/platform/api/draft/DraftModels.java) | `DraftContent` 由创建、修改命令组合。`EditableDraftDetail` 在原详情外携带修订；`PublishedVersion` 携带来源与完整 `PublishableContent`，复制字段列表以保护快照。 |
| [ApiDraftService](../../backend/src/main/java/platform/api/draft/ApiDraftService.java) 与 [ApiDraft](../../backend/src/main/java/platform/api/draft/ApiDraft.java) | 服务管理创建、整体修改、发布和主库读取。实体映射草稿，修订由条件 UPDATE 管理。写回执在事务内用本次目标值构造，提交确认后返回，不另开查询拼接回执。 |
| [ManagementAuthority](../../backend/src/main/java/platform/identity/user/ManagementAuthority.java) | 管理写事务取得共享锁后复核期限、账号、角色、待改密状态和认证版本。`ManagementFailureHandler` 复用身份拒绝映射。 |
| [SecurityConfig](../../backend/src/main/java/platform/identity/config/SecurityConfig.java) 与错误处理器 | 沿用 `/api/admin/**` 会话与 CSRF 过滤器。`ErrorResponses` 提供请求编号和错误结构，`ApiAccessDeniedHandler` 提供草稿管理拒绝文案。 |
| [apiDrafts.ts](../../frontend/src/apiDrafts.ts) | 封装全部草稿请求并验证回执。修改回执须匹配提交配置且修订恰好加 1；发布回执须匹配来源，但已有版本的来源修订可以不同于本次请求。示例不转为 JavaScript 数值后再序列化。 |
| [ApiDraftManagement](../../frontend/src/ApiDraftManagement.tsx) | 管理列表、表单、来源与发布状态、冲突对照及结果核对。新建与编辑共用控件和序列化，输入只存组件内存。 |
| [App](../../frontend/src/App.tsx) 与 [auth.ts](../../frontend/src/auth.ts) | App 恢复身份后挂载管理员页面，独立加载 CSRF。`apiRequest` 保留实际 HTTP 状态，`AuthError` 供发布流程匹配状态与错误码。身份及令牌恢复绑定当前身份代次。 |

服务只依赖本地数据库，没有 HTTP 客户端、DNS 解析或上游后台任务。日志与错误省略配置正文、示例、Cookie 和令牌，沿用 [ADR-0017](adr/0017-structured-logging-errors.md) 与 [ADR-0020](adr/0020-configuration-secrets.md)。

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

`publish` 在管理锁内先查已有版本，未命中才读取草稿、比较修订并调用 `forPublication`。通过后插入快照，使用同一组值构造 `PublishedVersion`。`findPublication` 用一次主库 LEFT JOIN 区分来源不存在、尚未见版本和已提交版本，只解码版本列，不重算默认值。写入次序与冻结保护见[发布事务](API-DATABASE-DESIGN.md#事务与可见性)。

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
            API->>DB: 插入唯一版本快照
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

<a id="验收入口"></a>
<a id="验收数据与测试入口"></a>
<a id="验收数据与测试入口-1"></a>
## 测试入口

运行环境和命令见[开发指南](DEVELOPMENT.md)，实际执行结果由原 Issue 和[开发日志](../../CHANGELOG.md)记录。

| 入口 | 断言范围 |
| --- | --- |
| [ApiDraftApiTests](../../backend/src/test/java/platform/identity/ApiDraftApiTests.java) | 随机端口 HTTP、独立 Cookie、PostgreSQL Testcontainers 和受控时钟。覆盖创建、修改、首次发布的字段、持久化、权限、并发、事务结果、读取故障及上游零请求。 |
| [DraftValidationTests](../../backend/src/test/java/platform/api/draft/DraftValidationTests.java) | 直接构造保存入口不允许的配置，验证发布校验及快照列表复制。 |
| [apiDrafts.test.tsx](../../frontend/src/apiDrafts.test.tsx) | 传输字段、成功状态、修订、回执配置、默认超时标记与已有版本来源修订。 |
| [ApiDraftManagement.test.tsx](../../frontend/src/ApiDraftManagement.test.tsx) | 组件模拟请求。覆盖字段编辑、CSRF 手动恢复、未知结果只读核对、修订冲突、身份与旧回调隔离、发布成组加载及异常状态码组合。 |
| [api-drafts.spec.ts](../../frontend/e2e/api-drafts.spec.ts) | Playwright 连接真实前后端和独立 PostgreSQL。覆盖创建、修改、冲突、补齐后发布、冻结、丢失真实成功回执、刷新、CSRF 与撤权恢复。浏览器拦截响应的场景不等同于后端提交故障。 |
| [LegacySessionCompatibilityTests](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) | 冻结旧应用签发 Cookie 并写入测试数据后升级；验证旧 Cookie、旧草稿原文与修订，以及旧客户端依赖的 HTTP 响应格式，不运行旧浏览器页面。 |

[AccountStatusTestFaults](../../backend/src/test/java/platform/identity/AccountStatusTestFaults.java) 识别三个草稿管理事务，在锁前、写入后与提交边界注入故障或暂停，用于验证回滚、未知提交、失权交错及在途读取。[ApiDraftTestFaults](../../backend/src/test/java/platform/identity/ApiDraftTestFaults.java) 注入草稿 JPA SQL 故障。夹具只位于测试代码，不进入生产 JAR。

[AuthDocumentation](../../backend/src/test/java/platform/identity/AuthDocumentation.java) 从已断言的同一次 HTTP 交互生成请求与响应片段，生成前脱敏 Cookie、CSRF 和会话值。[AsciiDoc 首页](../../backend/src/docs/asciidoc/index.adoc)引用创建、修改、发布及失败示例，[Maven 构建](../../backend/pom.xml)清理旧片段并在测试后编译 HTML，缺少引用时失败。[ADR-0021](adr/0021-test-generated-api-docs.md)
