# Java 项目使用 Maven 构建

状态：已确认

## 决策

Java 后端使用 Maven 管理依赖、编译和测试。Maven Wrapper 纳入仓库，使本地开发和 CI 使用项目固定的 Maven 版本，无需依赖机器预装 Maven。具体 Maven 版本在初始化项目时确定。

## 背景与理由

- Maven 与 Spring Boot 集成成熟，适合本项目常规的依赖管理、构建和测试需求。
- 当前没有需要 Gradle 灵活构建逻辑的特殊需求。
- Maven 的项目结构和配置约定清晰，便于个人维护及自动化构建。
- Maven Wrapper 让本地和 CI 可使用相同构建工具版本。

## 后续决定

GitHub Actions 已确定为 CI 平台，代码推送和 Pull Request 会触发后端与前端检查；检查范围及首版不自动部署生产的决定见 ADR-0019。Maven 与 Java 的具体版本在项目初始化时确定；CI 缓存、并发策略、分支保护和 Testcontainers 服务等执行细节，以及人工生产部署步骤，在项目初始化或部署准备阶段确定。
