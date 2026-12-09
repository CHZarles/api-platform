# API 平台开发约定

- **接手任务。** 按本次委托核对原 Issue 的验收项、依赖、分支和停止点，从 [README](README.md#文档导航) 查相关设计与 ADR。未决事项若改变用户可见行为，请用户决定。
- **实施与评审。** 按[从需求到交付](docs/api-platform/DEVELOPMENT.md#从需求到交付)推进可独立验收的行为。设计、契约和测试随代码更新；调整文档遵循[文档维护](docs/api-platform/DEVELOPMENT.md#文档维护)。
- **验证。** 启动和测试命令见[开发指南](docs/api-platform/DEVELOPMENT.md)，页面操作见[用户指南](docs/api-platform/USER-GUIDE.md)。接口示例从通过断言的测试生成。
- **交接。** 原 Issue 记录已验证项、复验命令与环境、分支或提交、遗留项和下一步。代码改动与实际验证写入英文 [CHANGELOG](CHANGELOG.md)，区分模拟测试、本地真实服务和生产部署。
