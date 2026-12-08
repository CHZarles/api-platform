# API 草稿的实施设计

本页记录首次保存、查阅与修改未发布草稿的实现。实施起点是正常管理员已能登录，停止点是保存后刷新能按原编号重新查阅。发布和调用闭环仍待实施。产品基线及验收编号见[草稿需求分析](PRODUCT_SCOPE.md#保存和重新查阅草稿的需求分析)和 [Issue #4](https://github.com/CHZarles/api-platform/issues/4)。

首次创建的接线与恢复见下文，修改特有的修订、事务和页面恢复见[未发布草稿修改](#未发布草稿修改)。实际执行及交付状态由开发日志和 Issue 持有。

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
