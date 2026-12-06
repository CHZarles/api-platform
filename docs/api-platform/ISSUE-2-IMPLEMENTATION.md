# Issue #2 实施设计

本页说明登录与开户的组件接线和当前调用顺序，包括 #3 切片 1 对共享认证流程的调整。业务规则见[领域模型](IDENTITY-DOMAIN-MODEL.md)，表结构与事务见[数据库设计](IDENTITY-DATABASE-DESIGN.md)，对外行为见 [HTTP 契约](IDENTITY-HTTP-API.md)。#2 的交付记录见 [Issue #2](https://github.com/CHZarles/api-platform/issues/2)，账号管理的进度见 [Issue #3](https://github.com/CHZarles/api-platform/issues/3)。

## 交付与停止点

#2 按以下两个行为交付，历史停止点与验收记录保留在原 Issue，后续任务以自己的委托范围为准。

1. **首个管理员网页登录**：部署初始化、网页登录、重复初始化和固定 12 小时会话。
2. **管理员创建普通用户**：网页开户、普通用户独立登录、密码边界和角色隔离。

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
| 管理员初始化 | `BootstrapRunner` 在应用启动时调用 `BootstrapService`，依照[初始化事务](IDENTITY-DATABASE-DESIGN.md#初始化事务)处理创建或跳过。 | 创建和跳过均可使应用就绪，初始化失败阻止就绪。 |
| Spring Security 过滤器链 | `SecurityConfig` 注册登录过滤器和失败处理器，配置匿名入口、CSRF 和受保护路径。 | 请求顺序与错误映射见 [HTTP 契约](IDENTITY-HTTP-API.md#错误及处理顺序)。 |
| `platform.identity.auth` | `PlatformUserDetailsService` 加载账号供 Spring Security 校验密码，`SessionService` 轮换会话 ID 并保存认证状态。 | 会话持久化见[会话表与属性表](IDENTITY-DATABASE-DESIGN.md#会话表与属性表)。 |
| `platform.identity.auth.web` | `LoginAuthenticationFilter` 校验原始表单。`AuthSuccessHandler` 写入精简身份并等待保存结果。`AuthController` 处理令牌、当前身份与退出。 | `WebConfig` 添加公共响应头，认证与授权处理器负责错误响应。 |
| 账号创建 | `AccountCreationController` 在安全过滤器检查后校验 JSON，并传入操作人身份和固定期限。`AccountCreationService` 在事务锁内复核操作人，再通过 JPA 写入并检查用户名唯一约束，提交得到确认后才返回成功。 | 与状态写入共用的锁和权限复核见[切片 1 组件职责](ISSUE-3-SLICE-1-DESIGN.md#组件职责)，事务协议见[数据库设计](IDENTITY-DATABASE-DESIGN.md#切片-1-迁移和事务设计)。 |
| [React 页面](../../frontend/src/App.tsx) | 恢复身份，向管理员显示开户表单，在内存中保存令牌、未提交表单和结果未知的用户名。 | [认证客户端](../../frontend/src/auth.ts)通过同源 `/api` 调用接口。页面恢复规则见 [HTTP 契约](IDENTITY-HTTP-API.md#错误及处理顺序)。 |

## 实现类型

持久化实体和会话属性见[数据库设计](IDENTITY-DATABASE-DESIGN.md)。以下类型连接 Spring Security 和 HTTP 层，字段的对外格式见 [HTTP 契约](IDENTITY-HTTP-API.md#第一步登录读取身份退出)。

| 类型 | 字段与 Java 类型 | 说明 |
| --- | --- | --- |
| `UserResponse` | `String id`、`String username`、`String role` | 把内部角色枚举转换为响应字段。 |
| `CurrentUserResponse` | `UserResponse user`、`Instant expiresAt` | 登录和当前身份共用。 |

## 登录流程

下图展示登录流程。HTTP 分支见[错误及处理顺序](IDENTITY-HTTP-API.md#错误及处理顺序)。

```mermaid
sequenceDiagram
    participant B as 浏览器
    participant S as Spring Security
    participant U as 用户认证组件
    participant P as PostgreSQL
    participant J as Spring Session JDBC
    B->>S: POST /api/auth/login（表单与 CSRF）
    S->>U: 校验原始用户名和密码
    U->>P: 查询账号、密码摘要、enabled 与 auth_version
    P-->>U: 当前账号与凭证
    U->>U: 检查启用状态，校验密码
    opt 密码正确且摘要需要升级
        U->>P: 按用户 ID 和旧摘要条件更新
        P-->>U: 写入结果或存储异常
        opt 更新影响零行
            U->>P: 重新查询账号和摘要
            P-->>U: 当前账号和摘要或存储异常
            U->>U: 重新校验提交的密码
            opt 密码仍正确且仍需升级
                U->>P: 用重读的摘要再执行一次条件更新
                P-->>U: 写入结果或存储异常
            end
        end
    end
    opt 启用状态、密码与摘要处理均通过
        U->>P: 按用户 ID 复查 enabled 与凭证验证时的 auth_version
        P-->>U: 当前认证状态或读取异常
    end
    alt 账号查询、最终复查或摘要写入失败
        U-->>S: 凭证存储异常
        S-->>B: 503 CREDENTIAL_READ_FAILED 或 CREDENTIAL_UPDATE_FAILED
    else 密码错误、账号禁用或最终复查不通过
        U-->>S: 无效凭证
        S-->>B: 401 INVALID_CREDENTIALS
    else 凭证与最终复查均通过
        U-->>S: 已验证的认证身份和 authVersion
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
        S->>P: 按用户 ID、enabled 与会话 authVersion 检查当前账号
        P-->>S: 账号状态或读取异常
        alt 账号启用且版本匹配
            S-->>B: 200 当前身份与 expiresAt
        else 账号不存在、禁用或版本不匹配
            S-->>B: 401 AUTHENTICATION_REQUIRED
        else 账号状态读取失败
            S-->>B: 503 ACCOUNT_STATUS_READ_FAILED，保留 Cookie
        end
    end
```

`SessionService` 通过反射取得当前 Spring Session 对象，以便在发送登录响应前保存。保存失败时丢弃当前请求的会话，避免 Spring Session 在写响应时重试。升级 Spring Session 后须复验登录成功及会话保存失败两条路径。

最终认证复查由 `PasswordUpgradeAuthenticationProvider` 在返回认证成功前执行；失败不会进入 Spring Security 的成功会话策略或写入本次身份。图中读取当前身份的成功路径以会话未到期为前提；期限和会话存储故障仍按 HTTP 契约提前返回。禁用与登录交错的边界见[切片 1 关键顺序](ISSUE-3-SLICE-1-DESIGN.md#禁用与登录交错)。

## 已确认的实现选择

| 主题 | 实现决定 |
| --- | --- |
| 登录入口 | 原值检查先于 Spring Security 标准过滤器的用户名裁剪。 |
| 会话期限与账号状态 | `SecurityConfig` 用同一匿名路径集合配置授权和过滤器范围。`SessionValidationFilter` 在 CSRF 过滤器之前检查所有受保护请求，先比对固定截止时间，再校验当前账号启用状态和认证版本。Spring Session 另外按最后访问时间计算 12 小时空闲期限。 |
| 会话读取故障 | Spring Security 首次读取认证身份时从 JDBC 加载会话。`SessionValidationFilter` 在读取阶段处理数据库访问与事务异常，并在 WARN 日志中记录与响应一致的 `request_id` 和异常类型。对外响应见 [HTTP 契约](IDENTITY-HTTP-API.md#错误及处理顺序)。日志字段与脱敏规则见 [ADR-0017](adr/0017-structured-logging-errors.md)。 |
| 旧会话失效 | Spring Session JDBC 在读取属性时才反序列化。`SessionValidationFilter` 识别这一阶段的反序列化失败，通过 `HttpSession.invalidate()` 撤销当前会话，由 Spring Session 清除 Cookie。响应与恢复动作见 [HTTP 契约](IDENTITY-HTTP-API.md#错误及处理顺序)。 |
| 退出撤销故障 | Spring Session 在删除数据库记录前标记 Cookie 待清除。`AuthController` 捕获撤销阶段的数据库访问或事务异常，在 WARN 日志中记录请求编号与异常类型，并设置本次请求的失败标记。Cookie 序列化器据此跳过清除操作。响应与重试行为见 [HTTP 契约](IDENTITY-HTTP-API.md#错误及处理顺序)。 |
| 会话 Cookie | `SecurityConfig` 让 Spring Session 按 [HTTP 契约](IDENTITY-HTTP-API.md#第一步登录读取身份退出)签发和清除 Cookie。默认按 Servlet 请求的安全标记决定是否加 `Secure`。生产 TLS 在反向代理终止且后端收到 HTTP 请求时，设置 `SESSION_COOKIE_SECURE=true`，让签发和清除响应都带 `Secure`。 |
| 密码参数 | `PasswordConfig` 为 Argon2id 配置内存 19 MiB、迭代 2 次、并行度 1、随机盐 16 字节和摘要 32 字节。 |
| 密码摘要升级 | `PasswordUpgradeAuthenticationProvider` 在密码验证通过后、创建会话前检查是否需要升级。条件更新由 `PlatformUserDetailsService` 在事务中通过参数化 JDBC 执行，避免 Hibernate 在写入异常中把失败行内容写入应用日志。 |
| 持久化偏好 | 初始化与开户使用 JPA；摘要条件更新、账号状态投影与更新使用参数化 JDBC。管理写入的 PostgreSQL 事务锁集中在 `ManagementAuthority`，具体边界见[数据库设计](IDENTITY-DATABASE-DESIGN.md#切片-1-迁移和事务设计)。 |
| 依赖版本 | 以 [Maven 配置](../../backend/pom.xml)及其 Spring Boot 依赖管理为准。Maven 发行版见 [Wrapper 配置](../../backend/.mvn/wrapper/maven-wrapper.properties)。 |

## 待落实

- 会话：生产 TLS 与反向代理在部署设计中落实。
- 部署：按 [ADR-0021](adr/0021-test-generated-api-docs.md)在生产入口验证 `/docs/` 路由和应用版本。

## 验证索引

完整验收项留在 Issue #2；本节只说明设计审查时应关注的风险和验证层级。

| 风险 | 权威规则 | 验证层级 |
| --- | --- | --- |
| 空库初始化、重复初始化和并发启动 | [领域模型](IDENTITY-DOMAIN-MODEL.md#初始化完成状态) · [数据库设计](IDENTITY-DATABASE-DESIGN.md#初始化事务) | Testcontainers PostgreSQL、进程重启、单次浏览器登录 |
| 登录输入、CSRF、凭证错误和恢复动作 | [HTTP 契约](IDENTITY-HTTP-API.md) | 真实端口 HTTP 测试、[Vitest/RTL](../../frontend/src/App.test.tsx)、[Playwright](../../frontend/e2e/auth.spec.ts) |
| 固定期限、应用重启后的会话恢复和无效会话属性 | [领域模型](IDENTITY-DOMAIN-MODEL.md#不变量与业务规则) · [数据库设计](IDENTITY-DATABASE-DESIGN.md#会话表与属性表) · [HTTP 契约](IDENTITY-HTTP-API.md#错误及处理顺序) | [认证 HTTP 测试](../../backend/src/test/java/platform/identity/AuthApiTests.java) · [同一 JVM 内重启回归](../../backend/src/test/java/platform/identity/SessionRestartTests.java) · 独立进程重部署和浏览器恢复 |
| 会话读取、保存和退出撤销故障 | [HTTP 契约](IDENTITY-HTTP-API.md#错误及处理顺序) | 真实端口 HTTP 测试和 Testcontainers PostgreSQL。[故障注入器](../../backend/src/test/java/platform/identity/SessionFault.java)随测试应用启动注册，一次故障只作用于带标记的请求。 |
| 开户、并发重名、事务结果未知和角色隔离 | [数据库设计](IDENTITY-DATABASE-DESIGN.md#写入与失败行为) · [HTTP 契约](IDENTITY-HTTP-API.md#第二步创建同事账号) | HTTP 测试、数据库查询、独立 Cookie 容器 |
| 网页开户、手动重试和独立登录 | [HTTP 契约](IDENTITY-HTTP-API.md#第二步创建同事账号) | [组件测试](../../frontend/src/App.test.tsx)覆盖错误提示与重试。[浏览器测试](../../frontend/e2e/auth.spec.ts)用两个独立会话验证开户后的登录和角色显示。 |
| 接口示例、脱敏和发布门禁 | [ADR-0021](adr/0021-test-generated-api-docs.md) | 从同一测试生成 REST Docs、检查最终 HTML |

## 当前交接

当前进度、复验命令和交付停止点见 [Issue #2](https://github.com/CHZarles/api-platform/issues/2)。历次改动与交付记录见[开发日志](../../CHANGELOG.md)。
