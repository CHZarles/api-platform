# 正式前端开发

- 从本次前端 Issue 确认范围和验收条件。页面、组件、路由、文案、测试与 agent 分工由前端任务决定，内部设计放在 `frontend/` 下。
- 对接只读取 [API 契约入口](../docs/api-platform/API-CONTRACTS.md)及相关 HTTP 契约。后端领域、数据库、实施设计、后端 Issue 和自用验证客户端流程不是前端规范或待办。
- 前端拥有 `frontend/**`。依据契约验证请求、认证、CSRF、响应、错误与结果未知等客户端行为；组件测试和浏览器测试的实现由前端维护，不要求沿用后端自用夹具的页面结构或断言写法。
- 需要新增或改变接口时，记录契约需求并引用对应接口。契约尚未可用时记录依赖，不在页面中把计划能力标作已实现。后端内部决策只有进入契约后才影响对接。
- 运行与本次改动相符的前端检查，在前端 Issue 记录结果；不修改 `backend/**` 或替后端确认验收。启动和联调命令见[开发指南](../docs/api-platform/DEVELOPMENT.md#本地启动)。

## 前端内部规范

> Frontend Standards v1.0（用户确认定稿：2026-12-11）。

按任务范围读取相关文档，不必为局部任务加载全部规范。规范等级与实施阶段见 [DEVELOPMENT](docs/DEVELOPMENT.md#规范等级与实施)。

| 文档 | 用途 |
| --- | --- |
| [PRODUCT-DESIGN](docs/PRODUCT-DESIGN.md) | 产品定位、用户任务、未来扩展边界 |
| [DESIGN-SYSTEM](docs/DESIGN-SYSTEM.md) | 主题、视觉令牌、组件、可访问性设计 |
| [UI-UX](docs/UI-UX.md) | 布局、导航、页面、表单、反馈与财务交互 |
| [ARCHITECTURE](docs/ARCHITECTURE.md) | 模块、路由、状态、网络层与安全边界 |
| [DEVELOPMENT](docs/DEVELOPMENT.md) | 编码、依赖、Git、Agent 工作流程 |
| [TESTING](docs/TESTING.md) | 测试、质量门槛、验证及交付证据 |

阶段性开发计划见 [ROADMAP](docs/ROADMAP.md)；它不属于长期规范，也不替代当前前端 Issue 和验收条件。

- 遵循根 `AGENTS.md` 的协作边界；内部设计依上述规范，接口行为依 HTTP 契约。发现冲突时先记录并解决，不静默覆盖契约或用户已确认的业务规则。
- 优先复用现有实现，按任务渐进演进。范围内的普通实现决策可自主完成，新增公共抽象和已确认依赖的引入应记录理由；重大产品、商业、安全及长期架构决策须由用户确认。
- 前端独立分支开发；未经授权不合并 `master`、不部署。实际验证与未执行、阻塞事项分别记录，不伪造测试或交付结果。
