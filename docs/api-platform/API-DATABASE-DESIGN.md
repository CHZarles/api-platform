# API 配置数据库设计

## 首次保存的迁移与映射

在 V5 之后新增 `V6__create_api_draft.sql`，只创建空表 `api_draft`。旧账号、会话和迁移无需回填。继续由 Flyway 管理结构，启动时由 Hibernate 校验映射。[ADR-0008](adr/0008-flyway-migrations.md) · [ADR-0011](adr/0011-spring-data-jpa.md)

| PostgreSQL 列 | 空值及约束 | Java 映射 |
| --- | --- | --- |
| `id uuid` | 非空，具名主键 `pk_api_draft`，无数据库默认值 | `UUID`，由创建者提供的编号，JPA `@Id`，无生成器 |
| `name varchar(128)` | 非空，`char_length(name) > 0`，允许重复 | `String name` |
| `description varchar(4096)` | 可空 | `String description` |
| `method varchar(8)` | 可空，已填值为 `GET` | `String method` |
| `upstream_base_url text` | 可空 | `String upstreamBaseUrl` |
| `upstream_path text` | 可空 | `String upstreamPath` |
| `input_fields_json text` | 可空，非空时为按顺序编码的 JSON 数组 | `String inputFieldsJson`，保存时编码已校验的字段描述，读详情时解码。`NULL`、`[]`、`[{}]` 含义不同。 |
| `upstream_auth varchar(8)` | 可空，已填值为 `NONE` | `String upstreamAuth` |
| `timeout_seconds integer` | 可空，已填值在 1 至 120 之间 | `Integer timeoutSeconds` |
| `request_example text` | 可空 | `String requestExample`，逐字符保存 JSON 源文 |
| `response_example text` | 可空 | `String responseExample`，逐字符保存 JSON 源文 |

