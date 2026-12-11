# 开发指南

本页用于本地启动、验证和维护。页面操作见[用户操作指南](USER-GUIDE.md)，接口请求与响应示例由[完整构建](#接口示例)生成并随 JAR 提供。

## 本地启动

### 准备环境

需要 Java 21、[Node.js 指定版本](../../frontend/.nvmrc)、npm 10、PostgreSQL 16。后端构建使用仓库内的 Maven Wrapper，无须单独安装 Maven。运行后端测试还需要 Docker。

使用独立开发库。以下凭证仅用于本机，不用于生产。若没有 PostgreSQL，可启动一个本地容器：

```sh
docker run --name api-platform-dev-db \
  -e POSTGRES_DB=identity -e POSTGRES_USER=identity \
  -e POSTGRES_PASSWORD=local-database-password \
  -p 127.0.0.1:15432:5432 -d postgres:16-alpine
```

已有同名容器时用 `docker start api-platform-dev-db`，不要重复创建。更换端口时同步调整下面的 JDBC 地址。

### 启动后端

在仓库根目录的终端设置：

```sh
export DATABASE_URL=jdbc:postgresql://127.0.0.1:15432/identity
export DATABASE_USERNAME=identity
export DATABASE_PASSWORD=local-database-password
export BOOTSTRAP_ADMIN_USERNAME=admin
export BOOTSTRAP_ADMIN_PASSWORD=local-development-password
cd backend
SESSION_COOKIE_SECURE=false ./mvnw spring-boot:run
```

应用默认监听 `8080`。Flyway 自动执行迁移，首次初始化创建管理员。已有初始化记录时保留原账号和密码，修改环境变量不会重置它们。

端口占用时，改用以下命令，例如监听 `18080`：

```sh
SESSION_COOKIE_SECURE=false ./mvnw spring-boot:run \
  -Dspring-boot.run.arguments=--server.port=18080
```

### 启动前端

在另一个终端，从仓库根目录运行：

```sh
cd frontend
npm ci
npm run dev
```

打开 Vite 输出的地址，用初始化管理员登录。`/api` 和 `/docs/` 默认代理到 `http://127.0.0.1:8080`。若后端监听 `18080`，用以下命令代替 `npm run dev`：

```sh
API_PROXY_TARGET=http://127.0.0.1:18080 npm run dev
```

## 构建与测试

以下命令分别从仓库根目录运行。

| 目的 | 命令 | 验证范围 |
| --- | --- | --- |
| 后端完整验证和打包 | `cd backend && ./mvnw clean verify` | JUnit、真实 HTTP、Testcontainers PostgreSQL、接口文档和 JAR |
| 前端组件测试 | `cd frontend && npm test` | 模拟 HTTP 的页面与客户端行为 |
| 前端构建 | `cd frontend && npm run build` | TypeScript 检查和生产构建 |

后端测试自行启动临时 PostgreSQL，不使用上面的开发库。完整验证包含构建真实旧应用的迁移测试，需要保留 Git 历史；所需基线由 [LegacySessionCompatibilityTests](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) 维护。浅克隆应先补齐历史：

```sh
git fetch --unshallow
```

macOS 使用 OrbStack 且 Testcontainers 找不到 socket 时，在构建终端设置：

```sh
export DOCKER_HOST="$(docker context inspect --format '{{.Endpoints.docker.Host}}' "$(docker context show)")"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
```

### 浏览器测试

保持后端运行。在另一个终端使用**同一测试库中的管理员凭证**，从仓库根目录运行：

```sh
cd frontend
export E2E_ADMIN_USERNAME=admin
export E2E_ADMIN_PASSWORD=local-development-password
export API_PROXY_TARGET=http://127.0.0.1:8080
npx playwright install chromium --only-shell
npm run test:e2e -- --workers=1
```

后端不是 `8080` 时修改代理地址。Playwright 自行启动 `4173` 端口的前端，不要在该端口另开 Vite。测试会创建随机账号和草稿，只能在开发或测试环境运行。

只复验目录网页时，用相同环境运行 `npm run test:e2e -- e2e/api-catalog.spec.ts --workers=1`。测试通过管理 HTTP 和网页准备已发布配置，用独立普通用户会话验证目录、分页、详情与刷新。测试数据保留在指定开发或测试库，不自动删除。

故障测试使用受控注入，时间边界测试可能使用测试时钟。测试通过不代表生产部署、HTTPS 或自然存储与网络故障已经验收。GitHub Actions 执行完整后端验证和前端安装、组件测试及构建，不自动运行上述真实服务浏览器测试。

<details>
<summary>密码流程：额外验证会话删除失败</summary>

在独立测试库设置上述数据库、初始化环境变量，在 `backend` 运行：

```sh
SESSION_COOKIE_SECURE=false ./mvnw spring-boot:test-run \
  -Dspring-boot.run.main-class=platform.identity.PasswordBrowserFixture \
  -Dspring-boot.run.arguments=--server.port=18081
```

另一个终端使用该库的管理员凭证，在 `frontend` 运行：

```sh
E2E_SESSION_FAULTS=true API_PROXY_TARGET=http://127.0.0.1:18081 npm run test:e2e -- --workers=1
```

此模式注入一次会话删除失败，检查改密成功后残留 Cookie 的登录恢复。夹具只在测试类路径存在，不进入生产 JAR。

</details>

### HTTP 复验

不启动前端也可验证账号和草稿接口。在 `backend` 运行定向的真实 HTTP 测试：

```sh
./mvnw -Dtest=AccountStatusApiTests test
./mvnw -Dtest=ApiDraftApiTests test
./mvnw -Dtest=ApiCatalogApiTests test
./mvnw -Dtest=ApiKeyApiTests,ApiKeyMaterialTests test
./mvnw -Dtest=ApiInvocationApiTests,ApiInvocationBoundaryTests,InvocationInputTests test
./mvnw -Dtest=ApiUnpublicationApiTests test
./mvnw -Dtest=LegacySessionCompatibilityTests#v9ApiAndKeySurviveUnpublicationMigrationAndRestart test
```

HTTP 测试使用独立 Cookie 客户端和临时数据库，覆盖请求顺序与状态断言；`ApiKeyMaterialTests` 单独验证随机材料与摘要。需要手工请求时，按运行中 `/docs/` 的示例取得 CSRF、登录，再使用登录后的 Cookie 和新令牌提交写操作。具体字段、错误码和顺序以[账号接口](IDENTITY-HTTP-API.md)、[草稿接口](API-HTTP-API.md)和[Key 接口](API-KEY-HTTP-API.md)为准。不得在日志、终端输出或请求附件中保存创建返回的完整 Key。

调用测试用真实管理 HTTP 准备账号、版本和 Key，再以无 Cookie 客户端连接可计数模拟上游，验证原 JSON、资格变化、错误、总截止时间和撤销顺序。手工调用从目录 HTTP 详情读取 `invocationPath`，只携带 Bearer Key，不需要 Cookie 或 CSRF。请求与错误见[调用接口](INVOCATION-HTTP-API.md)，不要在命令行历史或日志中保留完整 Key。

下架测试覆盖状态重读、目录及调用隐藏、锁顺序、在途请求、权限复核、回滚及回执丢失。V9 升级定向测试构建真实旧应用，迁移同一测试库并在下架后重启新应用。它需要 Docker 和上述完整 Git 历史；与原参数化旧 Cookie 回归分别运行。用例及故障注入范围见[下架验收夹具](API-CONFIGURATION-IMPLEMENTATION.md#下架验收夹具计划)。命令列出复验入口，实际执行结果见原 Issue 和[开发日志](../../CHANGELOG.md)。

## 接口示例

`./mvnw clean verify` 从通过契约断言的交互生成脱敏示例。片段在 `backend/target/generated-snippets/`，HTML 在 `backend/target/classes/static/docs/index.html`，并随 JAR 打包。运行 JAR 后打开 `http://127.0.0.1:8080/docs/`；经 Vite 访问时使用前端地址的 `/docs/`。

缺少必需片段、脱敏失败或文档构建失败会阻止构建。单独运行 `test` 会清理未打包的文档，不会更新此前生成的 JAR。[文档构建规则](adr/0021-test-generated-api-docs.md)

## 数据库迁移

迁移由 Flyway 在启动时执行，已执行的迁移文件不修改。需要变更表结构时新增迁移。[ADR-0008](adr/0008-flyway-migrations.md)

当前代码包含 V1 至 V10。账号、会话和角色记录见[身份数据库](IDENTITY-DATABASE-DESIGN.md)，草稿、内部修订、配置版本及下架记录见[API 数据库](API-DATABASE-DESIGN.md)，个人 Key 见[Key 数据库](API-KEY-DATABASE-DESIGN.md)。

升级时按跨越的版本执行：

- 从 V3 前升级：迁移前停止全部旧实例和流量。旧应用不检查禁用状态及认证版本。[账号状态迁移](IDENTITY-DATABASE-DESIGN.md#管理写入事务与账号状态迁移)
- 从 V4 前升级：同样先停旧实例。旧应用不执行待改密限制，不能与新版本混用。[待改密迁移](IDENTITY-DATABASE-DESIGN.md#密码写入事务与待改密迁移)
- 升级 V8：先更新后端，再更新前端；所有管理写入进入新后端。旧 V7 不检查来源冻结，不能在已形成版本后恢复写入。[发布迁移](API-DATABASE-DESIGN.md#首次发布)
- 升级 V9：新后端新增空的 Key 表和索引，不回填账号、会话或 API 配置。先部署后端并确认迁移成功，再开放未来的 Key 网页；本轮没有 Key 网页。[Key 迁移](API-KEY-DATABASE-DESIGN.md#只读与部署)
- 升级 V10：先停止旧后端流量及实例，再由新应用迁移并提供服务。旧 V9 忽略下架记录，不能混服，也不能在下架后接回目录或调用流量。升级失败时保持入口关闭，修正后继续使用支持下架的版本；不提供降级或恢复系统。[下架升级](API-DATABASE-DESIGN.md#旧应用升级计划)

旧 Cookie 或旧响应兼容测试不代表可以混用新旧应用部署。

本地 HTTP 设置 `SESSION_COOKIE_SECURE=false`。生产在反向代理终止 TLS、后端收到 HTTP 时，应设置 `SESSION_COOKIE_SECURE=true`。生产 HTTPS、代理和迁移操作仍须在部署环境验证。

### JAR 启动与会话恢复复验

完成完整构建后，保留后端终端的数据库和初始化环境变量，在 `backend` 运行：

```sh
SESSION_COOKIE_SECURE=false java -jar target/identity-0.1.0.jar
```

使用一个尚未创建其他账号的独立测试库，检查：

1. 登录并记录响应的 `user` 和 `expiresAt`。
2. 在到期前完全退出浏览器，再用同一浏览器配置打开原地址。当前身份应恢复，截止时间不变。
3. 停止后端，更换初始化环境变量为另一组有效凭证，用同一 JAR 和数据库重启。原会话及原管理员凭证应仍有效。
4. 新浏览器仍可用原凭证登录。查询 `SELECT id, username, role FROM platform_user ORDER BY id;`，应只有原管理员一行。

## 从需求到交付

### 前端协作边界

现有文档中的前端测试契约、页面状态、hash 路由、组件结构、交互顺序和浏览器断言，只约束本后端开发工作使用的简易验证前端。它用于自动测试和复验，不作为独立正式前端的设计规范或交付门槛。

正式前端可独立选择布局、组件、路由和交互实现，不要求通过简易前端专用测试。两者共同遵循已确认的业务规则、安全要求及后端 HTTP 契约；例如秘密不泄露、权限限制和不自动重发结果未知的写请求仍须满足。不能把某个页面实现方式等同于业务要求。

后端变更以接口和真实服务验证为依据。需要浏览器时维护简易验证前端，不为后端验收修改正式前端，也不把简易前端测试通过表述为正式前端已验收。正式前端的实现与验收由其独立任务负责。

仓库当前的 `frontend/` 就是正式前端，没有另设简易验证界面。历史上为后端复验写下的页面契约和浏览器断言留在仓库中，作为正式前端的回归测试：布局、路由、组件结构和文案可以按新设计改写，涉及会话、权限、CSRF、请求代次和结果未知写请求的断言必须保留。后端需要浏览器复验时，按上述原则在后端自己的测试范围内提供，不寄居在 `frontend/` 里。

#### 改动范围

按路径划分负责人，一方只改属于自己的一侧。

| 路径 | 负责人 | 说明 |
| --- | --- | --- |
| `backend/**` | 后端 | 接口、迁移、服务与后端测试 |
| `frontend/**` | 前端 | 正式前端的页面、设计系统、构建配置、组件测试和浏览器测试 |
| `docs/api-platform/` 中的领域模型、HTTP 契约、数据库设计与实施设计 | 后端 | 定义业务与接口；前端据此实现，不改这些文件 |
| `docs/api-platform/DEVELOPMENT.md`、`USER-GUIDE.md`、`README.md` | 各写自己那一段 | 不重写对方维护的章节 |
| `CHANGELOG.md` | 各写自己的条目 | 只修改本人本次的记录 |

- 后端不修改 `frontend/**`。需要界面配合时交给前端负责人，由前端改。浏览器测试双方都可以运行，但只有前端能改。
- 前端不改 `backend/**` 和上表中的后端文档。需要新字段、新状态码或新的恢复动作时，按契约向下单，不自行在页面里模拟。
- 一次变更若必须同时触及两侧，拆成两次提交：先后端契约与实现合入，再按已合入的契约改前端。不在同一次提交里同时改两侧，也不靠改对方测试来迁就自己的实现。
- 契约与实现不一致时以 `docs/api-platform/` 里的 HTTP 契约为准，双方各改自己那一侧。
- 发现对方路径的缺陷，报告位置和现象即可，不代改。

### 交付步骤

1. 从原 Issue 选择一个可独立验收的行为，确认依赖、分支和本次停止点。没有依据且影响用户可见行为的问题先由用户决定。
2. 按触达范围更新设计，明确正常流程、输入输出和必要失败路径。用具体场景确认可以写出断言。
3. 先写契约断言，运行现有实现。失败后实现并复验；若已通过，保留回归测试，说明原能力已经满足要求。
4. 对照规则、调用方和风险评审，从真实使用入口做必要验证。区分模拟测试、真实服务和生产环境。
5. 在原 Issue 记录已验证项、命令与环境、提交或分支、遗留项和下一步；代码与实际验证同步写英文 CHANGELOG。按约定提交 PR、合并或停止。

| 发生什么变化 | 更新什么文档 |
| --- | --- |
| 新业务概念、权限或不变量 | 对应领域模型；产品范围只说明目标与边界 |
| HTTP 路径、字段、状态码或恢复动作 | 对应 HTTP 契约；示例由测试生成 |
| 表、约束、索引或事务 | 对应数据库设计 |
| 组件关系或重要交互顺序 | 实施设计；复杂时序才用图 |
| 跨任务、长期且难撤销的选择 | ADR |

## 文档维护

- 按读者任务组织。操作指南讲步骤，参考文档讲规则，实施设计讲组件和关键时序。
- 长期文档按业务主题和职责命名，使用大写英文与连字符，不带 Issue 或切片编号。领域模型用 `*-DOMAIN-MODEL.md`，HTTP 接口用 `*-HTTP-API.md`，数据库设计用 `*-DATABASE-DESIGN.md`，实施设计用 `*-IMPLEMENTATION.md`。
- 指南、产品范围和术语表按用途命名，ADR 保留编号与现有命名。先用 README 导航区分用途，不因文件增加就新建目录。
- 一条规则只维护一处，其他页面链接引用。新增文件须有独立用途，不按每次开发过程拆文档。
- 正文描述当前系统。未来能力明确标为计划；实现后更新原章节，删除被取代的计划。历史版本由 Git 保留。
- 使用准确的名词和短句，删除重复总结、空话及无后续价值的阶段性记录。保留权限、边界、错误、迁移和重要决策。
- 图表须帮助解释。数据字典用表，多组件顺序用图，不用表格堆段落，也不在图后重复全套流程。
- 改名或移动时更新仓库内链接，保留仍有外部引用的旧标题锚点。检查已知 Issue 和 PR 链接；历史引用使用固定提交，不为兼容旧路径复制整份文档。交付前检查链接、示例、图示和代码一致性。

业务和接口定义不从历史 Issue 评论推断。交付进度由 Issue 持有，变更历史由 CHANGELOG 持有，详细测试场景由可执行测试持有。阅读入口见[README 文档导航](../../README.md#文档导航)。
