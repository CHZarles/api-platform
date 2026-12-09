# 前后端分离的 Web 架构

状态：已确认

## 决策

首版采用前后端分离结构。前端使用 React、TypeScript 和 Vite，并以 shadcn/ui 作为组件基础；后端使用 Java 和 Spring Boot 提供 HTTP API。前端构建为静态资源，与后端分别构建和部署。

首版不采用 Next.js 服务端渲染。当前产品是内部管理平台，尚无服务端渲染或搜索引擎收录需求。前端静态资源由 Nginx 或部署环境中的等效静态 Web 服务提供；具体生产路由和 TLS 配置需结合服务器现状在部署设计中确认。

## 原因

- 用户已选择前后端分离，并指定 shadcn/ui。
- Spring Boot 是成熟的 Java Web 框架，适合实现平台所需的认证、权限、数据库访问和 HTTP API。
- React、TypeScript 与 shadcn/ui 的组件模型匹配。
- 静态前端和 Java 后端可独立构建、验证和发布，同时可保存在同一个仓库中。
- 避免首版为未确认的服务端渲染需求增加运行和部署组件。

## 后续决定

生产域名、TLS 配置和服务器资源配额在部署设计时确定。当前前端接线见 [#2 实施设计](../IDENTITY-IMPLEMENTATION.md#组件与边界)，依赖与工具版本以 [Maven 配置](../../../backend/pom.xml)和[前端配置](../../../frontend/package.json)为准。CI 与人工部署边界见 [ADR-0019](0019-github-actions-ci.md)。
