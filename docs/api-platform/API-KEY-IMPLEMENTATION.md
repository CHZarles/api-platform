# 个人 API Key 实施设计

本页说明后端组件及待实现的网页设计。依据[已确认需求](PRODUCT-SCOPE.md#个人-api-key-创建的需求分析计划)。[领域模型](API-KEY-DOMAIN-MODEL.md)、[HTTP 接口](API-KEY-HTTP-API.md)及[数据库设计](API-KEY-DATABASE-DESIGN.md)各自维护规则，不以本页代替契约。后端验证结果见[开发日志](../../CHANGELOG.md)，网页尚未实现。

## 模块选择与复用

选择独立 `platform.api.key` 模块，而不是继续向 `platform.identity.user` 添加 Key 页面和存储。身份模块只新增一个权限复核组件；密码、会话和 API Key 的生命周期分别管理。不引入通用凭证框架、独立仓储接口或新的状态库。

创建编号有两种可行方式。仅服务端生成会在回执丢失后失去精确核对依据；选择复用草稿已有的客户端公开 UUID 方案。它只标识记录，秘密始终由服务端独立生成。新增按编号读取元数据端点，避免让用户靠创建时间、列表位置或并发记录猜测目标。

## 类职责与数据结构

以下后端组件已加入源码。前端组件为后续计划。

| 组件 | 方法与职责 |
| --- | --- |
| [ApiKeyController](../../backend/src/main/java/platform/api/key/ApiKeyController.java) | `create`、`list`、`detail`、`revoke` 处理 HTTP 边界、严格输入及状态映射；不生成凭证、不直接访问表。类为 public，供身份异常 advice 注册。 |
| [CreateKey](../../backend/src/main/java/platform/api/key/CreateKey.java)、[KeyMetadata](../../backend/src/main/java/platform/api/key/KeyMetadata.java)、[KeyPage](../../backend/src/main/java/platform/api/key/KeyPage.java) | 独立 record 分别表示创建命令、元数据和分页结果。公开 DTO 不复用实体。创建结果是服务内的 `Created(key, secret)`。 |
| [ApiKeyMaterial](../../backend/src/main/java/platform/api/key/ApiKeyMaterial.java) | `generate()` 使用 JDK 随机源与摘要，返回仅本次创建可用的完整值和摘要，不提供恢复秘密的方法。含完整值的对象使用脱敏 `toString`，禁止日志打印。 |
| [ApiKeyService](../../backend/src/main/java/platform/api/key/ApiKeyService.java) | `create(actor, expiresAt, command)`、`revoke(actor, expiresAt, id)` 拥有事务；`list(ownerId, after)`、`find(ownerId, id)` 只读元数据。只接受从已认证身份取得的 ownerId。 |
| [ApiKey](../../backend/src/main/java/platform/api/key/ApiKey.java) | JPA 实体，只存数据库设计中的验证材料和元数据，不含完整值，也不提供 HTTP 序列化入口。 |
| [PersonalKeyAuthority](../../backend/src/main/java/platform/identity/user/PersonalKeyAuthority.java) | `lockAndCheck` 复用现有锁和期限检查，校验当前普通用户资格；`checkExpiry` 委托既有期限检查，供写入前复核。留在身份包，不把 Key 业务塞入 `ManagementAuthority`。 |
| `frontend/src/apiKeys.ts`（待实现） | `createKey`、`listKeys`、`getKey`、`revokeKey` 复用 `apiRequest`，在网络边界验证完整返回形状与状态，向页面返回类型化结果。不打印秘密，不自动重试。 |
| `frontend/src/ApiKeyManagement.tsx`（待实现） | 拥有当前 Key 页面、元数据、请求状态及短暂的创建秘密；调用既有按钮、反馈和 CSRF 恢复能力。列表和详情内部共享，不新建路由框架。 |
| `App.tsx`（导航待接入） | 继续拥有身份及 CSRF 生命周期，为普通用户提供目录与个人 Key 导航。仅挂载当前 hash 对应页面；换页或身份恢复卸载旧 Key 组件。目录仍为普通用户默认页。 |

服务创建返回 `Created(key, secret)` 或 `CreateRejected(reason)`，拒绝原因是编号冲突、未保存、结果未知。撤销返回 `Revoked(key)` 或 `RevokeRejected(reason)`，拒绝原因是未找到、未撤销成功、结果未知。用 sealed interface 和记录类型区分结果，不用多组可空字段表示成功与失败。含秘密的创建成功对象同样使用脱敏 `toString`，序列化时只输出创建契约允许的成员。

`IdentityApplication` 在组件和实体扫描中加入 `platform.api.key`。`SecurityConfig` 在兜底授权前为 `/api/keys` 和 `/api/keys/**` 配置 `hasRole("USER")`，不放宽 `/api/admin/**` 或改动公开入口。`ManagementFailureHandler` 的 `assignableTypes` 增加新控制器，复用锁内身份拒绝映射；不要漏掉此处导致包内异常变成 500。现有拒绝处理器可返回通用 `FORBIDDEN`，无须新增角色过滤器。

Key 写入只接受 CSRF 头，有头时仍使用原 XOR 令牌解析。其他端点保留现有 CSRF 行为。项目没有文件上传，停用未使用的 multipart 自动解析，避免框架提前消费正文，使控制器能够按实际字节拒绝非空或超限的撤销请求。

## 页面与秘密生命周期

本节及下方时序中的页面动作均待实现。后端已提供所需的创建、读取和撤销操作。

| 地址或状态 | 行为 |
| --- | --- |
| `/#/keys` | 从首页读取个人元数据清单，提供下一页、重新读取、创建和单个撤销。空列表与读取失败分开。 |
| `/#/keys/{id}` | 正常进入时仅 GET 指定元数据；同时承担结果核对地址。存在、未查到及读取失败分开。 |
| `creating` | 主动操作时生成 UUID，同步保留核对地址并确认实时 hash，再发 POST；停用写按钮，路由读取不能触发第二次创建。地址保存失败则不发请求。 |
| `created` | 只在本次有效 `201` 回执中保留完整值，可查看与主动复制；提示立即安全保存。GET 回执不能进入此状态。 |
| `outcomeUnknown` | 丢弃不可信或不完整回执中的秘密，只允许读取原编号及后续主动撤销，不自动新建。 |
| `revoking` | 显示目标公开编号并确认撤销。提交期间停用写按钮；成功后用已撤销元数据更新，不影响其他 Key。 |

创建成功页刷新、离开、返回清单、手动重新读取、开始撤销、身份恢复、退出或换账号时，清除完整值。`pagehide` 时同步清除内存引用及可见内容，`pageshow` 从浏览器恢复页面时先清除再重读元数据，不能只依赖可能延迟执行的状态更新。除用户主动复制的系统剪贴板外，不写 localStorage、sessionStorage、history state、地址、下载文件或全局数据缓存；平台不承诺清除用户的系统剪贴板。

组件使用与目录相同的身份代次、请求代次和实时 hash 检查。异步成功、错误及 CSRF/身份恢复前后均验证当前作用域；换号、离页或卸载后的迟到完整值不得写入任何状态。加载元数据不等待 CSRF，写按钮才依赖有效令牌。恢复令牌只允许下一次主动操作，不重发旧请求。

## 创建与结果未知的时序

```mermaid
sequenceDiagram
    actor User as 普通用户
    participant Page as Key 页面
    participant API as Key 服务
    participant Auth as 身份复核
    participant DB as PostgreSQL
    User->>Page: 主动创建
    Page->>Page: 分配公开 UUID 并保留核对地址
    Page->>API: POST id 和 CSRF
    API->>API: 生成随机完整值及摘要
    API->>Auth: 在同一事务取得既有锁并复核身份
    Auth->>DB: 检查当前账号与认证版本
    API->>DB: 插入归属、摘要和元数据
    alt 提交确认且收到有效回执
        DB-->>API: 提交确认
        API-->>Page: 201 元数据和一次完整值
        Page-->>User: 显示完整值及保存提示
    else 提交或响应未知
        Page-->>User: 结果未知，不自动重发
        User->>Page: 主动核对
        Page->>API: GET 原 UUID
        API->>DB: 只查询当前用户的元数据
        API-->>Page: 元数据、本次未查到或读取失败
    end
    User->>Page: 刷新或重新打开
    Page->>API: 恢复身份后只 GET 元数据
```

## 撤销与核对的时序

```mermaid
sequenceDiagram
    actor User as 普通用户
    participant Page as Key 页面
    participant API as Key 服务
    participant DB as PostgreSQL
    User->>Page: 确认撤销目标编号
    Page->>API: POST 原 UUID 的 revoke 和 CSRF
    API->>DB: 取得既有锁并复核身份
    API->>DB: 仅更新本人且尚未撤销的记录
    alt 已确认提交或此前已撤销
        DB-->>API: 首次撤销时间，事务正常结束
        API-->>Page: 200 已撤销元数据
    else 事务或响应未知
        Page-->>User: 撤销待确认
        User->>Page: 主动读取原编号
        Page->>API: GET 原 UUID
        API-->>Page: 当前元数据
        Note over Page,API: 如需再次主动撤销，保留首次撤销时间
    end
```

## 验收数据与验证顺序

使用独立测试库与独立 Cookie 客户端。准备一名管理员、Alice/Bob 两名普通用户；另覆盖禁用、待改密、过期及已撤销会话。管理员只用于准备账号和状态变更，不替代普通用户客户端。真实网页沿用现有 PostgreSQL、JAR 与 Playwright 入口，不接生产服务。

| 数据或交错 | 必须观察的结果 |
| --- | --- |
| Alice 创建 K1，再主动创建 K2 | 两个不同完整值，各自匹配保存的 SHA-256；原文不出现在表、日志或非创建响应中。刷新和独立会话只读到同一元数据。 |
| Alice 请求 Bob 的公开编号 | 详情与撤销均为 404，不含归属、摘要或秘密；Alice 不能通过正文改变 owner。 |
| 非规范编号、重复参数、未知成员、重复 JSON 成员、非 JSON 类型及超限正文 | 按 HTTP 契约拒绝，不插入、不覆盖、不回显提交值；元数据端点不接受读取完整值的额外参数。 |
| 51 个本人 Key、Bob 的 Key、本人已撤销项 | 分页无重复、无漏掉已存在项，不含 Bob 数据；按编号核对不依赖分页，空列表与故障不同。 |
| 同一 UUID 重复或并发创建；不同 UUID 并发创建 | 同编号至多一行、一份秘密成功发放；冲突不补发。不同编号均可创建，不覆盖原行。摘要冲突另归类失败。 |
| 在实际 INSERT 后暂停，再提交或回滚 | 独立读取看不到未提交记录；提交后可查同编号，确认回滚后无本次记录。复用既有测试 Gate，不把夹具逻辑带入生产。 |
| 创建已提交但响应丢失，或提交确认丢失 | UI 保留原编号、显示未知；只读核对不重发、不恢复秘密。404 不当作最终失败；有记录时可主动撤销再新建。 |
| 同编号连续或并发撤销、撤销后再次创建同编号 | 首次撤销时间稳定；不改其他 Key；已撤销编号不能重新创建。撤销前暂停、提交确认丢失及回滚分别核对旧状态、未知和明确失败。 |
| 写入与禁用、重置、角色变化交错，等锁期间到期 | 按既有锁顺序产生合法结果；状态变更先提交则旧身份不能写。有效待改密、ADMIN 及无 CSRF 身份按契约拒绝。 |
| 错配状态、畸形回执、慢响应及身份/路由切换 | 创建或撤销归为未知，读取归为失败；旧回调不显示秘密、不退出新身份、不恢复旧写入口。 |
| 刷新、前进返回、pagehide/pageshow、换号与令牌恢复 | 不重发写请求，不恢复完整值；目录及管理侧原功能保持不变。 |
| V8 存量账号、会话、草稿和版本升级到 V9 | 仅新增空表与索引；旧内容和有效 Cookie 保留，新表校验及新组件扫描生效。 |

以现有共享身份测试夹具包中的 [ApiKeyApiTests](../../backend/src/test/java/platform/identity/ApiKeyApiTests.java) 完整行为契约为首个实施点，先确认缺失能力，再实现迁移、服务与权限边界，补故障、归属和并发测试。之后接入 `apiKeys.test.ts`、`ApiKeyManagement.test.tsx` 及 App 导航回归，最后用真实服务的 `e2e/api-keys.spec.ts` 验证创建、刷新、丢回执核对、撤销和隔离。随机源测试仅在测试中替换 JDK `SecureRandom`，验证 32 字节输入、规范编码、摘要和故障，不用少量样本宣称已统计证明随机强度。

完整值只在内存断言，不 dump 创建响应或写诊断附件。含完整值阶段禁用 trace、视频和网络正文录制，截图必须遮盖完整值；REST Docs 创建示例须在断言后脱敏。

`AccountStatusTestFaults` 的事务白名单包含 `api-key-create`、`api-key-revoke`，复用请求标记、提交故障和有界 Gate；`ApiKeyTestFaults` 在实际插入后提供创建暂停点，撤销更新后的暂停点由 `AccountStatusTestFaults` 提供。确认回滚的故障在写回调内注入并等待事务结束，不把提交监听器异常直接当作回滚证据。等锁期限测试须观察 `pg_locks` 中对应咨询锁的未获授状态后再推进时钟，不能仅以 HTTP 请求尚未结束推断数据库正在等待。

首条完整 HTTP 行为契约使用独立普通用户会话验证创建、刷新读取元数据、清单及重复撤销。后续测试另核对存储摘要、权限、输入、故障、并发与 V8 升级，不把内部存储检查混入原行为契约。实际执行结果由 [Issue #4](https://github.com/CHZarles/api-platform/issues/4) 和[开发日志](../../CHANGELOG.md)记录；测试代码已写入不等于已经执行，不能把图示或静态检查当作行为通过证据。
