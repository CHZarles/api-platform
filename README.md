# API Platform

面向内部用户的独立 API 平台。目前正在设计首个管理员登录与内部开户流程。首版规格和本次交付的验收项分别记录在 [Issue #1](https://github.com/CHZarles/api-platform/issues/1) 和 [Issue #2](https://github.com/CHZarles/api-platform/issues/2)。

## 文档导航

| 要查的问题 | 入口 |
| --- | --- |
| 首版交付什么，还有哪些产品问题待定？ | [产品范围](docs/api-platform/PRODUCT_SCOPE.md) |
| 项目里的术语是什么意思？ | [领域词汇表](docs/api-platform/GLOSSARY.md) |
| 为什么选择这套架构？ | [架构决策记录](docs/api-platform/adr/) |
| 一个用户、凭证和多个会话是什么关系？ | [内部身份领域模型](docs/api-platform/IDENTITY-DOMAIN-MODEL.md) |
| 用户字段、索引和唯一约束如何定义？ | [内部身份数据库设计](docs/api-platform/IDENTITY-DATABASE-DESIGN.md) |
| 登录如何实现、哪些决定已确认、怎样验收？ | [#2 实施设计](docs/api-platform/ISSUE-2-IMPLEMENTATION.md) |
| 如何协作、最近改了什么？ | [开发约定](AGENTS.md) · [开发日志](CHANGELOG.md) |

## 维护文档

具体规则写在负责该主题的文档，其他页面用相对链接引用。例如调整用户名唯一约束时更新数据库设计，修改账号的业务含义时更新领域模型。影响多个任务且需要保留取舍理由的决定适合写 ADR。单个任务的实现选择可以直接写在实施设计中。

新文档沿用同类文件的命名，如 `主题-DOMAIN-MODEL.md` 和 `主题-DATABASE-DESIGN.md`，任务设计带 Issue 编号，ADR 沿用编号和简短英文主题。主题足以独立查阅时再拆页。调整已发布的路径时，同步检查仓库和原 Issue 的入口。

设计变更用一句话交代已确认的范围和待定点，需要追溯时链接 Issue、ADR 或固定提交。实际验证结果记入原 Issue 和开发日志。
