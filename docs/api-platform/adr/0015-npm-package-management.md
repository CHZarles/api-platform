# 前端使用 npm 管理依赖

状态：已确认

## 决策

React + TypeScript + Vite 前端使用 npm 管理依赖。`package-lock.json` 纳入版本管理；本地和 CI 使用锁定文件安装依赖，确保安装结果可复现。Node.js 版本由 [.nvmrc](../../../frontend/.nvmrc)固定，npm 与依赖约束见 [package.json](../../../frontend/package.json)。

## 背景与理由

- npm 随 Node.js 提供，生态普遍，降低初始工具安装和维护负担。
- 当前单应用前端规模没有 pnpm 工作区或磁盘优化的明确需求。
- 锁文件可避免不同环境安装到不一致的依赖版本。

构建与测试命令见 [README](../../../README.md#本地登录验证)。
