# 17 Web 控制台

Gateway 会创建 `WebConsoleServer`。默认网关端口为 `10086`，控制台默认使用相邻端口 `10087`；以启动日志显示为准。控制台和 Agent Runtime 共享会话、配置和服务实例，因此页面操作会影响当前进程。

## 安全

`SecurityMiddleware` 处理 CORS、认证、会话和可选限流。`GatewayConfig` 默认用户名/密码为 `admin`/`glados`，仅适合作为本机初始值。认证可使用明文密码首次验证后生成的哈希，或直接配置 `passwordHash`；部署前必须修改凭据并收窄 `corsOrigin`。

## 主要 API 分区

| 前缀 | 功能 |
| --- | --- |
| `/api/chat`、`/api/chat/stream` | 普通与 SSE 聊天、请求取消 |
| `/api/sessions`、`/api/workspace`、`/api/upload` | 会话、工作空间和附件 |
| `/api/providers`、`/api/models`、`/api/mcp`、`/api/channels` | 运行配置与连接测试 |
| `/api/skills`、`/api/skill-marketplace`、`/api/plugins` | 技能和插件管理 |
| `/api/teams`、`/api/collaboration`、`/api/harness` | 团队、协同和 Harness 执行 |
| `/api/cron`、`/api/reflection`、`/api/security/approvals` | 自动化、反思和审批 |
| `/api/update`、`/api/feedback` | 更新和反馈 |

还有 token、文件和鉴权等专用 Handler。路由及其 HTTP 方法以 `WebConsoleServer` 和各 Handler 为唯一事实来源，前端不要依赖旧的 `/api/*` 列表。

## 聊天和上传

`ChatHandler` 支持普通响应与 SSE 流；附件受 `AttachmentPolicy` 和上传处理器约束。客户端应在断开或用户停止时调用相应取消逻辑，而不是假设每个 Provider 都能立即终止网络请求。
