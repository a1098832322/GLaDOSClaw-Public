package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import okio.BufferedSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * LLM 流式响应解析器。
 * 
 * 处理 SSE（Server-Sent Events）格式的流式数据，
 * 支持增量内容和工具调用的实时解析。
 */
public class StreamResponseParser {
    
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("provider");
    private final ObjectMapper objectMapper;
    
    public StreamResponseParser() {
        this.objectMapper = new ObjectMapper();
    }
    
    public StreamResponseParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }
    
    /**
     * 解析流式响应。
     * 
     * 处理 SSE（Server-Sent Events）格式的流式数据，
     * 支持增量内容和工具调用的实时解析。
     * 
     * @param source 响应数据源
     * @param callback 流式内容回调函数
     * @return 完整的 LLM 响应对象
     * @throws IOException 解析失败时抛出异常
     */
    public LLMResponse parseStreamResponse(BufferedSource source, LLMProvider.StreamCallback callback) throws IOException {
        return parseStreamResponse(source, callback, null);
    }

    /**
     * 解析流式响应，并把请求关联 ID 带进日志。
     *
     * <p>请求日志不再记录请求体之后，关联 ID 是唯一能把一次请求的多条日志串起来的线索。
     * 任何要落盘的错误文本都先经 {@link ProviderLogSanitizer#safeExcerpt} 脱敏限长——
     * 原始 SSE 错误载荷此前是按原文写入日志的（需求 §6.5）。</p>
     *
     * @param requestId 关联 ID，可为 {@code null}（非 HTTP 路径直接调用时）
     */
    public LLMResponse parseStreamResponse(BufferedSource source, LLMProvider.StreamCallback callback,
                                           String requestId) throws IOException {
        return parseStreamResponse(source, callback, requestId, "");
    }

    /** 物理尝试标识独立于逻辑请求标识，便于重试取证。 */
    public LLMResponse parseStreamResponse(BufferedSource source, LLMProvider.StreamCallback callback,
                                           String requestId, String physicalAttemptId) throws IOException {
        String correlationId = requestId == null ? "" : requestId;
        StringBuilder fullContent = new StringBuilder();
        Map<Integer, ToolCall> toolCalls = new TreeMap<>();
        String finishReason = "stop";
        LLMResponse.UsageInfo usage = null;
        boolean receivedDone = false;
        int chunkCount = 0;
        long startMs = System.currentTimeMillis();
        String currentEvent = null;   // SSE event: 行状态
        // 需求 §10.2：解析期间维护进度快照，失败时随异常抛出，供恢复策略判定安全重放
        StreamProgressTracker progress = new StreamProgressTracker();

        // 跟踪解码后的响应体字节，不为诊断额外读取或关闭调用方的数据源。
        BufferedSource trackedSource = okio.Okio.buffer(new okio.ForwardingSource(source) {
            @Override
            public long read(okio.Buffer sink, long byteCount) throws IOException {
                long count = super.read(sink, byteCount);
                progress.recordRead(count);
                return count;
            }
        });
        try {
            while (!trackedSource.exhausted()) {
                String line = trackedSource.readUtf8Line();
                if (line == null || line.trim().isEmpty()) {
                    currentEvent = null;  // 空行表示一个事件结束
                    continue;
                }

                // SSE event: 行 — 标记事件类型
                if (line.startsWith("event: ")) {
                    currentEvent = line.substring(7).trim();
                    continue;
                }

                // 跳过非 data 行（如注释 : 开头、id:、retry:）
                if (!line.startsWith("data:")) {
                    continue;
                }

                // SSE permits one optional space after the colon.
                String data = line.substring(5).stripLeading();

                // 结束标记
                if (data.equals("[DONE]")) {
                    receivedDone = true;
                    progress.recordDone();
                    break;
                }

                chunkCount++;
                progress.recordChunk();

                // 检测 SSE error 事件或 JSON 中的 error 字段
                if ("error".equals(currentEvent)) {
                    logger.error("SSE error event received from provider", Map.of(
                            "request_id", correlationId,
                            "error_category", ProviderLogSanitizer.errorCategory(data),
                            "data_excerpt", ProviderLogSanitizer.safeExcerpt(data)
                    ));
                    throw new LLMStreamException(LLMStreamException.Kind.UPSTREAM_ERROR,
                            "LLM stream error event: " + ProviderLogSanitizer.safeExcerpt(data),
                            null, null, null,
                            progress.snapshot(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD), null);
                }

                try {
                    JsonNode chunk = objectMapper.readTree(data);

                    // 检测 JSON 中的 error 字段（如 context_length_exceeded）
                    if (chunk.has("error")) {
                        JsonNode errNode = chunk.get("error");
                        String errMsg = errNode.isTextual() ? errNode.asText()
                                : errNode.toString();
                        // 需求 §6.4：Provider 在 SSE 里报的错误属于 provider_payload，
                        // 不能据此断言本地 HTTP/1.1 回退能修复
                        String providerCode = textOrNull(errNode, "code");
                        String providerType = textOrNull(errNode, "type");
                        logger.error("LLM returned error in stream chunk", Map.of(
                                "request_id", correlationId,
                                "error_category", ProviderLogSanitizer.errorCategory(errMsg),
                                "error_excerpt", ProviderLogSanitizer.safeExcerpt(errMsg),
                                "provider_error_code", providerCode == null ? "" : providerCode,
                                "failure_origin", StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD,
                                "sseEvent", currentEvent != null ? currentEvent : "none",
                                "chunkIndex", String.valueOf(chunkCount)
                        ));
                        throw new LLMStreamException(LLMStreamException.Kind.UPSTREAM_ERROR,
                                "LLM stream error: " + ProviderLogSanitizer.safeExcerpt(errMsg),
                                null, providerCode, providerType,
                                progress.snapshot(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD), null);
                    }

                    // 解析 usage 信息
                    if (chunk.hasNonNull("usage")) {
                        usage = parseUsage(chunk.get("usage"));
                    }

                    String eventType = currentEvent != null ? currentEvent
                            : chunk.path("type").asText("");
                    // Responses API 的语义失败：按"未正常完成"分类，而不是普通上游错误
                    if ("response.failed".equals(eventType) || "response.incomplete".equals(eventType)) {
                        String message = ProviderLogSanitizer.safeExcerpt(chunk.toString(), 200);
                        logger.error("LLM stream ended without completion", Map.of(
                                "request_id", correlationId,
                                "sseEvent", eventType,
                                "chunkIndex", String.valueOf(chunkCount)
                        ));
                        throw new LLMStreamException(LLMStreamException.Kind.INCOMPLETE,
                                "LLM stream incomplete (" + eventType + "): " + message,
                                null, null, null,
                                progress.snapshot(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD), null);
                    }
                    if ("response.reasoning_summary_text.delta".equals(eventType)) {
                        emitThinking(chunk.get("delta"), callback, progress);
                        continue;
                    }
                    if ("response.reasoning_summary_part.added".equals(eventType)) {
                        // 该事件只在摘要文本随 part 一同给出时才有内容；常见的增量文本
                        // 会由 response.reasoning_summary_text.delta 处理。
                        emitThinking(extractReasoningSummaryPart(chunk.get("part")), callback, progress);
                        continue;
                    }
                    if ("response.output_text.delta".equals(eventType)) {
                        String content = textValue(chunk.get("delta"));
                        if (!content.isEmpty()) {
                            fullContent.append(content);
                            progress.recordText(content);
                            if (callback != null) callback.onChunk(content);
                        }
                        continue;
                    }

                    if (!chunk.has("choices") || chunk.get("choices").isEmpty()) {
                        continue;
                    }

                    JsonNode choice = chunk.get("choices").get(0);

                    // 更新 finish_reason
                    if (choice.has("finish_reason") && !choice.get("finish_reason").isNull()) {
                        finishReason = choice.get("finish_reason").asText();
                    }

                    JsonNode delta = choice.get("delta");
                    if (delta == null || delta.isNull()) {
                        continue;
                    }

                    // 处理流式内容
                    if (delta.has("content") && !delta.get("content").isNull()) {
                        String content = delta.get("content").asText();
                        if (content != null && !content.isEmpty()) {
                            fullContent.append(content);
                            progress.recordText(content);
                            if (callback != null) {
                                callback.onChunk(content);
                            }
                        }
                    }

                    // DeepSeek/Qwen 通常使用 reasoning_content；GPT 兼容网关可能使用
                    // reasoning 或 reasoning_summary。三者都进入现有 THINKING 事件，
                    // 从而复用前端的可折叠思考块和历史持久化。
                    emitThinking(delta.get("reasoning_content"), callback, progress);
                    emitThinking(delta.get("reasoning"), callback, progress);
                    emitThinking(delta.get("reasoning_summary"), callback, progress);

                    // 处理工具调用（流式模式下可能分块传输）
                    if (delta.has("tool_calls")) {
                        parseStreamToolCalls(delta.get("tool_calls"), toolCalls, progress);
                    }

                } catch (LLMStreamException typed) {
                    // 上面各分支已经记过日志（含错误类别）。这里只透传，不再记一遍——
                    // 此前它落进下面的通用 catch，同一次失败会打两条 ERROR
                    // （「LLM returned error in stream chunk」+「Failed to parse stream chunk」）。
                    throw typed;
                } catch (Exception e) {
                    logger.error("Failed to parse stream chunk", Map.of(
                            "request_id", correlationId,
                            "error", e.getMessage(),
                            "data_excerpt", ProviderLogSanitizer.safeExcerpt(data)
                    ));
                    throw new LLMStreamException(LLMStreamException.Kind.CHUNK_PARSE,
                            "LLM stream chunk parse failed", e, null, null,
                            progress.snapshot(StreamProgressSnapshot.ORIGIN_LOCAL_PARSE), null);
                }
            }
        } catch (IOException e) {
            // 传输层中断（连接重置、读超时、用户取消）不是"提供商返回了坏数据"，
            // 不该记 ERROR——取消是正常操作，重置是网络/上游事件。语义失败才记 ERROR。
            if (e instanceof LLMStreamException typed) {
                logger.error("LLM stream failed", Map.of(
                        "request_id", correlationId,
                        "kind", typed.kind().name(),
                        "error", e.getMessage()));
                throw typed;
            }
            logger.warn("LLM stream transport interrupted", Map.of(
                    "request_id", correlationId,
                    "physical_attempt_id", physicalAttemptId,
                    "error_type", e.getClass().getSimpleName(),
                    "done_received", receivedDone,
                    "bytes_since_header", progress.snapshot(StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT).bytesSinceHeader(),
                    "last_upstream_read_at", progress.snapshot(StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT).lastUpstreamReadAt(),
                    "thread_interrupted", Thread.currentThread().isInterrupted()));
            // 需求 §7.4：传输中断也必须带上进度快照——否则"已经输出过一段文本再断连"
            // 会被恢复策略当成"尚未输出"而重放，用户会看到两遍内容。
            throw new LLMStreamException(LLMStreamException.Kind.TRANSPORT,
                    "LLM stream transport interrupted: "
                            + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()),
                    e, null, null,
                    progress.snapshot(StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT), null);
        }

        long elapsedMs = System.currentTimeMillis() - startMs;
        // DONE 是业务终点，禁止为日志再调用 exhausted() 触碰底层网络。
        StreamProgressSnapshot finalProgress = progress.snapshot(StreamProgressSnapshot.ORIGIN_NONE);
        logger.info("LLM stream parse finished", Map.of(
                "request_id", correlationId,
                "physical_attempt_id", physicalAttemptId,
                "receivedDone", String.valueOf(receivedDone),
                "done_received", receivedDone,
                "chunkCount", String.valueOf(chunkCount),
                "finishReason", finishReason != null ? finishReason : "null",
                "contentLen", String.valueOf(fullContent.length()),
                "elapsedMs", String.valueOf(elapsedMs),
                "bytes_since_header", finalProgress.bytesSinceHeader(),
                "last_upstream_read_at", finalProgress.lastUpstreamReadAt()
        ));
        if (!receivedDone) {
            // 主循环只可能在数据源耗尽或收到 DONE 时结束，这里使用已知状态。
            throw new LLMStreamException(LLMStreamException.Kind.INCOMPLETE,
                    "LLM stream incomplete: source exhausted without [DONE]", null, null, null,
                    progress.snapshot(StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT), null);
        }
        List<ToolCall> completedCalls = new ArrayList<>(toolCalls.values());
        validateToolCalls(completedCalls, finishReason, progress, correlationId, physicalAttemptId);
        return buildStreamResponse(fullContent.toString(), completedCalls, finishReason, usage);
    }

    /** 读取子节点的文本值；缺失/非文本返回 null（用于 Provider 错误码等结构化字段）。 */
    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.isObject()) return null;
        JsonNode value = node.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    private void emitThinking(JsonNode node, LLMProvider.StreamCallback callback,
                              StreamProgressTracker progress) {
        String content = textValue(node);
        if (!content.isEmpty() && callback != null) {
            progress.recordThinking(content);
            callback.onThinking(content);
        }
    }

    private JsonNode extractReasoningSummaryPart(JsonNode part) {
        if (part == null || part.isNull()) return null;
        if (part.has("text")) return part.get("text");
        if (part.has("content")) return part.get("content");
        return part.get("summary");
    }

    /** Extract only text-bearing fields from common OpenAI-compatible reasoning payloads. */
    private String textValue(JsonNode node) {
        if (node == null || node.isNull()) return "";
        if (node.isTextual()) return node.asText();
        if (node.isArray()) {
            StringBuilder content = new StringBuilder();
            for (JsonNode item : node) content.append(textValue(item));
            return content.toString();
        }
        if (!node.isObject()) return "";

        for (String field : List.of("text", "content", "summary", "delta", "value")) {
            if (node.has(field)) {
                String content = textValue(node.get(field));
                if (!content.isEmpty()) return content;
            }
        }
        return "";
    }
    
    /**
     * 解析非流式 LLM 响应。
     * 
     * 从 JSON 响应中提取内容、工具调用和使用统计信息。
     * 
     * @param responseBody 响应体 JSON 字符串
     * @return LLM 响应对象
     * @throws IOException 解析失败时抛出异常
     */
    public LLMResponse parseResponse(String responseBody) throws IOException {
        JsonNode root = objectMapper.readTree(responseBody);
        LLMResponse response = new LLMResponse();
        
        // 解析 token 使用统计
        if (root.has("usage")) {
            response.setUsage(parseUsage(root.get("usage")));
        }
        
        // 解析响应内容
        if (!root.has("choices") || !root.get("choices").isArray() || root.get("choices").isEmpty()) {
            throw new IOException("Expected Chat Completions choices; protocol mismatch or malformed response");
        }
        
        JsonNode choice = root.get("choices").get(0);
        JsonNode messageNode = choice.get("message");
        
        response.setFinishReason(choice.has("finish_reason") ? choice.get("finish_reason").asText() : "stop");
        response.setContent(messageNode.has("content") && !messageNode.get("content").isNull() 
                ? messageNode.get("content").asText() : "");
        
        // 解析工具调用
        if (messageNode.has("tool_calls") && messageNode.get("tool_calls").isArray()) {
            response.setToolCalls(parseToolCalls(messageNode.get("tool_calls")));
        }
        StreamProgressTracker progress = new StreamProgressTracker();
        if (messageNode.hasNonNull("tool_calls") && !messageNode.get("tool_calls").isArray()) {
            progress.recordToolCallStarted();
            throw invalidToolCalls(progress);
        }
        validateToolCalls(response.getToolCalls() == null ? List.of() : response.getToolCalls(),
                response.getFinishReason(), progress, "", "");

        logger.debug("LLM response", Map.of(
                "content_length", response.getContent() != null ? response.getContent().length() : 0,
                "tool_calls_count", response.hasToolCalls() ? response.getToolCalls().size() : 0,
                "finish_reason", response.getFinishReason()
        ));
        
        return response;
    }
    
    /**
     * 构建流式响应对象。
     * 
     * 将解析后的流式数据组装成完整的 LLMResponse 对象，
     * 并处理工具调用参数的 JSON 解析。
     * 
     * @param content 完整的文本内容
     * @param toolCalls 工具调用列表
     * @param finishReason 结束原因
     * @param usage token 使用统计
     * @return 完整的 LLM 响应对象
     */
    private LLMResponse buildStreamResponse(String content, List<ToolCall> toolCalls, 
                                           String finishReason, LLMResponse.UsageInfo usage) {
        LLMResponse response = new LLMResponse();
        response.setContent(content);
        response.setFinishReason(finishReason);
        response.setUsage(usage);

        if (!toolCalls.isEmpty()) {
            // 解析所有工具调用的 arguments
            for (ToolCall toolCall : toolCalls) {
                if (toolCall.getArguments() != null && toolCall.getArguments().containsKey("_raw_args")) {
                    String rawArgs = (String) toolCall.getArguments().get("_raw_args");
                    
                    // 检查 rawArgs 是否为空
                    if (rawArgs == null || rawArgs.trim().isEmpty()) {
                        toolCall.setArguments(new HashMap<>());
                        continue;
                    }
                    
                    try {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> parsedArgs = objectMapper.readValue(rawArgs, Map.class);
                        toolCall.setArguments(parsedArgs);
                    } catch (Exception e) {
                        // 解析失败，保留原始字符串
                        Map<String, Object> args = new HashMap<>();
                        args.put("raw", rawArgs);
                        toolCall.setArguments(args);
                        logger.warn("Failed to parse tool call arguments", Map.of(
                                "error", e.getMessage(),
                                "raw_args", rawArgs.length() > 100 ? rawArgs.substring(0, 100) : rawArgs
                        ));
                    }
                }
            }
            response.setToolCalls(toolCalls);
        }
        
        logger.debug("LLM stream response", Map.of(
                "content_length", content.length(),
                "tool_calls_count", toolCalls.size(),
                "finish_reason", finishReason
        ));
        
        return response;
    }
    
    /**
     * 解析流式工具调用（增量模式）。
     * 
     * 流式模式下，工具调用信息会分多个 chunk 增量传输，
     * 此方法负责将分散的数据片段拼接成完整的工具调用对象。
     * 
     * @param toolCallsNode 工具调用节点
     * @param toolCalls 工具调用列表（用于累积结果）
     */
    private void parseStreamToolCalls(JsonNode toolCallsNode, Map<Integer, ToolCall> toolCalls,
                                      StreamProgressTracker progress) throws LLMStreamException {
        // 需求 §5.3：只要收到工具调用名称、ID 或参数 delta，即视为工具调用已开始，
        // 此后禁止自动重放（避免重复副作用）。
        if (toolCallsNode != null && !toolCallsNode.isEmpty()) {
            progress.recordToolCallStarted();
        }
        if (toolCallsNode == null || !toolCallsNode.isArray()) {
            progress.recordToolCallStarted();
            throw invalidToolCalls(progress);
        }
        for (JsonNode tcNode : toolCallsNode) {
            if (!tcNode.isObject() || (tcNode.has("index") && (!tcNode.get("index").isIntegralNumber()
                    || !tcNode.get("index").canConvertToInt() || tcNode.get("index").intValue() < 0))) {
                throw invalidToolCalls(progress);
            }
            int index = tcNode.path("index").asInt(0);
            // 按实际出现的 index 聚合，不为稀疏/乱序 index 创建缺 name 的空槽位。
            ToolCall toolCall = toolCalls.computeIfAbsent(index, ignored -> new ToolCall());
            
            // 确保 arguments 不为 null
            if (toolCall.getArguments() == null) {
                toolCall.setArguments(new HashMap<>());
            }
            
            // 解析 ID
            String id = textOrNull(tcNode, "id");
            if (id != null && !id.isBlank()) {
                toolCall.setId(id);
            }
            
            // 解析 Type
            String type = textOrNull(tcNode, "type");
            if (type != null && !type.isBlank()) {
                toolCall.setType(type);
            }
            
            // 解析 Function（增量拼接）
            if (tcNode.has("function")) {
                JsonNode funcNode = tcNode.get("function");
                
                // 解析函数名称
                String name = textOrNull(funcNode, "name");
                if (name != null && !name.isEmpty()) {
                    toolCall.setName(toolCall.getName() == null ? name : toolCall.getName() + name);
                }
                
                // 增量拼接参数字符串
                if (funcNode.hasNonNull("arguments")) {
                    String argsChunk = funcNode.get("arguments").asText();
                    Map<String, Object> args = toolCall.getArguments();
                    String existing = (String) args.get("_raw_args");
                    args.put("_raw_args", existing == null ? argsChunk : existing + argsChunk);
                }
            }
        }
    }

    /** 当前轮必须完整交付；任何残片都不能被过滤后伪装成最终回答或部分工具批次。 */
    private void validateToolCalls(List<ToolCall> calls, String finishReason, StreamProgressTracker progress,
                                   String requestId, String physicalAttemptId) throws LLMStreamException {
        boolean declaredCalls = "tool_calls".equals(finishReason);
        if (declaredCalls || !calls.isEmpty()) progress.recordToolCallStarted();
        boolean invalid = declaredCalls && calls.isEmpty();
        for (int index = 0; index < calls.size(); index++) {
            ToolCall call = calls.get(index);
            if (call.getName() == null || call.getName().isBlank()) {
                invalid = true;
                logger.warn("Incomplete tool call in model response", Map.of(
                        "request_id", requestId, "physical_attempt_id", physicalAttemptId,
                        "tool_index", index,
                        "id_present", call.getId() != null && !call.getId().isBlank(),
                        "name_present", false));
            }
        }
        if (invalid) {
            logger.warn("Rejected incomplete tool call response", Map.of(
                    "request_id", requestId, "physical_attempt_id", physicalAttemptId,
                    "tool_calls_count", calls.size(), "finish_reason", finishReason));
            throw invalidToolCalls(progress);
        }
        // ID 仅用于本地结果配对；缺 ID 时延续历史修复的兼容行为，不推测缺失的名称。
        for (ToolCall call : calls) {
            if (call.getId() == null || call.getId().isBlank()) call.setId("call_" + UUID.randomUUID());
        }
    }

    private static LLMStreamException invalidToolCalls(StreamProgressTracker progress) {
        return new LLMStreamException(LLMStreamException.Kind.INVALID_TOOL_CALLS,
                "Model response contains incomplete tool calls; no tools from this response were executed",
                null, null, null, progress.snapshot(StreamProgressSnapshot.ORIGIN_LOCAL_PARSE), null);
    }

    /**
     * 解析 token 使用统计信息。
     * 
     * @param usageNode usage 节点
     * @return token 使用统计对象
     */
    private LLMResponse.UsageInfo parseUsage(JsonNode usageNode) {
        LLMResponse.UsageInfo usage = new LLMResponse.UsageInfo();
        usage.setPromptTokens(nonNegativeInt(usageNode.path("prompt_tokens")));
        usage.setCompletionTokens(nonNegativeInt(usageNode.path("completion_tokens")));
        usage.setTotalTokens(nonNegativeInt(usageNode.path("total_tokens")));
        usage.setPromptTokensReported(usageNode.path("prompt_tokens").isIntegralNumber() && usageNode.path("prompt_tokens").canConvertToInt() && usageNode.path("prompt_tokens").intValue() >= 0);
        usage.setCompletionTokensReported(usageNode.path("completion_tokens").isIntegralNumber() && usageNode.path("completion_tokens").canConvertToInt() && usageNode.path("completion_tokens").intValue() >= 0);
        var cache = CacheUsageParser.parse(usageNode, CacheUsageParser.Format.CHAT_COMPLETIONS,
                usageNode.path("prompt_tokens").isIntegralNumber() ? usage.getPromptTokens() : null);
        usage.setCacheUsage(cache);
        usage.setCachedTokens(cache.cacheStatus() == CacheUsage.Status.UNKNOWN ? null : cache.cachedInputTokens());
        return usage;
    }

    private static int nonNegativeInt(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0 ? value.intValue() : 0;
    }

    /**
     * 解析工具调用列表。
     * 
     * @param toolCallsNode 工具调用 JSON 节点
     * @return 工具调用列表
     */
    private List<ToolCall> parseToolCalls(JsonNode toolCallsNode) {
        List<ToolCall> toolCalls = new ArrayList<>();
        
        for (JsonNode tcNode : toolCallsNode) {
            ToolCall toolCall = new ToolCall();
            toolCall.setId(textOrNull(tcNode, "id"));
            toolCall.setType(tcNode.has("type") ? tcNode.get("type").asText() : "function");
            
            if (tcNode.has("function")) {
                JsonNode funcNode = tcNode.get("function");
                String name = textOrNull(funcNode, "name");
                String argsStr = funcNode.has("arguments") ? funcNode.get("arguments").asText() : "{}";
                
                toolCall.setName(name);
                toolCall.setArguments(parseToolArguments(argsStr));
            }
            
            toolCalls.add(toolCall);
        }
        
        return toolCalls;
    }
    
    /**
     * 解析工具调用参数。
     * 
     * @param argsStr 参数 JSON 字符串
     * @return 参数映射，解析失败时返回包含原始字符串的映射
     */
    private Map<String, Object> parseToolArguments(String argsStr) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> args = objectMapper.readValue(argsStr, Map.class);
            return args;
        } catch (Exception e) {
            Map<String, Object> args = new HashMap<>();
            args.put("raw", argsStr);
            return args;
        }
    }
}
