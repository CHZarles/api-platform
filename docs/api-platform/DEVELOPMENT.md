# 开发指南

本页用于本地启动、验证和维护。历史验证页面的操作见[后端验证客户端操作指南](USER-GUIDE.md)，不是正式前端用户手册。接口请求与响应示例由[完整构建](#接口示例)生成并随 JAR 提供。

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

工作草稿的新发布开关 `api.publication.republish-enabled` 默认 false，环境变量为 `API_REPUBLICATION_ENABLED`。关闭时仍可建立、读取、保存工作来源，保留初始发布、历史回执和已有 V2 的正常读取及调用。只有需要验证新发布的独立开发/测试环境显式开启；生产启用须先按[客户端兼容条件](API-WORKING-DRAFT-HTTP-API.md#兼容方案与启用条件)验收并取得部署授权。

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
| 后端完整验证和打包 | `cd backend && ./mvnw clean verify` | Surefire 真实 HTTP、Testcontainers PostgreSQL、接口文档、JAR 打包及 Failsafe 实际 JAR 进程验证 |
| 前端组件测试 | `cd frontend && npm test` | 模拟 HTTP 的页面与客户端行为 |
| 前端构建 | `cd frontend && npm run build` | TypeScript 检查和生产构建 |

后端测试自行启动临时 PostgreSQL，不使用上面的开发库。完整验证包含构建真实旧应用的迁移测试，需要保留 Git 历史；历史 Cookie 与 V9/V10 基线由 [LegacySessionCompatibilityTests](../../backend/src/test/java/platform/identity/LegacySessionCompatibilityTests.java) 维护，V11 至当前最终 JAR 的独立进程基线由 [ApiWorkingDraftPackagedIT](../../backend/src/test/java/platform/identity/ApiWorkingDraftPackagedIT.java) 维护。浅克隆应先补齐历史：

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

不启动前端也可验证后端。在 `backend` 使用 `./mvnw -Dtest=测试选择器 test`，按下表选择范围。同一工作树的 Maven 命令串行运行，避免相互清理构建产物。

| 行为 | 测试选择器 | 规则与实施入口 |
| --- | --- | --- |
| 初始化、登录与会话 | `BootstrapInitializationTests,AuthApiTests,SessionRestartTests` | [身份模型](IDENTITY-DOMAIN-MODEL.md) · [实施设计](IDENTITY-IMPLEMENTATION.md) |
| 禁用、启用与旧会话失效 | `AccountStatusApiTests` | [账号状态](ACCOUNT-STATUS-IMPLEMENTATION.md) |
| 重置密码与强制改密 | `PasswordApiTests` | [密码流程](ACCOUNT-PASSWORD-IMPLEMENTATION.md) |
| 授予与撤销管理员角色 | `AccountRoleApiTests` | [角色变更](ACCOUNT-ROLE-IMPLEMENTATION.md) |
| 草稿保存、修改与首次发布 | `ApiDraftApiTests,DraftValidationTests` | [配置模型](API-DOMAIN-MODEL.md) · [实施设计](API-CONFIGURATION-IMPLEMENTATION.md) |
| 共享工作来源、版本回执、默认关闭与严格边界 | `ApiWorkingDraftApiTests,ApiWorkingDraftDisabledApiTests,ApiWorkingDraftBoundaryApiTests` | [工作草稿契约](API-WORKING-DRAFT-HTTP-API.md) |
| 工作来源真实锁竞争、失权、回滚与结果未知 | `ApiWorkingDraftConcurrencyApiTests,ApiWorkingDraftFaultApiTests` | [完整验收范围](API-CONFIGURATION-IMPLEMENTATION.md#可执行验收设计) |
| 独立登录身份读取目录 | `ApiCatalogApiTests` | [目录规则](API-DOMAIN-MODEL.md#目录阅读规则计划) |
| 个人 Key 创建、元数据与撤销 | `ApiKeyApiTests,ApiKeyMaterialTests` | [Key 模型](API-KEY-DOMAIN-MODEL.md) · [实施设计](API-KEY-IMPLEMENTATION.md) |
| 五方法调用、PATH、输入与失败边界、受理交错 | `ApiInvocationApiTests,ApiInvocationBoundaryTests,InvocationInputTests` | [调用设计](INVOCATION-IMPLEMENTATION.md) |
| Bearer 管理、凭据故障拒绝、回滚及秘密输出 | `ApiBearerCredentialsApiTests,ApiBearerFaultApiTests,BearerDraftRedactionTests,BearerInvocationRedactionTests,UpstreamTokenCodecTests` | [Bearer 验收范围](INVOCATION-IMPLEMENTATION.md#上游-bearer-验收计划) |
| Bearer 换版提交、回滚及在途调用隔离 | `ApiBearerConcurrencyApiTests` | [换版及调用交错](INVOCATION-IMPLEMENTATION.md#上游-bearer-验收计划) |
| Bearer 五方法、TLS、重定向、上游 401 及原文回显 | `ApiBearerTransportApiTests` | [传输验收范围](INVOCATION-IMPLEMENTATION.md#上游-bearer-验收计划) |
| Bearer 管理权限、加密写入后事务故障及默认关闭再次发布 | `ApiBearerManagementApiTests,ApiBearerManagementDisabledApiTests` | [管理验收范围](INVOCATION-IMPLEMENTATION.md#上游-bearer-验收计划) |
| 路由方法、Allow、HEAD/OPTIONS 与网页挑战 | `HttpMethodApiTests,AccountRoleApiTests` | [方法清单与整改](HTTP-METHOD-AUDIT.md) |
| 下架与已受理调用 | `ApiUnpublicationApiTests` | [下架设计](API-CONFIGURATION-IMPLEMENTATION.md#管理员下架计划) |
| V9 升级 V10 并重启 | `LegacySessionCompatibilityTests#v9ApiAndKeySurviveUnpublicationMigrationAndRestart` | [迁移要求](API-DATABASE-DESIGN.md#旧应用升级计划) |
| 真实 V13 升级 V14、方法约束回滚及 POST 重启 | Failsafe：`-Dit.test=ApiPostInvocationPackagedIT clean verify` | [POST 实施与升级验收](INVOCATION-IMPLEMENTATION.md#post-json-调用设计计划) |
| 真实 V14 升级 V15、约束回滚及四方法重启 | Failsafe：`-Dit.test=ApiPutPatchInvocationPackagedIT clean verify` | [PUT/PATCH 实施与升级验收](INVOCATION-IMPLEMENTATION.md#putpatch-json-调用设计) |
| 真实 V15 升级 V16、约束回滚及 PATH/DELETE 重启 | Failsafe：`-Dit.test=ApiPathDeletePackagedIT clean verify` | [V16 存储与升级](API-DATABASE-DESIGN.md#path-与-v16-delete-方法设计) |
| 真实 V16 升级 V17、迁移回滚、密钥配置及 Bearer 重启 | Failsafe：`-Dit.test=ApiBearerPackagedIT clean verify` | [Bearer 打包验收](INVOCATION-IMPLEMENTATION.md#上游-bearer-验收计划) |

例如，单独复验下架时运行 `./mvnw -Dtest=ApiUnpublicationApiTests test`。这些是定向入口；交付所需完整回归使用上方 `clean verify`，不能以一个选择器替代全部验证。

实际打包 JAR 测试使用 Failsafe 选择器：`./mvnw -Dit.test=ApiWorkingDraftPackagedIT clean verify`。该命令仍运行 Surefire 断言并生成全部文档，package 后以 `java -jar target/identity-0.1.0.jar` 启动被测进程；不能用 `-Dtest=... test` 代替。IT 构建并完全停止固定 V11 旧进程后，同库验证 V12 末端 DDL 故障回滚、默认关闭、环境变量开启、已有 V2 关闭后重启、下架和服务中的文档。全部成功后输出无秘密的 `WORKING_DRAFT_PACKAGED_VERIFIED` 行，记录本次提交和实际 JAR SHA-256。

HTTP 测试使用独立 Cookie 客户端和临时数据库，覆盖请求顺序与状态断言；`ApiKeyMaterialTests` 单独验证随机材料与摘要。需要手工请求时，按运行中 `/docs/` 的示例取得 CSRF、登录，再使用登录后的 Cookie 和新令牌提交写操作。具体字段、错误码和顺序以[账号接口](IDENTITY-HTTP-API.md)、[草稿接口](API-HTTP-API.md)和[Key 接口](API-KEY-HTTP-API.md)为准。不得在日志、终端输出或请求附件中保存创建返回的完整 Key。

调用测试用真实管理 HTTP 准备账号、版本和 Key，再以无 Cookie 客户端连接可计数模拟上游，验证原 JSON、资格变化、错误、总截止时间和撤销顺序。手工调用从目录 HTTP 详情读取 `invocationPath`，只携带 Bearer Key，不需要 Cookie 或 CSRF。请求与错误见[调用接口](INVOCATION-HTTP-API.md)，不要在命令行历史或日志中保留完整 Key。

下架测试覆盖状态重读、目录及调用隐藏、锁顺序、在途请求、权限复核、回滚及回执丢失。V9 升级定向测试构建真实旧应用，迁移同一测试库并在下架后重启新应用。它需要 Docker 和上述完整 Git 历史；与原参数化旧 Cookie 回归分别运行。用例及故障注入范围见[下架验收夹具](API-CONFIGURATION-IMPLEMENTATION.md#下架验收夹具计划)。命令列出复验入口，实际执行结果见原 Issue 和[开发日志](../../CHANGELOG.md)。

## 接口示例

`./mvnw clean verify` 从通过契约断言的交互生成脱敏示例。片段在 `backend/target/generated-snippets/`，HTML 在 `backend/target/classes/static/docs/index.html`，并随 JAR 打包。运行 JAR 后打开 `http://127.0.0.1:8080/docs/`；经 Vite 访问时使用前端地址的 `/docs/`。

缺少必需片段、脱敏失败或文档构建失败会阻止构建。单独运行 `test` 会清理未打包的文档，不会更新此前生成的 JAR。[文档构建规则](adr/0021-test-generated-api-docs.md)

## 数据库迁移

迁移由 Flyway 在启动时执行，已执行的迁移文件不修改。需要变更表结构时新增迁移。[ADR-0008](adr/0008-flyway-migrations.md)

主分支包含 V1 至 V16。账号、会话和角色记录见[身份数据库](IDENTITY-DATABASE-DESIGN.md)，初始及工作来源、内部修订、配置版本和生命周期记录见[API 数据库](API-DATABASE-DESIGN.md)，个人 Key 见[Key 数据库](API-KEY-DATABASE-DESIGN.md)。本页描述代码与验证步骤，生产迁移状态由部署记录确定。

升级时按跨越的版本执行：

- 从 V3 前升级：迁移前停止全部旧实例和流量。旧应用不检查禁用状态及认证版本。[账号状态迁移](IDENTITY-DATABASE-DESIGN.md#管理写入事务与账号状态迁移)
- 从 V4 前升级：同样先停旧实例。旧应用不执行待改密限制，不能与新版本混用。[待改密迁移](IDENTITY-DATABASE-DESIGN.md#密码写入事务与待改密迁移)
- 升级 V8：先更新后端，再更新前端；所有管理写入进入新后端。旧 V7 不检查来源冻结，不能在已形成版本后恢复写入。[发布迁移](API-DATABASE-DESIGN.md#首次发布)
- 升级 V9：新后端新增空的 Key 表和索引，不回填账号、会话或 API 配置。先部署后端并确认迁移成功，再开放未来的 Key 网页；本轮没有 Key 网页。[Key 迁移](API-KEY-DATABASE-DESIGN.md#只读与部署)
- 升级 V10：先停止旧后端流量及实例，再由新应用迁移并提供服务。旧 V9 忽略下架记录，不能混服，也不能在下架后接回目录或调用流量。升级失败时保持入口关闭，修正后继续使用支持下架的版本；不提供降级或恢复系统。[下架升级](API-DATABASE-DESIGN.md#旧应用升级计划)

- 升级 V11：停止入口、排空受理调用和管理事务、停止所有旧实例；追加迁移以主体接收全部旧下架事实，校验后移除冗余表。新旧服务不得混用；旧客户端仍按原契约。[V11 切换顺序](API-DATABASE-DESIGN.md#v10-升级与切换顺序)

- 升级 V12：先停止入口并排空在途调用和管理事务，完全停止旧 V11 实例，再迁移永久来源归属、活动槽和正整数版本约束。旧 V11 缺少工作来源隔离，即使尚无 V2 也不能混服。先以新发布默认关闭验证旧 Cookie、Key、初始 V1 和来源隔离；正式客户端及直接调用者独立验收后，才按部署授权开放新发布。已有 V2 后关闭开关不回退版本，也不能接回旧后端。[V12 存储与切换](API-DATABASE-DESIGN.md#工作来源的存储提案)

- 升级 V13：先停止入口，排空在途调用和管理事务，完全停止旧实例，再由新应用迁移状态约束。旧 V12 无法正确读取已归档状态和只读工作来源，不得混服。迁移不改写原账号、Key、草稿及发布历史；再次发布仍默认关闭。正式客户端需支持 `ARCHIVED` 和 `READ_ONLY` 后再开放归档入口。[V13 升级要求](API-DATABASE-DESIGN.md#v13-归档设计)

- 升级 V14：排空在途请求和管理事务并停旧实例，再扩展草稿与版本的方法约束。旧 V13 只能读取 GET 配置，不能与 POST 新数据混服。先验证原 GET，再由支持 GET/POST、QUERY/BODY 的客户端接入 POST；再次发布默认值不变。[V14 升级要求](API-DATABASE-DESIGN.md#v14-post-方法设计计划)
- 升级 V15：排空请求及管理事务并停旧实例，再将两表方法约束扩为 GET/POST/PUT/PATCH。旧 V14 只识别 GET/POST，不得与新方法混服。先验证旧数据，再由支持新方法的客户端接入 PUT/PATCH；再次发布默认值不变。[V15 升级要求](API-DATABASE-DESIGN.md#v15-putpatch-方法设计计划)
- 升级 V16：排空请求及管理事务并停旧实例，再扩展两表约束以支持 DELETE。PATH 不新增列，但旧应用不能读取新模板和字段定义，同样不得混服。先验证旧数据和四方法，再验证 PATH、DELETE 与重启；客户端独立接入新枚举及输入规则。[V16 升级要求](API-DATABASE-DESIGN.md#path-与-v16-delete-方法设计)

旧 Cookie 或旧响应兼容测试不代表可以混用新旧应用部署。

本地 HTTP 设置 `SESSION_COOKIE_SECURE=false`。生产在反向代理终止 TLS、后端收到 HTTP 时，应设置 `SESSION_COOKIE_SECURE=true`。生产 HTTPS、代理和迁移操作仍须在部署环境验证。

### 上游 Bearer 升级准备

以下是 [V17](API-DATABASE-DESIGN.md#v17-上游-bearer-设计) 的升级要求。真实 V16 同库升级、迁移失败重试、密钥启动配置及 Bearer 重启使用实际 JAR 验证，不代表生产部署。验证范围见[契约入口](API-CONTRACTS.md)。

1. 按 [ADR-0020](adr/0020-configuration-secrets.md) 在仓库和镜像外单独生成并保管 32 个安全随机字节。密钥文件使用带填充的标准 Base64，单行 ASCII，末尾允许一个 LF。只读挂载给应用账号，环境变量 `API_UPSTREAM_TOKEN_KEY_FILE` 只传文件路径，对应 Spring 属性 `api.upstream-token.key-file`。所有实例和重启使用同一份密钥。单独受控备份，与数据库配套恢复。
2. 协调升级[管理客户端及脚本](API-HTTP-API.md#上游-bearer-配置设计)。停入口，排空调用与管理事务，停止全部旧实例，再由新应用迁移。旧版不能识别 Bearer，也不能正确替换密文字段。不得混服或把旧应用接回新库。再次发布仍默认关闭。
3. 应用启动只加载一次。未设置变量时允许启动，旧 `NONE`、无 Token 草稿及元数据读取仍可用。凡需加解密的操作均失败。显式配置为空、不可读、编码不规范或解码长度错误时停止启动，只报告固定配置错误。不自动生成或替换密钥。
4. 格式正确的错钥在解密旧数据时才会被发现，首次加密无法判断密钥归属。恢复写入前核对原密钥挂载。有既存 Bearer 时，用已授权且无副作用的已知调用核对原凭据，单看设置标志不够。失败先恢复原密钥再重启。密钥丢失无法从数据库还原原值，本次不提供自动轮换。

验证使用独立测试密钥与临时 TLS 信任库。完整 Git 历史、Docker 和 JDK 21 用于[真实 V16 升级及重启验收](INVOCATION-IMPLEMENTATION.md#上游-bearer-验收计划)。不要把密钥、测试证书私钥或真实 Token 放进 JAR、示例、命令行或日志。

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

前端与后端独立开发，只通过 [API 契约](API-CONTRACTS.md)对接。契约规定 HTTP 行为，各端自行决定内部设计、技术方案、agent 分工、模型和测试实现。共享仓库不使这些内部决定自动对另一端生效。

接手前端任务，只读取前端 Issue、前端自身文档及相关 HTTP 契约；接手后端任务，读取后端 Issue、后端设计及相关契约。另一端的计划、讨论和 Issue 评论不补充或覆盖契约。需要调整对外行为时，在契约中明确变更后分别实施。

#### 后端自用验证客户端

后端设计中的“前端约束”描述后端自动化测试自用的验证客户端。页面状态、hash 路由、组件结构、表单保留方式、精确操作顺序和浏览器断言均只约束该客户端；保留这些设计用于后端复验，不作为正式前端的页面规范或验收清单。

当前 `frontend/` 是正式前端，仓库没有独立的后端自用验证界面。后端需要这类夹具时，放在自己的测试范围内。历史文档指向 `frontend/` 的代码或测试链接只作历史实现参考，不表示这些文件属于后端，也不授权后端修改它们。

正式前端自行维护现有组件与浏览器测试，断言依据是 API 契约和前端任务。后端文档不要求保留某个组件、请求代次机制或断言写法。认证、CSRF、秘密处理及结果未知等对外语义仍按契约验证，不能因更换界面而丢失。后端自用客户端通过测试，不代表正式前端已验收。

#### 改动范围

按路径划分负责人，一方只改属于自己的一侧。

| 路径 | 负责人 | 说明 |
| --- | --- | --- |
| `backend/**` | 后端 | 接口、迁移、服务与后端测试 |
| `frontend/**` | 前端 | 正式前端的页面、设计系统、构建配置、组件测试和浏览器测试 |
| `docs/api-platform/*-HTTP-API.md`、`API-CONTRACTS.md` | 契约 | 后端维护接口及示例，前端据此接入；跨端变更明确记录在契约中 |
| `docs/api-platform/` 中的领域模型、数据库设计、实施设计及后端 ADR | 后端 | 后端内部设计与验证依据，不是正式前端规范 |
| `frontend/` 下的说明、设计与 agent 指令 | 前端 | 前端内部开发依据，不是后端规范 |
| `docs/api-platform/DEVELOPMENT.md`、`USER-GUIDE.md`、`README.md` | 各写自己那一段 | 不重写对方维护的章节 |
| `CHANGELOG.md` | 各写自己的条目 | 只修改本人本次的记录 |

- 后端不修改正式前端代码或测试，前端不修改后端代码或测试。联调可以运行另一端的已交付服务，但不把它的内部测试作为自己的实现规范。
- 跨端行为变更先明确契约，再由两端独立提交和验收。契约缺陷按[变更与不一致](API-CONTRACTS.md#变更与不一致)处理，不靠修改对方测试使实现通过。
- 根 `AGENTS.md` 仅路由共同协作规则；各端的 `AGENTS.md` 和任务指定的 skill、角色、模型只在相应任务范围生效。跨端治理任务可以按用户指定的范围同时调整双方文档。

#### Issue 与开发决策

每个开发 Issue 明确归属前端、后端或契约。新建时可在标题使用 `[frontend]`、`[backend]`、`[contract]`，不要求新增标签或改写历史 Issue。前后端分别维护自己的验收项、PR 和完成状态。

需要另一端提供能力时，只链接契约变更及其可用版本，在本端记录依赖。另一端的 Issue 仅是依赖线索，不是本端工作指令；其实现步骤、评审意见和进度不复制为本端待办。涉及用户可见行为的决定须进入契约，不能只留在任一端 Issue 或 agent 对话中。

一端完成、合并或关闭任务，不代表另一端完成。各端不修改对方 Issue 的验收项或状态。历史混合 Issue 按明确归属记录本端交付，不以局部完成勾选跨端组合验收项；需要继续开发时拆成相互引用的本端任务，保留原历史。

### 交付步骤

1. 从本端 Issue 选择一个可独立验收的行为，确认契约依赖、分支和本次停止点。没有依据且影响用户可见行为的问题先由用户决定。
2. 按触达范围更新设计，明确正常流程、输入输出和必要失败路径。用具体场景确认可以写出断言。
3. 先写契约断言，运行现有实现。失败后实现并复验；若已通过，保留回归测试，说明原能力已经满足要求。
4. 对照规则、调用方和风险评审，从真实使用入口做必要验证。区分模拟测试、真实服务和生产环境。
5. 在本端 Issue 记录已验证项、命令与环境、提交或分支、遗留项和下一步；代码与实际验证同步写英文 CHANGELOG，只增改自己的条目。按约定提交 PR、合并或停止。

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
