# 文本模型缓存用量观测

## 能力边界

实际文本传输仅支持 `CHAT_COMPLETIONS` 和 `RESPONSES`。前者解析 OpenAI 兼容、DashScope、火山方舟和 DeepSeek 的已识别字段；后者解析 Responses 字段。Anthropic Messages、Gemini Generate Content 和 Gemini SDK 投影仅有独立字段解析器，项目尚未接入其原生文本传输。是否支持缓存由模型、地域、接口和网关决定，供应商支持不代表本次请求命中或一定返回字段。

`HIT`、`MISS` 需要明确的命中字段；缺失或无效证据为 `UNKNOWN`。缓存创建与未命中分别保存，均不计入缓存命中。旧记录没有协议或字段来源时以 `unknown` 归档，不能还原当时的物理重试。缓存命中率只使用同时具有明确命中量和输入量的请求。缺少输入或输出用量时，费用不作为完整估价。

普通对话、团队/子代理执行器、摘要和提示词优化的 HTTP 文本请求按物理尝试写入用量文件；业务请求与物理尝试各有标识。未注入共享用量存储的其他独立 HTTPProvider 调用仍有日志和指标，但不会出现在持久化用量报表中。指标维度仅为 provider、model 和 protocol；请求标识只保留在日志与用量记录中。

## 验证记录

- 测试基线：`0b32937` 及其后的未提交工作区修改；未制作发行包。
- Mock：本机 HTTP 服务，provider `retry-test` / `error-test`，model `m`，协议 `RESPONSES`；另有 `CHAT_COMPLETIONS` 流和非流解析样例。无真实供应商凭据或线上请求。
- Responses 模拟字段 `usage.input_tokens_details.cached_tokens=80`、`input_tokens=100`：期望和实际均为 `HIT`，命中 80，路径为上述字段；日志测试验证状态、路径和物理尝试 ID，指标测试验证 provider/model/protocol 标签且不含请求 ID。
- 兼容接口的 `prompt_tokens_details.cached_tokens=0` 为 `MISS`；缺失字段为 `UNKNOWN`。DeepSeek 样例 hit=80、miss=20 保留为两个独立字段；DashScope 与 Anthropic 的 cache creation 字段不计入命中。Gemini 原生和 SDK 样例保留各自路径和来源。
- 字段类型错误、负数、超出输入、hit/miss 合计超限及矛盾字段返回 `UNKNOWN` 并标记解析错误；日志测试检查不含示例密钥、提示词、响应内容、Authorization 和 Cookie。
- Responses 的两次 429 后一次无 usage 成功：三个物理尝试均为 `UNKNOWN`，分别落盘，并归属同一逻辑请求。流式中断和重试策略另由 `HTTPProviderStreamRetryTest` 覆盖。
- 后端定向命令：`mvn '-Dtest=CacheUsageParserTest,HTTPProviderDualProtocolTest,HTTPProviderResponsesErrorTest#cacheLogAndMetricsContainEvidenceWithoutSensitiveResponseContent,HTTPProviderStreamRetryTest,StreamResponseParserTest,ReActExecutorTokenUsageTest,TokenUsageCacheTest,TokenStatsCostTest,PromptOptimizeServiceTest' test -q`。结果：77 项通过，0 失败。
- 桌面命令：`npx playwright test --config=desktop/test/browser/playwright.config.js desktop/test/browser/model-copy.spec.js --grep 'token usage|total cost|media estimates|cache observability'`。结果：4 项通过。
- Web 管理台命令：`npx playwright test src/test/browser/uiux.layout.spec.js --grep 'Token 用量'`。结果：2 项通过。
- 首次扩大运行 `HTTPProviderResponsesErrorTest` 全类时，`uncodedFailureAfterAnyOutputOrToolSignalNeverReplays[thinking]` 失败。随后工作区中的流式恢复代码并行更新；在更新后的工作区执行 `mvn -Dtest=HTTPProviderResponsesErrorTest,HTTPProviderStreamRetryTest test -q`，两组通过。未覆盖真实账号、原生 Anthropic/Gemini 端到端调用及所有网关变体。
