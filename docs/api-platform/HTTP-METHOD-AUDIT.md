# HTTP 方法审计

本页提供主分支的 HTTP 方法清单与整改依据。PATH/DELETE 与协议整改分别由 PR #75、#78 合入，后端整改经独立评审通过。前端兼容性仍待 #77 验收，整体审计由 [#76](https://github.com/CHZarles/api-platform/issues/76) 跟踪。业务细节以 [HTTP 契约](API-CONTRACTS.md)为准，执行日志与历史提交由 Issue 和 Git 保留。

依据：[RFC 9110](https://www.rfc-editor.org/rfc/rfc9110.html) §9、§10.2.1、§11.6.1、§15；PATCH 另依 [RFC 5789](https://www.rfc-editor.org/rfc/rfc5789.html) §2。安全方法不请求业务状态改变；会话校验、令牌建立和日志属于附带行为。幂等性约束重复请求的预期效果，不要求每次状态码或响应完全相同。

## Endpoint × Method

下表列出显式业务方法。MVC 的 GET 自动支持 HEAD；所有 MVC 路由另支持框架 OPTIONS。登录由安全过滤器处理，只支持 POST。调用网关显式拒绝 HEAD/OPTIONS，不会隐式调用上游。认证、权限、待改密和 CSRF 校验仍优先于 MVC 方法匹配；防火墙和 Servlet 容器拒绝的请求不保证使用应用错误信封。

| 路径 | 方法 | 正常行为与状态 | 实现 |
| --- | --- | --- | --- |
| `/api/auth/csrf` | GET | 200，会话 CSRF 令牌 | `AuthController` |
| `/api/auth/login` | POST | 表单认证，200，建立会话 | `LoginAuthenticationFilter` |
| `/api/auth/me` | GET | 200，当前身份及截止时间 | `AuthController` |
| `/api/auth/logout` | POST | 204，撤销当前会话 | `AuthController` |
| `/api/auth/change-password` | POST | 204，完成待改密流程 | `PasswordController` |
| `/api/admin/users` | GET / POST | 200 列表 / 201 开户 | `AccountStatusController` / `AccountCreationController` |
| `/api/admin/users/{id}/enabled` | PUT | 200，完整设置启用状态，重复不递增认证版本 | `AccountStatusController` |
| `/api/admin/users/{id}/role` | PUT | 200，完整设置角色，重复不新增角色变更 | `AccountRoleController` |
| `/api/admin/users/{id}/reset-password` | POST | 204，重置凭证并使旧会话失效 | `PasswordController` |
| `/api/admin/api-drafts` | GET / POST | 200 分页 / 201 创建，含 Location | `ApiDraftController` |
| `/api/admin/api-drafts/{id}` | GET / PUT | 200 详情 / 200 完整替换保存内容，预期修订控制并发 | `ApiDraftController` |
| `/api/admin/api-drafts/{id}/edit` | GET | 200，带修订的编辑基线 | `ApiDraftController` |
| `/api/admin/api-drafts/{id}/publication` | GET / POST | 200 历史回执 / 200 发布或返回既有回执 | `ApiDraftController` |
| `/api/admin/apis/{apiId}` | GET | 200，管理状态 | `ApiDraftController` |
| `/api/admin/apis/{apiId}/unpublish` | POST | 200，下架或返回已有下架状态 | `ApiDraftController` |
| `/api/admin/apis/{apiId}/archive` | POST | 200，归档或返回已有归档状态 | `ApiDraftController` |
| `/api/admin/apis/{apiId}/working-drafts` | POST | 201 新建 / 200 已有共享来源，含 Location | `WorkingDraftController` |
| `/api/admin/apis/{apiId}/working-draft` | GET | 200 活动来源，空槽 404，不创建 | `WorkingDraftController` |
| `/api/admin/apis/{apiId}/working-drafts/{draftId}` | GET / PUT | 200 详情 / 200 完整替换配置及递增修订 | `WorkingDraftController` |
| `/api/admin/apis/{apiId}/working-drafts/{draftId}/publication` | POST | 200 新版本或历史回执，再发布开关默认关闭 | `WorkingDraftController` |
| `/api/admin/apis/{apiId}/publications/{sourceDraftId}` | GET | 200，不可变历史回执 | `WorkingDraftController` |
| `/api/catalog` | GET | 200，只列在线 API，支持分页 | `ApiCatalogController` |
| `/api/catalog/{apiId}` | GET | 200，当前公开版本；隐藏、缺失 404 | `ApiCatalogController` |
| `/api/keys` | GET / POST | 200 本人元数据分页 / 201 创建，一次返回秘密，含 Location | `ApiKeyController` |
| `/api/keys/{id}` | GET | 200 本人元数据；他人、缺失均 404 | `ApiKeyController` |
| `/api/keys/{id}/revoke` | POST | 200，重复返回首次撤销时间 | `ApiKeyController` |
| `/api/invoke/{apiId}`、追加 `/{name}/{value}` | GET / POST / PUT / PATCH / DELETE | 实际方法必须匹配当前发布版本，一次请求上游；返回契约允许的上游状态与 JSON，204 空正文 | `ApiKeyHeaderFilter`、`ApiInvocationController` |

网关还映射 `/api/invoke` 和其余子路径作格式错误兜底，不能绕回网页认证。GET/DELETE 允许 PATH+QUERY 且正文为空；POST/PUT/PATCH 允许 PATH+BODY，正文为严格 JSON 对象，不接受非空 QUERY。

非业务入口：`/docs/` 转发至 `/docs/index.html`，GET/HEAD 匿名可读；静态资源与 OPTIONS 由 MVC 处理。`/error` 是容器错误分派，不是公开业务端点。未配置 Actuator、方法覆盖过滤器或另一套 Router。未知方法、防火墙拒绝和跨域预检不等于增加业务方法或开放 CORS。

## 语义与工程结论

- GET/HEAD 的目录、状态、来源及历史读取没有业务写入；读不到工作来源不隐式创建。HEAD 不发出上游调用。HEAD 可省略仅在生成正文时才能计算的 Content-Length；若提供必须等于相应 GET 长度。
- 平台自身 PUT 替换其目标子资源或完整配置，省略配置字段会被删除。修订是并发前置条件；原命令重放冲突不再次修改资源，符合幂等性。使用新修订是新命令，不是原请求重试。
- POST 发布、下架、归档、重置及撤销是已有业务命令。HTTP 不禁止幂等 POST，也不强制以 DELETE 替代这些状态转换；保留路径及方法避免破坏客户端。201 表示已创建，200 表示查询、变更回执或已存在来源，204 无正文。开户未返回 Location 不违反强制要求，不能凭空新增尚不存在的用户详情接口。
- 网关 PUT/PATCH/DELETE 是上游操作，平台不执行资源合并、替换或删除。PATCH 使用已确认的 JSON 对象上游契约，不声称支持 JSON Patch 或 Merge Patch。上游负责资源语义，平台保留方法、原始正文、版本绑定和不重试。不能从“PUT 幂等”推导网关可以自动重发。
- 管理写入锁内复核权限、截止时间与认证版本；来源修订和发布事务阻止覆盖或半发布；Key 撤销和生命周期变化不取消已受理的一次调用。现有同步点、回滚、结果未知及旧版本迁移测试继续作为回归依据，不更改数据库或旧迁移。

## 发现与处理

| 编号 | 风险 | 证据与原因 | 处理 |
| --- | --- | --- | --- |
| H1 | 中 | `LoginAuthenticationFilter` 对所有方法解析表单，非 POST 返回 415/400；不是方法能力响应 | 方法检查移至表单解析前，405、Allow: POST，正文沿用错误信封；CSRF 顺序不变 |
| H2 | 高 | MVC 方法错误经 `/error` 重新认证，已登录请求得到 401，缺失 Allow，客户端可能误判会话失效 | `HttpRoutingErrors` 直接映射 405，按 MVC 注册生成 Allow，包含隐式 HEAD/OPTIONS |
| H3 | 中 | 已登录访问未知 API 路径，404 也经错误分派变成 401 | 对 API 的 `NoResourceFoundException` 直接返回 404 `ENDPOINT_NOT_FOUND`；匿名路径仍按认证策略拒绝 |
| H4 | 中 | `frontend/src/apiCatalogs.ts`、`apiDrafts.ts` 只接受 GET，目录和已发布配置的新方法可能无法展示；发出的管理请求方法与契约一致 | 由前端任务 [#77](https://github.com/CHZarles/api-platform/issues/77) 独立处理；不以 GET 前端测试通过宣称支持五方法 |
| H5 | 中 | 网页 `ErrorResponses` 及管理拒绝返回 401 却没有 WWW-Authenticate；RFC 9110 §15.5.2 要求至少一个挑战。调用入口的 `InvocationProblem` 已正确发送 Bearer | 用户确认私有 Session 挑战；公共错误写入和锁内拒绝均补头，Key 入口保留 Bearer，不开放新认证方式 |
| H6 | 中 | `UpstreamClient.read` 透传上游 401/405 JSON，却丢弃 WWW-Authenticate/Allow；单段 206 丢失 Content-Range。真实 HTTP 三项探针均复现 | 用户确认将这三种上游状态映射为 502 `UPSTREAM_RESPONSE_INVALID`，不转发其正文或头，保留已受理版本和不重试 |
| H7 | 中 | Key 路由显式声明 JSON，客户端不接受 JSON 时应得 406，实际也经 `/error` 变成 401 | `HttpRoutingErrors` 直接返回 406 `NOT_ACCEPTABLE`；错误信封显式 JSON，防止重复协商再次失败 |

H1—H3、H7 的真实 HTTP 回归由 `HttpMethodApiTests` 覆盖。H5 另由锁内复核、登录、失效和到期响应断言覆盖；H6 覆盖五方法与三状态的组合。H4 仍待前端独立交付，完整审计不能因后端回归通过而将其视为完成。

兼容性变化：网页 401 只增加私有 Session 挑战头，状态和错误码不变；上游 401/405/206 改为平台 502，属于用户明确接受的状态透传范围收窄。依据分别见[网页挑战契约](IDENTITY-HTTP-API.md#公共响应)与[上游响应契约](INVOCATION-HTTP-API.md#返回与错误归属)。Session 挑战不冒充标准化的 Cookie 认证方案，不能据此宣称所有 HTTP 客户端可自动完成网页登录。

205 单独核验：上游发送 JSON 时，实际 Servlet 响应会抑制正文，没有向调用方输出 205 正文，不能仅凭控制器写操作判定协议缺陷。合法空 205 因现有“JSON 或特殊 204”契约而返回 502，属于明确的支持范围；本次不自行扩展。原先 206 被透传却缺少强制头的问题由 H6 的状态限制解决。

## 历史与客户端核对

历史检查使用 `git log` 与对应差异：`4e81bb4` 登录/固定会话；`c16a215` 状态 PUT；`6d8f589` 密码 POST；`e417935` Key；`f458abf` 首条 GET 调用；`ddbe1fe` 下架；`2a46ced` 工作来源；`c8400ac` 归档；`709bce9` POST；`ac17a6b` PUT/PATCH；`02f1b62` PATH/DELETE。当前业务方法是追加演进，未发现历史方法被无声替换。旧迁移保持原文，方法扩展通过 V14—V16 新迁移。

前端核对入口：`auth.ts` 的身份管理调用、`apiDrafts.ts` 的 POST/PUT 和发布、`features/api-operations/api.ts` 的状态命令、`features/api-keys/api.ts` 的创建/撤销、`apiCatalogs.ts` 的 GET 读取。传输层 `lib/httpClient.ts` 不自动重试。静态代码与既有测试只能证明其声明范围，不能替代五方法兼容验收。

验证命令、测试数量、CI、提交和未决事项在 #76 分阶段记录。生产部署、跨域开放、上游 Bearer 和正式前端新方法能力不属于本次已完成修复。
