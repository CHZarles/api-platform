# API Platform

面向内部用户的独立 API 平台。首个管理员登录与内部开户的整体设计已确认。第一步“首个管理员可以网页登录”等待用户通知开工。首版规格和本次交付的验收项分别记录在 [Issue #1](https://github.com/CHZarles/api-platform/issues/1) 和 [Issue #2](https://github.com/CHZarles/api-platform/issues/2)。

## 接手与回顾

- **第一次参与项目**，从[产品范围](docs/api-platform/PRODUCT_SCOPE.md)了解平台为谁服务、首版交付什么。准备动手时读[开发约定](AGENTS.md)，再按下表查与任务有关的文档。
- **接手具体任务**，打开原 Issue，查看验收项、工作分支和最近一次交接。沿 Issue 的设计链接找到待决定的问题，核对下一步及约定的停止点。例如接手 [#2](https://github.com/CHZarles/api-platform/issues/2) 时，先看哪一步尚待验收，再读[实施设计开头](docs/api-platform/ISSUE-2-IMPLEMENTATION.md)，即可知道哪些设计已经确认、接手后从哪里继续。
- **隔一段时间回来**，从[开发日志](CHANGELOG.md)找到上次参与以来的变化。查当前进度看原 Issue 的验收记录，查当时为什么这样做看对应 ADR 或实施设计。需要还原当时的原文时，打开记录中的固定提交，或用 `git log -- 文档路径` 查找历史版本。

## 文档导航

| 要查的问题 | 入口 |
| --- | --- |
| 首版交付什么，还有哪些产品问题待定？ | [产品范围](docs/api-platform/PRODUCT_SCOPE.md) |
| 项目里的术语是什么意思？ | [领域词汇表](docs/api-platform/GLOSSARY.md) |
| 为什么选择这套架构？ | [架构决策记录](docs/api-platform/adr/) |
| 一个用户、凭证和多个会话是什么关系？ | [内部身份领域模型](docs/api-platform/IDENTITY-DOMAIN-MODEL.md) |
| 用户字段、索引和唯一约束如何定义？ | [内部身份数据库设计](docs/api-platform/IDENTITY-DATABASE-DESIGN.md) |
| 登录如何实现、哪些决定已确认、怎样验收？ | [#2 实施设计](docs/api-platform/ISSUE-2-IMPLEMENTATION.md) |
| 网页怎样登录、读取当前身份和创建账号？ | [内部账号 HTTP 接口](docs/api-platform/IDENTITY-HTTP-API.md) |
| 如何协作、最近改了什么？ | [开发约定](AGENTS.md) · [开发日志](CHANGELOG.md) |

## 维护文档

具体规则写在负责该主题的文档，其他页面用相对链接引用。例如调整用户名唯一约束时更新数据库设计，修改账号的业务含义时更新领域模型。影响多个任务且需要保留取舍理由的决定适合写 ADR。单个任务的实现选择可以直接写在实施设计中。

新文档沿用同类文件的命名，如 `主题-DOMAIN-MODEL.md` 和 `主题-DATABASE-DESIGN.md`，任务设计带 Issue 编号，ADR 沿用编号和简短英文主题。主题足以独立查阅时再拆页。调整已发布的路径时，同步检查仓库和原 Issue 的入口。

提案写在对应的设计段落，标明待确认的具体问题。决定后就地更新结论和理由。旧决定被取代时，在旧记录指向新决定，保留当时的取舍。原 Issue 链接现行设计，需要还原某次评审时再附固定提交。

实际验收后，在原 Issue 勾选对应项，写下复验方法和观察结果，开发日志概括本次改动并链接证据。中途交接时，在原 Issue 留下工作分支、已完成和待验证的内容，以及下一位接手者可以直接开始的一步。
