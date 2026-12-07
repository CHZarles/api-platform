# 首版测试技术栈

状态：已确认

## 决策

后端使用 JUnit 5、Spring Boot Test 和 Testcontainers。Testcontainers 在测试中启动临时 PostgreSQL，验证 Flyway、数据库访问、会话、权限、Key 和事务行为；对外 HTTP 行为通过 Spring Boot 测试客户端或真实测试端口验证。

前端使用 Vitest 和 React Testing Library，覆盖关键组件和交互。使用 Playwright 编写少量浏览器端到端测试，验证登录、管理和调用等关键用户路径。

使用模拟上游服务验证代理转发、上游状态码、连接失败、超时和非 JSON 响应，不依赖真实外部 API。测试优先覆盖产品规格定义的对外 HTTP 行为，再根据风险扩展内部单元测试和页面测试。

## 背景与理由

- 平台的核心契约是对外 HTTP 接口，测试应优先验证外部可观察行为。
- Testcontainers 让 PostgreSQL 测试环境独立、可重复，避免依赖开发机器上的共享数据库。
- 前后端分别使用贴合各自生态的测试工具。
- 模拟上游可稳定覆盖失败和边界场景，不把测试绑定到外部服务可用性。

## 后续决定

当前测试入口和本地运行环境见 [README](../../../README.md#本地登录验证)，CI 范围见 [ADR-0019](0019-github-actions-ci.md)。并发性能测试工具和部署验收环境仍待确定。
