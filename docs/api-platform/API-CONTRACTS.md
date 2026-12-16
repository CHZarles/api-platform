# API 契约入口

这是正式前端与后端的对接入口。契约描述调用方能观察到的 HTTP 行为，不规定任一端的内部实现。

## 接口参考

| 对接能力 | 契约 |
| --- | --- |
| 登录、会话、CSRF、账号、密码和角色 | [身份 HTTP 接口](IDENTITY-HTTP-API.md) |
| 草稿、首次发布、API 状态、下架和目录 | [API 配置与目录 HTTP 接口](API-HTTP-API.md) |
| 工作草稿与再次发布，已合入 #44，再次发布默认关闭 | [工作草稿与再次发布 HTTP 契约](API-WORKING-DRAFT-HTTP-API.md) |
| 归档已下架 API，已合入 #64 | [归档与管理状态](API-HTTP-API.md#api-归档契约) · [只读工作草稿](API-WORKING-DRAFT-HTTP-API.md#归档后的工作来源) |
| 个人 Key 创建、元数据和撤销 | [API Key HTTP 接口](API-KEY-HTTP-API.md) |
| 使用 Key 调用 GET、POST、PUT、PATCH、DELETE API | [调用 HTTP 接口](INVOCATION-HTTP-API.md) |
| POST、PUT、PATCH 的 JSON 正文 | [正文与传输](INVOCATION-HTTP-API.md#post-正文) · [配置与目录](API-HTTP-API.md#post-配置与目录扩展计划) |
| 具名 PATH 与 DELETE 空正文 | [路径与输入规则](INVOCATION-HTTP-API.md#路径参数与-delete-输入设计待确认) · [保存、发布与目录](API-HTTP-API.md#path-与-delete-配置扩展) |
| 上游 Bearer，已合入 #82 | [只写 Token 与发布](API-HTTP-API.md#上游-bearer-配置设计) · [工作来源](API-WORKING-DRAFT-HTTP-API.md#上游-bearer-工作来源设计) · [调用](INVOCATION-HTTP-API.md#上游-bearer-调用设计) |
| 调用记录写入与本人查询；管理员筛选为计划 | [记录查询、结果与故障](INVOCATION-HTTP-API.md#调用记录契约计划) |

接口的路径、方法、字段、约束、状态码、错误码、响应头、认证方式、可见性和重复请求语义，以这些参考页为准。会话与 CSRF 恢复、秘密处理、结果未知时的核对和重试语义也属于契约。各端可选择自己的界面和代码结构来满足这些行为。

后端构建从已断言的 HTTP 交互生成 `/docs/` 示例，随 JAR 提供。示例用于核对实际交互，不替代完整契约。接入时记录所用的后端版本或提交；文档中的计划端点不代表运行实例已提供该能力。启动、代理和示例构建见[开发指南](DEVELOPMENT.md)。

五方法、PATH、HTTP 方法整改和上游 Bearer 均已合入主分支。Bearer 由 [PR #82](https://github.com/CHZarles/api-platform/pull/82) 交付，验收覆盖凭据管理、五方法传输、凭据故障拒绝、权限与事务、换版一致性，以及真实 V16 升级、密钥配置和 Bearer 重启。可执行测试见[调用实施设计](INVOCATION-IMPLEMENTATION.md#上游-bearer-验收计划)，部署要求见[升级准备](DEVELOPMENT.md#上游-bearer-升级准备)。混合 QUERY+BODY 未实现。正式前端的新方法兼容性由 [#77](https://github.com/CHZarles/api-platform/issues/77) 独立跟踪；后端合并不代表客户端验收或生产部署。

## 契约边界

后端实施设计中记载的页面状态、组件、路由、操作顺序和浏览器断言，属于[后端自用验证客户端](DEVELOPMENT.md#后端自用验证客户端)。HTTP 参考页中明确标为该用途的内容也一样。它们保留用于后端自动化验证，不约束正式前端布局、路由、文案或测试实现。

领域模型、数据库、类设计和后端 ADR 用于解释后端，前端接入无需加载。前端的设计决策也不反向决定后端存储、事务或类结构。若内部规则会影响调用方，须在对应 HTTP 契约中明确表达，不能要求另一端从源码、Issue 评论或 agent 对话推断。

## 变更与不一致

### 路由与方法错误

会话 API 保留认证、待改密、权限和 CSRF 的现有校验顺序。请求通过这些检查后，已注册路径不支持的方法返回 `405 METHOD_NOT_ALLOWED`，使用 `code`、`message`、`request_id` 信封；`Allow` 按实际 MVC 方法生成，包含自动支持的 HEAD 和 OPTIONS。未知 API 路径返回 `404 ENDPOINT_NOT_FOUND`，不再因容器错误分派变成 401。两者均保留公共请求编号及 `Cache-Control: no-store`，不会执行业务写入。

登录由过滤器处理，只支持 POST；非 POST 在通过现有安全检查后返回 `405 METHOD_NOT_ALLOWED` 和 `Allow: POST`。HEAD 响应无正文。调用网关沿用[独立方法与错误顺序](INVOCATION-HTTP-API.md)，不新增隐式 HEAD/OPTIONS，也不采用会话 API 的错误码。防火墙、容器拒绝与跨域预检继续使用原策略，不保证应用错误信封。

MVC 显式声明响应媒体类型的接口无法满足 Accept 时，返回 `406 NOT_ACCEPTABLE`。这些路由及协商错误的信封固定为 JSON，不再次按失败的 Accept 协商，也不改变会话身份。此规则不将原本忽略 Accept 的接口改为强制协商。

方法清单、协议整改依据和剩余客户端兼容问题见[HTTP 方法审计](HTTP-METHOD-AUDIT.md)。

### 契约协作

需要新字段、错误语义或行为变化时，先在相应 HTTP 契约中明确正常与失败结果，并在两端任务中引用该变更。各端独立安排实现与验证，不复制对方的内部计划。兼容性变化须说明旧客户端能否继续使用；不能以合并任一端的 PR 代替另一端的验收。

发现运行行为与契约不一致时，记录请求、实际响应、预期结果及版本，由相应端修复；不静默改契约来解释缺陷，也不靠修改对方测试使其通过。未确定的用户可见行为交用户决定。

两端分别通过测试后，影响完整用户流程的契约变更仍需用匹配版本做必要联调。接口验证、前端验证和跨端流程验证分别记录，不能相互替代；内部重构且契约未变时，不要求另一端同步修改。

Issue 归属、agent 上下文和自用测试的管理见[协作边界](DEVELOPMENT.md#前端协作边界)。
