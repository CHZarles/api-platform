# API 配置数据库设计

本页定义草稿、首次配置版本和下架记录的数据字典、索引、迁移及事务。业务规则见[领域模型](API-DOMAIN-MODEL.md)，外部响应见 [HTTP 契约](API-HTTP-API.md)。

<a id="首次保存的迁移与映射"></a>
## 草稿表

[V6](../../backend/src/main/resources/db/migration/V6__create_api_draft.sql)创建 `api_draft`，[V7](../../backend/src/main/resources/db/migration/V7__add_api_draft_revision.sql)增加内部修订。Flyway 管理结构，Hibernate 在启动时校验映射。[ADR-0008](adr/0008-flyway-migrations.md) · [ADR-0011](adr/0011-spring-data-jpa.md)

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
| `revision bigint` | 非空，默认 0，`CHECK (revision >= 0 AND revision <= 9007199254740991)` | `long revision`，`insertable=false, updatable=false`。数据库默认值和条件 UPDATE 管理，不使用 `@Version`。 |

数据库对方法、认证和超时使用 `CHECK`。HTTP 边界负责其余[字段格式](API-HTTP-API.md#创建字段)。所有可空列均无默认值。实体用 PostgreSQL `text` 映射长字符串，避免 `@Lob` 的大对象标识映射。本表没有调用地址、凭证、发布版本、状态转换列或名称唯一约束。来源读视图统一返回 `status=DRAFT`，是否已发布由版本表中的记录决定。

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

修改复用 `api_draft`，没有修改历史表或保存操作表。V7 将已有草稿修订回填为 0，不改变配置、账号和会话。修订上限保证 JavaScript 整数精确，无额外索引。发布后的来源保护见[首次发布](#首次发布)。

名称、可选配置、字段定义及示例的映射保持上表语义。修改对配置整体赋值；可选项缺省或 `null` 写为 SQL `NULL`，输入定义的 `NULL`、`[]`、`[{}]` 仍不同。ID 不允许改变。每次成功 PUT 都推进修订，包括提交相同内容；保存不是自动重试命令。

修改使用独立名为 `api-draft-update` 的 `TransactionTemplate`，复用原管理事务管理器、`READ_COMMITTED` 和 5 秒超时。

1. 先 `ManagementAuthority.lockAndCheck(actor, expiresAt)`，再读取目标实体。不存在时结束为未找到，不能插入。
2. 检查来源是否已有版本，再比较 `revision`，最后检查修订上限。已发布优先于修订冲突和上限，均不更新配置。检查与写入共用管理锁，落实 [E-Q1](PRODUCT-SCOPE.md#未发布草稿修改的并发决定)。
3. 使用 `JdbcTemplate` 条件 UPDATE 替换配置并设置 `revision=revision+1`。条件为 `id=? AND revision=? AND revision<9007199254740991`，并附 `NOT EXISTS (SELECT 1 FROM api_config_version WHERE source_draft_id = api_draft.id)`。影响一行才算更新；零行按上述顺序复核。不修改受管实体，以免 JPA flush 覆盖 JDBC 更新。回执由已校验输入和预期新修订构造，提交确认后返回，不另开查询或使用旧实体值。
4. 无法开启事务或确认回滚时归类未保存，旧数据保留。提交边界无法确认时归类未知，不把 `flush` 或回调结果当成提交成功。版本冲突、未找到结果也必须等待事务正常结束。

读取不占用管理锁，沿用当前请求鉴权与在途读语义。修改未提交时可读到旧修订；提交后读取新修订。未知结果查询只说明当前保存内容；即使读到不同修订，也不能据此确定是哪一位管理员写入。后续写入可能已经取代本次写入，当前表不承诺历史证明。

旧创建服务的插入使用数据库默认修订 0。原创建、列表与详情响应不增加修订字段，旧页面仍能创建与核对。新编辑请求只能由支持修订检查的后端处理，不能路由到旧服务。升级测试入口见[实施设计](API-CONFIGURATION-IMPLEMENTATION.md#测试入口)。

## 首次发布

[Flyway V8](../../backend/src/main/resources/db/migration/V8__api_config_version.sql) 创建 `api_config_version`。V1 至 V7 不变，旧草稿保留内容与修订，账号与会话无需回填。部署须先让全部管理写入进入支持来源冻结的新后端，再更新前端并开放发布。已有版本数据后，缺少冻结检查的 V7 后端不能接管草稿写入。[迁移约定](adr/0008-flyway-migrations.md) · [发布接线](API-CONFIGURATION-IMPLEMENTATION.md#首次发布)

| PostgreSQL 列 | 含义及约束 |
| --- | --- |
| `api_id uuid`, `version_number integer` | 复合主键 `pk_api_config_version`，两列非空。服务端生成平台 API 的 UUID v4。版本号为 `1`，`CHECK (version_number = 1)`。 |
| `source_draft_id uuid` | 非空，外键指向 `api_draft(id)`，删除受 `ON DELETE RESTRICT` 保护。`UNIQUE (source_draft_id)` 命名为 `uq_api_config_version_source_draft`，同时支持按来源查阅。 |
| `source_revision bigint` | 非空，0 至 9007199254740991。取自锁内读到的草稿，发布不递增修订。 |
| `name varchar(128)`, `description varchar(4096)` | 版本保留名称、说明原值。名称非空，`CHECK (char_length(name) > 0)`；说明可空。名称允许重复。 |
| `method varchar(8)`, `upstream_auth varchar(8)` | 非空，分别用 `CHECK` 限定 `GET`、`NONE`。 |
| `upstream_base_url text`, `upstream_path text` | 非空，分别保存已校验的原点和固定绝对路径原文。 |
| `input_fields_json text` | 非空。序列化完整的有序字段列表，保留 `[]`。存入前由发布校验检查数组及各行；按来源读整份版本，无需建 JSON 索引。 |
| `timeout_seconds integer`, `timeout_defaulted boolean` | 均非空。生效秒数在 1 至 120 内，`CHECK (NOT timeout_defaulted OR timeout_seconds = 30)`。原草稿超时为空时写 `(30,true)`，显式 30 写 `(30,false)`。 |
| `request_example text`, `response_example text` | 均可空，按已保存 JSON 源文逐字符复制，SQL `NULL` 与内容为 `null` 的文本不同。 |

主键和来源唯一约束自带的 B-tree 覆盖版本查询。版本表只提供首次插入与读取。草稿 PUT 只更新尚无版本的来源。当前没有活跃版本指针、发布任务或名称索引。

### 事务与可见性

1. 发布使用 `TransactionTemplate`，命名 `api-draft-publish`，主数据源、`READ_COMMITTED` 和 5 秒超时与修改一致。`ManagementAuthority.lockAndCheck(actor, expiresAt)` 取得已有事务咨询锁 `(348345, 1)`，在同一物理事务复核期限、角色、启用状态、待改密和认证版本。撤权先获锁则拒绝；发布先获锁并通过复核则可提交，之后另一正常管理员仍可读取。
2. 按来源唯一键先读版本。命中即返回原快照，无须分配编号、重做校验或计算默认值。未命中再读取草稿，缺行返回未找到。按已确认 [P-Q1](PRODUCT-SCOPE.md#首次发布的并发确认) 比较来源修订，过时则返回冲突。匹配后才对已保存内容做发布检查。问题一次返回，草稿不变。
3. 通过后在本事务分配 `api_id`，构造不可变版本并执行一条显式 INSERT。回执取本次插入的同一组值。确认点是 `execute` 正常完成。获锁的第二次发布将读到相同快照。约束或编号冲突按持久化失败回滚，不凭异常推断发布成功；结果核对由独立 GET 读取已提交快照。
4. 修改与发布共用该锁。PUT 先提交时，发布方按 P-Q1 处理新修订；发布先提交时，迟到的 PUT 按[修改事务](#未发布草稿修改)拒绝改写来源。首次发布不增加修订，已达修订上限的来源仍可发布。
5. 回调内数据库异常标记 `rollbackOnly`，等待事务结束。无法开启或已证实回滚归“本次未发布”；事务结束异常且提交或回滚无法确认归“结果未知”。`flush`、回调预备的成功或拒绝、连接中断均不能单独证明最终状态。沿用创建、修改的身份拒绝传播和结束异常优先级。

结果 GET 用主库只读事务，按 `api_draft.id` 单条 `LEFT JOIN api_config_version`。无来源、来源存在但本次未见版本、读到完整快照、读失败分别映射至[发布契约](API-HTTP-API.md#首次发布)。版本配置全部取自版本列。原编辑 GET 继续读取来源内容及修订，冻结后仍可用于核对保存结果。读取复用每次请求鉴权，不占管理锁。确认提交前的 GET 可以看到无版本，下一次读取可以看到版本 1。已授权在途读取遵循既有读语义。

<a id="目录读取计划"></a>
## 目录读取

目录直接投影 `api_config_version`，并排除下架记录，没有独立目录表、API 主表或物化副本。V8 中已有且未下架的已提交版本无须重新发布。当前后端依赖 V10 下架表；迁移及切换要求见[旧应用升级](#旧应用升级计划)。既有 V8 来源冻结要求不变。

当前表只允许每个 API 的版本 `1`，每一行均是一次已提交的首次发布。目录条件使用 `version_number = 1` 和[下架排除条件](#下架记录与可见性计划)，不从草稿的 `status:DRAFT` 推断是否发布。将来支持其他版本或生命周期时，须同步修改目录选择规则，不能直接放开过滤后返回多个版本。

| 读取 | 投影与索引 |
| --- | --- |
| 首屏或下一页 | 只取 `api_id`、`name`，条件为尚未下架的版本 `1`，可带 `api_id > :after`，按 `api_id` 升序取 51 行。返回前 50 行，第 51 行仅用于决定游标，不读取示例或上游列。 |
| 独立详情 | 按 `api_id = :apiId AND version_number = 1` 及下架排除条件查询，只取 HTTP 文档白名单对应的列。复合主键保证至多一行。无记录返回未找到，不连接或查询 `api_draft`。 |

查询形状如下，`JdbcTemplate` 的 `?` 分别绑定列表游标 `after` 或详情编号 `apiId`，不拼接客户端输入。

```sql
SELECT api_id, name
FROM api_config_version v
WHERE version_number = 1 AND api_id > ?
  AND NOT EXISTS (SELECT 1 FROM api_unpublication u WHERE u.api_id = v.api_id)
ORDER BY api_id
LIMIT 51;

SELECT api_id, version_number, name, description, method,
       input_fields_json, request_example, response_example
FROM api_config_version v
WHERE api_id = ? AND version_number = 1
  AND NOT EXISTS (SELECT 1 FROM api_unpublication u WHERE u.api_id = v.api_id);
```

首屏省略 `api_id > :after`。既有主键 B-tree 的首列为 `api_id`，覆盖目录编号排序和范围查找；详情使用完整主键。本设计不新增搜索或名称排序索引。

每次目录调用使用主数据源和既有事务管理器，独立只读 `TransactionTemplate` 命名为 `api-catalog-read`，隔离级别为 `READ_COMMITTED`。列表与详情各只执行一条版本查询，不获取管理咨询锁，不复查发布门槛，不重新计算默认值。鉴权与在途读取语义沿用[写入与读取](#写入与读取)。

`input_fields_json` 在数据访问边界解码为完整字段列表，保留顺序和显式 `false`；解码失败、缺失必需成员或无效枚举不能补默认值后返回成功。将这类损坏数据归为读取失败，不重跑全量草稿校验。示例列直接复制文本，未提供的可选列仍为空。读取或事务结束失败均传播至目录的 `503 CATALOG_READ_FAILED`，不返回部分结果。

发布提交前目录查询不可见该行，提交后且未下架时新查询可见；已有版本不可变，详情不会混用不同修订。分页不持有跨请求事务，与并发发布交错时可重新从首页浏览。普通用户目录不调用管理服务的完整版本读取再删字段，而是从查询和返回对象两处限制字段。

<a id="下架记录与可见性计划"></a>
## 下架记录与可见性

版本快照记录已发布配置，下架记录表示 API 已停止提供。本片只有版本 1，且下架是单向操作。只为已下架 API 插入记录，因此现有和新发布的版本默认可用，无须回填或更改首次发布事务。

[Flyway V10](../../backend/src/main/resources/db/migration/V10__create_api_unpublication.sql) 新建空表 `api_unpublication`。`api_id uuid PRIMARY KEY` 让每个 API 至多有一条下架记录。`version_number integer NOT NULL DEFAULT 1 CHECK (version_number = 1)` 用于与 `api_id` 组成外键，引用 V8 已有的 `api_config_version(api_id, version_number) ON DELETE RESTRICT`。无需给版本表再添唯一索引。状态投影只需主键，不记录原因、操作者、时间戳或操作流水。以后若支持多版本，需要另行设计；本片不以版本号作为下架命令参数。

管理 GET 在主库只读事务内从版本 1 按 API 编号查来源等元数据，`LEFT JOIN api_unpublication u ON u.api_id = v.api_id`，有版本时由 `u.api_id IS NOT NULL` 得到下架状态。查无版本才返回未找到。管理侧按来源读取完整版本、来源冻结检查和重复首次发布仍按 V8 的来源唯一键查**全部**版本，不使用目录条件。命中历史快照即返回原版本，不写下架表。

下架的 `api-unpublish` 短事务复用主库事务管理器、`READ_COMMITTED` 和 5 秒超时。步骤如下。

1. 在同一物理事务先 `ManagementAuthority.lockAndCheck(actor, expiresAt)`。锁内复核前不得按编号读状态，即使重复命令也如此。
2. 用管理 GET 相同的单条投影取得版本及状态。没有版本就结束为未找到；已下架就返回读到的状态；仅对 `PUBLISHED` 执行 `INSERT INTO api_unpublication(api_id) VALUES (?)`。插入一行后以本次读取的版本元数据构造 `UNPUBLISHED` 回执。管理锁串行化所有此类写入。约束异常按写入失败处理。
3. `TransactionTemplate.execute` 正常返回才交付预备结果。锁内身份拒绝按现有管理异常处理。回调中的数据库故障设置 `rollbackOnly`，待结束结果确认后答复。无法开启事务或确认回滚为 `API_UNPUBLISH_FAILED`；结束异常且提交或回滚未经确认时，未知结果优先于回调里的任何预备结果。[命令与恢复](API-HTTP-API.md#api-下架与状态读取计划)

目录列表、目录详情及受理事务读取各自既有投影，以 `v` 表示 `api_config_version`，均在原版本 1 条件上增加 `NOT EXISTS (SELECT 1 FROM api_unpublication u WHERE u.api_id = v.api_id)`。列表在排序和 `LIMIT 51` 之前过滤，两页之间游标指向的 API 即使下架也能继续分页。目录的每条查询各用一个主库语句快照，不锁管理操作。下架提交前已经取到的旧文档可读完，提交后新查询不返回该编号。读取失败仍为各接口原有读取错误。

<a id="旧应用升级计划"></a>
### 旧应用升级

保留 V1 至 V9 原文件。新表为空时，旧版本、草稿、Key 和 Cookie 全部沿用，无须重新发布。切换时先停止旧后端流量和实例，再由新应用迁移并提供服务。即使新表存在，V9 应用也会忽略其中的记录，不能与新后端混服或在下架发生后接回目录和调用流量。升级失败保持入口关闭，修正后以识别下架记录的版本继续。无需实现降级脚本、双写或恢复接口。[升级测试](API-CONFIGURATION-IMPLEMENTATION.md#下架验收夹具计划)

## API 主实体与多版本迁移计划

领域关系见[领域模型](API-DOMAIN-MODEL.md#api-身份与工作草稿的演进已确认尚未实现)。本节是详细设计输入，不是已执行迁移或最终 DDL。

基础切片拟新增 API 主体及同一 API 的当前版本引用，将现有版本 1 与下架事实回填为相应状态。尚未首次发布的草稿保持原身份和数据，不提前生成对外 apiId。现行 V1–V10 不修改；若实施时仍以 V10 为最新，新增 V11。保留原版本、来源外键、修订、快照、调用地址、会话和 Key。旧下架记录不可丢失；切换后只有一个权威生命周期来源，禁止双写产生不一致。先停旧实例及流量，确认迁移成功才开放服务，不允许不识别新状态或版本的旧应用混服。

后续多版本切片需评估版本号约束、来源唯一约束、工作草稿唯一性、当前指针的同 API 引用约束以及下架记录的关联。拟保留每来源最多一个不可变版本，区分可编辑工作来源与已冻结历史来源。版本插入、冻结及指针切换必须原子提交；目录分页先按生命周期与当前版本过滤再限制行数。详细设计须确定 DDL、锁与约束、迁移失败处理、真实旧应用升级及重启断言后才实施。不得以本节替代迁移脚本审查。
