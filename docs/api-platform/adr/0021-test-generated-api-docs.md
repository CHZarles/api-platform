# 使用 Spring REST Docs 和 Asciidoctor 构建接口文档

状态：已确认。

## 决策

平台在同源路径 `/docs/` 提供当前发布版本的静态 HTML 接口文档。页面标明应用版本或提交号，与对应版本的应用一起交付。

开发者用 AsciiDoc 编写操作说明，并在相应步骤引用 Spring REST Docs 生成的请求和响应片段。预期行为和决策理由仍在仓库的 Markdown 契约与 ADR 中维护，操作说明按需链接这些来源。

JUnit HTTP 契约测试按已确认的行为断言状态码、必要字段和响应头。Spring REST Docs 从同一次交互提取示例，在写入片段前将密码、令牌和会话标识替换为占位符。Maven 在测试通过后调用 Asciidoctor，将手写说明与本次构建生成的片段编译为 HTML。本地与 GitHub Actions 使用同一个 Maven Wrapper 构建入口。契约测试或文档构建失败时，停止发布该版本的文档。

## 选择理由

项目已有 Maven、JUnit 和 HTTP 验收约定。让测试和示例使用同一次交互，可在接口行为偏离已确认契约时发现差异。例如，#2 的测试在会话截止时携带原 Cookie 请求 `/api/auth/me`，先断言 `401 SESSION_EXPIRED`，再将该响应作为过期示例。单独的匿名请求生成 `401 AUTHENTICATION_REQUIRED` 示例。静态 HTML 可以与应用按同一版本归档和交付。[测试技术栈](0018-testing-stack.md) · [#2 验证索引](../IDENTITY-IMPLEMENTATION.md#验证索引)

## 实施与验收

从交付范围和接口契约确定本版本应展示的 HTTP 方法及路径。构建时逐项检查最终 HTML 的操作说明和对应的请求、响应片段，片段须来自本次构建并完成脱敏。缺少操作或其任一必需片段时，文档构建失败。

依赖与插件版本以 [Maven 配置](../../../backend/pom.xml)为准，构建和访问入口见 [README 文档构建](../../../README.md#文档构建)。各切片实施设计列出本次需要生成的接口示例及测试入口，实际执行结果保留在原 Issue。部署阶段验证 `/docs/` 提供对应版本的产物，正式发布沿用[持续集成约定](0019-github-actions-ci.md)。
