# 长期记忆

> 本文件由 Harness 记忆机制维护，保存跨会话仍然有效的事实、偏好与结论。
> 写入请使用记忆工具（memory save），不要直接用文件工具修改。

## 项目事实

- 本项目是 `hitl-chat` 的 Harness 版本，Agent 内核为 `HarnessAgent`（`agentscope-harness` 2.0.4）。
- 模型沿用原项目：`LOCAL`（Ollama）、`DASHSCOPE`（百炼）、`OPENAI`（兼容模式），由 `.env` 与 `AIConfig` 配置，前端可切换。
- MCP 配置保存在 MySQL 的 `hitl_chat` 库，由 `McpService` 注册到共享 `Toolkit`；Harness 的 `tools.json` 已关闭，避免重复注册。
- 危险工具清单持久化在 `workspace/dangerous-tools.json`，前端可勾选。
- 会话状态与会话记忆由 `WorkspaceSessionStore` 写入 `workspace/{agent}/{userId}/{sessionId}/`。

## 业务口径

- 车辆台账查询优先使用 `truck_wide_stats` 求总量，再按需下钻明细。
- “实销 / 开票 / 出库 / 入库”等口径必须显式指定时间字段，不能默认按订车时间。
