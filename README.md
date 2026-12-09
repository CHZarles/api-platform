# API Platform

面向内部用户的独立 API 平台。本地实现包括内部登录、管理员开户、账号状态管理、密码重置与强制改密、管理员角色授予与撤销，以及 API 草稿的保存、修改、首次发布和版本查阅。提交与验收状态见原 Issue。首版产品规格见 [Issue #1](https://github.com/CHZarles/api-platform/issues/1)。

从[本地启动与登录](#本地登录验证)开始。管理员操作见[开户](#网页开户与独立登录)、[禁用与重新启用](#网页禁用与重新启用)、[重置密码与强制改密](#网页重置密码与强制改密)、[授予与撤销管理员角色](#网页授予和撤销管理员角色)。

## 接手与回顾

- **第一次参与项目**：先读[产品范围](docs/api-platform/PRODUCT_SCOPE.md)了解用户和首版目标，再读[开发约定](AGENTS.md)。
- **接手具体任务**：打开原 Issue，确认验收项、工作分支、停止点和最近一次交接，再从“文档导航”进入相关权威页面。
- **隔一段时间回来**：从[开发日志](CHANGELOG.md)了解变化，从 Issue 查看当前验收状态。旧版本使用 Git 历史或 Issue 中明确记录的固定提交。

## 文档导航

每个事实只在一个页面定义。其他页面通过链接引用，不在新位置重新解释。

[未发布草稿修改设计](docs/api-platform/ISSUE-4-DRAFT-DESIGN.md#未发布草稿修改)描述当前接线及拒绝旧修订覆盖的行为。[首次发布设计](docs/api-platform/ISSUE-4-DRAFT-DESIGN.md#首次发布)包含版本快照、接口、事务、网页发布和结果恢复。发布时遇到草稿修订变化的行为见[已确认规则 P-Q1](docs/api-platform/PRODUCT_SCOPE.md#首次发布的并发确认)。

| 文档 | 只负责 | 不负责 |
| --- | --- | --- |
| [产品范围](docs/api-platform/PRODUCT_SCOPE.md) | 用户、首版能力、用户可见限制和未决产品问题 | 表结构、接口字段、实现接线 |
| [领域词汇表](docs/api-platform/GLOSSARY.md) | 术语及其固定含义 | 生命周期、状态码和物理字段 |
| [内部身份领域模型](docs/api-platform/IDENTITY-DOMAIN-MODEL.md) · [账号管理规则](docs/api-platform/IDENTITY-DOMAIN-MODEL.md#账号管理规则) | 概念关系、业务不变量和生命周期 | SQL、HTTP 细节、框架接线 |
| [API 配置领域模型](docs/api-platform/API-DOMAIN-MODEL.md) | 草稿、内部修订、平台 API 身份和版本快照 | 存储类型和传输格式 |
| [架构决策记录](docs/api-platform/adr/) | 跨任务的决策、理由、代价和取代关系 | 当前接口字段、迁移脚本和测试结果 |
| [内部身份数据库设计](docs/api-platform/IDENTITY-DATABASE-DESIGN.md) | 字段、类型、约束、索引、事务和持久化映射 | 业务规则、HTTP 错误和 UI 文案 |
| [API 配置数据库设计](docs/api-platform/API-DATABASE-DESIGN.md) | 草稿与版本存储、修订条件更新、迁移与事务 | HTTP 契约和组件接线 |
| [内部账号 HTTP 接口](docs/api-platform/IDENTITY-HTTP-API.md) | 路径、输入输出、状态码、错误码、Cookie、CSRF 和页面恢复 | 数据库事务、领域概念定义 |
| [API 配置管理 HTTP 接口](docs/api-platform/API-HTTP-API.md) | 草稿与首次发布的请求、结果和客户端恢复 | 数据库事务和组件接线 |
| [Issue #2](https://github.com/CHZarles/api-platform/issues/2) · [Issue #3](https://github.com/CHZarles/api-platform/issues/3) · [Issue #4](https://github.com/CHZarles/api-platform/issues/4) | 任务范围、验收清单、当前状态和证据索引 | 可复用的领域或接口规则 |
| [#2 实施设计](docs/api-platform/ISSUE-2-IMPLEMENTATION.md) | 共享登录、会话和开户的当前组件接线与调用顺序 | 重复的业务规则、契约、测试执行结果 |
| [#3 切片 1 实施设计](docs/api-platform/ISSUE-3-SLICE-1-DESIGN.md) | 账号状态管理的当前组件接线、并发顺序和测试入口 | 切片验收状态、已实现的接口承诺 |
| [#3 切片 2 实施设计](docs/api-platform/ISSUE-3-SLICE-2-DESIGN.md) | 密码重置与强制改密的当前组件接线、并发顺序和测试入口 | 切片验收状态、重复的业务和接口规则 |
| [#3 切片 3 实施设计](docs/api-platform/ISSUE-3-SLICE-3-DESIGN.md) | 授予和撤销管理员角色的组件接线、事务时序和测试入口 | 切片验收状态、重复的业务和接口规则 |
| [#4 草稿实施设计](docs/api-platform/ISSUE-4-DRAFT-DESIGN.md) | 保存、修改、发布与结果核对的前后端接线和时序 | 切片验收状态、重复的业务和接口规则 |
| 测试代码 | 自动化断言和可执行行为 | 产品规则本身 |
| [开发日志](CHANGELOG.md) | 按时间记录改动、验证、提交和部署状态 | 长期规则和完整设计 |

查看实际 HTTP 请求和响应，请打开运行中应用的 `/docs/`。示例由[契约测试生成并随 JAR 发布](#文档构建)。

## 从需求到交付

每次从原 Issue 选择一个能单独验收的行为。先确定本步涉及的产品、领域、数据和接口规则，再开始实现。

设计交付物由本次变更触达的层次决定，更新对应权威页面，不另建一份重复设计：

- 新概念、实体关系或业务不变量：更新相关领域模型（[身份](docs/api-platform/IDENTITY-DOMAIN-MODEL.md)、[API 配置](docs/api-platform/API-DOMAIN-MODEL.md)）。只有职责表讲不清成员和关联时才加类图。
- 表、字段、约束、索引或事务：在对应数据库设计（[身份](docs/api-platform/IDENTITY-DATABASE-DESIGN.md)、[API 配置](docs/api-platform/API-DATABASE-DESIGN.md)）写明数据字典和事务边界。
- 外部路径、请求响应、错误码或页面恢复：更新对应 HTTP 契约（[身份](docs/api-platform/IDENTITY-HTTP-API.md)、[API 配置](docs/api-platform/API-HTTP-API.md)）。
- 多组件调用顺序、事务或失败恢复是审查重点：在实施设计加时序图；否则用组件职责表即可。
- 跨任务且难以撤销的选择：写 ADR；任务级实现选择留在实施设计。

| 阶段 | 必须完成 | 交接证据 |
| --- | --- | --- |
| 确定范围 | 写明操作、可观察结果、前置依赖和停止点。改变用户可见行为的未决问题先交给用户确认。 | Issue 中的验收项和待决问题。 |
| 详细设计 | 按上表更新本步触达的领域模型、数据库设计、HTTP 契约或 ADR；实施设计只补组件职责、事务边界和关键调用顺序。 | 每个触达层的权威文档、组件职责、关键顺序和未决接线。 |
| 实现与测试 | 先按契约写可执行断言，再用现有实现运行。若断言失败，补齐行为并用同一测试复验。若现有实现已通过，保留新增的回归测试并记录验证范围。 | 测试位置、对应提交和契约链接。 |
| 评审与验证 | 对照验收项、ADR、调用方和失败路径检查改动；从文档约定入口复验。 | 命令或操作、环境、结果、模拟时间、未验证项。 |
| 交付与回顾 | 按约定停止点交接。只有发布时再记录版本、部署和恢复方式。 | 已验收项、提交、遗留问题和下一可执行步骤。 |

例如核对 #2 的固定期限时，使用原 Cookie 在截止时刻请求 `/api/auth/me`，并断言 `401 SESSION_EXPIRED`。验收记录必须说明数据库类型、是否使用模拟时间、对应提交和用户复验状态。

## 本地登录验证

准备 Java 21、[前端配置指定的 Node.js](frontend/.nvmrc)、npm 10 和一个独立的 PostgreSQL 16 测试库。首次启动使用空库，并为 `DATABASE_URL`、`DATABASE_USERNAME`、`DATABASE_PASSWORD`、`BOOTSTRAP_ADMIN_USERNAME` 和 `BOOTSTRAP_ADMIN_PASSWORD` 设置本地测试值。后端在启动时创建首个管理员。

在两个终端分别从仓库根目录启动后端和前端。

```sh
cd backend && SESSION_COOKIE_SECURE=false ./mvnw spring-boot:run
```

```sh
cd frontend && npm ci && npm run dev
```

打开 Vite 输出的地址，用初始化的管理员凭证登录。应显示用户名和管理员角色。刷新仍显示同一身份，退出后刷新应显示登录表单。本地 `/api` 默认代理到 `http://127.0.0.1:8080`，可在启动 Vite 前设置 `API_PROXY_TARGET`。

在 `frontend` 运行 `npm test` 验证页面恢复行为，运行 `npm run build` 检查类型和构建。运行端到端测试前，保持后端运行，并在执行测试的终端设置 `E2E_ADMIN_USERNAME` 和 `E2E_ADMIN_PASSWORD`。如果后端使用其他端口，也在该终端设置 `API_PROXY_TARGET`。Playwright 会自行启动前端测试服务器。

```sh
npx playwright install chromium --only-shell
npm run test:e2e
```

### 网页开户与独立登录

管理员登录控制台后，在「创建普通用户」表单填写用户名和密码。成功时页面显示新用户名并清空密码。用无痕窗口或另一个浏览器登录新账号，确认控制台显示「普通用户」。回到管理员窗口刷新，确认仍为管理员。端到端测试会在上述独立测试库创建一个随机用户名的普通用户，请使用测试库运行。

### 首次保存与重新查阅 API 草稿

1. 正常管理员登录后，点击「API 草稿管理」，再点击「新建 API 草稿」。只填写「API 名称」并点击「保存草稿」。成功后页面显示完整编号、已保存内容和「草稿」。
2. 刷新详情页，确认编号和内容一致。再次新建时可填写说明、GET、上游原点和固定路径、输入字段、无认证、超时及两个 JSON 示例。留空的配置不会被默认值替代。
3. 创建另一份同名草稿，在「草稿列表」按完整编号分别打开。名称可以重复。列表超过 50 项时，点击「下一页草稿」。
4. 已填写字段有格式错误时，按字段提示修正后手动保存。CSRF 恢复后仍需手动保存。保存结果未知时保留核对链接，只点击「重新核对」，不会自动重发创建。一次未查到不表示以后不会出现该记录。
5. 详情读取失败时点击「重新读取草稿」。普通用户、待改密和失效身份不能查阅草稿。输入只保留在当前表单内存，未保存输入在刷新或退出后丢弃。

首次创建始终只插入，不覆盖已有编号；已有草稿使用下方的修改入口。保存和读取不访问上游。网页发布见下文，调用、凭证、删除或自动保存尚未提供。[HTTP 契约](docs/api-platform/API-HTTP-API.md) · [浏览器验收](frontend/e2e/api-drafts.spec.ts)。Issue #4 的目录、Key 和调用闭环仍待实施。

### 修改未发布的 API 草稿

1. 正常管理员打开一份草稿详情，点击“修改草稿”。页面读取已保存配置；加载或读取失败时不能保存，失败后可重新读取。
2. 修改名称或其他配置，点击“保存草稿”。成功后回到同一编号的详情，刷新仍显示新内容。仍允许只有名称或部分配置；清空可选项会移除旧值。未保存输入只在页面内存中，取消或刷新不会保存。
3. 在两个标签页打开同一草稿的编辑页，先在第一个页面保存，再在第二个页面保存。第二个页面会提示草稿已被修改，保留本地输入，不覆盖第一个页面。点击“重新读取草稿”对照当前内容；选择“按最新内容重新编辑”会以最新内容开始编辑，丢弃本地未保存输入，不自动合并或提交。
4. 保存结果未知时只核对当前内容，不自动重发修改。当前内容不能证明某一次请求的历史结果。读取失败只重试读取；核对成功后可从当前保存内容重新进入编辑。
5. CSRF 恢复后等待主动保存。失效、撤权或待改密身份不能继续操作，输入会清除。恢复管理员资格后重新读取，不自动恢复旧输入或修改请求。

本次升级由 Flyway V7 为草稿增加内部修订，旧草稿初始为 0，不改变内容。内部修订用于拒绝旧页面覆盖，不是发布版本。部署先更新后端，再更新前端；原创建和详情响应保持兼容。[迁移与事务](docs/api-platform/API-DATABASE-DESIGN.md#未发布草稿修改) · [编辑契约](docs/api-platform/API-HTTP-API.md#未发布草稿修改)。

### 网页首次发布与结果查看

1. 正常管理员打开已保存草稿详情，等待来源和发布状态读取完成，再点击“首次发布检查”。核对来源编号、已保存修订和配置。编辑表单中的未保存输入须先手动保存。
2. 点击“首次发布”。不完整配置会列出字段问题，点击“修改来源草稿”补齐并保存，再主动发布。别人已保存新修订时，重新读取并核对后才能再次主动发布。
3. 成功后查看来源编号、来源修订、API 编号、版本号和完整生效配置。超时会区分默认值与显式配置。刷新或复制结果地址只读取同一来源的版本，不重发发布，也不访问上游。
4. 发布回执未知时，只按原来源读取核对。未查到或读取失败时可手动重读，不能据此断言原请求未提交。重新查看已保存配置后，可由管理员主动发起新操作。CSRF 恢复后也须等待主动发布。
5. 已发布来源只读，可进入配置版本页。身份失效或失权会清除配置和输入；恢复身份后重新读取。发布状态读取失败时不会开放写入。

Flyway V8 只新增版本表，保留旧草稿、修订、账号和会话。部署时先更新后端，再更新前端。所有管理写入须进入新后端，旧 V7 后端不能接管已形成版本后的草稿写入。新页面连接缺少发布接口的旧后端不会启用发布；若旧服务返回身份拒绝，页面按原身份契约清页并回登录。调用地址、目录、Key 与实际调用尚未提供。[迁移与冻结规则](docs/api-platform/API-DATABASE-DESIGN.md#首次发布) · [发布契约](docs/api-platform/API-HTTP-API.md#首次发布)

### 网页禁用与重新启用

1. 管理员登录后，在「用户管理」查看账号列表。新建账号后点击「刷新用户列表」。自己的禁用按钮不可操作。
2. 在两个独立浏览器会话中登录同一普通用户，确认都没有用户管理区域。在管理员页面禁用该用户，再刷新第一个普通用户页面，应返回登录页；禁用期间登录应被拒绝。
3. 管理员重新启用该用户，再刷新禁用期间一直未访问的第二个普通用户页面，仍应返回登录页。用新会话登录应成功。
4. 列表读取失败时点击「刷新用户列表」。状态操作结果未知时页面会先重新读取列表；若读取仍失败，成功核对前不能再次操作。CSRF 恢复后按提示手动重提，页面不会自动重复写请求。

普通用户已经打开的页面在下一次受保护请求时发现会话失效，不通过轮询即时关闭。自动化入口为[账号状态浏览器测试](frontend/e2e/account-status.spec.ts)和[页面恢复测试](frontend/src/UserManagement.test.tsx)。GitHub Actions 在推送和 PR 时执行后端验证及前端锁定安装、组件测试、类型检查和生产构建；浏览器测试按上面的本地环境步骤运行。

### 网页授予和撤销管理员角色

1. 管理员在「用户管理」选择其他账号的「授予管理员」或「撤销管理员」。检查确认表单中的目标用户名、当前角色和拟设角色，再点击「确认修改角色」。取消不会发送角色写请求，自己的角色按钮不可操作。
2. 目标用户的两个独立浏览器会话在下一次受保护请求或刷新时均回登录页。用原密码重新登录后，按新角色显示或隐藏开户和用户管理区域。操作人的管理能力保持可用。
3. 禁用或待改密账号可以改变角色，但不会因此启用账号或完成改密。平级管理员可以撤销对方角色；系统保证至少保留一名有效管理员。
4. 提交期间停用管理写入。结果未知时只读取列表，核对失败时也不能开户；读取成功后保留未知提示，重新选择目标并确认才能发起新操作，不自动重发。

浏览器自动验收见[角色管理测试](frontend/e2e/account-role.spec.ts)。事务回滚和并发断言见[角色接口测试](backend/src/test/java/platform/identity/AccountRoleApiTests.java)，升级兼容性见 [V5 迁移](docs/api-platform/IDENTITY-DATABASE-DESIGN.md#切片-3-角色变更记录与事务)。

### 网页重置密码与强制改密

管理员窗口和用户的无痕窗口必须使用同一个前端地址，并连接同一后端和数据库。机器上有多套验收服务时，先确认两个窗口的地址及 `API_PROXY_TARGET`，避免在一套环境重置、在另一套环境验证。

1. 管理员在「用户管理」选择其他账号的「重置密码」，输入至少 12 个字符且与目标当前密码不同的临时密码，确认后通知用户。旧密码及全部旧会话失效，自己的重置按钮不可操作。
2. 已登录用户刷新原页面，应回到登录页；旧密码不能登录。用临时密码登录，只显示当前身份、设置新密码和退出。再次刷新仍为改密页，不能进入管理或业务接口。页面不主动推送退出，旧会话在下一次受保护请求时被拒绝。
3. 设置与临时密码不同的新密码，成功后回登录页。用新密码重新登录才能使用控制台，其他待改密会话和临时密码均失效。
4. 结果未知时按提示核对，不自动重复操作。密码仅保留在当前表单内存；不会写入浏览器持久存储。

普通浏览器验收沿用上面的 `npm run test:e2e`，覆盖完整流程与原功能。额外验证会话清理故障时，在独立测试库、独立端口启动[测试专用后端](backend/src/test/java/platform/identity/PasswordBrowserFixture.java)。先按本页设置数据库和初始化管理员环境变量，在 `backend` 运行：

```sh
SESSION_COOKIE_SECURE=false ./mvnw spring-boot:test-run \
  -Dspring-boot.run.main-class=platform.identity.PasswordBrowserFixture \
  -Dspring-boot.run.arguments=--server.port=18081
```

另一个终端设置该测试库的 `E2E_ADMIN_USERNAME` 和 `E2E_ADMIN_PASSWORD`，在 `frontend` 运行：

```sh
E2E_SESSION_FAULTS=true API_PROXY_TARGET=http://127.0.0.1:18081 npm run test:e2e
```

此模式注入一次会话删除失败，验证改密仍成功、残留 Cookie 首次登录被清理、获取新令牌后手动登录成功。故障入口只在测试类路径存在，不进入生产 JAR。迁移及并发 HTTP 入口见[切片 2 验收矩阵](docs/api-platform/ISSUE-3-SLICE-2-DESIGN.md#验收数据与断言)。

### HTTP 禁用与重新启用复验

本步骤用独立 Cookie 文件验证账号状态接口，不需要前端。并发和故障测试入口见[切片 1 验收矩阵](docs/api-platform/ISSUE-3-SLICE-1-DESIGN.md#验收矩阵)，请求响应参考见[接口契约](docs/api-platform/IDENTITY-HTTP-API.md#切片-1查看和改变账号状态)和运行中的 `/docs/`。

沿用上面的独立测试库与后端启动方式。另开终端，准备 `curl`、`jq`，并设置该测试库中管理员的 `BOOTSTRAP_ADMIN_USERNAME` 和 `BOOTSTRAP_ADMIN_PASSWORD`。按顺序在同一终端执行；任一步未得到预期结果时先停止核对。

1. **登录管理员。** 调整后端地址，取得匿名令牌后登录，再取得登录后写操作使用的令牌。登录响应应包含管理员身份和 `expiresAt`。

```sh
STATUS_API_URL=http://127.0.0.1:8080
STATUS_DEMO_DIR="$(mktemp -d)"
STATUS_DEMO_USERNAME="status-demo-$(date +%s)"
STATUS_DEMO_PASSWORD=local-status-demo-password
STATUS_ADMIN_CSRF=$(curl -fsS -c "$STATUS_DEMO_DIR/admin.cookies" \
  "$STATUS_API_URL/api/auth/csrf" | jq -er '.token')
curl -fsS -b "$STATUS_DEMO_DIR/admin.cookies" -c "$STATUS_DEMO_DIR/admin.cookies" \
  -H "X-CSRF-TOKEN: $STATUS_ADMIN_CSRF" \
  --data-urlencode "username=$BOOTSTRAP_ADMIN_USERNAME" \
  --data-urlencode "password=$BOOTSTRAP_ADMIN_PASSWORD" "$STATUS_API_URL/api/auth/login" | jq .
STATUS_ADMIN_CSRF=$(curl -fsS -b "$STATUS_DEMO_DIR/admin.cookies" -c "$STATUS_DEMO_DIR/admin.cookies" \
  "$STATUS_API_URL/api/auth/csrf" | jq -er '.token')
```

2. **创建目标账号并建立两份独立会话。** 列表中应能找到新账号，`enabled` 为 `true`。两次目标登录响应都应显示普通用户。`dormant.cookies` 对应的会话留到重新启用后再访问。

```sh
STATUS_TARGET_ID=$(curl -fsS -b "$STATUS_DEMO_DIR/admin.cookies" \
  -H "X-CSRF-TOKEN: $STATUS_ADMIN_CSRF" -H 'Content-Type: application/json' \
  --data "$(jq -nc --arg username "$STATUS_DEMO_USERNAME" --arg password "$STATUS_DEMO_PASSWORD" \
    '{username:$username,password:$password}')" "$STATUS_API_URL/api/admin/users" | jq -er '.id')
curl -fsS -b "$STATUS_DEMO_DIR/admin.cookies" "$STATUS_API_URL/api/admin/users" | jq .
STATUS_TARGET_CSRF=$(curl -fsS -c "$STATUS_DEMO_DIR/target.cookies" \
  "$STATUS_API_URL/api/auth/csrf" | jq -er '.token')
curl -fsS -b "$STATUS_DEMO_DIR/target.cookies" -c "$STATUS_DEMO_DIR/target.cookies" \
  -H "X-CSRF-TOKEN: $STATUS_TARGET_CSRF" \
  --data-urlencode "username=$STATUS_DEMO_USERNAME" --data-urlencode "password=$STATUS_DEMO_PASSWORD" \
  "$STATUS_API_URL/api/auth/login" | jq .
STATUS_DORMANT_CSRF=$(curl -fsS -c "$STATUS_DEMO_DIR/dormant.cookies" \
  "$STATUS_API_URL/api/auth/csrf" | jq -er '.token')
curl -fsS -b "$STATUS_DEMO_DIR/dormant.cookies" -c "$STATUS_DEMO_DIR/dormant.cookies" \
  -H "X-CSRF-TOKEN: $STATUS_DORMANT_CSRF" \
  --data-urlencode "username=$STATUS_DEMO_USERNAME" --data-urlencode "password=$STATUS_DEMO_PASSWORD" \
  "$STATUS_API_URL/api/auth/login" | jq .
```

3. **禁用并检查旧会话。** PUT 应返回 `enabled=false`。目标访问当前身份应得到 `401 AUTHENTICATION_REQUIRED`；管理员仍能查询列表。

```sh
curl -fsS -X PUT -b "$STATUS_DEMO_DIR/admin.cookies" \
  -H "X-CSRF-TOKEN: $STATUS_ADMIN_CSRF" -H 'Content-Type: application/json' \
  --data '{"enabled":false}' "$STATUS_API_URL/api/admin/users/$STATUS_TARGET_ID/enabled" | jq .
curl -sS -i -b "$STATUS_DEMO_DIR/target.cookies" -c "$STATUS_DEMO_DIR/target.cookies" \
  "$STATUS_API_URL/api/auth/me"
curl -fsS -b "$STATUS_DEMO_DIR/admin.cookies" "$STATUS_API_URL/api/admin/users" | jq .
```

4. **重新启用并重新登录。** PUT 应返回 `enabled=true`。此前未访问的 `dormant.cookies` 仍得到 `401 AUTHENTICATION_REQUIRED`。使用全新 Cookie 文件登录后，当前身份应恢复为 `200`。

```sh
curl -fsS -X PUT -b "$STATUS_DEMO_DIR/admin.cookies" \
  -H "X-CSRF-TOKEN: $STATUS_ADMIN_CSRF" -H 'Content-Type: application/json' \
  --data '{"enabled":true}' "$STATUS_API_URL/api/admin/users/$STATUS_TARGET_ID/enabled" | jq .
curl -sS -i -b "$STATUS_DEMO_DIR/dormant.cookies" "$STATUS_API_URL/api/auth/me"
STATUS_FRESH_CSRF=$(curl -fsS -c "$STATUS_DEMO_DIR/fresh.cookies" \
  "$STATUS_API_URL/api/auth/csrf" | jq -er '.token')
curl -fsS -b "$STATUS_DEMO_DIR/fresh.cookies" -c "$STATUS_DEMO_DIR/fresh.cookies" \
  -H "X-CSRF-TOKEN: $STATUS_FRESH_CSRF" \
  --data-urlencode "username=$STATUS_DEMO_USERNAME" --data-urlencode "password=$STATUS_DEMO_PASSWORD" \
  "$STATUS_API_URL/api/auth/login" | jq .
curl -fsS -b "$STATUS_DEMO_DIR/fresh.cookies" "$STATUS_API_URL/api/auth/me" | jq .
rm -r "$STATUS_DEMO_DIR"
```

复验会保留一个新建的普通账号，测试库可按需重新创建。此流程只验证 HTTP 主路径；不代表账号管理网页或生产部署已验收。

### 浏览器重开与重复部署

按[文档构建](#文档构建)生成后端 JAR。使用上面的独立空测试库和前端启动方式。在 `backend` 目录导出数据库与初始化环境变量，然后启动 JAR。

```sh
SESSION_COOKIE_SECURE=false java -jar target/identity-0.1.0.jar
```

1. 使用初始化凭证网页登录。确认显示控制台，并在浏览器开发者工具的网络面板记录 `/api/auth/login` 响应中的 `user` 和 `expiresAt`。
2. 在原会话到期前完全退出浏览器，用同一份浏览器配置重新打开原地址。确认无需再次登录，`GET /api/auth/me` 返回 `200`，且 `user` 和 `expiresAt` 与登录时一致。
3. 停止后端进程，保留数据库和前端。在后端终端把 `BOOTSTRAP_ADMIN_USERNAME` 和 `BOOTSTRAP_ADMIN_PASSWORD` 改为另一组有效的本地测试值，再次用同一条 `java -jar` 命令启动。刷新原浏览器页面，确认 `/api/auth/me` 返回 `200`，身份和截止时间保持一致。
4. 在测试库运行 `SELECT id, username, role FROM platform_user ORDER BY id;`，确认只有原管理员一行。在新的浏览器配置中，用原用户名和密码登录，确认进入控制台。

此检查使用尚未执行开户步骤的独立测试库，避免将测试创建的普通账号误判为重复初始化。

## 文档治理

1. **一页只回答一个问题。** 新增内容若回答的是另一个问题，就更新对应权威页面，或只添加链接。
2. **一个事实只有一个所有者。** 修改前先查上面的职责表。字段改数据库设计，接口改 HTTP 契约，业务含义改领域模型，长期取舍改 ADR。
3. **新增文档需要独立生命周期。** 只有问题不同、维护者不同且会被多个任务复用时才拆页；否则写进现有页面。
4. **按信息形态排版。** 并列事实使用列表，可枚举的字段、状态和决策使用表格，原因与限制使用短段落。表格一行只放一个可独立判断的事实或场景。
5. **默认不用图。** 结构关系难以用短表表达时才用类图；顺序、事务或并发边界是审查重点时才用时序图。同一流程最多保留一张图，图后只说明阅读重点，不逐行复述。
6. **决策只登记结果。** 决策表保留结论、状态和权威链接。完整取舍进入 ADR，任务级实现选择留在实施设计，接口细节进入契约。
7. **状态不复制。** Issue 持有验收状态；测试持有执行事实；开发日志记录时间线。设计文档只声明设计状态，不维护另一套验收勾选。
8. **当前版本就地维护。** Git 保存历史；被取代的 ADR 添加指向新决定的链接；只有需要固定评审基线时才记录一次提交链接。
9. **计划与当前实现分开写。** 尚未实现的字段、接口及调用顺序放在明确标注的计划章节。实现后将已落地内容并入原有权威章节，更新共享流程和测试入口，删除被取代的计划描述；实施设计保留该切片特有的接线与并发说明。

评审文档时至少检查：是否重复了其他页面的定义，图和表是否承担不同信息，链接是否有效，状态是否与 Issue 一致，示例是否来自通过的测试，以及 Mermaid 是否实际渲染。

## 文档构建

启动 Docker 后，从仓库根目录运行以下命令。GitHub Actions 使用同一个 Maven Wrapper 入口。

```sh
cd backend && ./mvnw clean verify
```

macOS 使用 OrbStack 且 Testcontainers 找不到 Docker socket 时，在运行构建的终端先执行：

```sh
export DOCKER_HOST="$(docker context inspect --format '{{.Endpoints.docker.Host}}' "$(docker context show)")"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
```

HTTP 契约测试为登录、会话、开户、账号状态、密码、角色管理和 API 草稿生成脱敏示例。片段写入 `backend/target/generated-snippets/`，HTML 写入 `backend/target/classes/static/docs/index.html` 并随 JAR 打包。运行 JAR 后，打开 `http://127.0.0.1:8080/docs/`。通过本地 Vite 访问时，使用前端地址下的 `/docs/`。参见 [JAR 启动步骤](#浏览器重开与重复部署)和[构建规则](docs/api-platform/adr/0021-test-generated-api-docs.md)。

身份 HTTP 验收包含[真实旧版本 Cookie 迁移测试](backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java)，Git 检出须包含 #2 基线 `98b1144a3e97f5a6cbcbee4b9699858bf3c8d361`、切片 1 基线 `43220fee5f796af1d31db22bcca5e53ecd63682d`、切片 2 基线 `6d8f589d699291ef44119beabdbbc7163892a798`、V5 基线 `52c6e8664284e260b5e857c8eb9827acb8de5353`、V6 基线 `4642b505fdfe9853e45eb6bc0f3c92affc343ef6` 和 V7 基线 `7b83d5fa84806400d101dc2ba9e00c3c139d3cdc`。可用 `git cat-file -e <提交>^{commit}` 检查。CI 使用完整 Git 历史，浅克隆需先补齐历史。测试分别在临时目录构建旧应用，再用同库验证升级到 V8、原身份及期限保持，以及禁用、角色变化与重置撤销会话。V6 草稿升级后内容不变、内部修订从 0 开始；V7 旧服务先保存非零修订，升级后保持原内容与修订，再补齐、发布、读取版本，并验证原 PUT 拒绝改写冻结来源。

1. 编码前用一个具体场景走通用户操作、输入输出、状态变化和失败恢复，并确认能写出可执行断言。
2. 实现中发现设计遗漏时，先更新权威规则和对应断言，再同步代码。
3. 外部接口示例从通过契约断言的 HTTP 测试生成。写入片段前替换密码、令牌和会话标识。
4. 缺少必需片段、脱敏失败或文档构建失败时，停止发布该版本文档。
