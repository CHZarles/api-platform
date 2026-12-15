# API 配置数据库设计

本页定义草稿、API 主体、配置版本及生命周期的数据字典、索引、迁移及事务。迁移包含 [V17 上游 Bearer](#v17-上游-bearer-设计)。真实 V16 升级、迁移失败回滚与重试、Bearer 重启由 [打包验收](../../backend/src/test/java/platform/identity/ApiBearerPackagedIT.java)验证。业务规则见[领域模型](API-DOMAIN-MODEL.md)，外部响应见 [HTTP 契约](API-HTTP-API.md)。

<a id="首次保存的迁移与映射"></a>
## 草稿表

[V6](../../backend/src/main/resources/db/migration/V6__create_api_draft.sql)创建 `api_draft`，[V7](../../backend/src/main/resources/db/migration/V7__add_api_draft_revision.sql)增加内部修订。Flyway 管理结构，Hibernate 在启动时校验映射。[ADR-0008](adr/0008-flyway-migrations.md) · [ADR-0011](adr/0011-spring-data-jpa.md)

已合入的 #44 追加 [V12](../../backend/src/main/resources/db/migration/V12__add_api_working_drafts.sql)，增加下方的永久来源归属与活动槽；V1 至 V11 原文件保持不变。运行验收结果见 Issue #43 和 CHANGELOG，不代表生产迁移已经执行。

| PostgreSQL 列 | 空值及约束 | Java 映射 |
| --- | --- | --- |
| `id uuid` | 非空，具名主键 `pk_api_draft`，无数据库默认值 | `UUID`，由创建者提供的编号，JPA `@Id`，无生成器 |
| `name varchar(128)` | 非空，`char_length(name) > 0`，允许重复 | `String name` |
| `description varchar(4096)` | 可空 | `String description` |
| `method varchar(8)` | 可空，已填值为 `GET`、`POST`、`PUT`、`PATCH` 或 `DELETE` | `String method` |
| `upstream_base_url text` | 可空 | `String upstreamBaseUrl` |
| `upstream_path text` | 可空 | `String upstreamPath` |
| `input_fields_json text` | 可空，非空时为按顺序编码的 JSON 数组 | `String inputFieldsJson`，保存时编码已校验的字段描述，读详情时解码。`NULL`、`[]`、`[{}]` 含义不同。 |
| `upstream_auth varchar(8)` | 可空，已填值为 `NONE` 或 `BEARER`，与密文组合受 [V17](#v17-上游-bearer-设计)约束 | `String upstreamAuth` |
| `upstream_token_ciphertext bytea` | 可空，无默认值，格式及归属见[密文格式](#密文格式与归属) | 内部 `byte[] ciphertext`，复制后使用，不进入响应 |
| `timeout_seconds integer` | 可空，已填值在 1 至 120 之间 | `Integer timeoutSeconds` |
| `request_example text` | 可空 | `String requestExample`，逐字符保存 JSON 源文 |
| `response_example text` | 可空 | `String responseExample`，逐字符保存 JSON 源文 |
| `revision bigint` | 非空，默认 0，`CHECK (revision >= 0 AND revision <= 9007199254740991)` | `long revision`，`insertable=false, updatable=false`。数据库默认值和条件 UPDATE 管理，不使用 `@Version`。 |
| `owner_api_id uuid`, `base_version_number integer` | 同时为空或同时非空，工作来源永久归属和正整数基准；复合外键见[工作来源存储](#工作来源的存储提案)。旧行均为空。 | `UUID ownerApiId`、`Integer baseVersionNumber`，JPA 只读映射，工作来源由 JDBC 插入。 |

数据库对方法、认证和超时使用 `CHECK`。HTTP 边界负责其余[字段格式](API-HTTP-API.md#创建字段)。所有可空列均无默认值。实体用 PostgreSQL `text` 映射长字符串，避免 `@Lob` 的大对象标识映射。本表没有调用地址、凭证明文、发布版本、状态转换列或名称唯一约束。旧初始来源读视图仍返回 `status=DRAFT`；工作来源由新入口返回 EDITABLE 或 FROZEN，冻结的唯一事实是来源版本的存在。

编号是详情和分页唯一查找键。主键 B-tree 支持按编号升序向后读取。旧列表先限定 owner/base 均为空，再只投影编号与名称，按游标查询 `id > :after` 或从首项开始，最多取 51 行以判定下一页。无需读示例。

## 写入与读取

创建用名为 `api-draft-create` 的 `TransactionTemplate`，隔离级别 `READ_COMMITTED`，超时 5 秒，与现有管理写入一致。HTTP 输入先解析为已校验的草稿。事务使用现有主数据源和 JPA 事务管理器，`JdbcTemplate` 权限检查必须参加同一物理事务。

1. 调用 `ManagementAuthority.lockAndCheck(actor, expiresAt)`。取得事务咨询锁 `(348345, 1)` 后复核应用时钟、账号启用、管理员角色、非待改密及认证版本。若撤权、禁用、重置或到期先发生，按身份错误退出。草稿先取得锁并通过检查时，可先提交，后续失权的会话无法再查阅。
2. 先检查指定编号是否已存在，再按[凭据保存规则](API-CONFIGURATION-IMPLEMENTATION.md#上游-bearer-配置实施设计)生成密文。对新实体调用 `EntityManager.persist` 和 `flush`，强制执行插入。Spring Data 默认 `save` 对已分配编号可能走 `merge`，这里不得更新已有草稿。两个请求使用同一编号时至多插入一行。两个不同编号可写入同名草稿。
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
| `api_id uuid`, `version_number integer` | 复合主键 `pk_api_config_version`，两列非空。服务端生成平台 API 的 UUID v4。首次版本为 1；V12 将 V8 的固定 1 约束替换为 `CHECK (version_number > 0)`，上限由 integer 和服务加一前检查共同保证。 |
| `source_draft_id uuid` | 非空，外键指向 `api_draft(id)`，删除受 `ON DELETE RESTRICT` 保护。`UNIQUE (source_draft_id)` 命名为 `uq_api_config_version_source_draft`，同时支持按来源查阅。 |
| `source_revision bigint` | 非空，0 至 9007199254740991。取自锁内读到的草稿，发布不递增修订。 |
| `name varchar(128)`, `description varchar(4096)` | 版本保留名称、说明原值。名称非空，`CHECK (char_length(name) > 0)`；说明可空。名称允许重复。 |
| `method varchar(8)`, `upstream_auth varchar(8)` | 非空，方法限定 GET/POST/PUT/PATCH/DELETE；认证限定 NONE/BEARER，并受 [V17](#v17-上游-bearer-设计)组合约束。 |
| `upstream_token_ciphertext bytea` | NONE 时为空，BEARER 时非空；按 API 编号和版本号重新加密，不直接复制来源密文。 |
| `upstream_base_url text`, `upstream_path text` | 非空，分别保存已校验的原点和绝对路径或模板原文。 |
| `input_fields_json text` | 非空。序列化完整的有序字段列表，保留 `[]`。存入前由发布校验检查数组及各行；按来源读整份版本，无需建 JSON 索引。 |
| `timeout_seconds integer`, `timeout_defaulted boolean` | 均非空。生效秒数在 1 至 120 内，`CHECK (NOT timeout_defaulted OR timeout_seconds = 30)`。原草稿超时为空时写 `(30,true)`，显式 30 写 `(30,false)`。 |
| `request_example text`, `response_example text` | 均可空，按已保存 JSON 源文逐字符复制，SQL `NULL` 与内容为 `null` 的文本不同。 |

主键和来源唯一约束自带的 B-tree 覆盖版本查询。版本表只插入新的不可变版本并读取，原记录不覆盖或删除。草稿 PUT 只更新尚无版本的来源。V11 增加主体的当前版本指针，V12 发布新工作来源后原子推进指针；没有发布任务或名称索引。

### 事务与可见性

1. 发布使用 `TransactionTemplate`，命名 `api-draft-publish`，主数据源、`READ_COMMITTED` 和 5 秒超时与修改一致。`ManagementAuthority.lockAndCheck(actor, expiresAt)` 取得已有事务咨询锁 `(348345, 1)`，在同一物理事务复核期限、角色、启用状态、待改密和认证版本。撤权先获锁则拒绝；发布先获锁并通过复核则可提交，之后另一正常管理员仍可读取。
2. 先读取来源并限定 owner/base 均为空；工作来源和缺行返回旧未找到错误。再按来源唯一键读版本，命中即返回原 V1，无须分配编号、重做校验或计算默认值。未命中按已确认 [P-Q1](PRODUCT-SCOPE.md#首次发布的并发确认) 比较来源修订，过时则返回冲突。匹配后才对已保存内容做发布检查。问题一次返回，草稿不变。
3. 通过后在本事务分配 `api_id`，依[主体约束](#基础切片数据字典与约束)先插入主体，再插入不可变 V1，并显式检查延迟复合外键。回执取本次插入的同一组值。确认点是 `execute` 正常完成。获锁的第二次发布将读到相同快照。约束或编号冲突按持久化失败回滚，不凭异常推断发布成功；结果核对由独立 GET 读取已提交快照。
4. 修改与发布共用该锁。PUT 先提交时，发布方按 P-Q1 处理新修订；发布先提交时，迟到的 PUT 按[修改事务](#未发布草稿修改)拒绝改写来源。首次发布不增加修订，已达修订上限的来源仍可发布。
5. 回调内数据库异常标记 `rollbackOnly`，等待事务结束。无法开启或已证实回滚归“本次未发布”；事务结束异常且提交或回滚无法确认归“结果未知”。`flush`、回调预备的成功或拒绝、连接中断均不能单独证明最终状态。沿用创建、修改的身份拒绝传播和结束异常优先级。

结果 GET 用主库只读事务，按 `api_draft.id` 单条 `LEFT JOIN api_config_version`。无来源、来源存在但本次未见版本、读到完整快照、读失败分别映射至[发布契约](API-HTTP-API.md#首次发布)。版本配置全部取自版本列。原编辑 GET 继续读取来源内容及修订，冻结后仍可用于核对保存结果。读取复用每次请求鉴权，不占管理锁。确认提交前的 GET 可以看到无版本，下一次读取可以看到版本 1。已授权在途读取遵循既有读语义。

<a id="目录读取计划"></a>
## 目录读取

目录以 [当前版本读取与可见性](#当前版本读取与可见性) 的主体和版本复合 join 作为唯一来源，不维护目录表或物化副本。旧 V10 数据由 V11 回填，无须重新发布。列表只投影编号与名称，详情只投影原 HTTP 白名单；按 API UUID 升序取 51 行判定后续页。详情按编号直接查阅，不连接草稿。版本值由当前引用决定，不从草稿的 `status:DRAFT` 推断是否发布。

每次目录调用使用主数据源和既有事务管理器，独立只读 `TransactionTemplate` 命名为 `api-catalog-read`，隔离级别为 `READ_COMMITTED`。列表与详情各只执行一条版本查询，不获取管理咨询锁，不复查发布门槛，不重新计算默认值。鉴权与在途读取语义沿用[写入与读取](#写入与读取)。

`input_fields_json` 在数据访问边界解码为完整字段列表，保留顺序和显式 `false`；解码失败、缺失必需成员或无效枚举不能补默认值后返回成功。将这类损坏数据归为读取失败，不重跑全量草稿校验。示例列直接复制文本，未提供的可选列仍为空。读取或事务结束失败均传播至目录的 `503 CATALOG_READ_FAILED`，不返回部分结果。

发布提交前目录查询不可见该行，提交后且未下架时新查询可见；已有版本不可变，详情不会混用不同修订。分页不持有跨请求事务，与并发发布交错时可重新从首页浏览。普通用户目录不调用管理服务的完整版本读取再删字段，而是从查询和返回对象两处限制字段。

<a id="下架记录与可见性计划"></a>
## 下架记录与可见性

版本快照记录已发布配置；`platform_api.status` 是唯一可用性来源。下架是单向操作，保留当前引用、全部版本及冻结来源，不删除 API 或 Key。状态不记录原因、操作者或时间戳。

管理 GET 在主库只读事务内按 API 编号 join 当前版本；来源回执、来源冻结及重复首次发布仍按来源唯一键读版本，不随当前指针或状态改变。下架的 `api-unpublish` 短事务复用主库事务管理器、READ_COMMITTED 和 5 秒超时，锁内先复核权限，之后按[事务与职责](API-CONFIGURATION-IMPLEMENTATION.md#事务与职责)读取及条件更新主体。确认回滚与未知提交继续映射原 503；不自动重发。

目录及调用均按主体 PUBLISHED 及当前版本复合引用读取。下架提交前已完成读取或受理的请求可继续，提交后新请求不能获得下架配置。读取失败仍为原有读取错误。

<a id="旧应用升级计划"></a>
### 旧应用升级

历史 V10 新建稀疏下架表，V11 将其事实迁入主体。升级依[切换顺序](#v10-升级与切换顺序)停旧实例、执行追加迁移并复验。旧 V9 忽略下架记录；旧 V10 依赖已移除的表。均不可接回升级后的库。[升级测试](API-CONFIGURATION-IMPLEMENTATION.md#下架验收夹具计划)

## API 主实体与多版本迁移计划

基础切片实现见 [V11](../../backend/src/main/resources/db/migration/V11__create_platform_api.sql) 及三处 JDBC 服务；交付及验证状态见 [开发日志](../../CHANGELOG.md) 与 Issue #37。依据 [ADR-0022](adr/0022-api-identity-and-publication-lifecycle.md) 与[领域模型](API-DOMAIN-MODEL.md#api-身份与工作草稿的演进已确认尚未实现)。该 V11 基础切片当时只使已有 API 具有独立身份、唯一生命周期和当前版本引用，仍只允许 V1。该基础切片的完整迁移以上述 V11 脚本为准；本页后续工作来源与正整数版本结构对应追加的 V12。

### 基础切片数据字典与约束

V11 新增 `platform_api`，不复制版本配置、名称或来源修订。

| 列或约束 | 定义 |
| --- | --- |
| `api_id uuid` | 非空、主键 `pk_platform_api`；沿用已发布 API 编号；新编号仍在首次发布时分配。无数据库默认值。 |
| `current_version_number integer` | 非空，正整数；引用同一 API 的配置版本。基础切片保持 V8 的 version_number = 1 约束，故有效引用只能为 1。 |
| `status varchar(16)` | 非空，V11 至 V12 的 CHECK 仅允许 PUBLISHED、UNPUBLISHED。[V13](#v13-归档设计)增加 ARCHIVED。无默认状态；首次发布明确写 PUBLISHED。下架保留当前版本引用。 |
| `fk_platform_api_current_version` | 复合外键 (api_id, current_version_number) → api_config_version(api_id, version_number)，ON DELETE NO ACTION，DEFERRABLE INITIALLY DEFERRED。 |
| `fk_api_config_version_api` | api_config_version.api_id → platform_api.api_id，ON DELETE RESTRICT，非延迟。已有主键、来源唯一键、来源外键及配置约束均保留。 |

复合外键防止指针引用另一个 API 的版本；非空及外键防止已提交的主体没有版本。选择延迟检查当前引用，是为了首次发布在同一事务先插入主体、再插入版本，避免允许永久空指针、临时生命周期值或额外事务。版本写入后主动执行 `SET CONSTRAINTS fk_platform_api_current_version IMMEDIATE`，检查通过才构造预备回执；事务确认结束才返回。反向外键禁止无主体版本。管理 API 无删除或改写历史版本的入口。版本内容继续仅插入、读取；SQL 外键不替代来源冻结和服务层不可变规则。所有可达写入由[实施设计](API-CONFIGURATION-IMPLEMENTATION.md#api-主体与后续发布的实施边界计划)控制。

草稿 V6/V7 不新增列、不改 revision 或其默认值。初始草稿仍未关联主体，版本形成后才可通过来源唯一键追溯。旧 `api_unpublication` 只有 api_id 与固定版本 1 两项事实；回填后以主体中的同一编号、UNPUBLISHED 和当前 V1 完整表达。基础切片迁移成功后移除该冗余表，不保留可被误用的第二状态来源；不是删除下架 API 或历史版本，也不凭空添加原因、操作者和时间。若将来允许恢复上架，须另行明确是否保留独立操作历史。

主键索引支持按 API UUID 排序及范围读取；版本复合主键支持精确 join；来源唯一索引支持按来源核对。基础切片不增加名称索引、JSON 索引或额外目录表，也不因假设的未来负载增加索引；性能另按实际测量决定。

### V10 升级与切换顺序

V11 使用 PostgreSQL 16 的事务型 DDL 与 Flyway 追加迁移，保留 V1–V10 原文件和校验和。切换只允许旧后端全部停止后由新后端迁移，不允许滚动混服。

1. 记录旧应用提交、Flyway 已应用版本、目标库与可恢复备份；停止入口的新请求，排空已受理调用与旧管理事务，停止全部旧实例（含可能访问该库的后台进程）。未排空或无法确认无旧写入则不开始。不得以兼容旧客户端推断兼容旧后端。
2. 在单一迁移事务中创建主体表及指向现有版本的复合外键；按版本表全部 V1 记录插入一行主体。按旧下架记录判断 PUBLISHED / UNPUBLISHED，不重新生成 UUID，不从草稿推断状态。
3. 在旧表仍存在时验证回填：主体与版本行数一致；按 api_id 双向反连接均无缺项，指针等于原 version_number；主体 UNPUBLISHED 集合与旧下架集合双向差集为空，其余均为 PUBLISHED。任何校验失败中止迁移；不忽略、不自动补造版本或状态。草稿、版本的所有原列与 Key、账号、会话数据不重写。
4. 在回填后增加版本到主体的反向外键并验证；确认新约束有效后移除旧下架表。上述 DDL、回填、校验及移除须同一事务，要么全部完成，要么回滚。禁止以 IF EXISTS、ON CONFLICT DO NOTHING 等方式掩盖部分执行或不一致。迁移中断时按 Flyway 历史和实际结构确认状态，不手工修改已执行迁移记录。
5. 启动新应用并完成 Flyway、Hibernate 校验及原启动流程；先在关闭的入口内做结构与原 HTTP 行为检查，再开放新流量。升级后的应用不得再查询或写旧下架表。旧 V10 二进制因缺少主体插入且依赖旧表，不能重新接入该库。基础切片仅旧客户端兼容，旧服务端不兼容。
6. 迁移失败保持入口关闭，核对事务、版本与备份后修正并复验；升级成功后的应用故障优先前滚修正。已开始新写入后不得简单还原旧备份造成数据丢失。生产备份/恢复演练、具体权限和切换窗口另行授权，不提供降级脚本或本阶段生产操作。

回填关系的查询形状：

```sql
SELECT v.api_id, v.version_number AS current_version_number,
       CASE WHEN u.api_id IS NULL THEN 'PUBLISHED'
            ELSE 'UNPUBLISHED' END AS status
FROM api_config_version v
LEFT JOIN api_unpublication u ON u.api_id = v.api_id
WHERE v.version_number = 1;
```

迁移将上述投影完整插入主体，使用全部版本/下架记录双向差集、行数与显式延迟引用检查；再添加反向外键及移除旧表。空库须可全量迁移；含同名 API、非零修订、未发布草稿及已下架 API 的 V10 库须无损升级。执行与证据要求见[基础验收计划](API-CONFIGURATION-IMPLEMENTATION.md#基础切片验收计划)。

### 当前版本读取与可见性

管理状态按主体编号单条语句 join 当前版本，返回原字段及主体状态，管理侧不以 PUBLISHED 为过滤条件；来源回执和草稿冻结检查仍按来源唯一键读取全部版本，绝不跟随当前指针。目录/调用先按 PUBLISHED 选择主体，再精确匹配指针，不把每个历史版本当一个 API。读操作和受理各使用其既有白名单，不能把管理完整快照直接公开。目录列表示意：

```sql
SELECT a.api_id, v.name
FROM platform_api a
JOIN api_config_version v
  ON v.api_id = a.api_id
 AND v.version_number = a.current_version_number
WHERE a.status = 'PUBLISHED' AND a.api_id > ?
ORDER BY a.api_id
LIMIT 51;
```

首页省略游标谓词；详情改按编号等值条件并仅选择原 HTTP 白名单。管理状态查询同样按编号等值，不限制状态；调用投影仅取原受理所需的生效字段。连接键必须包含两个字段，不能靠 MAX(version_number)、版本 1 常量或无排序 LIMIT 1 选择当前版本。单条语句快照保证状态及配置一致。现有读取或解码失败仍走读取失败，不以无效数据构造默认配置。分页不承诺跨请求快照；游标指向的 API 下架后仍按 UUID 范围继续。锁及事务顺序由[配置实施](API-CONFIGURATION-IMPLEMENTATION.md#api-主体与后续发布的实施边界计划)与[调用实施](INVOCATION-IMPLEMENTATION.md#当前版本选择的演进计划)维护。

<a id="后续多版本存储演进边界"></a>
### 工作来源的存储提案

以下设计已在 #44 的 [V12](../../backend/src/main/resources/db/migration/V12__add_api_working_drafts.sql)落地，不属于 V11。[工作草稿契约的对外选择](API-WORKING-DRAFT-HTTP-API.md#对外选择)已获用户确认。V1 至 V11 不修改；运行验收与部署状态分别记录。

永久来源归属与活动槽分别存储。`api_draft` 的两列永久记录归属与建立基准，活动槽只保存当前可编辑来源的位置。发布冻结以 `api_config_version` 的来源记录为唯一依据，不另存发布布尔值或发布版本指针。

| 表与列 | 约束和用途 |
| --- | --- |
| `api_draft.owner_api_id` | 可空 UUID。初始来源为空，工作来源永久属于一个既有 API。 |
| `api_draft.base_version_number` | 可空 integer。与 owner 同时为空或同时非空；非空时为正整数，创建后不变。 |
| 两列的复合外键 | `MATCH FULL` 引用 `api_config_version(api_id, version_number)`，禁止删除被工作来源引用的基准版本。成对 CHECK 明确两类来源。 |
| `api_draft` 归属唯一键 | `UNIQUE(owner_api_id, id)`，供活动槽的复合外键引用。保留原 `id` 主键。 |
| `api_working_draft.api_id` | 主键，引用 `platform_api(api_id)`。每 API 至多一个活动槽。 |
| `api_working_draft.draft_id` | 非空 UUID 且唯一。同一来源不能属于两个槽。 |
| 活动槽复合外键 | `(api_id, draft_id)` 引用 `api_draft(owner_api_id, id)`，只能装入本 API 的工作来源，不能装入初始来源。 |

全部外键保持删除限制。工作来源的 owner 和 base 无更新入口。原始配置、修订、当前指针、API 状态与版本快照继续各自持有原有事实。来源在三种合法持久状态中取一项。

| 来源 | 永久归属 | 活动槽 | 来源版本 |
| --- | --- | --- | --- |
| 初始来源 | 两列均为空 | 无 | 未首次发布时无，首次发布后为 V1。 |
| 可编辑工作来源 | 两列均非空 | 唯一匹配槽 | 无。 |
| 冻结工作来源 | 保留原归属与基准 | 不再占槽 | 唯一的下一版本。 |

跨表的“活动来源尚未发布”“未发布工作来源有匹配槽”“新版本与来源属于同一 API”由同一管理锁内的条件写入及行数检查保证，普通 CHECK 不保证这些条件。发现矛盾时失败，不自动删除槽、改变归属或把工作来源当作初始草稿。HTTP 和实际回滚断言必须覆盖所有入口，见[实施提案](API-CONFIGURATION-IMPLEMENTATION.md#工作草稿与再次发布的实施提案)。

新增迁移将 V8 固定 1 的 CHECK 替换为正整数约束，先从 PostgreSQL 目录核实约束名。保留 PostgreSQL integer、版本复合主键、来源唯一约束、全部配置约束和 V11 双向引用。版本上限为 2147483647，服务在加一前拒绝溢出。历史版本只插入和读取，不覆盖或删除。

迁移不回填工作来源，旧草稿新增两列均为空，活动表为空。旧字段、编号、修订、V1、API 状态、当前引用、账号、会话及 Key 不变。新增列、索引、外键和版本约束调整在一个 Flyway 事务内执行，任何一步失败全部回滚。迁移失败应核对 Flyway 历史和实际结构，不修改历史脚本或忽略约束。

升级前停止入口、排空受理请求及管理事务、停止全部旧实例。旧 V11 即使尚未遇到 V2，也会把工作来源误当初始来源，不能与新库混服。新应用完成迁移后以新发布开关关闭的配置验证原接口与工作来源隔离，再按[客户端启用条件](API-WORKING-DRAFT-HTTP-API.md#兼容方案与启用条件)安排开放。已有 V2 后关闭新发布开关不回退当前版本，也不允许接回旧服务端。

升级失败保持入口关闭，按事务结果修正后继续升级；已产生新写入后不简单还原旧备份。生产备份、恢复演练和部署窗口另按实际授权执行。本提案不提供降级脚本、重新上架或回滚操作。

## V13 归档设计

[V13 迁移](../../backend/src/main/resources/db/migration/V13__allow_archived_api_status.sql)只扩展 `platform_api.status` 的检查约束。沿用 `varchar(16) NOT NULL`，允许 `PUBLISHED`、`UNPUBLISHED`、`ARCHIVED`。状态只存一处，无新增表、列、索引或版本行。

在同一 Flyway 事务内，按 V12 的做法从 `pg_constraint` 核对 `platform_api` 上仅涉及 `status`、值域为原两值的唯一 CHECK。V11 未显式命名该约束。找不到或不唯一时终止迁移。只替换该约束，新约束命名 `ck_platform_api_status` 并验证现有行。V1 至 V12 保持原样，不改旧状态、当前版本、外键及历史数据。

### 归档写入与读取

在[管理事务](API-CONFIGURATION-IMPLEMENTATION.md#管理员归档)中读到 `UNPUBLISHED` 后，执行以下条件更新。参数依次为 API 编号和锁内读到的当前版本。必须恰好更新一行，否则回滚。重复归档直接返回真实状态，不执行更新。

```sql
UPDATE platform_api
SET status = 'ARCHIVED'
WHERE api_id = ? AND status = 'UNPUBLISHED' AND current_version_number = ?
```

`api_working_draft` 保留未发布来源的唯一关联。槽表示存在一份未发布工作草稿，写权限由 API 状态决定。删除槽会使按 API 查询丢失草稿，也会破坏既有归属校验。按同一读取快照推导以下结果。

| 工作来源事实 | 主体状态 | 详情 `state` |
| --- | --- | --- |
| 已有对应发布版本，不占槽 | 全部 | `FROZEN` |
| 无发布版本，占本 API 的槽，基准等于当前版本 | 已发布、已下架 | `EDITABLE` |
| 同上 | 已归档 | `READ_ONLY` |

无槽时当前草稿不存在。指定未发布来源却无对应槽、已发布来源仍占槽等矛盾继续按数据故障处理。`READ_ONLY` 不写入数据库。归档不修改 `api_draft`、`api_config_version` 或任何 Key。目录和调用保留 `a.status='PUBLISHED'`，无需增加排除条件。

### 升级验证

先在隔离库验证空库安装和 V12 升级。比较迁移前后业务行及原迁移校验和，验证三种合法状态和非法值拒绝。在替换约束中途注入失败，确认事务回滚后旧约束仍有效且无成功 V13 记录。修正后重试升级。

升级时排空请求并停旧实例。遇到 `ARCHIVED` 时，V12 的管理查询会误报 `PUBLISHED`，工作草稿服务会在读取状态枚举时失败，无法执行保存。禁止新旧实例混写或让旧程序接管已归档数据。确认管理客户端满足[兼容条件](API-HTTP-API.md#api-归档契约)后再开放归档。数据库升级本身不归档任何 API。

<a id="v14-post-方法设计计划"></a>
## V14 POST 方法

Issue #6 的 POST 切片追加 `V14__allow_post_api_method.sql`。V1 至 V13 原文不变。迁移测试及真实 V13 升级验收的执行状态由 Issue #6 记录，不从本设计推断生产已升级。

| 对象 | 变化 |
| --- | --- |
| `api_draft.method` | 保留 `varchar(8)`、可空，CHECK 从仅 GET 扩为 `method IN ('GET', 'POST')`。覆盖初始和工作来源，空值继续表示草稿未填。 |
| `api_config_version.method` | 保留 `varchar(8) NOT NULL`，CHECK 扩为相同值域。历史 GET 版本不更新。 |
| `input_fields_json` | 沿用现有有序描述数组和四成员行，POST 发布写 BODY；GET 写 QUERY。无需新列、表、索引或请求体存储。 |

V6、V8 未给方法 CHECK 显式命名。迁移在同一 Flyway 事务中，从 `pg_constraint` 按所属表、仅涉及 `method` 列、原 GET 值域核实唯一约束，再分别替换为 `ck_api_draft_method`、`ck_api_config_version_method`。不能按名称猜测或匹配其他 CHECK，找不到或不唯一时终止。

只改这两项约束，不重写业务行、来源关系、修订、版本、当前指针、生命周期状态、Key 或会话。字段位置适配仍由发布及存储读取边界检查，不增加重复的 JSON 数据库模式。

升级验收须覆盖空库安装、真实 V13 JAR 写入旧样本后停机升级、两约束替换中途失败的事务回滚、重启和旧数据逐项比较。迁移失败不能留下半个新约束或成功 V14 记录。修复后可重新升级。

升级时排空请求及管理事务并停旧实例，不能让只识别 GET 的 V13 程序与 POST 新数据混服。升级先验证已有 GET 及来源读取，再通过新管理客户端配置 POST；数据库升级本身不转换现有 API。客户端仅需遵循[新增契约](API-HTTP-API.md#post-配置与目录扩展计划)，不需要了解内部类或迁移 SQL。再次发布开关保持既有默认值。

## PATH 与 V16 DELETE 方法设计

PATH 模板使用原 `upstream_path`，字段使用原有序 `input_fields_json` 和 `location:PATH`，无新表、列、索引或请求值持久化。路径与字段的对应关系由发布和存储读取边界校验，不依赖 SQL 正则解析模板。既有业务行和历史版本不重写。

DELETE 追加 V16，仅将 `api_draft.ck_api_draft_method` 和 `api_config_version.ck_api_config_version_method` 扩为 GET、POST、PUT、PATCH、DELETE。保留列长度、草稿可空和版本不可空。两项约束替换处于同一 Flyway 事务，V1 至 V15 字节不变。

真实升级基线为 V15 应用提交 `8d5059d3a403a9c2931fcfa0f76d5d8613257e03`。用旧应用经 HTTP 写入四方法、部分 PATH 定义草稿、账号、会话、Key 和历史回执，完全停旧进程后升级。在新约束之间注入失败，确认旧约束、业务行及迁移历史整体回滚；移除故障后重试。新 PATH 和 DELETE、旧四方法、旧会话和 Key 在重启后均须复验。

PATH 本身无迁移不代表旧程序可读取新模板。升级先排空请求和管理事务、停止所有旧实例，再开放新配置；不得新旧应用混服。数据库升级本身不转换、发布或删除 API，再次发布开关保持默认关闭。未提供生产部署或降级承诺。

<a id="v15-putpatch-方法设计计划"></a>
## V15 PUT/PATCH 方法

追加 [V15 迁移](../../backend/src/main/resources/db/migration/V15__allow_put_patch_api_methods.sql)，仅将 `api_draft` 的 `ck_api_draft_method`、`api_config_version` 的 `ck_api_config_version_method` 扩为 `method IN ('GET', 'POST', 'PUT', 'PATCH')`。V14 已显式命名约束，因此按已确定名称替换，不再扫描或猜测名称。V1 至 V14 原文保持不变。

保持方法列原长度及草稿可空、版本不可空。无新表、列、索引或正文持久化，不更新业务行、版本、修订、指针、生命周期、会话或 Key。BODY 位置及字段规则仍由发布和存储边界检查。

两约束替换处于同一 Flyway 事务。真实 V14 基线固定为 `709bce9da01c3c1d72372143499749f12684cbfc`，先启动旧 JAR 经 HTTP 写 GET/POST 和历史样本，完全停旧进程后升级。在第一项新约束完成、第二项尚未完成时注入失败，确认旧约束、所有业务行和迁移历史整体保留，无成功 V15 记录；移除故障后重新升级并重启，验证新方法及旧样本。

旧应用只识别 GET/POST，升级须排空请求和管理事务、停止所有旧实例，禁止与新方法数据混服。先核对旧接口，再用新管理契约配置 PUT/PATCH。数据库升级不会自行转换或发布 API；再次发布开关仍默认关闭。不提供降级脚本或生产部署。

## V17 上游 Bearer 设计

[V17 迁移](../../backend/src/main/resources/db/migration/V17__allow_upstream_bearer.sql)为 `api_draft` 和 `api_config_version` 各增加 `upstream_token_ciphertext bytea`，可空，无默认值。原 `upstream_auth varchar(8)` 保持草稿可空、版本非空。无需凭据表、索引、已设置标志或 Token 回填。V16 旧行新列均为 NULL。

V6、V8 没有显式命名认证 CHECK。沿用 [V14](#v14-post-方法设计计划) 的 `pg_constraint` 查询，按表、唯一涉及的 `upstream_auth` 列和原 `NONE` 定义定位，未命中或不唯一则中止。同一事务内替换为 `ck_api_draft_upstream_auth`、`ck_api_config_version_upstream_auth`。只允许下表组合。认证未选时显式检查 `upstream_auth IS NULL AND upstream_token_ciphertext IS NULL`，其他分支先检查 `upstream_auth IS NOT NULL`，并按表限定密文，避免 SQL UNKNOWN 放过非法行。

| `upstream_auth` | 草稿密文 | 版本密文 |
| --- | --- | --- |
| NULL | 必须 NULL | 禁止 |
| `NONE` | 必须 NULL | 必须 NULL |
| `BEARER` | NULL 或至少 30 字节 | 非 NULL 且至少 30 字节 |

长度用 `octet_length`。应用校验格式、HTTPS 和认证标签。V1 至 V16 不改，旧行、修订、活动槽、版本、当前指针和生命周期不变。迁移中途失败时两表及 Flyway 历史整体回滚。停旧实例与恢复见[升级准备](DEVELOPMENT.md#上游-bearer-升级准备)。

### 密文格式与归属

平台 Key 只需校验摘要，上游 Token 必须能还原。按 [OWASP 存储建议](https://cheatsheetseries.owasp.org/cheatsheets/Cryptographic_Storage_Cheat_Sheet.html#cipher-modes)选用认证加密。使用 JDK 21 的 [Cipher](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/javax/crypto/Cipher.html) `AES/GCM/NoPadding`、256 位[部署密钥](DEVELOPMENT.md#上游-bearer-升级准备)和 [GCMParameterSpec](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/javax/crypto/spec/GCMParameterSpec.html) `(128, iv)`。明文为经过校验的 ASCII Token，不含方案名。存储字节按顺序为 `0x01`、每次加密用 `SecureRandom` 新取的 12 字节 IV、非空密文、16 字节标签。不得复用 IV。

加解密均先调用 `updateAAD` 绑定下列 UTF-8 文本，再用 `doFinal` 一次处理全部数据。花括号替换为小写规范 UUID 和无前导零十进制版本号。最后不加换行。

- 草稿用 `bearer/1/draft/{draftId}`。
- 版本用 `bearer/1/version/{apiId}/{versionNumber}`。

同一草稿保持 Token 时解密验证后沿用原密文。发布从来源修订转到目标版本，新工作草稿从当前版本转到新来源修订 0。跨行复制都需解密并按新归属重新加密。绑定只保护凭据的行归属，不保证其他列完整性或防止同一草稿旧密文重放。清除只把本草稿列写为 NULL，不抹除冻结来源、历史版本或备份。
