# Issue #3 切片 3 实施设计

管理员在用户管理页确认授予或撤销角色。目标的旧会话失效，重新登录后使用新角色。本文说明当前接线和验收夹具。业务规则见[领域模型](IDENTITY-DOMAIN-MODEL.md#管理员角色变更)，接口与页面恢复见 [HTTP 契约](IDENTITY-HTTP-API.md#切片-3授予和撤销管理员角色)，表结构与提交边界见[数据库设计](IDENTITY-DATABASE-DESIGN.md#切片-3-角色变更记录与事务)。交付状态见 [Issue #3](https://github.com/CHZarles/api-platform/issues/3)。

## 组件接线

| 入口 | 当前职责与复用点 |
| --- | --- |
| [SecurityConfig](../../backend/src/main/java/platform/identity/config/SecurityConfig.java) | 新路径已被 `/api/admin/**` 的 `ADMIN` 规则覆盖。沿用会话版本、CSRF、待改密和角色检查的既有顺序。 |
| [AccountRoleController](../../backend/src/main/java/platform/identity/user/AccountRoleController.java) | 接收 `PUT /api/admin/users/{id}/role`。按[状态控制器](../../backend/src/main/java/platform/identity/user/AccountStatusController.java)的流式读取模式显式检查查询串和完整正文，将合法值映射为 [Role](../../backend/src/main/java/platform/identity/user/Role.java)。从认证身份与请求属性取得操作人和期限。状态控制器文件中的 `ManagementFailureHandler` 已包括角色控制器，统一处理锁内拒绝。 |
| [AccountRoleService](../../backend/src/main/java/platform/identity/user/AccountRoleService.java) | 接收 `SessionPrincipal actor, Instant expiresAt, long targetId, Role role`。沿用[状态服务](../../backend/src/main/java/platform/identity/user/AccountStatusService.java)的 `TransactionTemplate` 与提交异常分类，调用 [ManagementAuthority.lockAndCheck](../../backend/src/main/java/platform/identity/user/ManagementAuthority.java)。用参数化 JDBC 写账号和记录，成功返回现有 `AccountStatusService.Account` 投影。控制器将目标缺失、自我修改、回滚和提交结果未知分别映射到契约。 |
| [认证客户端](../../frontend/src/auth.ts) | `changeAccountRole(id, role, csrf)` 按确认时指定的 `Account['role']` 发送请求，使用现有 `apiRequest<Account>`、令牌头和 `AuthError`。 |
| [UserManagement](../../frontend/src/UserManagement.tsx) 与 [App](../../frontend/src/App.tsx) | 列表行展示确认或取消，保留选定的目标和拟设角色。沿用行更新、`loadUsers`、令牌刷新与会话恢复。角色请求进行中或结果待核对时，把写入禁用状态传给 `App` 的开户表单，同时阻止列表中的其他管理写入。成功核对后清除旧确认，下一次更改须重新确认。 |

`UserManagement` 为挂载效果记录代次。列表、状态、重置和角色请求完成时核对代次；卸载或 StrictMode 重挂载后，旧响应不再更新页面、恢复身份、刷新令牌或发起结果核对，避免干扰重新登录后的身份。

## 关键顺序

```mermaid
sequenceDiagram
    actor Admin as 操作人
    participant Web as 安全过滤器与角色接口
    participant Service as 角色服务
    participant DB as PostgreSQL
    Admin->>Web: 确认目标与拟设角色，提交 PUT
    Web->>Service: 传入已验证身份、截止时间、目标 ID 与角色
    Service->>DB: 开始事务，取得共用管理锁
    Service->>DB: 按锁内当前时间和账号状态复核操作人，再读目标
    alt 其他账号已是所请求角色
        Service->>DB: 结束只读操作
        Service-->>Web: 当前目标投影
    else 实际变化
        Service->>DB: 更新角色与版本，取得响应投影
        Service->>DB: 插入本次角色变更记录
        alt 插入失败且确认回滚
            Service->>DB: 回滚账号更新
            Service-->>Web: ROLE_UPDATE_FAILED
        else 写入成功
            Service->>DB: 提交
            alt 确认提交
                DB-->>Service: 提交成功
                Service-->>Web: 更新后的目标投影
            else 提交确认丢失
                Service-->>Web: ROLE_UPDATE_OUTCOME_UNKNOWN
            end
        end
    end
    Web-->>Admin: 返回投影或相应错误
```

提交决定旧身份失效的时点。已通过过滤器的其他管理写入仍须等锁并复核。登录与提交交错沿用[登录最终复查](ISSUE-3-SLICE-1-DESIGN.md#禁用与登录交错)。接口提交结果未知或浏览器丢失响应时，页面进入[只读核对流程](IDENTITY-HTTP-API.md#角色页面与结果核对)。

## 验收数据与断言

[AccountRoleApiTests](../../backend/src/test/java/platform/identity/AccountRoleApiTests.java) 在独立 PostgreSQL 16 和真实 HTTP 端口使用初始化管理员 A，通过开户接口创建 B 和对照用户 C。用 C 登录，保存独立 Cookie 及 `/me` 返回的身份和截止时间。撤权用例在登录前将 B 设为 `ADMIN`，授权用例保留 `USER`。保存数据库分配的 ID，每例记录目标初始版本 `v`、摘要、启用与待改密标志，以及变更表总行数 `n`。为目标保留两份独立 Cookie B1、B2，写请求从对应会话取得 CSRF。并发用例只设 A、B 两名有效管理员。各用例重新准备初始数据。

| 场景 | 操作与断言 |
| --- | --- |
| 撤销 B 的管理员角色 | A 提交 `USER` 得 `200`，账号投影为 B 的字符串 ID、原用户名、`USER`、`enabled=true`。B1 读 `/api/auth/me`、B2 读管理列表均 `401 AUTHENTICATION_REQUIRED`。B 用原密码新登录，`/me` 为 `USER`，列表 `403 ADMIN_REQUIRED`。库内版本 `v+1`，记录 `n+1`，新增行是 A→B、`ADMIN`→`USER`。用请求前后两次数据库时间夹住 `changed_at`，按 UTC 比较。A 仍可读列表，C 的身份与期限保持原值。 |
| 授予 B 管理员角色 | A 提交 `ADMIN` 得 `200`，旧 B1/B2 均 `401`。用原密码新登录取得 `ADMIN`，读管理列表 `200`。版本 `v+1`、记录 `n+1`，新增行是 A→B、`USER`→`ADMIN`，摘要及两个标志与初始值相同。 |
| 角色相同及自我修改 | A 连续两次提交 B 的初始角色，各得 `200` 原投影，B1/B2 仍可读身份，版本 `v`、记录 `n`。A 对自己分别提交 `USER` 和 `ADMIN` 均得 `409 SELF_ROLE_CHANGE_FORBIDDEN`，A 的权限、版本及记录数保持原值。 |
| 禁用或待改密的目标 | 先经状态或重置接口准备 B，再取基线。分别为禁用、待改密目标授予 `ADMIN`，断言 `200`、`v+1`、`n+1`，摘要与两个标志保持原值。禁用者仍不能登录。待改密者的旧受限 Cookie `401`，用临时密码重新登录后仍为受限身份，管理列表 `403 PASSWORD_CHANGE_REQUIRED`。 |
| 权限与输入顺序 | 用非法 ID 和坏正文分别配匿名会话、缺 CSRF 的正常会话、有效 CSRF 的待改密管理员或普通用户，按[判断顺序](IDENTITY-HTTP-API.md#角色请求的判断顺序与失败)先断言 `401` 或对应的 `403` 错误码。以 A 覆盖 ID 为 `0` 或超出 `BIGINT`、媒体类型错误、查询串、契约列出的每种坏 JSON 及合法但不存在的 ID，断言对应 `400`、`415` 或 `404`。均无写入。 |
| 审计插入失败 | 只在独立测试库对目标的记录插入设置抛错的 `BEFORE INSERT` 触发器。A 撤销 B 得 `503 ROLE_UPDATE_FAILED`。另开连接读取 B，断言仍是 `ADMIN`、`v`、原摘要与原标志，记录 `n`。B1/B2 仍能读管理列表。解除故障后手动重提可成功，验证最终 `v+1`、`n+1`。 |
| 互相撤权及交叉禁用、重置 | A 撤权 B，同时 B 分别尝试撤权、禁用或重置 A。两请求均通过过滤器后，在真实管理锁上控制两种取锁顺序。先提交的撤权或禁用得 `200`，重置得 `204`；落后者均 `401 AUTHENTICATION_REQUIRED`。只有先行者的目标版本加一，仅当先行者执行撤权才增加一条记录。通过先行者原 Cookie 读管理列表 `200`，再从数据库核对有效管理员恰剩一人。 |
| 等锁期间到期、登录与撤权交错 | 用测试时钟在角色请求等待管理锁期间推进至 `expiresAt`，断言 `401 SESSION_EXPIRED`、版本 `v`、记录 `n`。暂停 B 的登录于最终复查前或复查后但保存前，再由 A 撤权。前者登录 `401 INVALID_CREDENTIALS`，后者即便收到 `200`，其旧快照访问 `/me` 仍为 `401`。 |
| 结果未知与页面恢复 | 注入提交成功后确认丢失，HTTP 返回 `503 ROLE_UPDATE_OUTCOME_UNKNOWN`，独立数据库连接确认 `v+1`、`n+1`。页面测试另模拟写响应丢失、请求未到达、首次核对读取失败。每次操作只发送一个 PUT，随后仅 GET，读失败期间无法写入；成功读取当前角色后仍显示未知结果。取消确认发送零次 PUT。CSRF 恢复后等待用户手动确认。 |
| V4 升级与既有路径 | 使用切片 2 基线 `6d8f589` 生成含非零版本的旧账号与 Cookie，同库迁移 V5，断言记录表为空、旧 `/me` 身份及截止时间一致，首次实际变更才使旧 Cookie 失效。继续执行[切片 1 回归](ISSUE-3-SLICE-1-DESIGN.md#验收矩阵)和[切片 2 回归](ISSUE-3-SLICE-2-DESIGN.md#验收数据与断言)。 |

并发沿用[管理锁测试同步点](../../backend/src/test/java/platform/identity/AccountStatusTestFaults.java)确认真实等待。角色事务命名为 `account-role`，测试夹具的 `isManagement` 包括该名称。写入故障匹配 `UPDATE platform_user SET role`，事务开始和提交确认故障分别使用 `begin` 和 `commit`；记录插入失败使用真实数据库触发器。`response-lost` 在提交后暂停，客户端用真实 Socket 断开连接。锁等待超时及认证版本上限也验证为确认失败。各故障断言观察对应同步点或预期错误码。

[页面测试](../../frontend/src/UserManagement.test.tsx) 检查确认、取消、执行期间停用开户、明确失败与手动重提、令牌恢复及未知结果只读核对。[浏览器测试](../../frontend/e2e/account-role.spec.ts) 用两个独立上下文完成授权、重新登录、撤权、再次登录，核对管理入口随当前身份显示。[旧 Cookie 测试](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) 包含 V4 基线。通过断言的授予和撤销交互生成脱敏片段，接入[现有接口文档构建](../../README.md#文档构建)。
