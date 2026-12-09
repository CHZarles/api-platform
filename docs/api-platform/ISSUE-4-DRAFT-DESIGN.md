# API 草稿的实施设计

本页记录首次保存、查阅与修改未发布草稿的实现。实施起点是正常管理员已能登录，停止点是保存后刷新能按原编号重新查阅。发布和调用闭环仍待实施。产品基线及验收编号见[草稿需求分析](PRODUCT_SCOPE.md#保存和重新查阅草稿的需求分析)和 [Issue #4](https://github.com/CHZarles/api-platform/issues/4)。

首次创建的接线与恢复见下文，修改特有的修订、事务和页面恢复见[未发布草稿修改](#未发布草稿修改)。实际执行及交付状态由开发日志和 Issue 持有。

[首次发布](#首次发布)以已交付的草稿修改能力为前提。网页通过后端接口按来源编号发布与读取。

## 记录与编号选择

| 比较项 | 备选 | 本步采用 |
| --- | --- | --- |
| 一份草稿存什么 | API 主记录、配置版本和字段子表分别写入，需要指定当前版本和处理多行关联。 | 一条草稿记录保存标量、有序字段描述和两个示例。当前只整体创建、整体读详情，列表只读编号和名称。以后发布另行设计版本快照。[领域模型](API-DOMAIN-MODEL.md) · [数据库设计](API-DATABASE-DESIGN.md) |
| 回执丢失后如何定位 | 服务端生成编号时，客户端还须预留操作号，服务端另存操作号与记录编号的对应关系。仅凭同名列表无法还原本次请求。 | 浏览器生成 UUID v4，同时作为提交编号和草稿主键。一次请求只插入，按同一编号 GET 即可核对。数据库无需另建请求表。[创建与查询](API-HTTP-API.md#首次创建与查阅) |

字段描述只在详情整体读取，文本编码足以保留行序与可空字段。示例要求完整呈现，使用验证过的 JSON 源文本能保留大整数和排版，也能区分未填和显式 `null`。输入定义供后续检查使用，示例只供查阅。保存二者不需要 JSON Schema 引擎。

## 组件接线

后端组件位于 `platform.api.draft` 包。[IdentityApplication](../../backend/src/main/java/platform/identity/IdentityApplication.java) 显式把 `platform.identity`、`platform.api.draft` 纳入组件和实体扫描（Spring Boot 4 的 `org.springframework.boot.persistence.autoconfigure.EntityScan`）。草稿服务直接使用 `EntityManager`，无需增加 Repository 扫描。

| 位置 | 接口和责任 |
| --- | --- |
| `ApiDraftController` | 三个处理函数 `create(request, actor)`、`list(request)`、`detail(request, id)`。创建解析严格 JSON 并收集字段问题，生成 `CreateDraft`。从请求属性取 `expiresAt`。将服务结果、身份异常和读失败映射到[HTTP 契约](API-HTTP-API.md)。 |
| `ApiDraftService`、实体 `ApiDraft` | `create(SessionPrincipal actor, Instant expiresAt, CreateDraft draft)` 返回已提交的 `DraftDetail` 或确定失败类别。`list(UUID after)` 返回 `DraftPage`，`find(UUID id)` 返回可空详情。实体存储和列表投影见[数据库设计](API-DATABASE-DESIGN.md)。三条路径都只依赖本地数据库，没有 HTTP 客户端。 |
| [DraftModels](../../backend/src/main/java/platform/api/draft/DraftModels.java) 中的 `CreateDraft`、`InputField` | 创建命令含 UUID、名称与[配置成员](API-HTTP-API.md#创建字段)。已解析的可空整数、枚举和布尔值保留缺项。可空有序 `List<InputField>` 与示例源文本分开。`DraftDetail` 映射已存字段，`DraftPage` 仅返回列表投影与游标。 |
| [DraftValidation](../../backend/src/main/java/platform/api/draft/DraftValidation.java) | 专用严格 JSON 解析器检查重复成员、容器深度和字段格式。示例按词法验证后保留源文，字段错误只定位已定义字段或所属对象。 |
| 现有管理权限 | [ManagementAuthority](../../backend/src/main/java/platform/identity/user/ManagementAuthority.java) 只公开类和 `lockAndCheck` 供注入与调用。构造器由 Spring 调用，其余锁方法和 `Rejected` 留在原包。公有 `ApiDraftController` 已加入 [ManagementFailureHandler](../../backend/src/main/java/platform/identity/user/AccountStatusController.java) 的 `assignableTypes`，由原处理器映射异常。 |
| 现有身份和错误响应 | [SecurityConfig](../../backend/src/main/java/platform/identity/config/SecurityConfig.java) 已覆盖新路径。复用 [ErrorResponses](../../backend/src/main/java/platform/identity/auth/web/ErrorResponses.java) 和请求编号。为新路径在 [ApiAccessDeniedHandler](../../backend/src/main/java/platform/identity/auth/web/ApiAccessDeniedHandler.java) 返回描述管理草稿的 `ADMIN_REQUIRED` 文案。保留原账号路径文案和 CSRF 优先级。 |
| 事务和诊断 | 参照[开户](../../backend/src/main/java/platform/identity/user/AccountCreationService.java)的提交确认和唯一约束识别、[状态服务](../../backend/src/main/java/platform/identity/user/AccountStatusService.java)的事务分类。日志用路由模板、请求编号、操作者及草稿 ID、耗时、状态和错误类别，略去配置正文及内部异常消息。 |
| `frontend/src/apiDrafts.ts` | 提供 `createDraft(payload, csrf)`、`listDrafts(after?)`、`getDraft(id)`。在 [auth.ts](../../frontend/src/auth.ts) 导出现有同源 `apiRequest`，把传输错误的 `field` 从身份表单字段联合改为 `string`。各表单只映射自己认识的字段路径。保留 `AuthError` 及已有身份调用方。创建客户端检查回执的 `201`、编号及详情形状，保留状态信息所需的可选预期状态参数，其余调用方沿用原语义。 |
| `ApiDraftManagement` 与 [App](../../frontend/src/App.tsx) | App 先 `restoreIdentity`，控制台仅为正常管理员显示草稿入口。草稿组件负责列表、新建表单、只读详情和按编号核对。由 App 提供 `recoverSession`、身份重读、`loadToken(true,true)`、`clearManagementNotice` 和 CSRF 值。只读不依赖令牌就绪。 |

`App.restoreIdentity` 将身份确认与令牌加载分开。身份确认后即允许只读页面挂载，令牌独立加载，只门控需要 CSRF 的写操作。令牌挂起或获取失败不能阻止列表、详情或结果核对读取；身份读取失败时不挂载草稿页。令牌异步回调遵守下文的身份代次约束。

超时编辑值保留为原始字符串。构造创建请求前，非空值须符合十进制整数语法，转换后须为 1 至 120 的整数；过长数字、越界、小数或指数写法均定位到字段并保留原输入，不发送 POST。空值仍省略该成员，有效值仍按 JSON 数字传输。

## 页面与结果核对

使用同一网页入口，`/#/drafts` 为列表，`/#/drafts/new` 为新建，`/#/drafts/{id}` 为只读详情，`/#/drafts/check/{id}` 为结果核对。片段只含操作和 UUID。列表以名称和完整 ID 区分同名项，每项链接其详情。详情展示所有已填项、完整编号和“草稿”，空项显示“未填写”。示例按纯文本展示。列表只有成功读到空页且为第一页时才显示“暂无草稿”。

管理员界面挂载时解析 `location.hash`。普通链接、浏览器前进和返回由 `hashchange` 重新解析，卸载时移除监听。保存过程使用的 `replaceState` 不会触发此事件，故处理回执的代码同时设置页内视图。提交期间继续显示等待中的原表单；若此时刷新，页面按地址恢复为核对页。新建编号保存在当前表单内存，确认未写入后手动重提沿用它。刷新已退回的新建页会丢弃未保存输入并生成新编号。

```mermaid
sequenceDiagram
    actor Admin as 管理员
    participant Page as 草稿页
    participant API as 管理接口
    participant DB as PostgreSQL
    Admin->>Page: 主动保存
    Page->>Page: 固定本次 UUID，先写核对地址
    Page->>API: POST 配置和 UUID
    API->>DB: 在事务锁内复核权限并插入
    alt 已确认提交并收到有效回执
        DB-->>API: 提交确认
        API-->>Page: 201 和草稿详情
        Page-->>Admin: 打开同一编号的详情
    else 提交或响应结果未知
        Page-->>Admin: 保留编号，提示核对
        Page->>API: GET 同一编号
        API-->>Page: 当前记录、暂未查到或读取失败
    end
    Admin->>Page: 刷新详情或核对页
    Page->>API: 恢复身份后重新 GET 同一编号
```

| 触发 | 页面行为 |
| --- | --- |
| 进入新建页、主动保存 | 新建草稿使用 `crypto.randomUUID()`。编辑内容仅在组件内存中。发送前以 `history.replaceState` 将地址改为核对地址，保留当前表单与提交中的状态。同步标记正在提交以挡住双击。此次地址替换不触发核对 GET，整页刷新或收到未知结果才进入核对。 |
| 确认创建成功 | 将当前地址替换为详情地址，使用已确认回执显示已保存的配置。重新打开、刷新或从列表进入时均重新请求详情，不从草稿表单或浏览器缓存还原。 |
| 格式、有据可查的未保存 | 恢复新建地址和同一编号，保留表单及可定位的错误。修正后可手动保存。CSRF 失效也保留输入，等待获取令牌，再由管理员手动提交。下次保存通过本地校验并保留核对地址后，由 App 清除上次令牌恢复的全局提示，再发送 POST；新结果只显示当前详情或核对状态。恢复令牌失败只提供获取令牌的重试。 |
| 结果未知、编号冲突 | 保留核对地址。提示“暂时无法确认此次保存”或“编号已存在，本次未新建”。停用本表单的保存。只按该编号 GET 一次，失败后由用户手动重读。命中只报告“已查到此编号的草稿”，展示实际保存的详情。冲突不报告本次创建成功。核对时若内存里还有本次输入，可供管理员对照；不拿旧表单充当详情。 |
| 核对返回 404、网络或读取失败 | 404 提示“本次尚未查到此编号”；读失败提示“暂时无法读取”。保留“重新核对”和可复制的核对链接，禁止重发原创建。管理员可主动返回列表或另行新建，离开时提示保留原编号，新的空表单使用新编号，不复制或自动提交未知请求。详情页正常的 404 显示“未找到此编号”，读取故障仍只重试读取。 |
| 失效、失权、切换用户 | 撤下草稿内容和内存输入，按[身份错误](API-HTTP-API.md#拒绝顺序与恢复)恢复。重新获得管理员身份只允许重新读取，不能自动带出旧输入或恢复写请求。用户退出时清除当前草稿界面，浏览器历史中的编号本身不授予访问资格。 |

用户切换页面、同页改变编号、重新发起同类读取或卸载时，使旧请求失效。参照 [UserManagement 的 generation](../../frontend/src/UserManagement.tsx)，每次处理响应、进入身份或令牌恢复回调、以及异步回调返回后，都对照当前组件代次、当前身份及请求序号。App 的异步身份和令牌恢复也须绑定发起的身份代次，避免旧 `401` 退出新会话或旧令牌覆盖新令牌。无效草稿片段只提示返回管理列表，未获权时不发草稿请求。密码、会话和 CSRF 沿用现有身份流程，草稿页不持久化令牌、表单或示例。

## 验收入口

后端 [ApiDraftApiTests](../../backend/src/test/java/platform/identity/ApiDraftApiTests.java) 使用随机 HTTP 端口、独立 Cookie 罐、PostgreSQL Testcontainers 和可拨动的 `Clock`。[账号角色接口夹具](../../backend/src/test/java/platform/identity/AccountRoleApiTests.java) · [事务故障夹具](../../backend/src/test/java/platform/identity/AccountStatusTestFaults.java)。前端入口为 [ApiDraftManagement.test.tsx](../../frontend/src/ApiDraftManagement.test.tsx)（Vitest、RTL）与 [api-drafts.spec.ts](../../frontend/e2e/api-drafts.spec.ts)（Playwright、真实前后端、独立 PostgreSQL）。表中列出各入口的断言责任，实际执行结果记入开发日志。

| 需求 | 后端 HTTP | 页面组件 | 真实浏览器 |
| --- | --- | --- | --- |
| D-A1 | 缺失、null、全空白名称，各返回名称错误，按提交 ID 查不到记录。 | 名称控件旁显示缺失提示。 | 登录后留空保存，停在新建页。 |
| D-A2 | 仅名称及客户端编号，断言 201、Location 和 GET 详情。 | 未填写的控件不提交默认值。 | 仅输入名称，保存后查看编号与草稿状态。 |
| D-A3 | 使用[完整样例](API-HTTP-API.md#契约示例)，按 ID 回读每一项，尤其 `required:false` 和大数示例原文。另试部分定义及独立路径。 | 控件读写字段顺序、显式无认证、未填值与 JSON `null` 示例。 | 输入全套配置并逐项核对页面内容。 |
| D-A4 | 用独立 GET 读取提交记录，返回同一编号及 `DRAFT`。 | 以已有详情或核对片段冷启动，身份成功后让 CSRF 请求持续等待，仍发出详情 GET 并显示结果，保存保持禁用；身份读取失败时不发草稿请求。 | 两份不同完整度的草稿各刷新一次，核对同一编号与已填内容。 |
| D-A5 | 匿名、普通用户、过期、禁用、撤权、待改密分别请求三个端点。写权限测试携带对应 CSRF。两个管理员验证共享读取。 | 普通及受限身份没有草稿内容，直接打开片段也不请求草稿。 | 独立普通用户会话打开管理员复制的详情地址；管理员窗口刷新仍可读。 |
| D-A6 | 确认回滚、提交确认丢失及响应丢失分别断言状态和按 ID 读取。 | 分类展示与手动恢复，双击、令牌恢复、刷新或一次 404 均不会多发 POST。 | 浏览器拦截已到达真实后端的创建回执，丢弃回执后按原编号核对。 |
| D-A7 | 分别令列表和详情查询失败，均为 503，解除故障后读回原数据。 | 列表失败、详情失败和核对失败均给出重读入口。 | 已保存详情刷新时阻断一次 GET，重试后读回原详情。 |
| D-A8 | 相同名称、不同 ID 和说明均 201。列表包含两个 ID，每个 GET 仅返回自己的配置。 | 按列表显示的完整 ID 打开各自详情。 | 主动新建两次，刷新后分别打开并读取不同说明。 |
| D-A9 | 错误地址返回具名字段错误及零插入；省略地址成功。本地 HTTP 和 HTTPS 目标仅做格式校验。 | 原地址保留，定位错误。 | 输入错误地址、得到反馈，清空后再主动保存。 |

另外用以下交错验证同一组入口。

- 在[事务夹具](../../backend/src/test/java/platform/identity/AccountStatusTestFaults.java)的管理事务名中加入 `api-draft-create`。按请求在事务开启、写入、提交后及响应发送前注入故障。使用门闩暂停已过过滤器的请求，待另一管理员撤权、禁用或应用时钟过期再放行，断言 `401`，由另一有效管理员查询证明无行。反向顺序断言已确认的草稿保留。
- 让创建在提交前暂停，核对先读到 404，解除门闩后重新 GET 读到原 ID。并发插入同一 ID 和两份不同内容，只能得到一次 201、一次 409，随后可读到获胜内容。延迟返回旧身份的 401 和上一个草稿的详情，断言新页面与新身份不受影响。
- 用独立的本地计数模拟上游，只给测试配置其地址。测试驱动先对夹具发一次请求，确认计数可观测后清零。创建、读取和身份拒绝后均断言计数为零。检查详情及列表没有平台代理调用地址，使用已认证测试客户端请求未映射的调用候选路径时无成功路由、计数仍为零。将来引入真实调用入口时再用该入口回归。
- 从 V5 库带旧用户和会话升到 V6，验证旧身份可读取空列表。再写入 51 条草稿，读两页并校验编号不重不漏、末页游标为空。数据库测试区分未填、空数组、空行及 JSON 文本 `null`。

[AuthDocumentation](../../backend/src/test/java/platform/identity/AuthDocumentation.java) 的草稿专用入口接收同一次已断言 HTTP 交互和无敏感值的示例请求。Cookie、CSRF 和会话标识脱敏，成功响应保留 `Location`。创建、列表、详情、字段错误和未知结果的请求与响应已加入 [AsciiDoc 首页](../../backend/src/docs/asciidoc/index.adoc)。[Maven 构建](../../backend/pom.xml)清除旧片段，测试通过后编译 HTML，缺少引用时停止。复验命令见[文档构建](../../README.md#文档构建)和[本地登录验证](../../README.md#本地登录验证)。

## 未发布草稿修改

目标是“管理员修改未发布草稿并保存，刷新后仍能查看修改内容”。需求来自[ P-R9](PRODUCT_SCOPE.md#已确认的行为细则)，并发冲突遵守[用户已确认的 E-Q1](PRODUCT_SCOPE.md#未发布草稿修改的并发决定)。契约与迁移分别由 [HTTP 契约](API-HTTP-API.md#未发布草稿修改)及[数据库设计](API-DATABASE-DESIGN.md#未发布草稿修改)持有。

### 方案选择与数据结构

比较两种形式。局部 PATCH 要区分未提交成员与主动清除成员，页面还需维护每个字段的修改集合；整体 PUT 则直接提交编辑表单的当前配置，复用创建字段解析。选择整体 PUT，不引入通用 JSON Patch、草稿历史或保存任务框架。

并发采用修订条件更新，落实 E-Q1 的拒绝旧修订覆盖规则。修订号采用数据库条件 UPDATE，不同时引入 JPA 自动版本递增，保证每次保存恰好加 1，包括相同内容。

| 数据结构 | 成员与职责 |
| --- | --- |
| `DraftContent` | `name` 及现有全部可选配置，Java 中复用原字段类型。`CreateDraft(UUID id, DraftContent content)` 与 `UpdateDraft(long revision, DraftContent content)` 组合它；只是内部类型，创建 JSON 仍扁平，不改变 POST 输入。 |
| `EditableDraftDetail` | `DraftDetail draft` 和 `long revision`，JSON 为 `{"draft":{…},"revision":0}`。修订不是发布版本，原扁平 `DraftDetail`、POST 回执及列表投影均不变，避免旧页面严格字段校验拒绝新响应。 |
| `UpdateResult` | 成功为本次已提交 `EditableDraftDetail`；失败为 `NOT_FOUND`、`CONFLICT`、`REVISION_LIMIT`、`ROLLED_BACK` 或 `OUTCOME_UNKNOWN`。使用局部 sealed interface 及两个结果 record，避免新增可任意组合的成功/失败可空字段。创建结果暂不为此重构。 |
| 前端 `UpdateDraft` | `Omit<CreateDraft,'id'> & { revision:number }`，只容纳已读取修订和表单配置。JSON 示例保持原始字符串；超时保留编辑字符串直到边界验证。 |
| 页面编辑状态 | `id`、读取基线 `EditableDraftDetail`、编辑表单、提交阶段及字段错误。基线与输入分开，旧 GET 不得覆盖正在编辑的表单。未知核对仅在内存保留本次提交用于对照。 |

### 类与方法责任

| 位置 | 方法与责任 |
| --- | --- |
| `DraftValidation` | `validateContent(JsonNode,List<FieldError>)` 供 `validateCreate`、`validateUpdate` 使用；入口各自严格检查允许成员和编号或修订，内部复用字段格式解析。`revision` 的整数字面量检查与超时一致，JSON 词法约束仍在 HTTP 边界。 |
| `ApiDraftController` | `editable(String id,HttpServletRequest request)` 处理编辑 GET，`update(String id,HttpServletRequest request,SessionPrincipal actor)` 处理 PUT。读取并验证正文，取会话期限，调用服务并映射结果。创建与修改沿用同一严格 JSON 校验器、媒体类型规则及字段错误响应。 |
| `ApiDraftService` | `findEditable(UUID id)` 在只读事务中取得配置和修订；`update(SessionPrincipal actor,Instant expiresAt,UUID id,UpdateDraft command)` 的权限复核、读取修订及条件 UPDATE 在同一事务内。回调构造本次目标编辑详情，执行器提交确认后才返回成功。编码输入定义沿用现有 ObjectMapper。SQL 和事务归本服务，不暴露给前端或控制器。 |
| `ApiDraft` | 只读映射修订，`revision()` 取出它，由服务与原 `detail(mapper)` 组合编辑详情；创建构造器从 `DraftContent` 赋值。修改不对受管实体作脏更新，避免 JDBC 条件更新与 JPA flush 相互覆盖。 |
| `apiDrafts.ts` | `getEditableDraft(id)` 读取编辑详情，`updateDraft(id,payload,csrf)` 发 PUT 并要求 `200`，验证原编号、修订恰好加 1、详情形状及提交配置。配置比较使用与创建解析一致的空说明归一化，保持示例原文和字段行序，不比较 JSON 对象成员顺序。保留原 detail/list 校验及共享身份请求行为。 |
| `ApiDraftManagement` | 管理编辑读取、修改表单、冲突对照和修改结果核对；新建与修改共用控件和配置序列化。沿用代次、请求序号和同步提交标记，清理旧全局提示。App 的身份及 CSRF 能力直接复用。 |

### 页面交互与关键顺序

详情提供“修改草稿”，链接为 `/#/drafts/{id}/edit`。冷启动先恢复身份再 GET 编辑详情端点；加载或读失败时不展示空白可编辑表单，读取成功后才以保存值初始化。只读及编辑加载不等待 CSRF，保存按钮仍需要令牌就绪。取消编辑回详情，不写入；未保存输入不写 localStorage、sessionStorage 或 URL。

提交前将地址改成 `/#/drafts/{id}/check-update`，页面仍保留原表单等待结果。与创建的 `/#/drafts/check/{id}` 分开，防止已有草稿在修改失败时被误判为创建成功。若地址保留失败，不发 PUT。未知后只 GET；整页刷新按核对地址读当前内容，不重发。`replaceState` 后同时更新页内视图，不能依赖 hashchange。

收到有效 `200` 后，`replaceState` 恢复为 `/#/drafts/{id}` 并同步切到普通详情视图，使用回执的 `draft` 展示；刷新再走原普通详情 GET，不出现未知提示。若成功回执后的地址替换失败，保留修改核对页而不宣称已经进入普通详情，不重发 PUT。

```mermaid
sequenceDiagram
    actor Admin as 管理员
    participant Page as 编辑页
    participant API as 草稿服务
    participant DB as PostgreSQL
    Admin->>Page: 打开原编号的编辑页
    Page->>API: GET 编辑详情
    API-->>Page: 已保存配置与修订 r
    Admin->>Page: 主动保存当前配置
    Page->>Page: 保留修改核对地址
    Page->>API: PUT 配置与读取时修订 r
    API->>DB: 同一事务取得管理锁并复核权限
    API->>DB: 按编号与修订条件更新
    alt 修订过时
        DB-->>API: 未更新
        API-->>Page: 409 冲突
        Page-->>Admin: 保留输入，要求重新读取
    else 提交已确认且回执有效
        DB-->>API: 提交成功
        API-->>Page: 200 原编号及修订 r+1
        Page->>Page: 地址替换为普通详情并切换视图
        Page-->>Admin: 显示保存详情
    else 提交或响应未知
        Page->>API: 只 GET 原编号核对
        API-->>Page: 当前保存内容或读取失败
        Page-->>Admin: 不判定本次请求历史结果，不重发
    end
    Admin->>Page: 刷新详情
    Page->>API: GET 原编号
    API-->>Page: 当前已提交配置
```

字段、格式或确认未保存错误保留表单并恢复编辑地址；CSRF 先恢复令牌再等主动保存。冲突时停用保存，保留输入并显示“重新读取草稿”。该按钮读取并显示最新基线及本地输入供对照，不自动合并。管理员选择“按最新内容重新编辑”才以新基线初始化表单，明确提示会丢弃本地未保存输入。读取失败不清空对照输入，也不恢复旧修订保存。

未知结果立即撤下可提交表单，只显示当前内容和核对提示；手动“重新核对”不会触发 PUT。管理员可从成功读到的当前内容重新进入编辑，但不得静默复用未知请求的旧表单。404 或读取失败仍只核对。切换草稿、退出、失权、受限身份及卸载使旧响应失效并清理输入；身份恢复后只读，不自动提交。

### 验收数据与测试入口

使用 HTTP、组件和真实浏览器入口验证外部行为。并发部分按已确认的 E-Q1 验证；下表列出断言责任，执行结果及 RED/GREEN 证据见开发日志和 Issue。

| 编号 | 数据与可观察断言 |
| --- | --- |
| E-A1 | 从仅名称草稿修订 0 出发，PUT 修改名称和说明；编辑 GET 为原 ID、新配置、修订 1。普通详情 GET 同样读到新配置；成功地址为 `/#/drafts/{id}`，刷新后仍是普通详情、无未知提示。随后相同内容主动保存得到修订 2。 |
| E-A2 | 全配置含有序字段、`required:false` 和 JSON 大数原文。修改并重排、清空配置，断言逐项保留或清除；缺项、空定义、空行和显式 JSON null 示例不同。仍允许部分配置，不进行发布检查。 |
| E-A3 | 缺名称、错误 revision、格式错误、重复成员、未知 id/status、超限、错媒体类型、查询及路径错误，均零更新。400 位超时在页面保留并定位，不发 PUT。 |
| E-A4 | 同名不同 ID 仅目标更新。不存在返回 404，不生成新记录。POST 已有 ID 仍冲突不覆盖，列表分页不受新增修订影响。 |
| E-A5 | 两管理员或两标签同读修订 0；先保存成功，另一提交旧修订返回 409。并发也只成功一次，整份配置无混合。冲突重新读取不自动覆盖输入或重发。 |
| E-A6 | HTTP 夹具在 UPDATE 后注入回滚、提交确认丢失和真实断连；分别断言旧内容或新内容及错误类别。浏览器只丢弃真实 200 后的回执，核对不增加 PUT；并发后续保存出现时只展示当前内容，不宣称原请求成功或失败。 |
| E-A7 | 通过过滤器后暂停保存，另一管理员先撤权、禁用、重置或时钟到期，放行后锁内拒绝且旧草稿不变。普通用户和待改密不能读写，失权后清输入，旧错误不得退出新身份。 |
| E-A8 | 真实 CSRF 拒绝后恢复令牌，等待用户再次点击，两个主动 PUT 使用同一基线修订；成功或回执丢失均清除旧提示。读取不依赖 CSRF 完成。 |
| E-A9 | V6 含旧用户、旧 Cookie 及上述草稿的数据集升级 V7，原内容和身份保持，修订为 0。首次修改推进到 1。主库读取故障重试后仍可读回，更新和读取上游计数始终 0。 |
| E-A10 | 回归创建、同名、分页、刷新、创建未知回执与原账号/会话流程。旧前端连接新后端实际创建、刷新和核对仍可用，GET/POST 响应没有额外修订字段；新前端连接旧后端时编辑不可用且不发送 PUT，不猜测修订。编辑读取、字段错误、修改成功、冲突及未知结果 REST Docs 由已断言交互生成；正式 JAR 文档含这些操作且脱敏。 |

具体入口为 [ApiDraftApiTests](../../backend/src/test/java/platform/identity/ApiDraftApiTests.java)、[apiDrafts.test.tsx](../../frontend/src/apiDrafts.test.tsx)、[ApiDraftManagement.test.tsx](../../frontend/src/ApiDraftManagement.test.tsx)、[api-drafts.spec.ts](../../frontend/e2e/api-drafts.spec.ts) 和 [LegacySessionCompatibilityTests](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java)。`AccountStatusTestFaults` 识别 `api-draft-update` 事务，并在真实 UPDATE 后注入回滚故障，夹具不进入生产 JAR。先定向验证新行为，再运行必要的原功能回归。执行结果写开发日志与 Issue，本节不维护通过状态。

## 首次发布

管理员在网页核对已保存配置，主动生成一个不可变版本，并按来源编号读取。前提为 V7 已有的手动保存、修订检查、管理事务和会话。此处范围限于管理侧发布与读取。目录、Key、调用入口及与调用记录的关联另行交付。[P-R1 至 P-R11](PRODUCT_SCOPE.md#首次发布草稿的需求分析) · [来源与版本身份](API-DOMAIN-MODEL.md#首次发布)

### 版本记录与组件职责

方案保留原草稿表，新增一张版本表。版本行同时保存来源编号、来源修订和配置快照，用来源唯一约束处理首次发布，用平台 API 编号和版本号识别版本。另一种方案先建平台 API 主表，再插入版本、更新生效指针；对于本步唯一可读的版本，主表与指针会引入第二个写入点。选择只新增版本表。等需要切换生效版本时再决定主表与指针的维护方式。[版本列、索引与写入次序](API-DATABASE-DESIGN.md#首次发布)

| 后端位置与签名 | 数据与责任 |
| --- | --- |
| `DraftModels.PublishCommand(long revision)` | 严格解析发布正文，只接受正在查阅的修订。尚无版本时按已确认 [P-Q1](PRODUCT_SCOPE.md#首次发布的并发确认) 拒绝过时修订；已有版本时返回原结果。 |
| `DraftValidation.forPublication(DraftContent saved, List<FieldError> errors)` | 纯函数返回 `PublishableContent`，失败时返回空值并填充字段错误列表。复用原文本、原点、路径和示例格式判断，再检查发布必填、位置、重名。输入取自锁内草稿。发布配置包含只读的完整查询字段列表、有效超时及来源标记。每行由 `PublishedInputField` 持有完整值，`required` 使用原始布尔类型。 |
| `PublishedVersion(UUID apiId, int versionNumber, UUID sourceDraftId, long sourceRevision, PublishableContent configuration)` | 不可变读模型，快照构造时复制字段列表，保留示例字符串。插入回执与结果查阅使用同一模型。原 `DraftDetail` 只描述来源。 |
| `ApiDraftService.publish(actor, expiresAt, UUID sourceDraftId, PublishCommand command)` | 在现有管理锁内读取、验证并插入。局部 `PublishResult` 区分 `Published(version)`、`InvalidContent(errors)`、未找到、修订冲突、确定回滚、结果未知。重复请求返回 `Published`。权限拒绝沿用 `ManagementAuthority.Rejected` 处理链。将草稿已保存字段读为 `DraftContent`，修改服务在同锁内执行冻结检查。 |
| `ApiDraftService.findPublication(UUID sourceDraftId)` | 单次主库查询返回 `PublicationRead(sourceExists, version)`，区分版本、无来源或尚未见版本。读事务或快照解码故障独立归为读取失败。读取只解码持久化快照，不重做发布检查或超时默认值计算。服务不依赖 HTTP 客户端、DNS 或后台任务。 |
| `ApiDraftController.publish(id, request, actor)`、`publication(id, request)` | 在现有控制器映射两个操作，沿用安全过滤器、身份异常映射和请求号。区分命令格式错误与已保存内容达不到发布门槛。对外错误和响应以 [HTTP 契约](API-HTTP-API.md#首次发布)为准。 |

### 前端组件

| 位置与签名 | 数据与责任 |
| --- | --- |
| `auth.ts` 的 `AuthError`、`apiRequest` | 为错误对象增加 HTTP 状态，`apiRequest` 从实际响应传入。保留原 `problem` 和现有调用方式，兼容仅传 `problem` 的构造；没有状态的错误在新发布流程中不能作为已知拒绝。正文解析失败仍作为未识别错误。原身份及其他管理流程不在此处改写分类。 |
| `apiDrafts.ts` 的 `publishDraft(id, revision, csrf)`、`getPublication(id)` | 返回经解析的 `PublishedVersion`。复用 `apiRequest(...,200)`，错误按 [HTTP 状态与错误码契约](API-HTTP-API.md#客户端恢复)分类。核对来源 UUID、有效 API 编号、版本号、来源修订、完整配置和超时标记；只接受与来源相符的回执。已有版本的来源修订允许与本次请求不同。对成功响应的格式错误，写操作进入未知核对，读操作进入读失败。 |
| `ApiDraftManagement` | 在现有 `Page` 联合类型中增加发布检查及结果视图；沿用 `generation`、`request` 和同步 `submitting`。来源与发布状态作为一次页面加载，分配一个请求序号，顺序读取并分别保存结果，不为第二次 GET 递增序号。过期、失权、切换身份或换页使整次加载的旧回调失效。 |

### 页面与后端事务顺序

新列表展示“来源草稿”、名称和完整编号，列表的旧 `DRAFT` 值只标明记录种类。普通详情、编辑页及发布检查页共用来源与发布状态加载流程，包括直接打开、刷新及浏览器返回。先读取来源，普通详情用原详情 GET，编辑页和发布检查页用编辑 GET；来源成功后再 GET 发布结果。加载期间禁止修改保存与发布。只有来源读取成功且发布状态明确为 `404 DRAFT_NOT_PUBLISHED`，才允许编辑或发布检查中的后续操作；写按钮还须满足 CSRF 和现有忙碌限制。

已查到版本时，展示“已形成配置版本 1”和结果链接，来源只读。状态读取失败时仍能查看成功读取的来源，只提供重读状态；不能仅凭编辑 GET 成功或已取得 CSRF 启用发布。任一读取返回契约内的身份拒绝，立即清除整页配置及输入，停止剩余加载并进入现有身份恢复，不能保留另一读取的成功数据。重读沿用同一加载流程，旧请求不能覆盖新页。修改结果未知的旧核对入口仍可从编辑 GET 查看当前来源，重新编辑前须查询发布结果。迟到的 PUT 若收到 `DRAFT_ALREADY_PUBLISHED`，撤下保存操作并引导查看版本。

`/#/drafts/{id}/publish` 通过上述加载流程后展示已保存内容及修订，发布只取这份基线。编辑表单中的未保存输入必须先主动保存，再从详情进入发布。发送前保留 `/#/drafts/{id}/publication` 地址并同步标记提交中。地址写入失败则本次不发请求。该结果地址可直接复制，刷新或返回时只 GET。结果页显示完整来源编号、来源修订、API 编号、版本号、生效配置及超时来源。

```mermaid
sequenceDiagram
    actor Admin as 管理员
    participant Page as 管理页面
    participant API as 草稿服务
    participant DB as PostgreSQL
    Admin->>Page: 打开或刷新发布检查页
    Page->>API: GET 来源的编辑基线
    API-->>Page: 已保存内容及修订
    Page->>API: GET 来源的发布结果
    API-->>Page: 404 DRAFT_NOT_PUBLISHED
    Note over Page: 两次读取共用一次加载序号，全部检查通过才启用发布
    Admin->>Page: 核对已保存配置并主动发布
    Page->>API: POST 来源编号和已查看修订
    API->>DB: 开事务，取得管理锁并复核权限
    API->>DB: 按来源查询首次版本
    alt 已有版本
        DB-->>API: 返回已保存快照
    else 尚无版本
        API->>DB: 读来源内容和修订
        API->>API: 核对修订（P-Q1）及发布门槛
        opt 检查通过
            API->>DB: 插入唯一版本快照
        end
    end
    API->>DB: 结束事务并释放锁
    alt 已提交版本且回执有效
        API-->>Page: 200 和同一版本
    else 明确拒绝或确认回滚
        API-->>Page: 拒绝原因或本次未完成
    else 提交或回执未知
        Page-->>Admin: 保留来源编号，提示结果未知
    end
    Page->>API: 核对或刷新时 GET 原来源的发布结果
    API->>DB: 只读查询已提交版本
    API-->>Page: 同一版本、本次未查到或读取失败
```

字段拒绝回到发布检查，列出字段和行号，提供“修改来源草稿”。管理员主动保存后再发布。尚无版本的修订冲突按 P-Q1 要求重新查看并主动发布。确认回滚只允许手动重提。CSRF 被拒绝则先恢复令牌，清除上次提示并等待下一次主动点击。会话、账号读取失败且确认请求未进入发布事务，提示恢复读取后再操作。失权时清除配置和输入，身份恢复后重新读。

响应中断、未知状态或回执无效时，只 GET 一次。若读到版本则显示“此来源已有配置版本 1”，无需推断哪次点击创建了它。读到尚无版本时允许手动重读；读失败显示失败，原编号及核对链接保留。管理员可主动回到发布检查重新查看已保存配置并发起新操作。刷新、令牌恢复、读到 404 及离开结果页都不会触发 POST 或 PUT。

### 验收数据与测试入口

后端断言由 [ApiDraftApiTests](../../backend/src/test/java/platform/identity/ApiDraftApiTests.java) 的真实 HTTP、PostgreSQL、Cookie 与受控时钟夹具执行，发布检查的不可保存输入由 [DraftValidationTests](../../backend/src/test/java/platform/api/draft/DraftValidationTests.java) 验证。[旧应用兼容测试](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java)覆盖升级。执行结果由开发日志与 Issue 持有。

下表保留完整行为的验收数据。前端传输和页面断言由 [apiDrafts.test.tsx](../../frontend/src/apiDrafts.test.tsx)、[ApiDraftManagement.test.tsx](../../frontend/src/ApiDraftManagement.test.tsx) 执行，真实服务的发布及原草稿流程由 [api-drafts.spec.ts](../../frontend/e2e/api-drafts.spec.ts) 执行。组件模拟结果与真实浏览器结果分别记录在开发日志与 Issue。

| 需求 | 数据、入口与可观察结果 |
| --- | --- |
| P-A1 | 真实浏览器在原编号补入固定 GET、`NONE` 及显式 `[]` 后保存并主动发布。HTTP 断言 POST 与独立 GET 的来源、修订、API 编号、版本 1 和配置相同；刷新结果地址只发 GET，另一管理员可读。 |
| P-A2 | 两份同名不同 ID 来源，一份仅名称，一份完整。验证所有缺项（含缺 `inputFields`）的定位、版本数为零且草稿及修订未变；完整者省略说明和示例仍成功。缺名称、非法原点或模板不能经当前写入口保存，保留保存拒绝断言，并用内存 `DraftContent` 单测发布检查，避免伪造合法 HTTP 前置。 |
| P-A3 | `[]` 成功，`[{}]` 定位四个成员；`PATH`、`BODY` 定位行位置，两个 `QUERY warehouse` 定位后行名称。五种基本类型、`required:false`、字段顺序、非匹配示例、含大数和空白的 JSON 源文均按约定读回。 |
| P-A4 | 从部分配置得到 422，原编号手动 PUT 后刷新再发布。仅在表单修改时没有发布按钮或隐式 PUT。交错测试分别暂停两个写事务：PUT 先提交时按 P-Q1 拒绝旧基线、重读后主动发布；发布先提交时，带旧或当前修订的 PUT 均 409，两个 GET 读取各自冻结内容。另用上限修订验证 PUT 上限与可首次发布。 |
| P-A5 | 不同管理员并行 POST，同一来源返回相同结果，主库仅一行。带旧合法修订重试返回同一结果；重试及冻结后 PUT 前后逐项核对持久化快照。另一个同名来源产生独立 API。组件同步双击只发一次 POST。 |
| P-A6 | 扩展已有事务故障夹具识别 `api-draft-publish`。分别在开事务前失败、INSERT 后回滚、提交确认丢失、真实提交回执丢失。区分确定失败与未知，验证版本数及来源未变。暂停提交时 GET 得到 `DRAFT_NOT_PUBLISHED`，放行再读到原版本。浏览器丢弃真实 200 后只 GET，后续手动首次发布仍只有一行。客户端补 POST `500 CSRF_TOKEN_INVALID`、错误状态缺失及错误正文无效用例，均进入未知核对，不宣称确认未发布，不刷新令牌后重发。 |
| P-A7 | 经有效会话、适当 CSRF 验证匿名、普通、待改密、到期、禁用、撤权与重置；先过过滤器后在管理锁前撤权的请求不写入。反向顺序已提交版本由第二管理员可读。重复发布已有版本也须鉴权。组件验证 CSRF 恢复只等主动提交、受限身份清页和跨身份迟到响应。成组加载分别覆盖来源读取被拒、来源成功后发布状态读取被拒；两者均清除整页数据，前者不继续请求发布状态。延迟旧页响应后切页或换身份，旧响应不能恢复数据或写按钮。 |
| P-A8 | 已有版本时让真实主库读取受控失败，HTTP 应为 503；新页禁用写入，手动 GET 恢复为同一结果。区分来源不存在、当次无版本、非契约 404 及故障。客户端补 `503 DRAFT_NOT_PUBLISHED`、`404` 配未知错误码及无效正文，均按读取失败，不能开放写入。普通用户读同一编号得到身份拒绝。组件覆盖直达及刷新发布检查页，来源读取成功但发布状态未完成或失败时，发布不可用且不发送 POST；只有契约内的未见版本结果可启用主动发布。 |
| P-A9 | 未填、显式 30、1、120 秒分别验证生效值和 `timeoutDefaulted`，来源未填仍为空。使用已有 URI 语法用例覆盖 HTTPS、本地、内网、元数据原点及离线目标。用本地计数上游先探测夹具后清零，发布成功、拒绝、重试和结果读取后的计数均为零。 |
| P-A10 | [LegacySessionCompatibilityTests](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java)用冻结 V7 应用实际登录签发旧 Cookie，并保存仅名称、同名、显式空字段、部分行、大数示例及非零修订。升级新库结构后用同一 Cookie 核对旧内容及修订、初始零版本，再完成首次发布。旧浏览器连接新后端，实际创建、列表、详情刷新、创建及修改丢回执核对、未发布编辑仍工作；已冻结来源的旧详情与编辑 GET 仍可读，旧 PUT 被拒且版本不变。新页连接缺少发布接口的旧后端，分别从详情进入、直接打开及刷新发布检查页，即使编辑 GET 和 CSRF 均成功，也不能启用发布或发送 POST。读取故障只提供手动重读；旧服务若返回契约内身份拒绝，则按现有身份恢复清页并回登录，不将其当作未发布。回归原账号及管理请求的错误处理、期限、CSRF、退出及旧修订保存。 |

REST Docs 从已断言的 HTTP 交互生成首次及重复发布 200、结果 GET、未见版本 404、字段 422、过时修订拒绝、冻结后 PUT 409、确认回滚、提交未知及读取失败示例。打包文档引用这些片段，Cookie、会话和 CSRF 在生成前脱敏。[ADR-0021](adr/0021-test-generated-api-docs.md) · [构建与浏览器复验入口](../../README.md#本地登录验证)