数据库对方法、认证和超时使用 `CHECK`。HTTP 边界负责其余[字段格式](API-HTTP-API.md#创建字段)。所有可空列均无默认值。实体用 PostgreSQL `text` 映射长字符串，避免 `@Lob` 的大对象标识映射。每一行都是草稿，读视图统一给出 `status=DRAFT`。本表没有调用地址、凭证、发布版本、状态转换列或名称唯一约束。

编号是详情和分页唯一查找键。主键 B-tree 支持按编号升序向后读取。列表只投影编号与名称，按游标查询 `id > :after` 或从首项开始，最多取 51 行以判定下一页。无需读示例或添加其他索引。

## 写入与读取

创建用名为 `api-draft-create` 的 `TransactionTemplate`，隔离级别 `READ_COMMITTED`，超时 5 秒，与现有管理写入一致。HTTP 输入先解析为已校验的草稿。事务使用现有主数据源和 JPA 事务管理器，`JdbcTemplate` 权限检查必须参加同一物理事务。

1. 调用 `ManagementAuthority.lockAndCheck(actor, expiresAt)`。取得事务咨询锁 `(348345, 1)` 后复核应用时钟、账号启用、管理员角色、非待改密及认证版本。若撤权、禁用、重置或到期先发生，按身份错误退出。草稿先取得锁并通过检查时，可先提交，后续失权的会话无法再查阅。
2. 对带指定 UUID 的新实体调用 `EntityManager.persist` 和 `flush`，强制执行插入。Spring Data 默认 `save` 对已分配编号可能走 `merge`，这里不得更新已有草稿。两个请求使用同一编号时至多插入一行。两个不同编号可写入同名草稿。
3. 以 `TransactionTemplate.execute` 的返回作为提交确认点。回调返回和 `flush` 完成均不能提前发送 `201`。提交后响应丢失时，数据库保留原行。

| 发生位置或证据 | 归类与结果 |
| --- | --- |
| 锁内身份检查拒绝，事务正常回滚 | 传播 `ManagementAuthority.Rejected`，映射为已有的 `401` 和稳定错误码。 |
| 唯一约束 `pk_api_draft` 冲突且回滚确认 | 本次未创建，返回编号冲突。同名不走该分支。 |
| 无法开启事务，或锁读取、插入、刷新失败且确认回滚 | 确认未保存。回调内的持久化或数据访问异常设置 `rollbackOnly`，由外层等待事务结束。`UnexpectedRollbackException` 表示实际回滚。 |
| 执行器结束事务时出现无法证实提交或回滚的异常 | 结果未知。即使回调已准备好返回成功、冲突或未保存，也不得按回调结果答复。 |

列表与详情各在独立只读事务中对主库执行一次查询。沿用 `SessionValidationFilter` 和角色过滤器在每个请求上核实身份的语义。读取不占用管理写锁。请求通过授权后才发生的撤权允许这次在途读完成，下次请求重新鉴权。查询或只读事务失败归为读取失败，不转换为空集合或不存在。按编号读取看到的是查询时已经提交的行；与尚未提交的创建交错时，第一次读取可以为空，之后再次读取可见。

## 未发布草稿修改

并发行为依据[已确认的 E-Q1](PRODUCT_SCOPE.md#未发布草稿修改的并发决定)。修改复用 `api_draft`，没有修改历史表或保存操作表。发布后的来源保护见[首次发布](#首次发布)。

| 新增成员 | 迁移与映射 |
| --- | --- |
| `revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0 AND revision <= 9007199254740991)` | [V7 迁移](../../backend/src/main/resources/db/migration/V7__add_api_draft_revision.sql)将现有草稿回填为 0，新增草稿从 0 开始。`ApiDraft` 的 `long revision` 映射 `insertable=false, updatable=false`，由数据库默认值和条件 UPDATE 管理，不使用 `@Version`。上限保证 JavaScript 整数精确；无额外索引，V1–V6 不变。 |

名称、可选配置、字段定义及示例的映射保持上表语义。修改对配置整体赋值；可选项缺省或 `null` 写为 SQL `NULL`，输入定义的 `NULL`、`[]`、`[{}]` 仍不同。ID 不允许改变。每次成功 PUT 都推进修订，包括提交相同内容；保存不是自动重试命令。

修改使用独立名为 `api-draft-update` 的 `TransactionTemplate`，复用原管理事务管理器、`READ_COMMITTED` 和 5 秒超时。

1. 先 `ManagementAuthority.lockAndCheck(actor, expiresAt)`，再读取目标实体。不存在时结束为未找到，不能插入。
2. 对比请求的 `revision` 与实体当前修订；不等时返回冲突，配置不变。该判断在管理写锁内执行，不先读后另开写事务。
3. 使用 `JdbcTemplate` 执行一条条件 UPDATE，替换配置并设置 `revision=revision+1`，条件为 `id=? AND revision=? AND revision<9007199254740991`。影响一行才算更新；零行须区分不存在、冲突和修订上限。不要修改受管实体再 flush，否则可能覆盖 JDBC 更新。事务回调从已校验输入组装编辑详情和预期新修订，只有执行器确认提交后才能返回；不在提交后另开读取来构造本次回执。原实体只用于存在性和修订检查，当前事务不再用其旧值生成回执。
4. 无法开启事务或确认回滚时归类未保存，旧数据保留。提交边界无法确认时归类未知，不把 `flush` 或回调结果当成提交成功。版本冲突、未找到结果也必须等待事务正常结束。

读取不占用管理锁，沿用当前请求鉴权与在途读语义。修改未提交时可读到旧修订；提交后读取新修订。未知结果查询只说明当前保存内容；即使读到不同修订，也不能据此确定是哪一位管理员写入。后续写入可能已经取代本次写入，当前表不承诺历史证明。

升级验证数据包括 V6 的仅名称、全部字段、同名两条草稿、空定义和 JSON 大数示例，迁移后通过编辑读取均以修订 0 读回原文。已有账号和会话不变。旧版只支持插入而非修改，其插入使用数据库默认修订 0。原 GET/POST 响应保持不变，旧浏览器页面仍能创建与核对；新的编辑端点只由新服务提供。部署按先迁移及更新后端、再更新前端的顺序进行，不将新编辑请求路由到旧服务。无需为本片声称旧服务能修改旧行，也不额外设计滚动部署系统。

## 首次发布

在 V7 后用 [Flyway V8](../../backend/src/main/resources/db/migration/V8__api_config_version.sql) 新建空表 `api_config_version`。V1–V7 无需改写，旧草稿维持原内容与修订，旧账号与会话无需回填。部署时先让管理写流量全部进入能识别冻结来源的新后端，再开放首次发布入口。存在版本数据后，V7 后端的旧 PUT 无冻结检查，不能接管草稿写入。[迁移约定](adr/0008-flyway-migrations.md) · [方案取舍](ISSUE-4-DRAFT-DESIGN.md#首次发布)

| PostgreSQL 列 | 含义及约束 |
| --- | --- |
| `api_id uuid`, `version_number integer` | 复合主键 `pk_api_config_version`，两列非空。服务端生成平台 API 的 UUID v4。本步写入 `1`，`CHECK (version_number = 1)`。 |
| `source_draft_id uuid` | 非空，外键指向 `api_draft(id)`，删除受 `ON DELETE RESTRICT` 保护。`UNIQUE (source_draft_id)` 命名为 `uq_api_config_version_source_draft`，同时支持按来源查阅。 |
| `source_revision bigint` | 非空，0 至 9007199254740991。取自锁内读到的草稿，发布不递增修订。 |
| `name varchar(128)`, `description varchar(4096)` | 版本保留名称、说明原值。名称非空，`CHECK (char_length(name) > 0)`；说明可空。名称允许重复。 |
| `method varchar(8)`, `upstream_auth varchar(8)` | 非空，分别用 `CHECK` 限定 `GET`、`NONE`。 |
| `upstream_base_url text`, `upstream_path text` | 非空，分别保存已校验的原点和固定绝对路径原文。 |
| `input_fields_json text` | 非空。序列化完整的有序字段列表，保留 `[]`。存入前由发布校验检查数组及各行；按来源读整份版本，无需建 JSON 索引。 |
| `timeout_seconds integer`, `timeout_defaulted boolean` | 均非空。生效秒数在 1 至 120 内，`CHECK (NOT timeout_defaulted OR timeout_seconds = 30)`。原草稿超时为空时写 `(30,true)`，显式 30 写 `(30,false)`。 |
| `request_example text`, `response_example text` | 均可空，按已保存 JSON 源文逐字符复制，SQL `NULL` 与内容为 `null` 的文本不同。 |

主键和来源唯一约束自带的 B-tree 已覆盖本步查询。版本表的业务写入只有首次插入，服务只提供发布与读取方法。草稿 PUT 只更新尚无版本的来源。当前无需活跃版本指针、发布任务或名称索引。

### 事务与可见性

1. 发布使用 `TransactionTemplate`，命名 `api-draft-publish`，主数据源、`READ_COMMITTED` 和 5 秒超时与修改一致。`ManagementAuthority.lockAndCheck(actor, expiresAt)` 取得已有事务咨询锁 `(348345, 1)`，在同一物理事务复核期限、角色、启用状态、待改密和认证版本。撤权先获锁则拒绝；发布先获锁并通过复核则可提交，之后另一正常管理员仍可读取。
2. 按来源唯一键先读版本。命中即返回原快照，无须分配编号、重做校验或计算默认值。未命中再读取草稿，缺行返回未找到。按已确认 [P-Q1](PRODUCT_SCOPE.md#首次发布的并发确认) 比较来源修订，过时则返回冲突。匹配后才对已保存内容做发布检查。问题一次返回，草稿不变。
3. 通过后在本事务分配 `api_id`，构造不可变版本并执行一条显式 INSERT。回执取本次插入的同一组值。确认点是 `execute` 正常完成。获锁的第二次发布将读到相同快照。约束或编号冲突按持久化失败回滚，不凭异常推断发布成功；结果核对由独立 GET 读取已提交快照。
4. 修改与发布共用该锁。PUT 在锁内依次判定来源存在、版本已存在、修订过时、修订上限，再执行原条件 UPDATE，额外附 `NOT EXISTS (SELECT 1 FROM api_config_version WHERE source_draft_id = api_draft.id)`。零行时按同一优先级复核。已发布始终拒绝更新。PUT 先提交时，新修订由发布方按 P-Q1 处理；发布先提交时，迟到的 PUT 无法改写来源。同一来源处于修订上限仍可首次发布，因为发布不增加修订。
5. 回调内数据库异常标记 `rollbackOnly`，等待事务结束。无法开启或已证实回滚归“本次未发布”；事务结束异常且提交或回滚无法确认归“结果未知”。`flush`、回调预备的成功或拒绝、连接中断均不能单独证明最终状态。沿用创建、修改的身份拒绝传播和结束异常优先级。

结果 GET 用主库只读事务，按 `api_draft.id` 单条 `LEFT JOIN api_config_version`。无来源、来源存在但本次未见版本、读到完整快照、读失败分别映射至[发布契约](API-HTTP-API.md#首次发布)。版本配置全部取自版本列。原编辑 GET 继续读取来源内容及修订，冻结后仍可用于核对保存结果。读取复用每次请求鉴权，不占管理锁。确认提交前的 GET 可以看到无版本，下一次读取可以看到版本 1。已授权在途读取遵循既有读语义。
