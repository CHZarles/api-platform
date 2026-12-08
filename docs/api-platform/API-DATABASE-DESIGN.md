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

并发行为依据[已确认的 E-Q1](PRODUCT_SCOPE.md#未发布草稿修改的并发决定)。修改复用 `api_draft`，没有历史表、保存操作表或发布表。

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
