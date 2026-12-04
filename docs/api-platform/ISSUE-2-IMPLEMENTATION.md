# Issue #2 实施设计

状态：整体设计已确认，按用户要求暂停在文档交接阶段。待用户明确通知开工后，从第一步“首个管理员可以网页登录”开始。两步应用验收均待执行。

领域模型、用户表字段与约束、初始化记录表及会话存储方案均已确认。创建用户接口 T9.2 已确认成功响应、输入校验规则、错误消息格式和权限检查优先于表单校验的顺序。依赖版本、框架配置及本地复验命令在实施时落实。

需求和验收进度见 [Issue #2](https://github.com/CHZarles/api-platform/issues/2)，工作分支为 `issue-2-internal-login`。此前设计讨论可通过[整理前的固定快照](https://github.com/CHZarles/api-platform/blob/d89ced281b92433c469f0ef0cab8bbbfa15a8595/docs/api-platform/ISSUE-2-IMPLEMENTATION.md)追溯。

## 交付顺序

第一步交付首个管理员初始化、网页登录、重复初始化和固定 12 小时会话期限。完成后提供可复制的本地启动和复验命令、预期结果及关键代码位置，记录实际验证结果并提交，等待用户亲自运行并通知继续。

第二步依赖用户的继续指令，交付管理员网页创建普通用户、普通用户独立会话登录、密码边界和后端角色隔离验证。每一步同步更新原 Issue 与 CHANGELOG.md。

## 沿用的架构决策

| 领域 | 已有决定 | 依据 |
| --- | --- | --- |
| 身份 | 独立用户系统，管理员与普通用户，部署初始化首个管理员 | [ADR-0001](adr/0001-independent-identity-and-internal-roles.md) |
| Web | React、TypeScript、Vite、shadcn/ui，Java Spring Boot 后端，分别构建 | [ADR-0004](adr/0004-separated-web-frontend.md) |
| 数据 | PostgreSQL，Spring Data JPA，Hibernate 校验表结构，Flyway 负责迁移 | [ADR-0006](adr/0006-postgresql.md)、[ADR-0008](adr/0008-flyway-migrations.md)、[ADR-0011](adr/0011-spring-data-jpa.md) |
| 认证 | Spring Security 服务端会话，PostgreSQL 存储，安全 Cookie，CSRF 防护 | [ADR-0009](adr/0009-web-session-authentication.md) |
| 密码存储 | Argon2id，独立随机盐，摘要保存算法参数 | [ADR-0012](adr/0012-password-hashing.md) |
| 访问入口 | 同站点访问，开发环境 Vite 代理 `/api` | [ADR-0016](adr/0016-same-origin-web-access.md) |
| 配置与错误 | 环境变量注入敏感值，稳定错误类别及 request_id，日志隐藏凭证 | [ADR-0017](adr/0017-structured-logging-errors.md)、[ADR-0020](adr/0020-configuration-secrets.md) |
| 测试 | JUnit 5、Spring Boot Test、Testcontainers PostgreSQL，前端 Vitest/RTL，浏览器 Playwright | [ADR-0018](adr/0018-testing-stack.md) |

## 一次登录的职责分配

登录提交和成功响应见 T4.1、T4.3。框架过滤器的具体顺序和持久化行为待实施验证。

1. 浏览器加载登录页，获取 CSRF 令牌，提交用户名、密码和令牌。
2. Spring Boot 校验 CSRF，按用户名查询 PostgreSQL，取得用户 ID、角色及密码摘要，并通过密码库验证输入。
3. 登录成功后更换会话标识，保存认证身份、登录时间和固定到期时间，将会话写入 PostgreSQL，通过 Cookie 返回会话标识。
4. 浏览器访问受保护资源时自动携带 Cookie。后端加载会话，在执行业务前检查认证状态和固定到期时间，按接口要求检查角色。

浏览器持有会话标识。后端负责认证、到期与角色判断。PostgreSQL 保存账号、摘要和服务端会话。密码原文不持久化，应用不将密码写入浏览器持久存储。

## 第一步详细设计

以下是实现前的职责分配。类型名为建议名。持久化字段见[数据库设计](IDENTITY-DATABASE-DESIGN.md)，浏览器可见字段及失败响应见 [HTTP 契约](IDENTITY-HTTP-API.md)。

| 类型或组件 | 数据与职责 | 协作边界 |
| --- | --- | --- |
| `PlatformUser`、`BootstrapState`（JPA 实体） | 分别映射用户记录和初始化完成记录。密码摘要属于用户记录。 | 初始化服务通过 JPA 读写两者。认证组件按用户名读取用户。 |
| `AdminBootstrapService`（应用服务） | 在一次事务内锁定初始化记录，读取完成标记。未完成时创建管理员并更新标记，任一写入失败则回滚。 | 应用就绪前执行。已完成时直接结束事务，保留原凭证。详见 T2。 |
| Spring Security 认证组件 | 接收表单凭证，通过密码编码器校验摘要。按 T8.2 完成所需的摘要升级后构造会话身份。 | 用户查询临时失败时终止本次认证并返回 `503 CREDENTIAL_READ_FAILED`。原始密码仅用于本次认证。登录响应须等待 Spring Session JDBC 保存成功。 |
| `SessionPrincipal`（可序列化的认证身份） | 保存用户 ID、用户名、角色。认证成功时另外写入会话属性 `authenticatedAt`、`expiresAt`。 | 服务端恢复身份时读取。会话序列化及兼容要求见 T5.2。 |
| 受保护请求的会话期限检查 | 读取 `expiresAt` 并校验类型。属性缺失或类型错误时使会话失效，返回 `401 AUTHENTICATION_REQUIRED`。仅在取得有效截止时间后使用可替换的 `Clock` 比较当前时间。 | 在业务处理前使到期会话失效。后续访问沿用原截止时间。 |
| `CurrentUserResponse`（响应 DTO） | 从会话身份和截止时间生成 `user` 和 `expiresAt`，用户 ID 输出为字符串。 | 登录及 `/api/auth/me` 共用该结构。 |

### 管理员登录设计类图

```mermaid
classDiagram
    direction TB
    class PlatformUser {
        -Long id
        -String username
        -String passwordHash
        -Role role
    }
    class Role {
        <<enumeration>>
        ADMIN
        USER
    }
    class BootstrapState {
        -Integer id
        -boolean completed
    }
    AdminBootstrapService ..> BootstrapState : 锁定并标记完成
    AdminBootstrapService ..> PlatformUser : 创建管理员
    PlatformUser --> Role
    AuthenticationProvider ..> PlatformUser : 核对凭证
    AuthenticationProvider ..> SessionPrincipal : 认证成功后构造
    class SessionPrincipal {
        -Long userId
        -String username
        -Role role
        -long serialVersionUID$
    }
    class Serializable {
        <<interface>>
    }
    Serializable <|.. SessionPrincipal
    class AuthenticatedSession {
        -Instant authenticatedAt
        -Instant expiresAt
    }
    AuthenticatedSession --> "1" SessionPrincipal : 通过认证上下文持有
    SessionExpiryCheck ..> AuthenticatedSession : 读取截止时间
    SessionExpiryCheck ..> Clock : 获取当前时间
    class CurrentUserResponse {
        -UserResponse user
        -Instant expiresAt
    }
    class UserResponse {
        -String id
        -String username
        -Role role
    }
    CurrentUserResponse *-- "1" UserResponse
```

`AuthenticatedSession` 表示 Spring Session 管理的单个已认证会话。建议在 Java 中用 `Instant` 表示时间。登录时向该会话写入两个时间属性，`expiresAt = authenticatedAt + 12 小时`。同一账号在两个浏览器登录，各自拥有一组时间属性。期限检查组件只读取本次请求对应的截止时间。

管理员和普通用户共用 `PlatformUser`，通过 `role` 区分。认证组件核对 `passwordHash` 后，只把用户 ID、用户名和角色复制到 `SessionPrincipal`。虚线空心三角表示它实现 Java 的 `Serializable` 接口。生成响应时把 ID 转为字符串，并把本次会话的截止时间输出为 UTC 时间。

### 管理员登录时序图

下面的 UML 时序图从已完成初始化且浏览器已取得 CSRF 令牌开始，展示有效凭证的登录及后续访问。凭证拒绝、摘要升级和会话读取失败的分支见 [HTTP 错误表](IDENTITY-HTTP-API.md#错误及处理顺序)。

```mermaid
sequenceDiagram
    participant B as 浏览器
    participant A as Spring Security 认证组件
    participant S as Spring Session JDBC
    participant D as PostgreSQL
    participant G as 受保护请求的会话期限检查
    B->>A: POST /api/auth/login（表单及 CSRF 令牌）
    A->>D: 校验 CSRF 后通过 JPA 查询用户
    break 用户查询临时失败
        D-->>A: 查询失败
        A-->>B: 503 CREDENTIAL_READ_FAILED
    end
    D-->>A: 用户及密码摘要
    Note over A: 校验密码，完成所需摘要升级，更换会话标识
    A->>S: 保存认证身份、登录时间和固定截止时间
    S->>D: 写入认证会话
    alt 写入失败
        A-->>B: 503 SESSION_SAVE_FAILED
    else 保存成功
        A-->>B: 200 用户信息、截止时间及会话 Cookie
        B->>G: GET /api/auth/me（携带 Cookie）
        G->>S: 取得当前会话
        S->>D: 读取会话及属性
        D-->>S: 会话记录
        S-->>G: 认证身份及会话属性
        alt expiresAt 缺失或类型错误
            G->>S: 使会话失效
            G-->>B: 401 AUTHENTICATION_REQUIRED
        else 当前时间已达截止时间
            G->>S: 使会话失效
            G-->>B: 401 SESSION_EXPIRED
        else 当前时间早于截止时间
            G-->>B: 放行，由当前用户接口返回 200
        end
    end
```

走读时对照[验收计划](#验收计划)的“重复初始化”“登录时用户查询失败”“登录时会话写入失败”“会话截止时间无效”和“固定期限”，核对事务边界、认证失败后的会话状态及原 Cookie 的有效期。

## 数据模型与事务

用户、角色、密码凭证和会话的关系见[领域模型](IDENTITY-DOMAIN-MODEL.md)。用户表字段、命名约束和写入行为以[数据库设计](IDENTITY-DATABASE-DESIGN.md)为准。首次初始化的事务见 T2。需要升级摘要时，先完成摘要升级或并发凭证核对（见 T8.2），再保存认证会话。

密码校验通过后，登录接口须等认证会话成功写入 PostgreSQL 才返回成功。若会话写入暂时失败，接口返回 `503 Service Unavailable`，错误正文遵循 [ADR-0017](adr/0017-structured-logging-errors.md)。网页停留在登录页，显示“暂时无法完成登录，请稍后重试。”本次请求不能为浏览器建立可用的认证会话。

## 技术决策跟踪

决策编号沿用 Issue 讨论中的引用。表中“已确认”表示设计结论，运行结果按末尾验收计划记录。

用户要求尽量减少对数据库独特生态的依赖。业务持久化优先使用 JPA 标准能力、通用关系约束和事务。数据库方言细节交给 ORM 适配，迁移脚本与会话存储适配中的产品相关部分集中管理。需要使用专属能力时，先说明必要性与替代方案。

| 编号 | 讨论内容 | 当前状态与提案 |
| --- | --- | --- |
| T1 | 首个管理员初始化的执行时机 | 已确认 A。应用启动时自动执行，初始化成功后才就绪。已有完成记录时跳过，可以移除初始化凭证。首次缺少凭证或初始化失败时启动失败。 |
| T2 | 初始化事务、完成记录及并发执行 | 已确认采用 JPA 标准悲观锁接口。迁移预置一条未完成的初始化记录，事务先锁定该记录，再检查完成状态，创建管理员并标记完成，统一提交。失败全部回滚，其他初始化进程等待锁后重新检查。 |
| T3.1 | 本地迁移执行时机 | 已确认启动时自动执行 Flyway，先完成迁移与 JPA 结构校验，再初始化管理员，成功后就绪。迁移失败则启动失败。 |
| T3.2 | 用户角色存储 | 已确认。用户表使用非空字符串列保存 ADMIN 或 USER，Java 枚举通过 JPA EnumType.STRING 映射，迁移添加合法值 CHECK 约束。每个账号只有一个角色。 |
| T3.3 | 用户标识 | 已确认。用户表使用数据库生成的 BIGINT 主键，Java 使用 Long，JPA 使用 GenerationType.IDENTITY。标识独立于用户名，关联数据通过标识引用用户。 |
| T3.4 | 用户名输入规则 | 已确认长度为 1～64 个 Unicode 码点，拒绝首尾空白和控制字符，保留中间空格。 |
| T3.5 | 用户表及其余数据结构 | 用户表字段与约束、初始化记录表均已确认。会话采用 Spring Session JDBC 自带的会话表和属性表，见[数据库设计](IDENTITY-DATABASE-DESIGN.md)。用户名比较配置与依赖版本对应的建表脚本待落实。 |
| T4.1 | 登录提交格式 | 已确认 A。POST /api/auth/login 使用 application/x-www-form-urlencoded，由 Spring Security 标准表单认证过滤器处理，成功和失败处理器返回 JSON。默认用户名裁剪之前校验原始用户名。 |
| T4.2 | 登录凭证错误响应 | 已确认。账号不存在和密码错误均返回 401，错误类别 INVALID_CREDENTIALS，提示“用户名或密码错误”，附带 request_id。 |
| T4.3 | 登录成功与当前用户接口 | 已确认。POST /api/auth/login 与 GET /api/auth/me 成功均返回 200 和相同用户及 expiresAt 结构。JSON 用户 ID 为字符串，时间为 UTC ISO 8601，Cache-Control 为 no-store，响应头传递请求编号。 |
| T4.4 | 无有效认证会话的响应 | 已确认。可读取且确认到期时返回 401 SESSION_EXPIRED；无可用认证会话时返回 401 AUTHENTICATION_REQUIRED。前端结合当前页面认证状态展示过期或登录提示。 |
| T4.5 | 其余认证 HTTP 契约 | 错误响应字段已按 ADR-0017 确认。退出响应、请求头及错误码见[内部账号 HTTP 接口](IDENTITY-HTTP-API.md)。 |
| T5.1 | 会话中的认证身份 | 已确认保存精简身份信息，包括用户 ID、用户名、角色；登录时间和固定到期时间作为会话属性保存。密码摘要只保存在用户表，认证完成后的会话身份不包含完整 JPA 实体或凭证。 |
| T5.2 | 会话序列化 | 已确认本次使用 Spring Session 默认 Java 序列化，精简身份类声明固定 serialVersionUID。不兼容结构变更时旧会话失效，用户重新登录，具体恢复与失败处理通过 HTTP 验证。 |
| T5.3 | Spring Security 与 Spring Session 接线 | 待落实。确定认证入口、会话保存、标识更换及反序列化失败处理，核对所选框架版本行为。 |
| T6.1 | 固定截止时间的存储与判断 | 已确认。authenticatedAt 与 expiresAt 作为服务端会话属性随会话保存到 PostgreSQL，expiresAt 为认证成功时间加 12 小时。每个受保护请求在业务执行前检查 now >= expiresAt，到期使当前会话失效并返回 401。Cookie 使用同一截止时间。 |
| T6.2 | 空闲超时与过期清理 | 已确认已认证会话的空闲超时设为 12 小时，固定截止时间仍为最晚有效时间。无操作和持续操作均按登录后 12 小时到期，具体清理与响应顺序待实现设计。 |
| T7.1 | 浏览器重启后的登录状态 | 已确认。使用持久 Cookie，关闭并重新打开浏览器后保留尚未到期的登录状态，Cookie 到期时间与登录的固定 12 小时截止时间一致。主动退出使当前服务端会话失效并清除 Cookie。 |
| T7.2 | CSRF 令牌获取与发送 | 已确认。GET /api/auth/csrf 返回令牌及请求头名称，React 内存保存并在写请求头中发送。进入登录页、登录成功后和退出后重新获取令牌。会话 Cookie 保持 HttpOnly。 |
| T7.4 | 其余 Cookie 属性 | 待落实。本地 HTTP 关闭 Secure 是提案，生产沿用 Secure 与 HttpOnly。 |
| T7.5 | CSRF 失效恢复 | 已确认。会话有效时返回 403 和明确 CSRF 错误类别，前端重新获取令牌、保留表单输入，提示“页面验证信息已更新，请重新提交”，由用户手动再次提交。会话到期时返回 401 并重新登录。 |
| T7.3 | 同一账号的多个会话 | 已确认允许多个浏览器会话同时登录，每个会话各自从登录成功起计算 12 小时期限。新登录不撤销其他会话。 |
| T8.1 | Argon2id 参数基线 | 已确认初始基线为内存 19 MiB、迭代 2 次、并行度 1、随机盐 16 字节、摘要 32 字节。算法、盐及参数随摘要保存，实施时核对库的参数单位并测量本地验证耗时。 |
| T8.2 | 旧密码摘要升级 | 已确认成功登录后按需升级。先用旧参数验证，成功后若需升级则以当前策略和新随机盐生成摘要，条件更新旧摘要，避免覆盖并发修改。 |
| T8.3 | 密码验证实现 | 待落实。确定受维护的库及版本、码点计数及输入边界。 |
| T9.1 | 创建账号重名 | 已确认。返回 409 Conflict，提示“用户名已存在”，保留原账号的密码和角色。用户名按已确认的大小写敏感规则比较，数据库唯一约束保证并发请求的一致性。 |
| T9.2 | 创建用户接口 | 已确认先检查管理员权限，再校验表单。输入错误返回 `400`，创建事务提交后返回 `201 Created`。详见[创建用户接口](#t92-创建用户接口)。 |
| T10 | 本地运行和验收 | 验收场景见文末。实施时确定版本和数据卷，实测启动命令及 HTTP、浏览器复验步骤。测试框架沿用 ADR-0018。 |

生产迁移回退、生产 TLS 和正式部署安排在部署阶段确定。本次交付为 #2 本地实现和验收。

### T1 与 T2 决定

T1 已确认启动时自动初始化。采用该方案以减少本地首次启动的操作步骤，代价是首次启动进程需要接收初始化凭证。初始化完成后可以移除凭证，后续启动先检查完成记录并跳过初始化。

T2 已确认采用 JPA 标准悲观锁接口。由 Flyway 迁移预置一条固定标识、未完成的初始化记录。初始化在一个数据库事务中执行以下操作。

1. 通过 JPA 标准 `LockModeType.PESSIMISTIC_WRITE` 锁定该记录，在 Spring Data JPA 查询上声明锁模式，由 Hibernate 生成目标数据库的加锁 SQL。
2. 获得锁后读取完成状态。已完成则跳过，结束事务。
3. 尚未完成则校验初始化配置，生成 Argon2id 摘要并插入管理员账号。
4. 更新初始化记录为已完成，提交事务。

账号插入或完成记录更新失败时，整个事务回滚，初始化记录仍为未完成，应用启动失败。进程在提交前中断时，同样由数据库回滚。若提交已完成而进程随后退出，下次启动读取完成记录并跳过。

两个进程同时初始化时，后取得锁的进程等待前一个事务结束，再检查完成状态。前一个成功则后一个跳过，前一个回滚则后一个可以继续尝试。数据库另设用户名唯一约束，首次初始化遇到已有同名账号时失败，不覆盖或提升其权限。

该方案使用 JPA 标准悲观锁。锁等待、事务隔离及错误处理仍需在所选 PostgreSQL 与 Hibernate 版本上实际验证。锁等待超时或数据库故障时，初始化失败并阻止应用就绪，允许修正后重启。具体超时配置在实施时核对所选版本支持情况。更换数据库时也需重新验证对应方言和迁移脚本，使用标准接口不等于已经完成跨数据库验收。

拟验证失败后账号与完成记录均未部分提交、保留数据库重启后原凭证有效，以及并发初始化后只有一个初始化管理员。具体测试安排在 T10 中确定。

### T3.1 本地迁移执行时机

已确认本地启动时由 Spring Boot 集成 Flyway 自动执行尚未应用的版本化 SQL 迁移。执行顺序为 Flyway 迁移、JPA 结构校验、管理员初始化、应用就绪。迁移失败则启动失败，修正问题后重试。重复启动根据 Flyway 历史跳过已应用脚本，已应用的版本化脚本通过后续迁移演进。

该选择简化从空数据库启动的本地流程。生产迁移执行方式、权限与回退在部署阶段决定。

### T3.2 用户角色存储

已确认在用户表以非空 VARCHAR 列保存 ADMIN 或 USER，每个账号只有一个角色。Java 使用枚举，通过 JPA EnumType.STRING 保存名称，迁移脚本添加合法值 CHECK 约束。管理员初始化赋值 ADMIN，创建同事账号由后端赋值 USER。角色校验由后端执行。

当前角色只有管理员和普通用户，采用单个字符串列可避免独立角色表及用户角色关联的维护。增加角色名称时需同步修改枚举与数据库约束。

### T3.3 用户标识

已确认用户表使用数据库生成的 BIGINT 主键，Java 使用 Long，JPA 使用标准 GenerationType.IDENTITY。用户名作为独立的唯一登录字段，关联用户的数据使用用户标识。该标识仅用于定位记录，接口仍须验证权限。

另一方案为应用生成 UUID，便于多个写入节点独立分配标识，但增加键和索引的存储开销。当前单数据库部署选择 BIGINT。迁移采用标准 identity 列语法，具体方言仍按 PostgreSQL 验证，序号允许因事务回滚而出现间隔。

IDENTITY 表示由数据库在 INSERT 时生成主键，Hibernate 获取生成值并写回实体的 id 字段。应用创建实体时不手动分配该值，数据库的主键约束保证唯一性。该策略依赖实际执行 INSERT 才能取得 ID，可能限制 Hibernate 对这类插入的 JDBC 批处理，当前逐个创建账号的场景可接受。

### T3.4 用户名输入规则

已确认用户名长度为 1～64 个 Unicode 码点，拒绝首尾空白和控制字符，保留中间空格。初始化与创建账号采用相同验证规则，前端给出输入提示，后端执行最终校验。登录保留用户名原样，不自动去除空白或修改大小写。前后端按[接口契约的用户名校验](IDENTITY-HTTP-API.md#用户名校验)判定 Unicode 空白和控制字符。

### T4.1 登录提交格式

已确认 A。POST /api/auth/login 使用 application/x-www-form-urlencoded，通过浏览器 URLSearchParams 编码 username 和 password，并在请求头携带 CSRF 令牌。正确编码可保留密码中的空格、加号及其他特殊字符。凭证从表单正文接收，登录入口拒绝查询字符串中的凭证及重复凭证参数。

Spring Security 标准 formLogin 接收凭证，认证成功与失败处理器返回 JSON，前端根据响应导航。原始用户名校验位于 CSRF 检查之后、标准登录过滤器之前，按 T3.4 拒绝非法输入，使用统一 JSON 失败响应。密码保留原样。

GPT-6.2 子代理核对 Spring Security 7.0.0 源码发现标准过滤器默认对用户名执行 trim。前置校验使通过校验的用户名经过该操作后仍保持原值。实施时复核最终依赖版本。保留标准 formLogin 装配的会话认证策略和 SecurityContextRepository，并验证认证成功后会话标识更换、CSRF 令牌刷新及下一请求的认证状态。

JSON 提交也可以通过框架认证管理器和凭证转换器实现，需要额外装配对应的解析、会话持久化及 CSRF 更新。当前选择 A 以减少自行装配的范围。两种格式均无新增数据库专属依赖。响应契约见[内部账号 HTTP 接口](IDENTITY-HTTP-API.md)。

验收使用真实 HTTP 覆盖大小写、Unicode、中间空格、首尾空白及控制字符拒绝，密码首尾空格和字面加号保留，缺少 CSRF 令牌被拒绝，以及登录后的会话生命周期。当前仅完成源码评审，应用行为尚未运行验证。

源码核对依据为 [UsernamePasswordAuthenticationFilter](https://github.com/spring-projects/spring-security/blob/7.0.0/web/src/main/java/org/springframework/security/web/authentication/UsernamePasswordAuthenticationFilter.java#L73-L87) 和 [表单认证配置](https://github.com/spring-projects/spring-security/blob/7.0.0/config/src/main/java/org/springframework/security/config/annotation/web/configurers/AbstractAuthenticationFilterConfigurer.java#L271-L303)。

### T4.2 登录凭证错误响应

已确认账号不存在和密码错误统一返回 HTTP `401`。响应的 `code` 为 `INVALID_CREDENTIALS`，`message` 为“用户名或密码错误”，并附带 `request_id`。两种情况均省略 `errors`，前端展示相同提示。

### T7.1 关闭浏览器后的登录状态

已确认登录 Cookie 使用持久 Cookie，到期时间与本次登录的固定 12 小时截止时间一致。关闭并重新打开浏览器后，若 Cookie 仍存在且会话未到期，用户继续登录。后端始终检查服务端截止时间，后续请求设置 Cookie 时不得把到期时间延长为从当前时刻起 12 小时。

选择持久 Cookie 以明确浏览器重启后的使用行为。主动退出登录应立即使当前服务端会话失效并清除 Cookie。浏览器会话 Cookie 的关闭后保留行为受浏览器会话恢复设置影响。

### T7.3 同一账号的多个会话

已确认允许同一账号在多个浏览器或设备中同时登录。各会话从各自认证成功时起计算固定 12 小时期限，新登录不撤销其他会话。同一浏览器共享同一 Cookie 的标签页属于同一浏览器会话，独立会话验收使用独立浏览器上下文或独立 Cookie 容器。

此项仅讨论并行登录。ADR-0001 与 ADR-0009 中禁用账号或重置密码时撤销全部会话的规则继续适用，对应功能按所属 Issue 实施。

### T9.1 创建账号重名

已确认管理员创建已有同名账号时拒绝请求，返回 HTTP 409 Conflict，消息为“用户名已存在”，保留原账号的密码和角色。管理员修改输入后可以重新提交。已有 Alice 时可以创建 alice，再次创建 Alice 被拒绝。

数据库唯一约束作为并发一致性的最终保障。前置查询可以改善提示，但唯一约束冲突仍须转换为相同的稳定错误响应。验证重复及并发创建结果，确认原账号仍可使用原凭证登录，且只有一个完全同名账号。

### T9.2 创建用户接口

已确认多余字段的处理。管理员通过会话、CSRF 和权限检查后，若 JSON 请求包含 `username`、`password` 以外的任何字段，后端拒绝整个请求，返回 `400`，目标账号不入库。

已确认 `POST /api/admin/users` 的成功响应。后端按 T3.2 赋予 `USER` 角色，在同一事务中保存账号和密码摘要。事务提交成功后返回 `201 Created`，JSON 响应体只有 `id`、`username` 和 `role` 三个字段，例如 `{"id":"42","username":"alice","role":"USER"}`。

已确认 `username` 和 `password` 均为必填 JSON 字符串。字段缺失、类型错误或违反输入规则时返回 `400`，目标账号不入库。

后端先检查会话、CSRF 令牌和管理员权限，再校验请求体。无有效会话返回 `401`。有效会话的令牌校验失败返回 CSRF 错误 `403`。普通用户持有效令牌请求时，即使提交的密码过短，也返回权限错误 `403`，提示“只有管理员可以创建账号，请联系管理员。”响应省略字段错误数组 `errors`。通过权限检查的管理员才会收到字段修正提示。重名按 T9.1 处理。

错误消息采用已确认的 [ADR-0017 契约](adr/0017-structured-logging-errors.md)。例如密码过短时返回 `400`，顶层 `code` 为 `VALIDATION_FAILED`。`errors` 中包含 `field` 为 `password`、`code` 为 `TOO_SHORT` 的一项，网页在密码框旁显示该项的 `message`，例如“密码至少需要 12 个字符”。

### T6.1 固定截止时间

已确认将 authenticatedAt 和 expiresAt 保存为服务端会话属性，随 Spring Session 数据持久化到 PostgreSQL。使用明确的时间表示，expiresAt 为认证成功时间加 12 小时，后续活动不更新该值。各独立会话使用各自的截止时间，重启应用后继续加载原值。

后端在受保护请求进入业务处理前检查 now >= expiresAt，到期使当前会话失效并返回 401。Cookie 到期时间使用同一截止值。时间比较使用后端时钟，测试进程可替换时钟以验证边界。空闲超时、会话清理后的响应和 CSRF 处理顺序仍需分别落实并验证。

### T6.2 空闲超时

已确认已认证会话的最大空闲时间设为 12 小时，后端同时执行 T6.1 固定截止时间检查。登录后未操作的会话在 12 小时内可继续访问，持续操作的会话也在原截止时间失效。该设置避免引入更短的空闲期限，保证用户在固定截止时间前不会仅因长时间未操作而需要重新登录。

### T7.2 CSRF 令牌接口

已确认提供 GET /api/auth/csrf，返回 CSRF 令牌及对应请求头名称。React 将令牌保存在内存中，登录、创建账号、退出登录等写请求通过该请求头发送令牌，同时由浏览器携带会话 Cookie。会话 Cookie 使用 HttpOnly。

打开登录页时获取匿名令牌，登录成功后重新获取认证会话的令牌，退出后继续展示登录页时重新获取匿名令牌。接口与认证响应设置 Cache-Control: no-store，避免缓存会话相关数据。响应字段为 `token` 和 `headerName`。验证令牌缺失或错误时请求被拒绝，登录及退出后的令牌更新正确，非授权来源无法读取令牌。

该方式需要在首次打开页面和登录成功后各获取一次令牌。受保护请求的认证失效与 CSRF 检查顺序须满足已确认的到期 401 行为。

### T7.5 CSRF 失效恢复

已确认会话仍有效而 CSRF 令牌失效时，返回 HTTP 403 和明确的 CSRF 错误类别。前端重新获取令牌，成功后保留当前表单输入并提示“页面验证信息已更新，请重新提交”，由用户手动再次提交。获取新令牌失败时显示相应错误，只有获取成功才显示更新完成提示。前端不自动重放写请求。

若会话已到期，按会话到期规则返回 401，页面进入登录页并提示重新登录。验证多标签页登录变化导致的旧令牌拒绝、新令牌获取及用户重新提交，以及到期会话携带旧令牌时的 401 行为。表单输入仅在当前页面内存中保留。

### T8.1 Argon2id 初始参数

已确认初始基线为内存 19 MiB（19456 KiB）、迭代 2 次、并行度 1、独立随机盐 16 字节、摘要输出 32 字节。算法、参数和盐随摘要格式保存，已有摘要继续按其保存的参数验证。具体库与版本在实施时选择，核对其内存参数单位。

实施时记录测试机器环境及密码摘要生成、正确和错误密码验证的耗时，并据此复核参数。当前尚无性能测量结果。

### T8.2 成功登录后按需升级摘要

已确认先按已有摘要保存的算法及参数验证密码。验证成功后，若摘要需要升级，则使用本次输入的密码、当前参数策略和新的独立随机盐生成摘要。用户继续使用原密码。验证失败时不更新摘要，密码原文仅用于本次请求处理。

写入使用 JPA 条件更新，仅在用户标识及旧摘要仍匹配时替换摘要，避免覆盖其他请求已修改的密码。条件不匹配时重新读取并核对当前凭证状态，处理并发升级与密码变更的差别，具体认证流程在实施时接入框架并验证。升级策略避免降低已有摘要的安全参数，具体参数比较规则随所选密码库落实。

验证旧参数摘要可登录并升级、当前参数摘要无需更新、错误密码不更新，以及并发更新不会覆盖新密码。若必须升级的摘要暂时无法写入，本次登录返回 `503 CREDENTIAL_UPDATE_FAILED`，`message` 为“暂时无法完成登录，请稍后重试。”，页面保留在登录页。从全新会话发起时，恢复数据库后直接访问 `/api/auth/me` 应返回 `401 AUTHENTICATION_REQUIRED`，再次用原密码成功登录后才返回 `200`。条件更新命中零行仍按上文的并发核对流程处理。当前尚未实施验证。

### T5.1 会话中的认证身份

已确认认证会话保存精简的用户 ID、用户名、角色。authenticatedAt 与 expiresAt 按 T6.1 作为会话属性保存。后端以该身份执行权限检查，页面通过受保护接口获取显示所需字段。

密码摘要仅保存在用户表，认证完成后保存到会话的身份不包含密码原文、密码摘要或完整 JPA 实体。实现使用可序列化的精简身份对象，并确认 Spring Security 清理认证凭证后的实际保存内容。序列化格式与版本兼容按 T5.2 执行。

用户标识用于关联会话。禁用、密码重置和角色变更对已有会话的处理按相关 Issue 与 ADR 实施。验证登录后通过下一次 HTTP 请求及应用重启可以读取认证状态，并检查数据库中的会话数据未包含密码或摘要。

### T5.2 会话序列化

已确认本次使用 Spring Session JDBC 默认 Java 序列化，将认证身份及其他需持久化的会话属性转换为字节保存到数据库，请求加载会话时再还原。精简身份类实现 Serializable 并声明固定 serialVersionUID。该方式复用框架序列化配置。

固定 serialVersionUID 不能保证任意结构变更都兼容。后续出现不兼容变更时，旧会话失效并要求重新登录。实施须落实无法读取旧会话时的清理和稳定认证失败响应，避免直接向用户返回内部异常。验证同版本应用重启后认证恢复，以及不兼容会话的失败处理。当前尚未实施验证。

### T4.3 登录成功与当前用户接口

已确认 POST /api/auth/login 和 GET /api/auth/me 成功时均返回 HTTP 200，结构如下。

```json
{
  "user": {
    "id": "42",
    "username": "Alice",
    "role": "ADMIN"
  },
  "expiresAt": "2026-12-04T00:00:00Z"
}
```

数据库用户 ID 继续使用 BIGINT，Java 使用 Long，JSON 输出字符串以避免 JavaScript 数字精度损失。expiresAt 使用 UTC ISO 8601，前端按本地时区显示。期限由后端独立执行。

登录成功后前端进入受保护页面。页面刷新及浏览器重新打开后，调用 GET /api/auth/me 恢复当前身份，等待期间显示加载状态，收到 401 后进入登录页。两个接口均返回 JSON 并设置 Cache-Control: no-store，响应头传递请求编号，前端执行页面导航。GET /api/auth/me 作为登录、应用重启恢复及固定到期时间的对外 HTTP 验收资源。请求编号使用 `X-Request-ID`，其值与错误正文的 `request_id` 一致。

### T4.4 无有效认证会话的响应

已确认后端能读取会话并确认固定期限已到时，返回 HTTP 401，错误类别 SESSION_EXPIRED，页面进入登录页并提示“登录已过期，请重新登录”。没有可用的认证会话时，返回 HTTP 401，错误类别 AUTHENTICATION_REQUIRED。前端若此前已处于登录状态，展示登录失效提示；首次加载无法恢复身份时直接展示登录页。

Cookie 被浏览器删除、会话被清理或不兼容数据被移除后，后端可能无法区分首次访问与旧会话失效，采用 AUTHENTICATION_REQUIRED。刷新页面且无可恢复身份时直接展示登录页。两种情况均拒绝受保护资源访问，不为区分提示另行长期保存过期会话。HTTP 验收分别覆盖可读取的到期会话与无可用会话，浏览器验收覆盖已登录页面失效及首次加载。

## 验收计划

以下均为待执行计划。

生成 REST Docs 示例的每次 HTTP 交互均执行[公共响应断言](IDENTITY-HTTP-API.md#公共响应)，覆盖成功、过滤器拒绝、业务错误及退出的 `204`。检查 `Cache-Control: no-store` 和非空 `X-Request-ID`。有正文时检查媒体类型为 `application/json`，错误正文的 `request_id` 必须与响应头一致，退出成功时检查正文为空。验收断言时，在测试夹具中只改变一次 `403` 响应的正文请求编号，预期契约测试失败并阻止文档发布。

按 [ADR-0021](adr/0021-test-generated-api-docs.md#实施与验收) 检查最终 HTML。第一步覆盖 `GET /api/auth/csrf`、`POST /api/auth/login`、`GET /api/auth/me`、`POST /api/auth/logout`，第二步加入 `POST /api/admin/users`。每个操作都应能读到本次测试生成的请求和响应示例。在临时副本移除退出响应示例的 AsciiDoc 引用，保留章节标题和通过的 HTTP 测试，重新构建时产物检查应失败。恢复引用后从干净检出构建应通过。

| 行为 | 操作与预期结果 |
| --- | --- |
| 空库初始化与网页登录 | 使用真实 PostgreSQL 从空库启动，初始化管理员，浏览器登录后访问受保护页面。 |
| 登录时用户查询失败 | 用全新会话取得 CSRF 令牌，仅模拟 JPA 按用户名查询时发生临时故障，以正确凭证登录。预期为 `503 CREDENTIAL_READ_FAILED`，核对约定提示和 `request_id`，页面停留在登录页。恢复查询后，携原 Cookie 访问 `/api/auth/me` 应返回 `401 AUTHENTICATION_REQUIRED`。用原凭证重新登录，再访问 `/api/auth/me`，均应返回 `200`。 |
| 密码摘要升级写入失败 | 为账号准备需升级的旧摘要。从全新会话用正确密码登录，在测试环境模拟摘要写入失败，检查 `503 CREDENTIAL_UPDATE_FAILED`、约定提示及请求编号。恢复写入后，同一浏览器直接请求 `/api/auth/me` 应返回 `401 AUTHENTICATION_REQUIRED`。用原密码重新登录并再次请求 `/api/auth/me`，两者均应返回 `200`。 |
| 登录时会话写入失败 | 使用全新浏览器会话获取 CSRF 令牌，在测试环境模拟认证会话写入失败，以正确凭证登录。预期返回 `503`、约定提示和请求编号。恢复写入后，用同一浏览器直接请求 `GET /api/auth/me`，预期返回 `401`。再用原凭证登录，预期登录和随后访问 `/api/auth/me` 均返回 `200`。 |
| 用户名格式与凭证错误 | 使用有效 CSRF 令牌，分别在登录和管理员开户表单输入首部或尾部含 `U+00A0` 的用户名，核对页面字段提示；通过 HTTP 提交相同原值，均应得到 `400 VALIDATION_FAILED` 和 `username/INVALID_FORMAT`。以未占用的 `alice bob` 和合法密码开户应返回 `201`，在独立会话用原值登录应返回 `200`。对该账号提交错误密码，以及用格式合法的未知账号登录，均应得到 `401 INVALID_CREDENTIALS`，省略 `errors`。 |
| HTTP 认证 | 正确凭证登录并访问受保护资源，错误密码及匿名访问返回 401。检查签发与清除 Cookie 时均使用 `Path=/api`。第二步用同一管理员浏览器会话先读 `/api/auth/me`，再携有效 CSRF 令牌创建账号，预期分别为 `200` 和 `201`。 |
| 退出只撤销当前会话 | 同一管理员在独立 Cookie 容器 A、B 登录，两者访问 `/api/auth/me` 均为 `200`。在截止前用 A 的有效 CSRF 令牌退出，核对 `204` 和清除 Cookie 的响应头。显式携带 A 退出前保存的 Cookie 请求 `/api/auth/me`，应返回 `401 AUTHENTICATION_REQUIRED`。携 B 原 Cookie 请求同一接口，应返回 `200` 和该管理员 ID。 |
| 浏览器重开与会话丢失 | 登录后在截止前关闭浏览器，使用同一配置重新打开，预期恢复身份。另用全新浏览器首次访问，预期直接显示登录页。在已登录页面清除 Cookie 后再次请求受保护资源，预期返回登录页并显示登录失效提示。 |
| 重复初始化 | 记录首次登录返回的管理员 ID。保留数据库和初始化用户名，将初始化密码换为另一合法测试值后重建应用。在独立匿名会话中分别登录，原密码应返回 `200` 和首次记录的 ID，新配置密码应返回 `401 INVALID_CREDENTIALS`。再移除初始化凭证并保留数据库重启，应用应就绪，原凭证仍可登录。查询数据库确认始终只有一个初始化管理员。 |
| 应用重启后恢复原会话 | 登录后保存 Cookie、用户 ID 和 `expiresAt`。在截止前保留同一 PostgreSQL 数据库，重启同版本应用并保持测试时钟连续。直接携原 Cookie 请求 `/api/auth/me`，预期 `200`、相同用户 ID 和原 `expiresAt`。原截止前一秒再次访问应返回 `200`。保持记录可读取，在原截止时刻显式携同一 Cookie 请求应返回 `401 SESSION_EXPIRED`。全程只登录一次。 |
| 会话截止时间无效 | 建立两个认证会话，在测试夹具中分别移除 `expiresAt`、将其替换为错误类型，保留其余属性。在原期限内分别携原 Cookie 请求 `GET /api/auth/me`，首次及重复请求均应返回 `401 AUTHENTICATION_REQUIRED`。核对原会话已失效。重新登录后用新 Cookie 请求 `/api/auth/me` 应返回 `200`。 |
| 固定期限 | 登录后保存原会话 Cookie，核对 Cookie 和 `expiresAt` 的截止时间，持续访问时两者均沿用原值。保持服务端会话记录可读取，在测试时钟推进到登录后 11:59:59 和 12:00:00 时分别显式携带原 Cookie 请求 `/api/auth/me`，预期先返回 `200`，再返回 `401 SESSION_EXPIRED`。单独发送无 Cookie 请求，预期 `401 AUTHENTICATION_REQUIRED`。重新登录恢复访问。报告注明使用模拟时间。 |
| 开户遇到临时故障并确认回滚 | 以有效管理员会话、CSRF 令牌和未占用的用户名提交开户请求，模拟临时写入失败并确认事务回滚。核对 `503 ACCOUNT_CREATE_FAILED`、接口约定的 `message` 和 `request_id`。目标账号应为 0 行，页面保留原用户名。恢复后手动重试应返回 `201`，目标账号应为 1 行。 |
| 开户提交结果未知 | 使用两个未占用的用户名，分别模拟数据库实际提交和未提交、但后端都未收到提交确认。浏览器两次均应收到 `503 ACCOUNT_CREATE_OUTCOME_UNKNOWN`、约定的 `message` 和 `request_id`。核对页面保留原用户名、提示核对且未自动重发。恢复后按原用户名手动重试，已提交例应返回 `409` 并继续提示核对，未提交例应返回 `201`。分别核对目标账号最终为 1 行，并用原凭证在独立会话登录。 |
| 开户响应丢失 | 用未占用的用户名开户，模拟事务已提交但浏览器未收到响应。核对页面保留原用户名并提示核对，且未自动重发。手动以原用户名重试应返回 `409 USERNAME_ALREADY_EXISTS`，页面继续提示核对原账号。验证同事可在独立会话用原凭证登录，数据库中只有一行目标账号。 |
| 同事登录 | 管理员网页创建普通用户，普通用户在独立浏览器上下文和独立 Cookie 中登录。 |
| 密码边界 | 管理员通过 HTTP 提交合法用户名和 11 字符密码。核对 `400`、`VALIDATION_FAILED`、密码字段的 `TOO_SHORT`、可读提示及 `request_id`，查询确认账号未创建。改用 12 个相同字母可创建并登录。补充 Unicode 与空格行为的回归验证。 |
| 开户 JSON 字段重复 | 管理员携有效 CSRF 令牌直接发送原始 JSON 正文。第一例写两个不同且未占用的 `username` 和一个合法密码。第二例写一个未占用的 `username` 和两个相同的合法 `password`。两次均应返回 `400 INVALID_REQUEST`、约定的格式错误提示和 `request_id`，省略 `errors`。每次按正文涉及的所有用户名查询 `platform_user`，预期均为 0 行。 |
| 开户 JSON 结构 | 管理员携有效 CSRF 令牌分别提交 `[]`、`null` 和 `{}`。前两者应返回 `400 INVALID_REQUEST` 并省略 `errors`，空对象应返回 `400 VALIDATION_FAILED` 和两个必填字段错误。 |
| 多个字段错误 | 按接口文档的组合示例提交开户请求，按字段核对三项错误码和可读修正提示，响应省略输入值。 |
| 登录密码输入 | 获取有效 CSRF 令牌，分别省略密码和提交空密码，均应得到 `400` 和 `password/REQUIRED`。非空错误密码应得到 `401 INVALID_CREDENTIALS`。 |
| 会话存储暂时不可用 | 在有效会话中模拟 `/me` 读取失败，预期 `503 SESSION_READ_FAILED`，恢复后重试应返回 `200`。分别在退出和开户的认证阶段模拟读取失败，均应返回 `503 SESSION_READ_FAILED` 及相应消息。恢复后用同一 Cookie 读取 `/me` 应为 `200`，目标用户名应为 0 行；手动重试原操作分别得到 `204` 和 `201`（使用独立会话设置两例）。另模拟退出时撤销写入失败且未提交，预期 `503 SESSION_REVOCATION_FAILED`，Cookie 仍在且页面提示退出待确认。恢复后重试退出应返回 `204`，再读 `/me` 应返回 `401`。 |
| 登录后获取令牌失败 | 让登录返回 `200`，随后令牌请求返回 `503 CSRF_TOKEN_UNAVAILABLE`。检查页面可读 `/me`，写操作暂时停用。重试取得令牌后恢复写操作，核对整个过程仅一次登录 POST。 |
| CSRF 恢复 | 写请求被拒后分别模拟重新获取令牌成功、暂时不可用和网络中断。核对输入保留、各分支提示和写请求次数，只有用户再次提交才发出第二次写请求。 |
| 角色隔离 | 普通用户在独立会话携带有效 CSRF 令牌，用未占用的用户名分别提交合法密码和 11 字符密码。两次均应返回 `403` 和权限提示，响应省略 `errors`。每次请求后按目标用户名查询 `platform_user`，预期为 0 行。 |
| 创建请求含多余字段 | 管理员携带有效 CSRF 令牌，以未使用的用户名和合法密码提交创建请求，额外传入 `"role": "ADMIN"`。预期返回 `400`，按目标用户名查询 `platform_user` 得到 0 行。 |

后端以真实端口 HTTP 测试和 Testcontainers PostgreSQL 验证。数据库查询补充确认账号数量及拒绝请求后的数据状态。浏览器验证页面操作与导航。本地服务验收、自动化测试、模拟时间和用户复验分别按实际结果记录。
