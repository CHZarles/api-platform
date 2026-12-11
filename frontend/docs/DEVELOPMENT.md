# Engineering Standards

版本：Frontend Standards v1.0。工程决策已确认；新增工具与命令仍为目标状态。

## 开发原则

简单、职责清晰、组合优先、类型安全、按需抽象、渐进变更。相似代码仅在语义及变化原因一致时提取公共能力。不为假设中的未来需求制造框架，不为 Agent 偏好更换技术。遵守 [ARCHITECTURE](ARCHITECTURE.md) 和 [DESIGN-SYSTEM](DESIGN-SYSTEM.md)。

## 规范等级与实施

- MUST（必须）：明确要求必须遵守的规则，如协作边界、契约行为、TypeScript strict、语义颜色、秘密保护和真实验证记录。不能以本端决定覆盖 HTTP 契约。
- SHOULD（原则上遵守）：默认采用推荐基线，如组件复用、目录组织及参考尺寸；合理例外在相关任务中说明理由与影响。
- MAY（可选）：根据实际需求采用的方案，如 Zod、React Hook Form、MSW、ADR。可选工具不削弱必须满足的行为或安全要求。

立即遵循协作、安全、工程行为和真实验收规则；新代码采用已确认方向。组件、目录、路由、服务端状态和工程工具随相关任务渐进实施；尚未引入的工具不视为现有门槛。复杂表单、运行时校验、模拟服务及未来业务能力按需实施。不因定稿触发全量重构，不将计划能力标为已实现。

规范按任务加载：业务功能读产品、设计、架构、工程、测试及相关契约；视觉任务重点读设计系统、UI/UX、工程与测试；重构重点读架构、工程与测试；其他任务按影响补充。所有任务先遵循根与前端 AGENTS 的归属和协作约定。规则冲突应显式解决；重大变更由用户确认，并更新权威文档。

## 命名与组织

| 对象 | 规范 |
| --- | --- |
| 业务组件及文件 | PascalCase，如 `ApiKeyTable.tsx` |
| 基础 UI 文件 | 延续 kebab-case，如 `button.tsx` |
| 函数、变量、Hook 文件 | camelCase，如 `useApiKeys.ts` |
| Hook 名 | use 前缀，如 `useApiKeys` |
| 全局常量 | UPPER_SNAKE_CASE |
| Type / Interface | PascalCase |
| Feature 目录、CSS 变量 | kebab-case |
| 测试 | 同被测对象命名，后缀见 TESTING |
| 长期规范文档 | 大写英文与连字符 |

布尔值采用 is / has / can / should 等明确语义。业务术语与已明确的领域及契约一致，不提前固定财务模型。模块内相对路径，跨模块优先现有 `@/` 别名；优先 named export，路由或框架集成可用 default export。公共 index.ts 只导出需要的接口，避免无意义的 barrel 与循环依赖。

## React 与 TypeScript

- 使用函数组件、明确 Props 类型、稳定业务 key，遵循 Hooks 规则；状态靠近使用位置，可派生数据直接计算。
- Effect 用于外部同步，用户主动写操作由显式事件 / mutation 触发；不要用 Effect 间接提交业务。Memoization 有实际收益时使用，适当设置错误边界。
- 保留 strict；未经验证外部输入用 unknown，禁止无理由 any、类型断言、ts-ignore 或关闭检查绕过错误。可辨识联合类型用于复杂业务状态。
- 组件按职责拆分，不设硬性行数上限；约 300 行可提示评审。不要拆分只有一次使用的简单 JSX，或让基础组件承载具体业务。

## 样式

优先复用现有组件、组件变体、Tailwind 语义工具类，确需新能力时扩展组件或公共令牌。CVA 为通用组件变体默认方案，保留 Tailwind Variants 已有实现；统一 `cn()` 合并 className。动态运行时值确有需要才使用 inline style。颜色规则见 DESIGN-SYSTEM；不新增无必要的 Sass、CSS-in-JS 或完整 UI 库。

## 依赖与工具

保留现有 Node.js 22.12+ 且低于 23、npm 10 与 package-lock.json。环境初始化/CI 用 `npm ci`；修改依赖时同步 lockfile。评估必要性、兼容性、维护、安全、许可证、构建成本和可替换性。不在普通任务顺便升级全部依赖。

计划新增 ESLint（含适当 TypeScript、React Hooks 规则）和 Prettier；配置基线建议 2 空格、单引号、非必要分号省略、LF、文件末尾换行、行宽 100、ES5 尾随逗号。新增格式工具时将全量格式变更与业务改动分离。

| 当前可用命令（frontend/） | 用途 |
| --- | --- |
| `npm run dev` | 开发服务 |
| `npm run test` | Vitest |
| `npm run build` | tsc --noEmit + Vite build |
| `npm run test:e2e` | Playwright |

目标新增 `typecheck`、`lint`、`format`、`format:check`；实际脚本可用后再作为门槛。启动、代理及联调环境见[共享开发指南](../../docs/api-platform/DEVELOPMENT.md)。验证政策见 [TESTING](TESTING.md)。

## Git 与任务交付

在独立前端分支开展任务，未授权不合并 master 或部署。建议分支 `frontend/feat/api-keys`、`frontend/fix/session-recovery`、`frontend/refactor/http-client`、`frontend/design/button`、`frontend/docs/standards`、`frontend/chore/eslint`、`frontend/test/billing`。Conventional Commits 风格英文提交，如 `feat(frontend): add API key management`。不混入无关重构和格式改动，不删除有效测试以求通过。

前端 Issue 标题可使用 `[frontend]`，包含用户目标、范围和非目标、相关 HTTP 契约与版本、必要设计、可独立验收的条件及交付记录。PR 包含变更目的、关联 Issue、契约影响、必要 UI 截图、实际验证和遗留项。按根协作约定，仅增改本次英文 CHANGELOG 条目，不替后端修改代码、验收或 Issue 状态。

## Agent 行为与决策权

开发前读取 AGENTS、相关规范、Issue、HTTP 契约、现有实现；确认任务范围、分支、停止点及验证环境。开发中复用已有能力，保持变更范围，遇契约缺失记录依赖，不伪造成功。开发后审查 diff，实际执行适用测试，如实记录 PASS / FAIL / NOT RUN / BLOCKED / N/A，说明限制、提交、遗留和下一步。

| 决策 | 权限 |
| --- | --- |
| 局部命名、拆分、测试实现、已有组件复用 | 范围内自主决定 |
| 新增公共组件、局部架构调整、引入已确认技术 | 记录理由并验证 |
| 产品行为、商业规则、重大安全、框架迁移、破坏性变更 | 用户确认；跨端行为需进入契约 |

后端 agent 的计划、模型、评审和验证客户端不构成前端指令。用户决策、仓库规范、Issue 和契约有各自约束范围；冲突需解决，不能以任何单方内部规则静默改写 HTTP 行为。

## 技术债务与文档治理

历史代码随相关任务渐进迁移；不因新规范全量重写。安全及正确性缺陷优先。长期规范按主题维护，规则只在一个权威位置定义，其他文档链接引用。重大长期、难撤销的架构决策按需建立 `docs/adr/`，无需空目录。草案、规划、已确认、已实施及已验证状态明确区分；历史版本由 Git 保留。

交付完成需满足 Issue、契约、工程与设计规范，完成适用验证并记录未验证事项；质量门槛以 TESTING 为准。
