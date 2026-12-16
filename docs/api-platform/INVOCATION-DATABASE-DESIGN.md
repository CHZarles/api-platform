# API 调用记录数据库设计

本页定义 #7 的 V18 结构、记录写入与查询事务。表、两阶段写入和本人查询已实现；真实 V17 → V18 升级及重启验收尚未完成。业务范围见[记录需求](PRODUCT-SCOPE.md#调用记录需求分析)，公开字段见[记录契约](INVOCATION-HTTP-API.md#调用记录契约计划)，组件与顺序见[实施设计](INVOCATION-IMPLEMENTATION.md#调用记录实施设计计划)。

## V18 数据字典

[V18__create_api_invocation_record.sql](../../backend/src/main/resources/db/migration/V18__create_api_invocation_record.sql) 创建空表 `api_invocation_record`。V1 至 V17 原文件保持不变，不从现有进程日志回填历史调用。

| PostgreSQL 列 | 约束与用途 |
| --- | --- |
| `id uuid` | 主键 `pk_api_invocation_record`，无默认值。使用调用入口由平台新生成的请求 UUID，对应原调用的 `X-Request-ID`，不接受调用者指定。 |
| `owner_id bigint` | 非空，外键 `fk_invocation_record_owner` 指向 `platform_user(id)`，`ON DELETE RESTRICT`。归属取本次有效 Key 的持有人。 |
| `api_id uuid`、`version_number integer` | 均非空，版本为正整数。复合外键 `fk_invocation_record_version` 指向 `api_config_version(api_id, version_number)`，`ON DELETE RESTRICT`。绑定受理时的历史版本，不引用主体的当前版本。 |
| `started_at timestamptz` | 非空。控制器进入时取应用 UTC 时钟，截断到微秒；排序和时间筛选均用此列。 |
| `state varchar(16)` | 非空，只允许 `UNCONFIRMED` 或 `COMPLETED`。新记录明确写入 `UNCONFIRMED`，不设置数据库默认值。 |
| `http_status integer` | 未确认时为空；完成时为平台本次形成的 HTTP 状态，200 至 599。 |
| `response_source varchar(8)` | 未确认时为空；完成时只允许 `platform` 或 `upstream`。 |
| `duration_ms bigint` | 未确认时为空；完成时非负且不超过 9007199254740991。来源为单调时间差，不由两次墙上时间相减。 |
| `error_code varchar(40)` | 未确认时为空；完成时按[公开结果映射](INVOCATION-HTTP-API.md#记录的结果分类)使用固定类别，成功为 null。不保存错误消息或异常文本。 |
| `upstream_attempted boolean` | 未确认时为空；完成时必有。false 表示受理字段或方法拒绝，没有调用网络客户端；true 表示已进入一次网络执行，不证明上游收到或处理请求。 |

不保存 Key 编号、摘要、完整值、Token、上游地址、字段名值、请求或响应正文、完整 HTTP 头、用户名或 API 名称副本。查询不联表加载版本配置或凭证，只读取记录元数据。

`ck_invocation_record_result` 使用显式 `IS NULL` 与 `IS NOT NULL` 检查状态组合，不能依赖 SQL CHECK 对 NULL 的隐式通过。

- `UNCONFIRMED` 的五个结果列 `http_status`、`response_source`、`duration_ms`、`error_code`、`upstream_attempted` 均为 NULL。
- `COMPLETED` 的状态、来源、耗时、执行标记均非空。`upstream` 必须为 `upstream_attempted=true`；2xx 时错误类别为空，4xx 或 5xx 时类别为 `UPSTREAM_HTTP_ERROR`，且不得是调用契约拒绝的 401、405、206 或 3xx。
- `platform` 的状态、类别与执行标记必须匹配[结果映射](INVOCATION-HTTP-API.md#记录的结果分类)。405、400、422 对应 `upstream_attempted=false`；502、504、500 对应 true。未确认的记录不能补出一个平台失败结果。

按 [ADR-0011](adr/0011-spring-data-jpa.md)，`InvocationRecord` 使用 JPA 实体映射，标量保存用户和版本编号，不增加实体关系、级联或双向集合。初始记录用 `EntityManager.persist` 与 `flush` 写入，不以 `save/merge` 更新已有请求编号。Flyway 管结构，Hibernate 只校验。

实体的编号使用 `UUID`、用户编号使用 `long`、版本使用 `int`、开始时间使用 `Instant`。状态、来源和错误类别使用字符串枚举映射，不能用枚举序号落库。可空结果列映射为 `Integer`、`Long`、`Boolean` 或可空枚举，不能用基本类型默认的 0 或 false 代替未确认。查询投影同样保留 NULL；`owner_id` 转成十进制字符串后返回。

## 访问与索引

新增 `(owner_id, started_at DESC, id DESC)` 和 `(started_at DESC, id DESC)` 两个索引，分别服务本人列表及计划中的管理员全局时间列表。主键用于唯一请求定位与结果更新。管理员其他可选条件计划用参数化 SQL 与时间范围组合，是否增加 API 或状态索引留给实际查询测量。

列表固定按 `(started_at, id)` 降序，使用同一对值作为游标，最多查 51 行、返回前 50 行。UTC 时间可能相同，UUID 负责稳定区分。下一页使用严格小于关系，不使用 OFFSET，不假设 UUID 自身有时间顺序。

本人查询的 SQL 始终含 `owner_id = 当前会话用户编号`。后续管理员查询的可选用户、API、状态、开始时间及游标条件须逐项绑定，不能拼接提交的 SQL、列名或排序。状态筛选只匹配已确认的 `http_status`，不把 NULL 当作失败状态。

只读事务为 `invocation-record-read`，复用主数据源、READ_COMMITTED 和 5 秒超时，不取管理锁。一次 SQL 读取记录白名单；事务正常结束后才返回结果。映射或事务失败整体返回读取失败，不能交付部分列表。

每页是本次主库读的结果，不保持跨页快照。已提交记录可在下一次请求读到；在途结果可从未确认变为完成。刷新从第一页开始，不能用旧游标寻找新记录。时间筛选按 `started_at` 的 `[from,to)`，不按完成时间或当前 API 状态筛选。

## 初始记录与受理事务

沿用 `invocation-admit` 的管理咨询锁、READ_COMMITTED、5 秒时限与同一 JPA 事务管理器。现有 `JdbcTemplate` 复核与 `EntityManager` 插入必须参加同一物理事务。

1. 锁内确认 Key/账号资格并完整装载在线版本，包括 Bearer 解密。此前的拒绝不创建记录。
2. 按请求编号插入 `UNCONFIRMED` 并 flush。插入必须成功，主键冲突也作为受理失败，不合并记录、不改旧归属。
3. 继续方法与业务字段校验，以内存结果区分可执行调用和需要记录的拒绝。拒绝不能抛出事务回调导致初始记录回滚。
4. 事务正常结束后，才允许结束拒绝记录或执行一次上游请求。任何插入、flush、回滚或提交确认故障返回现有 `503 INVOCATION_READ_FAILED`，不带版本头，零上游请求。

提交确认丢失时可能已存在未确认记录，但不能据此转发或补记预备的 422 等结果。此时客户端实际得到 503，而业务输入校验结果尚未对外确定。不开第二个事务猜测初始提交，不自动重试插入或上游。

## 结果写入

结果形成后，在写响应前执行独立 `invocation-record-finish` 短事务。复用主事务管理器，READ_COMMITTED、5 秒超时；受理事务必须已经结束，不持有管理锁，也不再次查询 Key、账号或当前 API 版本。

按主键与 `state='UNCONFIRMED'` 条件原子 UPDATE，写入结果字段和 `COMPLETED`。不要把已加载的初始实体跨事务传递后 merge。恰好更新一行且事务正常结束，才确认结果记录成功；零行、异常、回滚或提交确认丢失都报告固定记录故障事件。

记录故障不替换已形成的调用响应，不增加上游请求，不回滚已经完成的网络行为。最终写入确认丢失时数据库可能已经完成，以之后的查询为准；否则保留未确认行。不把故障改写为调用 503，不用故障自身覆盖原 200、422、502 或 504。

未确认可能表示在途、初始提交确认丢失、进程中断或结果写入失败。结果字段均为空，不能假定其执行阶段。首版不增加恢复队列、后台重放、超时改判或人工改结果端点。

## 升级与验收

先停止 V17 入口新请求，排空已受理请求并停止旧实例，再由新后端执行 V18，完成检查后开放入口。不混用会漏写记录的 V17 实例与新实例。新增表不改已有用户、会话、Key、主体、草稿、版本或历史回执，不宣称补齐升级前记录。

结构验收覆盖主键、用户及版本外键、状态组合、结果映射和索引。用迁移中途故障证明建表、约束、索引和 Flyway 版本一起回滚，再在同库重试。

真实升级用 V17 JAR 通过 HTTP 写入账号、Key、NONE/Bearer API 与历史版本样本，停旧进程后升级。用旧 Key 调用并查询新记录，重启新 JAR 后核对记录、原会话和配置历史。固定线上旧版本样本来自已交付的 V17 后端，不用新代码降 Flyway 版本伪装旧应用。部署、备份与生产切换另按现有[开发指南](DEVELOPMENT.md)执行。
