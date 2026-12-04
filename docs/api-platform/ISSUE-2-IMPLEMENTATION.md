# Issue #2 实施设计

状态：后端已完成部署初始化（切片 1）和登录/身份/退出接口 + 固定 12 小时会话（切片 2）；前端页面、真实服务验收和用户复验未完成。

本页负责把已确认行为映射到组件、调用顺序和实现边界。产品范围见 [Issue #2](https://github.com/CHZarles/api-platform/issues/2)，业务规则见[领域模型](IDENTITY-DOMAIN-MODEL.md)，表结构与事务见[数据库设计](IDENTITY-DATABASE-DESIGN.md)，对外行为见 [HTTP 契约](IDENTITY-HTTP-API.md)。本页不重复这些定义，也不记录验收结果。

## 交付与停止点

1. **首个管理员网页登录**：完成部署初始化、网页登录、重复初始化和固定 12 小时会话。交付启动命令、预期结果、关键代码位置和实际验证记录后停止，等待用户亲自复验并通知继续。
2. **管理员创建普通用户**：完成网页开户、普通用户独立登录、密码边界和角色隔离。该步依赖用户对第一步的继续指令。

实际验收状态只在 [Issue #2](https://github.com/CHZarles/api-platform/issues/2) 更新。测试代码出现后，具体断言和运行结果以测试及 Issue 证据为准。

## 沿用的决策

| 主题 | 决定 | 权威依据 |
| --- | --- | --- |
| 身份与角色 | 独立账号系统，首个管理员由部署初始化创建 | [ADR-0001](adr/0001-independent-identity-and-internal-roles.md) |
| Web 与数据 | React 前端、Spring Boot 后端、PostgreSQL、JPA、Flyway | [ADR-0004](adr/0004-separated-web-frontend.md)、[ADR-0006](adr/0006-postgresql.md)、[ADR-0008](adr/0008-flyway-migrations.md)、[ADR-0011](adr/0011-spring-data-jpa.md) |
| 认证 | Spring Security 服务端会话，Spring Session JDBC 持久化，CSRF 防护 | [ADR-0009](adr/0009-web-session-authentication.md) |
| 密码 | Argon2id，独立随机盐，摘要保存算法参数 | [ADR-0012](adr/0012-password-hashing.md) |
| 同源访问 | 前端静态资源和 `/api` 同站点提供；本地 Vite 代理 `/api` | [ADR-0016](adr/0016-same-origin-web-access.md) |
| 错误与配置 | 稳定错误类别、请求编号、凭证脱敏、环境变量注入敏感值 | [ADR-0017](adr/0017-structured-logging-errors.md)、[ADR-0020](adr/0020-configuration-secrets.md) |
| 构建与测试 | Maven、JUnit、Spring Boot Test、Testcontainers、Vitest/RTL、Playwright | [ADR-0007](adr/0007-maven-build.md)、[ADR-0018](adr/0018-testing-stack.md) |

## 组件与边界

| 组件 | 数据与职责 | 协作边界 |
| --- | --- | --- |
| 启动器与管理员初始化服务 | 完成迁移和 JPA 校验后执行；调用数据库设计中的初始化事务，所有实例都跳过时才允许应用就绪 | 初始化记录、并发和回滚由[数据库设计](IDENTITY-DATABASE-DESIGN.md#初始化事务)定义。 |
| Spring Security 过滤器链 | 接收同源网页请求，执行认证、CSRF 和角色检查；连接登录、当前身份、退出和开户入口 | 请求顺序、状态码和错误正文由 [HTTP 契约](IDENTITY-HTTP-API.md#错误及处理顺序)定义。 |
| 用户认证组件 | 按原值查询账号，使用已保存参数校验密码；需要时条件升级摘要，再构造精简认证身份 | 密码原文只用于本次请求；不得把 JPA 实体、密码摘要或凭证复制进会话。 |
| 会话生命周期组件 | 登录成功后更换会话标识，在保存会话成功后才返回登录成功；恢复身份时校验固定截止时间 | 会话属性、失效规则和序列化约束见[数据库设计](IDENTITY-DATABASE-DESIGN.md#会话表与属性表)，传输行为见 HTTP 契约。 |
| HTTP 接口层 | 负责公共响应头、JSON 形态、表单与 JSON 解析、稳定错误映射和页面恢复动作 | 本层不重新定义业务规则；接口、字段、状态码和文案以 HTTP 契约为准。 |
| 账号创建服务 | 权限通过后以事务创建普通用户；唯一冲突和提交结果未知分别映射为稳定响应 | 角色、唯一约束和事务结果见[数据库设计](IDENTITY-DATABASE-DESIGN.md#写入与失败行为)。 |
| React 页面 | 保存 CSRF 令牌和未提交表单，恢复当前身份，展示契约规定的登录、过期与重试状态 | 不持久化密码；失败后只由用户手动重试写操作。 |

## 实现类型

类型名均为建议名；持久化实体字段以[数据库设计](IDENTITY-DATABASE-DESIGN.md)为准，下面只列出实现层需要确认的类型形状。

| 类型 | 字段与 Java 类型 | 说明 |
| --- | --- | --- |
| `PlatformUser`（JPA 实体） | 见[数据库设计](IDENTITY-DATABASE-DESIGN.md#数据字典) | 持久化用户实体，不进入认证会话。 |
| `BootstrapState`（JPA 实体） | `Integer id`、`boolean completed` | 初始化完成记录，由 Flyway 预置一行。 |
| `SessionPrincipal` | `Long userId`、`String username`、`Role role`、`long serialVersionUID` | 可序列化的精简认证身份；`Role` 为已确认枚举。 |
| 会话时间属性 | `Instant authenticatedAt`、`Instant expiresAt` | 认证成功时写入当前会话，后续读取沿用原值。 |
| `UserResponse` | `String id`、`String username`、`Role role` | JSON 中 `id` 用字符串，避免 JavaScript 数字精度损失。 |
| `CurrentUserResponse` | `UserResponse user`、`Instant expiresAt` | 登录和 `/api/auth/me` 共用；时间序列化为 UTC ISO 8601。 |

## 登录流程

下图只展示组件顺序和两个关键提交点。输入校验、CSRF、服务恢复和凭证错误分支由 [HTTP 契约](IDENTITY-HTTP-API.md#错误及处理顺序)定义，不在此重复。

```mermaid
sequenceDiagram
    participant B as 浏览器
    participant S as Spring Security
    participant U as 用户认证组件
    participant P as PostgreSQL
    participant J as Spring Session JDBC
    B->>S: POST /api/auth/login（表单与 CSRF）
    S->>U: 校验原始用户名和密码
    U->>P: 查询用户与当前密码摘要
    P-->>U: 用户、角色和密码摘要
    U->>U: 校验密码，按需条件升级摘要
    U-->>S: 精简认证身份
    S->>S: 更换会话标识并写入固定截止时间
    S->>J: 保存认证会话
    J->>P: 写入会话与会话属性
    J-->>S: 保存成功
    S-->>B: 200 身份、expiresAt 与会话 Cookie
    B->>S: GET /api/auth/me（携带 Cookie）
    S->>J: 读取本次会话
    J->>P: 读取会话与会话属性
    J-->>S: 身份、authenticatedAt、expiresAt
    S->>S: 校验截止时间
    S-->>B: 200 当前身份与 expiresAt
```

登录响应必须等待会话保存成功。受保护请求先完成会话与固定期限检查，再执行业务和角色判断。期限异常、读取失败和会话保存失败均按 HTTP 契约失败关闭，不生成可用认证状态。

## 已确认的实现选择

| 主题 | 实现决定 |
| --- | --- |
| 启动顺序 | 依次执行 Flyway 迁移、JPA 结构校验、管理员初始化，全部成功后才就绪。迁移或初始化失败时应用启动失败。 |
| 管理员初始化 | 应用启动时自动执行；完成记录存在时跳过并保留原凭证。首次缺少初始化凭证时启动失败；成功后可以移除该凭证。 |
| 登录入口 | 使用 Spring Security 标准表单过滤链和 `application/x-www-form-urlencoded`；在标准过滤器裁剪用户名之前完成原始值校验。实现时复核所选版本过滤器行为。 |
| 会话身份 | `SessionPrincipal` 只含用户 ID、用户名和角色；`authenticatedAt`、`expiresAt` 作为独立会话属性保存。 |
| 会话期限 | `expiresAt = authenticatedAt + 12 小时`。Spring Session 的最大空闲时间也设为 12 小时，绝对期限与空闲期限都不延长。 |
| 会话序列化 | 使用 Spring Session JDBC 默认 Java 序列化；精简身份类声明固定 `serialVersionUID`。不兼容会话必须失效并要求重新登录。 |
| 密码参数 | Argon2id 基线为内存 19 MiB、迭代 2 次、并行度 1、随机盐 16 字节、摘要 32 字节。实施时核对库的参数单位并测量本地验证耗时。 |
| 摘要升级 | 正确密码验证成功后，如参数需升级，则以当前策略和新随机盐生成摘要，并按用户 ID 与旧摘要条件更新，避免覆盖并发变更。 |
| 持久化偏好 | 业务数据优先使用 JPA 标准能力、关系约束和事务；数据库方言差异集中在迁移脚本和 Spring Session JDBC 适配。 |
| 时间测试 | 期限判断通过可替换时钟测试；生产请求使用后端时钟。 |
| 依赖版本 | Spring Boot 4.0.10、Spring Security 7.0.9、Spring Session JDBC 4.0.6、Flyway 11.14.1、Bouncy Castle bcprov-jdk18on 1.87、PostgreSQL 42.7.14、Testcontainers 2.0.5、Spring REST Docs 4.0.3；Java 21，Maven Wrapper 3.9.16。REST Docs 使用 MockMvc 集成，Testcontainers 使用 2.x 模块。 |

## 待落实

- 已实现：Spring Security 与 Spring Session 接线、认证/授权失败处理器、会话标识轮换；待补：旧会话反序列化失败处理。
- 确定 Argon2 参数单位、密码码点边界及本机验证耗时。
- 已实现：按 Spring Session JDBC 4.0.6 随附脚本创建两张会话表（`V2__create_spring_session_tables.sql`）。
- 确定本地与生产 Cookie 的 Secure 配置、TLS 和反向代理边界。
- 实测应用启动、HTTP、浏览器、数据库和文档构建命令，并记录真实结果。

## 验证索引

完整验收项留在 Issue #2；本节只说明设计审查时应关注的风险和验证层级。

| 风险 | 权威规则 | 验证层级 |
| --- | --- | --- |
| 空库初始化、重复初始化和并发启动 | [领域模型](IDENTITY-DOMAIN-MODEL.md#初始化完成状态) · [数据库设计](IDENTITY-DATABASE-DESIGN.md#初始化事务) | Testcontainers PostgreSQL、进程重启、单次浏览器登录 |
| 登录输入、CSRF、凭证错误和恢复动作 | [HTTP 契约](IDENTITY-HTTP-API.md) | 真实端口 HTTP 测试、Vitest/RTL、Playwright |
| 固定期限、应用重启后的会话恢复和无效会话属性 | [领域模型](IDENTITY-DOMAIN-MODEL.md#不变量与业务规则) · [数据库设计](IDENTITY-DATABASE-DESIGN.md#会话表与属性表) · [HTTP 契约](IDENTITY-HTTP-API.md#错误及处理顺序) | 可替换时钟的 HTTP 测试、保留数据库重启、浏览器恢复 |
| 开户、并发重名、事务结果未知和角色隔离 | [数据库设计](IDENTITY-DATABASE-DESIGN.md#写入与失败行为) · [HTTP 契约](IDENTITY-HTTP-API.md#第二步创建同事账号) | HTTP 测试、数据库查询、独立 Cookie 容器 |
| 接口示例、脱敏和发布门禁 | [ADR-0021](adr/0021-test-generated-api-docs.md) | 从同一测试生成 REST Docs、检查最终 HTML |

## 当前交接

- 工作分支：`issue-2-internal-login`。
- 已完成：整体设计确认；后端 Maven 构建骨架、依赖版本矩阵和 Maven Wrapper；切片 1 的部署初始化；切片 2 的四个认证接口、固定 12 小时会话和稳定错误响应。
- 未完成：前端登录页和受保护页（切片 3）、REST Docs 生成、摘要按需升级、持久会话 Cookie 与生产 `Secure` 配置、受保护写请求的截止时间检查、会话读取和撤销失败处理、保留数据库重启验证和用户复验。
- 下一步：实现切片 3 前端页面，然后做第一步本地整体验收（空库初始化 → 网页登录 → 重复部署 → 12 小时会话），再交给用户复验。
