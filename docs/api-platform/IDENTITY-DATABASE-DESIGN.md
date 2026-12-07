# 内部身份数据库设计

本文定义数据表、约束、事务和持久化映射。表结构见 [V1 初始化迁移](../../backend/src/main/resources/db/migration/V1__create_platform_user_and_bootstrap_state.sql)、[V2 会话迁移](../../backend/src/main/resources/db/migration/V2__create_spring_session_tables.sql)、[V3 账号状态迁移](../../backend/src/main/resources/db/migration/V3__add_account_status.sql)和 [V4 待改密迁移](../../backend/src/main/resources/db/migration/V4__add_must_change_password.sql)。业务含义见[领域模型](IDENTITY-DOMAIN-MODEL.md)，HTTP 行为见[接口契约](IDENTITY-HTTP-API.md)，验收结果见 [Issue #2](https://github.com/CHZarles/api-platform/issues/2) 和 [Issue #3](https://github.com/CHZarles/api-platform/issues/3)。

当前源码及迁移覆盖 V1～V5。密码写入事务见[切片 2](#切片-2-迁移和事务设计)，V5 和角色写入事务见[切片 3](#切片-3-角色变更记录与事务)。

## 用户表 platform_user

每行表示一个内部用户账号，对应 JPA 实体 `PlatformUser`。管理员和普通用户共用此表。

### 数据字典

| 字段 | SQL 类型 | Java 类型 | 可空 | 生成或赋值 | 业务含义与依据 |
| --- | --- | --- | --- | --- | --- |
| id | BIGINT identity | Long | 否 | 数据库生成，JPA IDENTITY | 已确认的稳定用户标识，主键 |
| username | VARCHAR(64) | String | 否 | 初始化配置或管理员输入 | 唯一登录名，1～64 Unicode 码点，区分大小写 |
| password_hash | VARCHAR(512) | String | 否 | 密码编码器生成 | 保存 Argon2id 算法、参数、随机盐和摘要的完整编码，512 为已确认存储容量 |
| role | VARCHAR(16) | Role 枚举 | 否 | 后端显式赋 ADMIN 或 USER | 每个账号恰好一个角色，JPA EnumType.STRING，16 为已确认列长度 |
| enabled | BOOLEAN | boolean | 否 | 迁移和创建时为 true | 账号是否启用 |
| auth_version | BIGINT | long | 否 | 迁移和创建时为 0 | 认证状态版本，非负；每次实际状态变更递增 |
| must_change_password | BOOLEAN | boolean | 否 | 迁移和创建时为 false | 重置后必须先更换密码；与启用状态和角色独立 |

密码输入长度与摘要列容量分别校验。编码器参数变更时，应检查完整编码仍能保存到摘要列。

主键采用数据库生成的 `BIGINT`，当前单数据库部署不需要跨节点分配标识。应用生成 UUID 可减少对数据库序列的依赖，但会增加键和索引空间，本任务没有该需求。当前角色固定为两种，使用字符串列和检查约束即可；引入可扩展角色模型时再评估独立角色表。

### 键、约束及索引

| 名称 | 定义 | 保障 |
| --- | --- | --- |
| platform_user_pkey（PostgreSQL 自动命名） | PRIMARY KEY (id) | 稳定且唯一的记录标识 |
| uk_platform_user_username | UNIQUE (username) | 完全相同的用户名最多一行，包含并发写入 |
| ck_platform_user_username_length | CHECK (CHAR_LENGTH(username) BETWEEN 1 AND 64) | 拒绝空用户名，保护存储长度边界 |
| ck_platform_user_role | CHECK (role IN ('ADMIN', 'USER')) | 仅保存已确认的角色值 |
| ck_platform_user_auth_version | CHECK (auth_version >= 0) | 认证版本不为负数，递增溢出时由数据库拒绝更新 |

各列声明 NOT NULL。数据库通过主键和唯一约束建立相应索引，当前账号查询按 ID 或用户名进行。角色由应用显式赋值，数据库不设置角色默认值。

用户名查询和唯一约束必须使用同一套大小写敏感、精确字符串比较语义。V1 迁移继承数据库默认排序规则。部署时应核对数据库编码和排序规则，并用 `Alice`、`alice`、精确重复和 Unicode 用户名验证比较行为。

用户名首尾空白及控制字符规则由后端执行，网页按原值提交并展示字段错误。数据库长度约束提供附加保护。密码摘要由编码器生成，登录时按该列保存的参数验证。

### 概念到存储的映射

用户、当前密码凭证及单个角色共同映射到 platform_user 的一行。该映射符合当前一对一凭证关系，创建账号时一次插入即可保存这三部分。会话由 Spring Session 表持久化，一个用户可以有多个已认证会话，具体映射见下文的会话表与属性表。

### 写入与失败行为

| 操作 | 写入 | 事务与失败处理 |
| --- | --- | --- |
| 首个管理员初始化 | INSERT，role 为 ADMIN | 与初始化完成标记在同一事务提交，失败全部回滚 |
| 管理员创建普通用户 | INSERT，role 为 USER | 提交后才返回成功；唯一约束冲突和事务结果由接口层映射 |
| 按需升级密码摘要 | 按 id、旧 password_hash 和首次 auth_version 条件 UPDATE | 避免覆盖并发凭证变更，条件不匹配时按认证流程重新核对 |
| 管理员禁用或重新启用账号 | 按 id 更新 enabled 并递增 auth_version | 状态实际改变才写入；与开户共用下文的管理写入事务协议 |
| 重置或强制改密 | 同时替换摘要、待改密标志并递增 auth_version | 与状态写入共用管理锁；提交后全部原会话失效 |

初始化与创建账号使用相同用户名和密码规则。开户遇到临时数据库故障时，持久化层必须区分已确认回滚和提交结果未知；HTTP 响应与用户恢复动作见[接口契约](IDENTITY-HTTP-API.md#错误及处理顺序)。提交时连接中断本身不足以证明回滚。摘要及密码输入均不出现在普通错误响应或日志中。

摘要更新影响零行时，重新读取账号，核对用户 ID、启用状态、首次认证版本和当前摘要。仅在版本未变且当前摘要仍接受本次密码时继续最终认证复查。若仍需升级，以新读取的摘要及同一首次版本再试一次。再次发生冲突时按摘要更新失败处理。

### 切片 1 迁移和事务设计

V3 Flyway 迁移为已有账号设置 `enabled = true`、`auth_version = 0`，两列 `NOT NULL`，版本列加非负检查。新账号使用相同初始值。状态没有实际变化时不增加版本；状态发生变化时，在同一条 `UPDATE` 中写状态并递增版本，失败时均回滚。版本达到 `BIGINT` 上限时拒绝写入并按已回滚故障处理，不得回绕。

管理员写入使用 PostgreSQL `READ COMMITTED`，事务超时为 5 秒。在同一物理事务内用独立的第一条 SQL 获取固定的事务级 advisory lock，保留键 `(348345, 1)` 由 `ManagementAuthority` 集中使用。取得锁后先按当前时间复核会话期限，再用后续查询读取操作人和目标的已提交状态。查询使用主库投影，避免使用锁等待前读到的实体。开户也遵守相同协议，按操作人 ID 确认账号仍启用、角色为 `ADMIN` 且与会话版本相同。写入结果按[切片 1 HTTP 契约](IDENTITY-HTTP-API.md#切片-1查看和改变账号状态)映射。

状态修改事务在锁内复核操作人并检查目标存在与自我禁用。操作人必须是已启用、无需改密的 `ADMIN`。只允许禁用其他账号，因此提交后至少还剩操作人一名有效管理员。实际状态变化时仅更新目标的 `enabled` 和 `auth_version` 两列，保留并发密码摘要升级写入的 `password_hash`。在同一事务内获取该次操作的目标账号响应字段，提交确认后才能返回成功。明确拒绝或回滚时，账号和版本保持原值。提交结果未知时，数据库可能已完成更新。锁在提交或回滚时自动释放。后续授撤权也须在同一锁内检查有效管理员下限。

认证读取按用户 ID、`enabled` 和 `auth_version` 查询主库，使用凭证验证时的版本与当前记录比较，不按用户名或 Spring Session 的 principal 索引推断全部会话。受保护请求同样查询主库，不使用可能延迟的只读副本或状态缓存。登录最终复查、会话保存和过滤器的调用顺序见[登录流程](ISSUE-2-IMPLEMENTATION.md#登录流程)，与禁用交错时的处理见[切片 1 关键顺序](ISSUE-3-SLICE-1-DESIGN.md#关键顺序)。

升级部署须先停止所有旧应用实例和管理写入，完成迁移后再启动新版本；旧版本不能与新版本同时提供流量，因为旧版本不会校验版本或遵守管理写入锁。保留旧会话数据。新 `SessionPrincipal` 保持原 `serialVersionUID`，新增基本类型 `long authVersion`，旧序列化数据读取为 0，匹配迁移后的初始版本。回退到旧版本后不要求支持账号禁用：旧版本不检查启用状态，可能允许已禁用账号登录。新版本会话与旧版本的兼容性也不在本切片保证范围内。部署前备份并在演练环境验证迁移和旧 Cookie；本段不声称已完成部署。

### 切片 2 迁移和事务设计

V4 为存量账号增加默认 `false` 的待改密字段，保留 V3 的版本及非负约束。字段见上方数据字典，`PlatformUser` 映射同名列。禁用后仍可保留待改密状态，无需组合约束或新索引。只有当前摘要占用 `password_hash` 一列。

`SessionPrincipal` 保留 `serialVersionUID = 1L`，基本类型 `boolean mustChangePassword` 在 V4 前的序列化身份中读为 `false`，匹配存量账号。原 `authVersion` 和固定截止时间直接沿用。V4 后的重置照常使这些旧身份版本过时。登录读取的账号、凭证、版本、待改密标志来自同一条主库记录。升级须先停止旧实例；旧应用不执行待改密限制，不能与新版本混用。

两种密码写入都使用[切片 1 的管理事务协议](#切片-1-迁移和事务设计)。先取得相同 advisory lock，再读主库。开户、禁用、启用及重置在锁内复核操作人时增加 `NOT must_change_password` 条件。有效管理员执行禁用或重置只能作用于其他人，自己的记录在本事务中始终满足有效管理员条件；因此每次成功提交都有这名管理员保底，无需扫描全表计数。对已禁用或待改密管理员的操作也适用这一证明。

| 写入 | 锁内检查 | 同一条参数化 UPDATE 的结果 |
| --- | --- | --- |
| 管理员重置 | 锁内核对操作人和期限，再查目标 ID，拒绝自我重置。用编码器 `matches` 比较候选值和目标当前摘要。 | 按目标 ID 设置 `password_hash`、`must_change_password = TRUE`、`auth_version = auth_version + 1`。允许已禁用目标。 |
| 受限会话设置新密码 | 先取同一锁并核对期限。按会话用户 ID、`enabled`、`must_change_password` 和原 `auth_version` 读取当前摘要。缺行即会话失效。用 `matches` 比对新密码与该摘要。 | 按同一组条件更新摘要，设置 `must_change_password = FALSE` 并递增版本，须恰好更新一行。待改密管理员自此重新计入有效管理员。 |

两个操作均在校验长度后、取锁前用现有 `PasswordEncoder.encode` 生成新摘要，缩短持锁时间。在锁内比对发现同值时结束请求，不写任何列。写入前再次检查固定截止时间。版本溢出、SQL 错误或编码失败且尚未提交时按本次写入失败处理。每笔成功提交只递增一次版本；服务端在事务提交确认后响应。两次改密、改密与再次重置、改密与禁用都按同一把锁的取得顺序复核。先提交的新版本使旧会话提交的改密失败；管理员后取得锁且仍有权限时可以再次重置或禁用。逻辑撤销由版本保证，无需在凭证事务中删除 Spring Session 记录。

登录期间的摘要升级沿用独立短事务。条件更新限定 `id = ? AND password_hash = ? AND auth_version = ?`，其中版本取自首次验证的凭证快照，只写摘要。升级先写成功，重置随后替换摘要并递增版本；重置先提交，旧升级写零行。冲突后重新读取账号时，若 ID 或**首次版本**变化、账号禁用或密码不匹配，拒绝登录。相同版本的并发升级才可沿用已有的一次重试。最终复核始终使用首次版本。摘要升级成功本身不改变待改密标志和版本。验收交错见[切片 2 验收数据](ISSUE-3-SLICE-2-DESIGN.md#验收数据与断言)。

持久化回归入口见 [#2 验证索引](ISSUE-2-IMPLEMENTATION.md#验证索引)和[切片 1 验收矩阵](ISSUE-3-SLICE-1-DESIGN.md#验收矩阵)。

## 切片 3 角色变更记录与事务

[V5 迁移](../../backend/src/main/resources/db/migration/V5__create_account_role_change.sql)创建空表 `account_role_change`，每行对应一次已提交的角色变化。既有账号的初始角色没有对应的变更事件，迁移不回填历史。V1～V4 脚本、现有账号行和已序列化会话均无需改写。应用启动须在 V5 成功后提供新接口。原 Cookie 沿用既有版本和截止时间，之后角色变化按新版本撤销旧身份。[Flyway 约定](adr/0008-flyway-migrations.md)

| 字段 | PostgreSQL 类型与约束 | 值的来源 |
| --- | --- | --- |
| `id` | `BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY` | 数据库分配记录标识 |
| `actor_id` | `BIGINT NOT NULL REFERENCES platform_user(id) ON DELETE RESTRICT` | 锁内复核通过的会话用户 ID |
| `target_id` | `BIGINT NOT NULL REFERENCES platform_user(id) ON DELETE RESTRICT` | 锁内读到的目标用户 ID |
| `old_role` | `VARCHAR(16) NOT NULL CHECK (old_role IN ('USER','ADMIN'))` | 更新前的目标角色 |
| `new_role` | `VARCHAR(16) NOT NULL CHECK (new_role IN ('USER','ADMIN'))` | 本次写入的目标角色 |
| `changed_at` | `TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp()` | PostgreSQL 执行记录插入语句的时刻。使用 UTC 瞬时值核对，包含锁等待之后的实际操作时间。 |

表级检查 `CHECK (actor_id <> target_id)` 和 `CHECK (old_role <> new_role)` 限制可记录的变化。应用只追加记录。本期仅需主键索引。

角色服务使用[现有管理事务协议](#切片-1-迁移和事务设计)。`lockAndCheck` 返回后，按 ID 从主库读目标投影。依次检查目标存在、自我修改及角色相同。其他账号角色相同时直接返回所读投影，事务不写数据。操作人已在锁内通过有效管理员检查，且写入目标只能是另一账号，成功提交时该操作人仍为有效管理员。

实际变化时按目标 ID 执行参数化 `UPDATE platform_user SET role = ?, auth_version = auth_version + 1 WHERE id = ? RETURNING id, username, role, enabled`，须恰好返回一行。再用同一事务、同一连接插入一条角色变更记录，保留该次 `RETURNING` 的响应投影，确认提交后才交给调用方。任一步失败且已确认回滚，角色、版本和记录都保留原状。提交确认丢失时这三项可能已经一起提交。会话撤销沿用受保护请求的主库版本检查。故障及交错的测试数据见[切片 3 验收矩阵](ISSUE-3-SLICE-3-DESIGN.md#验收数据与断言)。

## 初始化记录表 bootstrap_state

此表只有 `id` 和 `completed` 两列。`id` 为整数主键，检查约束限定其值为 `1`；`completed` 为非空布尔值。Flyway 预置一行 `(1, false)`。

### 初始化事务

1. Flyway 完成迁移，JPA 校验实体与表结构一致。
2. 初始化服务开启事务，以 JPA 标准 `LockModeType.PESSIMISTIC_WRITE` 锁定 `bootstrap_state.id = 1`。
3. 锁内读取 `completed`。已为 `true` 时结束事务并跳过初始化，不读取或覆盖既有管理员凭证。
4. 为 `false` 时校验初始化配置，生成 Argon2id 摘要，插入管理员账号并把 `completed` 更新为 `true`。
5. 账号插入和完成标记在同一事务中提交；任一步失败则全部回滚，应用不应就绪。

并发初始化时，后取得锁的事务在锁释放后重新检查完成标记。前一个提交成功则后一个跳过；前一个回滚则后一个仍可执行。数据库的用户名唯一约束另提供最终保障。保留数据库并移除初始化环境变量后，应用读取已完成标记并正常启动。

锁等待超时、事务隔离和异常映射必须在选定的 PostgreSQL 与 Hibernate 版本上验证。更换数据库时也要重新验证方言和迁移脚本。

## 会话表与属性表

采用 Spring Session JDBC 自带的会话表和属性表。属性表通过会话主键关联会话表。认证成功时，后端将精简的 `SessionPrincipal`、登录时间 `authenticatedAt` 和固定截止时间 `expiresAt` 写入会话。`SessionPrincipal` 包含用户 ID、用户名、角色、认证版本 `authVersion` 和待改密标志 `mustChangePassword`。不保存完整 JPA 实体、密码原文或密码摘要。与已有序列化会话的兼容方式见[切片 1](#切片-1-迁移和事务设计)及[切片 2](#切片-2-迁移和事务设计)。

`SessionPrincipal` 使用 Spring Session 默认 Java 序列化，并声明固定 `serialVersionUID`。`expiresAt` 为 `authenticatedAt` 加 12 小时，后续请求沿用登录时写入的值。无法反序列化或属性无效的会话不得产生认证身份，按接口契约失败关闭。

已认证身份通过用户 ID 关联账号。V2 迁移采用 Spring Session JDBC 4.0.6 的 PostgreSQL 表结构。属性值保存为 `BYTEA`，删除会话时由外键级联删除属性。
