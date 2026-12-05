# 17 Web 控制台

Gateway 会创建 `WebConsoleServer`。默认网关端口为 `10086`，控制台默认使用相邻端口 `10087`；以启动日志显示为准。控制台和 Agent Runtime 共享会话、配置和服务实例，因此页面操作会影响当前进程。

## 安全

`SecurityMiddleware` 处理 CORS、认证、会话和可选限流。`GatewayConfig` 默认 `username`/`password` 为**空字符串**——两者都非空时才启用认证（`isAuthEnabled`），因此**默认不启用认证**，仅适合本机使用。认证可使用明文密码首次验证后自动生成的哈希，或直接配置 `passwordHash`；暴露到非本机网络前必须配置强凭据并收窄 `corsOrigin`（默认 `http://127.0.0.1:10086`）。

## 主要 API 分区

| 前缀 | 功能 |
| --- | --- |
| `/api/chat`、`/api/chat/stream`、`/api/chat/continue` | 普通与 SSE 聊天、请求取消、流式中断后续写/继续生成 |
| `/api/sessions`、`/api/workspace`、`/api/upload` | 会话、工作空间和附件 |
| `/api/providers`、`/api/models`、`/api/models/{name}/probe`、`/api/mcp`、`/api/channels` | 运行配置、连接测试与模型探活（🆕 2.5.1 探活） |
| `/api/image/generate`、`/api/image/tasks`、`/api/image/tasks/{id}`、`/api/image/tasks/{id}/cancel` | AI 生图直连与异步任务（🆕 2.6.0；2.6.1 增 `dashscope_mm` 协议） |
| `/api/video/tasks`（创建/列表/详情/取消 + SSE） | AI 视频生成任务（🆕 2.6.1） |
| `/api/knowledge-base`（`/store`、`/store/types`、`/store/test`、`/store/discover`、`/embedding`、`/embedding/test`、`/bases`、`/bases/adopt`、`/status`） | 本地知识库：向量库与 Embedding 配置、知识库管理与入库（🆕 2.6.1） |
| `/api/prompt/optimize`、`/api/prompt/optimize/status` | Prompt 优化与能力探测（🆕 2.6.1） |
| `/api/config/share/{export,inspect,import}` | 配置加密分享：导出、预览与导入（🆕 2.6.1，仅本机回环） |
| `/api/agents` | 持久化智能体 CRUD 与消息投递（🆕 2.5.0） |
| `/api/skills`、`/api/skill-marketplace`、`/api/plugins` | 技能和插件管理 |
| `/api/teams`、`/api/collaboration`、`/api/harness` | 团队、协同和 Harness 执行 |
| `/api/team/*` | 人类团队身份、角色与部署（🆕 2.5.0） |
| `/api/memory`（`/diary`、`/candidates`、`/promote`、`/backfill`） | 梦境记忆整理状态与产物（🆕 2.5.0） |
| `/api/web-tools`、`/api/web-tools/{search,fetch,private-network,test,dry-run,analyze,integrations,audit}` | 网络搜索/抓取提供方、描述符测试与 AI 自动接入、内网白名单与审计（🆕 2.6.x） |
| `/api/cron`、`/api/reflection`、`/api/security/approvals`、`/api/security/approvals/audit` | 自动化、反思、待审批请求和只读审计记录 |
| `/api/update`、`/api/feedback` | 更新和反馈 |

控制台页面（🆕 2.5.0 新增）：`agents`（智能体）、`teams`（智能体团队）、`collaboration`（智能体协作）、`team-deployment`（成员与权限）、`dreams`（记忆/梦境）、`evolution-review`（进化审核）、`workspace`（工作空间）、`web-tools`（网络工具，🆕 2.6.x）、`knowledge-base`（本地知识库，🆕 2.6.1）、`guide`（用户手册）。

安全审计页位于设置中的“安全审计记录”，顶部“安全配置”按钮会直接打开“环境配置 → 安全配置”。页面支持按时间、决策和审批方式筛选；高级筛选提供工具、规则、会话、操作/审批 ID、审计模型和主体。待审批操作仍在主对话页处理，输入框上方会同步显示安全审计 AI 的读取、审核和转人工状态。

还有 token、文件和鉴权等专用 Handler。路由及其 HTTP 方法以 `WebConsoleServer` 和各 Handler 为唯一事实来源，前端不要依赖旧的 `/api/*` 列表。

## 聊天和上传

`ChatHandler` 支持普通响应与 SSE 流；附件受 `AttachmentPolicy` 和上传处理器约束。客户端应在断开或用户停止时调用相应取消逻辑，而不是假设每个 Provider 都能立即终止网络请求。
