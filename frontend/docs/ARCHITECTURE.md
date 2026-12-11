# Application Architecture

版本：Frontend Standards v1.0。架构决策已确认；目标结构和新依赖尚未整体实施。

## 应用与技术方向

单一 React SPA，内部轻量 Feature-based Architecture。React 19、TypeScript strict、Vite、Tailwind CSS 4、Radix UI、Remix Icon、Fetch 保留。React Router 与 TanStack Query 为确认的目标技术；全局客户端状态优先 React Context，不引入 Redux / Zustand；复杂表单按需 React Hook Form，运行时校验按需 Zod。暂不采用微前端、多个 SPA 或迁移 Next.js。引入新依赖须结合真实任务及版本兼容验证。

## 目录及依赖

以下为目标组织，不要求一次性迁移或创建空目录：

```text
src/
  app/                 # 入口、路由、全局 providers
  layouts/             # 区域布局
  pages/               # 路由与页面组合
  features/            # 业务模块
    auth/
    users/
    api-catalog/
    api-management/
    api-keys/          # 对应任务开发时建立
  components/ui/       # 基础通用组件
  components/shared/   # 跨业务组合组件
  lib/                 # HTTP、格式化、通用工具
  hooks/               # 通用 hooks
  styles/themes/       # 主题
  style.css
  main.tsx
```

App 负责初始化、路由、Provider 和全局边界；Layout 负责共享布局；Page 组合业务模块；Feature 持有自身组件、请求、类型、数据逻辑；共享 UI / lib / hooks 不依赖具体业务。按职责采用单向依赖，避免循环依赖。跨 Feature 通过必要的公开接口协作，不访问彼此内部状态。模块按实际需要设置 `api.ts`、`types.ts`、`schemas.ts`、`hooks/`、`components/`、`utils.ts` 和公共 `index.ts`，不强制齐全。

渐进式重构与业务任务结合；例如逐步分离当前 App 中身份、开户、改密、表单及路由职责。保留契约行为，不要求保留历史实现机制或旧测试写法。未来 usage、billing、payments、organization 等按实际需求新增。

## 路由

采用 React Router。部署支持 SPA 路径回退时优先 Browser History，否则可采用 Hash；迁移需验证刷新、直接链接、回退、旧链接兼容及权限。保留服务端 `/api`、`/docs/` 等代理路径，不将前端公开文档与现有后端示例服务冲突。Public / Auth / Developer / Admin 为逻辑区域，具体 URL 与菜单在功能任务中定义。

集中区分匿名、身份恢复中、正常会话、受限会话（如强制改密）、会话恢复错误；处理不存在的路由和权限不足。路由守卫和菜单隐藏只负责体验，不是资源访问授权。根据契约恢复会话，校验返回地址避免开放重定向。

## 状态管理

| 状态类型 | 方案 |
| --- | --- |
| 服务端状态 | TanStack Query |
| 局部交互 | useState / useReducer |
| 会话及共享客户端状态 | 专用 Context Provider |
| 导航相关状态 | Router / URL，按需要 |
| 非敏感偏好 | Context / localStorage 等 |
| 复杂表单 | 按需 React Hook Form |

避免重复存储可推导状态。查询 Key 按领域、身份及权限上下文组织；明确缓存时效、失效与刷新。会话切换、退出或权限变化时取消/隔离旧请求并清理相关缓存；旧响应不得污染新身份。读取重试仅在允许安全重试时使用；写入默认不自动重试，按契约处理未知结果。关键财务操作不得使用未经后端确认的乐观余额更新。敏感响应不得进入持久化查询缓存。

## HTTP 与数据模型

使用原生 Fetch，将通用 HTTP 基础设施从认证业务中渐进拆分；业务 API 模块负责端点、参数、响应校验与业务语义，Query / Mutation 或专用 Hook 负责请求生命周期，业务 UI 负责交互反馈。通用客户端不直接控制弹窗、路由或业务文案。

明确区分网络、HTTP、契约结构、业务、认证错误及写操作未知结果。处理非 JSON 错误、空响应、取消/超时、异常结构及相关状态码；具体行为依 HTTP 契约。超时、断网或响应解析失败不能单独证明写入未执行。CSRF、Cookie/Session 认证及恢复行为依契约，不自行改变。

外部数据视为 unknown，在适当边界验证；简单数据可直接复用 DTO，复杂业务才建立领域模型和展示模型。按需使用 Zod，不强制拒绝契约允许的新增字段。表单客户端校验不替代服务端校验。金额依契约使用整数最小单位或精确十进制等适当精度模型，不用浮点数直接计算关键资金。

## 安全与隐私

- 密码、完整 API Key、支付凭证等不得进入持久化存储、URL、普通日志或敏感信息不必要的缓存；临时展示与清理依契约。
- 严格隔离用户、角色及未来业务上下文；后端授权为准。
- 外部 HTML 不直接作为可信内容渲染；验证外部跳转目标。客户端环境变量与构建产物不能存储服务端秘密。
- 财务权威结果以服务端为准；未知结果依契约查询或恢复，不自行模拟成功。

安全和财务专项验证见 [TESTING](TESTING.md)。
