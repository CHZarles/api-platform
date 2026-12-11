# API Platform

面向内部人员的 API 管理平台，使用独立的用户名和密码登录。管理员管理账号与 API 配置，用户通过个人 API Key 调用已发布的 GET API。

## 当前能力

| 功能 | 已实现范围 |
| --- | --- |
| 登录 | 首次启动创建管理员；登录、退出和会话恢复 |
| 账号管理 | 开户、用户列表、禁用与启用、重置密码、强制改密、授予与撤销管理员角色 |
| API 配置 | 草稿保存与查阅、未发布草稿修改、首次发布和版本查阅；管理员通过 HTTP 下架并读取当前状态 |
| API 目录 | 普通用户登录后浏览尚未下架的已发布 API，打开文档详情；支持分页、详情直达和刷新 |
| 个人 API Key | 普通用户通过 HTTP 创建、分页读取本人元数据和永久撤销；完整值仅随创建成功返回，尚无网页入口 |
| API 调用 | 通过 HTTP 用 Key 调用已发布的固定路径 GET、无上游认证 API；返回上游状态码和 JSON，支持输入校验与明确错误 |

下架停止新的目录读取和调用，保留管理历史及已受理调用。下架后端已实现，最终验证状态见 [Issue #5](https://github.com/CHZarles/api-platform/issues/5) 和[开发日志](CHANGELOG.md)。Key、调用和下架的正式网页入口、调用记录、其他 HTTP 方法、上游认证，以及重新发布、重新上架和归档尚未实现。完整产品目标见[产品范围](docs/api-platform/PRODUCT-SCOPE.md)。

## 快速开始

准备 Java 21、Node.js 22、npm 10 和 PostgreSQL 16。先按[本地启动](docs/api-platform/DEVELOPMENT.md#本地启动)设置数据库和首个管理员，再从仓库根目录分别启动两个终端：

```sh
cd backend && SESSION_COOKIE_SECURE=false ./mvnw spring-boot:run
```

```sh
cd frontend && npm ci && npm run dev
```

打开 Vite 输出的地址，用初始化管理员凭证登录。端口冲突、测试和 JAR 启动见[开发指南](docs/api-platform/DEVELOPMENT.md)。

## 文档导航

| 你要做什么 | 阅读入口 |
| --- | --- |
| 使用管理页面或阅读 API 文档 | [用户操作指南](docs/api-platform/USER-GUIDE.md) |
| 启动、测试或修改项目 | [开发指南](docs/api-platform/DEVELOPMENT.md) |
| 理解业务规则与后续范围 | [产品范围](docs/api-platform/PRODUCT-SCOPE.md) · [术语表](docs/api-platform/GLOSSARY.md) |
| 使用或修改 GET API 调用 | [已确认规则](docs/api-platform/PRODUCT-SCOPE.md#首个-get-api-调用的需求分析) · [调用 HTTP 接口](docs/api-platform/INVOCATION-HTTP-API.md) |
| 查个人 API Key 的需求和设计 | [需求](docs/api-platform/PRODUCT-SCOPE.md#个人-api-key-创建的需求分析计划) · [领域模型](docs/api-platform/API-KEY-DOMAIN-MODEL.md) · [HTTP 接口](docs/api-platform/API-KEY-HTTP-API.md) · [数据库](docs/api-platform/API-KEY-DATABASE-DESIGN.md) · [实施设计](docs/api-platform/API-KEY-IMPLEMENTATION.md) |
| 查登录和账号规则 | [身份模型](docs/api-platform/IDENTITY-DOMAIN-MODEL.md) · [HTTP 接口](docs/api-platform/IDENTITY-HTTP-API.md) · [数据库](docs/api-platform/IDENTITY-DATABASE-DESIGN.md) |
| 查 API 配置与目录规则 | [API 配置模型](docs/api-platform/API-DOMAIN-MODEL.md) · [HTTP 接口](docs/api-platform/API-HTTP-API.md) · [数据库](docs/api-platform/API-DATABASE-DESIGN.md) |
| 查首次 GET 调用设计 | [调用 HTTP 接口](docs/api-platform/INVOCATION-HTTP-API.md) · [实施设计](docs/api-platform/INVOCATION-IMPLEMENTATION.md) |
| 理解组件与关键时序 | [登录](docs/api-platform/IDENTITY-IMPLEMENTATION.md) · [账号状态](docs/api-platform/ACCOUNT-STATUS-IMPLEMENTATION.md) · [密码](docs/api-platform/ACCOUNT-PASSWORD-IMPLEMENTATION.md) · [角色](docs/api-platform/ACCOUNT-ROLE-IMPLEMENTATION.md) · [API 配置与目录](docs/api-platform/API-CONFIGURATION-IMPLEMENTATION.md) |
| 查技术选择的原因 | [架构决策 ADR](docs/api-platform/adr/) |

完整构建后的后端 JAR 在 `/docs/` 提供由 HTTP 契约测试生成的请求与响应示例。[构建方法](docs/api-platform/DEVELOPMENT.md#接口示例)

## 接手与回顾

任务范围和验收状态看原 Issue，历史变更看 [CHANGELOG](CHANGELOG.md)。已交付的身份与账号能力见 [#2](https://github.com/CHZarles/api-platform/issues/2) 和 [#3](https://github.com/CHZarles/api-platform/issues/3)；API 发布与调用的后续工作由 [#4](https://github.com/CHZarles/api-platform/issues/4) 跟踪。参与开发前读 [AGENTS.md](AGENTS.md)。代码合并不代表已经部署。

<a id="本地登录验证"></a>
<a id="网页开户与独立登录"></a>
<a id="首次保存与重新查阅-api-草稿"></a>
<a id="修改未发布的-api-草稿"></a>
<a id="网页首次发布与结果查看"></a>
<a id="网页禁用与重新启用"></a>
<a id="网页授予和撤销管理员角色"></a>
<a id="网页重置密码与强制改密"></a>

原 README 中的页面操作已移至[用户操作指南](docs/api-platform/USER-GUIDE.md)；环境准备见[本地启动](docs/api-platform/DEVELOPMENT.md#本地启动)。

<a id="从需求到交付"></a>
<a id="文档治理"></a>
<a id="文档构建"></a>
<a id="http-禁用与重新启用复验"></a>
<a id="浏览器重开与重复部署"></a>

原开发约定、构建及复验步骤已移至[开发指南](docs/api-platform/DEVELOPMENT.md)。这些锚点保留给已有链接。
