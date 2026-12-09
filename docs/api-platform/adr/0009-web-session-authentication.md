# 网页登录使用服务端会话

状态：已确认

## 决策

网页登录使用 Spring Security 的服务端会话，不使用 JWT 作为浏览器登录凭证。会话保存在平台 PostgreSQL 数据库中，并通过安全 Cookie 在浏览器与平台间传递会话标识。沿用产品规则：会话在登录后 12 小时失效；禁用用户或重置密码时立即撤销其全部有效会话。

Cookie 设置 `HttpOnly` 和 `Secure`，并启用 CSRF 防护。生产环境优先通过同一站点入口提供前端静态资源和后端 API，以避免不必要的跨站 Cookie 配置。

## 背景与理由

- 服务端维护会话状态，可立即撤销被禁用用户或密码重置用户的会话。
- JWT 通常需要额外的撤销机制才能满足同样的即时撤销要求。
- 会话数据使用已有的 PostgreSQL，不为首版增加 Redis 等独立服务。
- 浏览器 Cookie 可设置 HttpOnly，降低客户端脚本直接读取会话凭证的风险；CSRF 防护用于处理浏览器自动携带 Cookie 的跨站请求风险。

## 后续决定

前端获取和发送 CSRF 令牌、Cookie 和会话失效行为见[内部账号 HTTP 接口](../IDENTITY-HTTP-API.md)。Spring Security 与 Spring Session 的接线和依赖来源见 [#2 实施设计](../IDENTITY-IMPLEMENTATION.md#已确认的实现选择)。生产 HTTPS 与反向代理设置在部署设计中确定。

账号变更及并发登录的会话边界见[会话失效规则](../IDENTITY-DOMAIN-MODEL.md#会话失效)。

API Key 是程序调用凭证，与网页会话分开设计和管理。
