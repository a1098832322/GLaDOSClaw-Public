# Chat Completions / Responses 双协议

模型的 `chat_protocol` 决定聊天请求格式，Provider 只决定认证、API Base 与连接策略。未设置时仍使用 `CHAT_COMPLETIONS`；不根据服务商或模型名称猜测协议，不自动探测或降级。

在「模型管理 → 添加 / 编辑」选择聊天协议。API Base 继续由 Provider 配置，例如 `https://api.openai.com/v1`；系统集中追加 `/chat/completions` 或 `/responses`，不开放自定义 endpoint URL。点击检测时使用该模型的协议，且只发起一次请求。

配置示例（合并到现有 `models.definitions`，Provider 需已配置）：

```json
{
  "models": {
    "definitions": {
      "aliyun-kimi-k3": {
        "provider": "aliyun",
        "model": "kimi-k3",
        "type": "text",
        "chat_protocol": "CHAT_COMPLETIONS",
        "unsupported_params": ["temperature"]
      },
      "openai-responses": {
        "provider": "openai",
        "model": "YOUR_MODEL_ID",
        "type": "text",
        "chat_protocol": "RESPONSES",
        "supports_thinking": true,
        "thinking_protocol": "reasoning_effort",
        "supports_vision": true
      }
    }
  }
}
```

`unsupported_params` 仅能屏蔽可选生成参数，例如 `temperature`、`reasoning_effort`、`max_tokens`、`tool_choice`。屏蔽 `max_tokens` 同时阻止协议转换后的输出预算参数。不能屏蔽 `model`、`messages`、`input`、`instructions`、`tools`、`stream` 或 `store`。手工配置未知参数会产生启动警告，Web 保存会明确拒绝。未配置时 Chat 请求的原有字段顺序和内容保持一致。

Responses 会把 system 消息按原顺序合并为 `instructions`，把文本、图片、本地函数定义、工具调用与工具结果映射为对应结构。它不上传任意本地文件，不启用上游内置工具，也不改变本地工具审批、沙箱和审计路径。非法工具参数不会进入执行器。reasoning 的公开摘要通过既有 THINKING 事件展示，原始 reasoning / encrypted_content 不作为正文展示或写入本地会话。

## 缓存与重试

每个会话使用稳定的 `prompt_cache_key`，重试复用已序列化的请求体，避免图片、工具或参数在重试时变化。Provider 结构化日志中的 `LLM cache usage` 和提供商诊断的 `streamStats` 包含 cached token 指标；`unknown` 表示上游未返回该指标，不能据请求成功推断缓存命中。中转站是否透传及是否真正缓存需要在线验证。

业务重试默认最多 5 次，不含首次请求。网络连接失败使用独立预算，默认最多 5 次，等待依次为 5s、10s、20s、40s、60s，最长 60s。两种预算都受恢复总时限约束，默认 60s；所以默认总时限下不会实际等待完所有网络退避。后续尝试的 HTTP deadline 也受剩余时限约束，首次正常生成仍使用原读取超时。

提供商可配置 `networkMaxRetries`（0–20）、`networkRetryBaseDelayMs`（100–60000）、`networkRetryMaxDelayMs`（500–60000）及现有 `streamRecoveryMaxDurationMs`。`streamRecoveryMode=disabled` 或 `streamMaxRetries=0` 仍关闭流式重试，探活和审计保持单次请求。403 直接停止并提示检查密钥、权限和模型开通状态；524 直接停止，避免快速连环重试。等待期间可取消或关闭 Provider。

正文或思考摘要已输出后不从头重放；一旦发现工具调用，即使参数尚不完整，也进入工具状态不确定流程。Responses 正常完成只依赖 `response.completed`，不接受 `[DONE]` 替代终态。

## 可选上游存储与上下文串联

**默认关闭**：`responses_stateful=false`，请求明确发送 `store=false`，不发送 `previous_response_id`。

仅在确认服务商存储策略后，才在 Responses 模型编辑页显式勾选「保存上游响应并串联上下文」，或设置 `responses_stateful=true`。这时会发送 `store=true`。这是 P1-4 的额外显式授权，基础文本/工具模式保持不存储。

启用后仅在以下条件全部满足时使用 `previous_response_id`：

- 上一条响应完整成功，且没有工具调用；当前本地历史也没有工具项。
- 当前本地历史与上一请求及其正文形成逐项一致的前缀，system 指令、模型、工具定义、reasoning 和输出预算等参数一致。
- 会话、Provider、模型、协议和凭据仍属于同一路由代次。

条件不满足则从本地完整历史重新构造请求，不使用旧 ID。映射有条数和 10 分钟 TTL 上限；切换路由、失败、工具出现或 Provider 关闭都会让相关状态失效。诊断记录会话哈希与 response ID，映射只保存输入哈希，不把完整历史另存到状态缓存。

`previous_response_id` 串联的是**新响应的上下文**，不是恢复同一条 HTTP SSE 流的游标，也不保证免除历史输入计费。`supportsNativeResume()` 因此仍返回 false。已经输出内容或出现工具调用的中断不会通过此功能自动重放。默认关闭的 `conversation`、`background`、上游内置高权限工具均未开放。

## 验证范围

本地测试覆盖双协议请求/解析、SSE 终态、并行函数参数、工具调用 ID 持久化与回填、安全恢复、取消、配置 CRUD、协议路由缓存和浏览器编辑/复制。真实 Provider 连通、真实收费与缓存命中、网关透传需要在配置凭据后单独验收；本地模拟测试不能替代这些在线结果。
