# Java 项目使用 Maven 构建

状态：已确认

## 决策

Java 后端使用 Maven 管理依赖、编译和测试。Maven Wrapper 纳入仓库，使本地开发和 CI 使用[固定的 Maven 版本](../../../backend/.mvn/wrapper/maven-wrapper.properties)，无需依赖机器预装 Maven。

## 背景与理由

- Maven 与 Spring Boot 集成成熟，适合本项目常规的依赖管理、构建和测试需求。
- 当前没有需要 Gradle 灵活构建逻辑的特殊需求。
- Maven 的项目结构和配置约定清晰，便于个人维护及自动化构建。
- Maven Wrapper 让本地和 CI 可使用相同构建工具版本。

## 后续决定

构建命令和 Testcontainers 环境见 [README](../../../README.md#文档构建)，Java 版本与依赖见 [Maven 配置](../../../backend/pom.xml)，CI 及部署边界见 [ADR-0019](0019-github-actions-ci.md)。
