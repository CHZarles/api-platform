# 个人 API Key 数据库设计

本页定义 V9 表结构及事务。[领域规则](API-KEY-DOMAIN-MODEL.md)与[HTTP 契约](API-KEY-HTTP-API.md)分别维护状态和返回含义。迁移随新后端启动执行；代码已包含迁移不表示现有环境已升级。

## 凭证材料

按 [ADR-0010](adr/0010-api-key-storage.md)，使用 JDK `SecureRandom` 独立生成 32 字节随机值，经不带填充的 Base64url 编码，前置 `apk_`。完整值为 47 个 ASCII 字符，包含 256 位随机熵。公开 UUID 不参与生成秘密。

只保存完整值 ASCII 字节的 SHA-256 摘要，不截断、不保存可逆密文，不使用登录密码的 Argon2id，也不增加 pepper 或密钥服务。完整值只在本次请求的候选材料及成功回执中短暂存在，不进入实体、会话、日志或错误。生成失败不产生记录；摘要唯一冲突按创建失败处理，不自动循环创建。

`ApiKeyVerifier` 按完整凭证的 SHA-256 定位现有唯一摘要，并复核撤销状态和账号启用状态。格式校验见[调用 HTTP 接口](INVOCATION-HTTP-API.md#入口与凭证)，锁内查询见[受理事务](INVOCATION-IMPLEMENTATION.md#受理事务与数据读取)，不改变本页的存储结构。

## V9 数据字典

[V9__create_api_key.sql](../../backend/src/main/resources/db/migration/V9__create_api_key.sql) 创建空表 `api_key`。V1–V8 保持不变，不回填账号或会话，不更改序列化身份。按 [ADR-0011](adr/0011-spring-data-jpa.md)使用 `platform.api.key.ApiKey` 实体映射；Flyway 管结构，Hibernate 仅校验。

| PostgreSQL 列 | 空值与约束 | Java 映射 |
| --- | --- | --- |
| `id uuid` | 非空，主键 `pk_api_key`；无默认值，由创建请求提供 | `UUID`，`@Id`，无生成器 |
| `owner_id bigint` | 非空，外键 `fk_api_key_owner` 指向 `platform_user(id)`，`ON DELETE RESTRICT` | `long`，标量映射，不加载用户实体 |
| `secret_digest bytea` | 非空，`CHECK (octet_length(secret_digest) = 32)`，唯一约束 `uk_api_key_secret_digest` | `byte[]`，不使用 `@Lob`，不进入公开 DTO |
| `created_at timestamptz` | 非空，无数据库默认值；创建时由应用时钟赋值 | `Instant`，截断至微秒后写入和返回 |
| `revoked_at timestamptz` | 可空；只从空值变为首次撤销时间 | `Instant`，应用时钟，微秒精度 |

增加索引 `ix_api_key_owner_id`，列顺序为 `(owner_id, id)`，支持个人清单及按编号定位。主键防止重复编号产生多份凭证，摘要唯一约束防止不同记录共享同一秘密。没有完整值、秘密前缀、角色、认证版本、到期、可恢复状态或独立操作记录列。

不增加 `revoked_at >= created_at` 约束，避免墙上时钟回拨阻止撤销；排序按 UUID，不依赖时间。时间由本次事务中的同一应用时钟取得，不以时间推断不同请求的顺序。

## 事务与身份复核

创建与撤销分别使用 `api-key-create`、`api-key-revoke` 的 `TransactionTemplate`，`READ_COMMITTED`、5 秒超时，复用主数据源与既有 JPA 事务管理器。实体操作和 `JdbcTemplate` 必须参加同一物理事务。

新增身份侧 `PersonalKeyAuthority.lockAndCheck(actor, expiresAt)`。它复用同包 `ManagementAuthority.lockAndCheckExpiry` 取得现有事务咨询锁 `(348345, 1)` 并核对固定期限，再从主库确认操作人 `enabled`、`role='USER'`、非待改密及 `auth_version` 与会话一致。失败传播既有身份拒绝，不按 Key 错误吞掉。原管理权限方法及所有原调用保持不变。

这使 Key 写入与已有禁用、重置、改密及角色写入使用同一顺序。账号变化先提交则旧身份不能创建或撤销；Key 写入先通过锁内检查则允许完成，后续请求重新鉴权。真正写入前再次调用既有 `checkExpiry`，不因等锁或生成候选值绕过固定期限。不为本切片另设全局锁框架或逐用户锁协议。

### 创建

1. 输入在 HTTP 边界解析为 `CreateKey(UUID id)`。候选凭证在进入事务前生成；失败归类未创建，不记录候选内容。
2. 锁内复核身份、期限，用 `EntityManager.persist` 和 `flush` 插入新实体，永不使用 `save/merge` 更新已有编号。归属只取 `actor.userId`，实体只接收摘要。
3. 用本次实体元数据和候选完整值构造待返回结果。只有 `TransactionTemplate.execute` 正常结束，才交给控制器返回 `201`。不另开查询补回秘密。
4. 已有主键冲突且回滚确认，返回编号冲突。生成器、其他唯一约束或存储错误不得误报为编号冲突。重复编号不替换原摘要、归属或时间，也不返回旧秘密。

实体的专用 `@SQLInsert` 对摘要唯一约束使用 `ON CONFLICT ... DO NOTHING`，避免 PostgreSQL 约束诊断输出凭证摘要。`Expectation.RowCount` 要求恰好插入一行，零行触发失败并回滚，不能成为创建成功。公开编号主键冲突仍单独识别。该 SQL 依赖实体可插入属性的绑定顺序，修改映射或升级 Hibernate 时须重跑创建与两类冲突测试。

### 撤销

锁内复核后，执行带 `owner_id`、`id` 和 `revoked_at IS NULL` 条件的参数化 UPDATE，将首次撤销时间设为本次时钟值，并 `RETURNING id, created_at, revoked_at`。只读出元数据。

更新零行时，在同一事务按当前用户及编号读取元数据：已撤销则返回原记录；没有记录则未找到。所有成功或未找到结果均等事务正常结束后答复。不得通过查全局编号补查归属，不对受管实体设置脏字段导致后续 flush 覆盖撤销时间。

### 结果分类

回调内持久化、数据访问及事务异常设置 `rollbackOnly`，外层等待事务结束。无法开启事务或已确认回滚归类明确失败；事务完成阶段无法证实提交或回滚归类结果未知。即使回调已准备好成功、冲突或未找到，也不能覆盖事务结束失败。复用既有写事务的分类方式，不增加可重放完整值缓存或自动重试。

## 只读与部署

列表与按编号读取各使用独立主库只读事务 `api-key-read`，`READ_COMMITTED`。投影只含 `id`、`created_at`、`revoked_at`，每条查询始终带 `owner_id = 当前会话用户`，不取摘要再删除字段。

列表按 `id` 升序，首屏或 `id > after` 最多读取 51 行，返回前 50 行，第 51 行只决定游标。包含已撤销项，不提供删除。按编号读取以 `owner_id` 和 `id` 定位，与分页无关。读取失败不能降为空集合或不存在。

读取不取得写锁，沿用目录的每请求鉴权与在途读语义。未提交的创建不可见；未提交的撤销可以读到旧的空撤销时间。之后的新请求读取已提交状态，不保持跨页快照。并发创建的 UUID 可能落在旧游标之前，用户可回首页读取；按原编号核对不受此影响。

先部署执行 V9 的新后端，再开放前端入口。加入新组件与实体扫描；不改变已有账号、会话或草稿映射。旧 V8 应用不提供这些新端点，不把数据库升级测试当作新旧应用混用验收。
