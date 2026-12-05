package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.Getter;

import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.UUID;

@Getter
/**
 * 流式输出事件，用于传递多种类型的过程信息。
 * 
 * 支持的事件类型：
 * - CONTENT: 普通文本内容（主 Agent 的回复）
 * - TOOL_START: 工具调用开始
 * - TOOL_END: 工具调用结束
 * - SUBAGENT_START: 子代理开始执行
 * - SUBAGENT_CONTENT: 子代理输出内容
 * - SUBAGENT_END: 子代理执行结束
 * - COLLABORATE_START: 多 Agent 协同开始
 * - COLLABORATE_AGENT: 协同中的 Agent 发言
 * - COLLABORATE_END: 多 Agent 协同结束
 * - THINKING: 思考/推理过程（可选展示）
 */
public class StreamEvent {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public enum EventType {
        /** 普通文本内容（主 Agent 的回复） */
        CONTENT,
        /** 工具调用开始 */
        TOOL_START,
        /** 工具调用结束 */
        TOOL_END,
        /** 子代理开始执行 */
        SUBAGENT_START,
        /** 子代理输出内容 */
        SUBAGENT_CONTENT,
        /** 子代理执行结束 */
        SUBAGENT_END,
        /** 多 Agent 协同开始 */
        COLLABORATE_START,
        /** 协同中的 Agent 发言（完整消息） */
        COLLABORATE_AGENT,
        /** 协同中的 Agent 发言增量（流式 chunk） */
        COLLABORATE_AGENT_CHUNK,
        /** 协同轮次更新 */
        COLLABORATE_ROUND,
        /** 多 Agent 协同结束 */
        COLLABORATE_END,
        /** 思考/推理过程 */
        THINKING,
        /** Token 消耗统计 */
        TOKEN_USAGE,
        /**
         * 请求发出前的上下文构成预估（还没有实测总量）。
         *
         * <p>Provider 只在响应里返回 usage，首个请求从发出到返回的这段时间里没有任何数字，
         * 流式过程中也就没有构成可看。执行器在调用 Provider 之前先推这份纯估算快照，
         * 等实测到达后由 {@link #TOKEN_USAGE} 覆盖。前端据 {@code contextSource=estimated}
         * 展示来源徽标，且不得把它计入本轮累计 Token。</p>
         */
        CONTEXT_ESTIMATE,
        /** Trusted model provenance for the visible response */
        MODEL_INFO,
        /** Desktop model failover status; absent from requests that do not opt in. */
        MODEL_ROUTE,
        /**
         * 本轮思考参数的实际生效结果。
         *
         * <p>页面选择 high 不等于服务端最终采用 high：该事件回报
         * requested / effective / protocol / status，发生回退或不可关闭时
         * 前端据此给出低打扰说明，而不是让选中状态冒充 Provider 实际效果。</p>
         */
        REASONING_INFO,
        /** 生图工具产出的一张图片（base64 data URL 内联，前端渲染为图片卡片） */
        IMAGE,
        /** 生视频工具产出的一段视频（工作空间相对引用，前端渲染为视频播放器，需求 VGI-16） */
        VIDEO,
        /**
         * 流式连接波动、正在自动重试（需求 §11.1）。
         *
         * <p>只用于首输出前的安全重试：页面显示"连接波动，正在重试 x/y…"，
         * 不重复展示失败尝试的内部事件。</p>
         */
        STREAM_RETRY,
        /**
         * 流式响应中断，已保留部分输出（需求 §11.3）。
         *
         * <p>携带可继续性、是否工具不确定与部分消息标识；前端据此渲染中断卡片与
         * "继续生成"入口，而不是把部分内容当作完整回复。</p>
         */
        STREAM_INTERRUPTED,
        /**
         * 异步生图任务的结构化阶段（需求 §6.3）。
         *
         * <p>phase 取自任务状态机（SUBMITTED/QUEUED/IN_PROGRESS/DOWNLOADING），
         * label 是对应的中文阶段文案。<b>只有结构化状态才产生本事件</b>：
         * 供应商普通文本里的百分比不会被解析成进度（需求 §1.3/§6.3）。</p>
         */
        IMAGE_PROGRESS,
        /**
         * 主对话上下文压缩的结构化阶段（PreTurn 同步压缩）。
         *
         * <p>phase 为 STARTED / COMPLETED / SKIPPED / FAILED。压缩是本轮采样前的一个
         * step：STARTED 与终态之间不会有 CONTENT/THINKING 事件，前端据此显示一条
         * 「正在压缩上下文」的状态行，而不是让用户以为模型卡住了。</p>
         */
        COMPACTION
    }

    private final EventType type;
    private final String content;
    private final Map<String, Object> metadata;

    private StreamEvent(EventType type, String content, Map<String, Object> metadata) {
        this.type = type;
        this.content = content;
        this.metadata = metadata;
    }

    // ==================== 工厂方法 ====================

    /** 创建普通内容事件 */
    public static StreamEvent content(String content) {
        return new StreamEvent(EventType.CONTENT, content, null);
    }

    public static StreamEvent modelRoute(String status, int attempt, int maxAttempts,
                                         String fromModel, String toModel, String reason) {
        return modelRoute(status, attempt, maxAttempts, fromModel, toModel, reason,
                "REPLAY", false, false);
    }

    public static StreamEvent modelRoute(String status, int attempt, int maxAttempts,
                                         String fromModel, String toModel, String reason,
                                         String recoveryMode, boolean lossy,
                                         boolean toolReplayPossible) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("status", status == null ? "" : status);
        metadata.put("attempt", attempt);
        metadata.put("maxAttempts", maxAttempts);
        metadata.put("fromModel", fromModel == null ? "" : fromModel);
        metadata.put("toModel", toModel == null ? "" : toModel);
        metadata.put("reason", reason == null ? "" : reason);
        metadata.put("recoveryMode", recoveryMode == null ? "REPLAY" : recoveryMode);
        metadata.put("lossy", lossy);
        metadata.put("toolReplayPossible", toolReplayPossible);
        return new StreamEvent(EventType.MODEL_ROUTE, "", metadata);
    }

    /**
     * 创建生成图片事件。
     *
     * <p>{@code imageReference} 是工作空间相对引用（{@code uploads/generated-images/...}），
     * 由前端解析为 {@code /api/files/...} 后经文件服务读取。事件里<b>不得</b>携带
     * base64 或 data URL：流事件会实时进入浏览器内存，内联图片会让一次生图把整张图
     * 复制进事件流。</p>
     */
    public static StreamEvent imageGenerated(String imageReference, String model, Double cost) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("imageReference", imageReference);
        metadata.put("model", model != null ? model : "");
        if (cost != null && cost > 0) metadata.put("cost", cost);
        return new StreamEvent(EventType.IMAGE, "image", metadata);
    }

    /**
     * 创建生成视频事件（需求 VGI-16）。
     *
     * <p>{@code videoReference} 是工作空间相对引用（{@code uploads/generated-videos/...}），
     * 由前端解析为 {@code /api/files/...} 后经文件服务读取；事件里<b>不得</b>携带 base64
     * 或 data URL——视频体积远大于图片，内联会让事件流失控。</p>
     */
    public static StreamEvent videoGenerated(String videoReference, String model, Double cost,
                                             Integer durationSeconds, Integer fps) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("videoReference", videoReference);
        metadata.put("model", model != null ? model : "");
        if (cost != null && cost > 0) metadata.put("cost", cost);
        if (durationSeconds != null) metadata.put("durationSeconds", durationSeconds);
        if (fps != null) metadata.put("fps", fps);
        return new StreamEvent(EventType.VIDEO, "video", metadata);
    }

    /** 创建工具调用开始事件 */
    public static StreamEvent toolStart(String toolName, Map<String, Object> args) {
        return toolStart(toolName, args, null);
    }

    public static StreamEvent toolStart(String toolName, Map<String, Object> args, String activityId) {
        return toolStart(toolName, args, activityId, null);
    }

    public static StreamEvent toolStart(String toolName, Map<String, Object> args, String activityId,
                                        String semanticPhase) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("tool", toolName);
        metadata.put("args", args != null ? args : Map.of());
        if (activityId != null && !activityId.isBlank()) metadata.put("activityId", activityId);
        if (semanticPhase != null && !semanticPhase.isBlank()) metadata.put("semanticPhase", semanticPhase);
        putToolEnvelope(metadata);
        return new StreamEvent(EventType.TOOL_START, toolName, metadata);
    }

    /** 创建工具调用结束事件 */
    public static StreamEvent toolEnd(String toolName, String result, boolean success) {
        return toolEnd(toolName, result, success, null);
    }

    public static StreamEvent toolEnd(String toolName, String result, boolean success, String activityId) {
        return toolEnd(toolName, result, success, activityId, null);
    }

    public static StreamEvent toolEnd(String toolName, String result, boolean success, String activityId,
                                      String semanticPhase) {
        return toolEnd(toolName, result, success, activityId, semanticPhase, null);
    }

    public static StreamEvent toolEnd(String toolName, String result, boolean success, String activityId,
                                      String semanticPhase, com.zl.ai.gladosclaw.tools.WorkspaceDeletionTracker.Result deletions) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("tool", toolName);
        metadata.put("success", success);
        if (activityId != null && !activityId.isBlank()) metadata.put("activityId", activityId);
        if (semanticPhase != null && !semanticPhase.isBlank()) metadata.put("semanticPhase", semanticPhase);
        if (deletions != null) metadata.put("workspaceDeletions", deletions);
        putToolEnvelope(metadata);
        return new StreamEvent(EventType.TOOL_END, result, metadata);
    }

    /**
     * 工具事件的统一信封。
     *
     * <p>实时 SSE 与历史 {@code /api/sessions} 必须给同一份执行事件同样的字段：
     * 缺了 eventId，前端无法把实时事件与刷新后拉到的历史事件对上；
     * 缺了 timestamp，乱序/迟到事件的排序只能靠到达顺序。</p>
     */
    private static void putToolEnvelope(Map<String, Object> metadata) {
        metadata.put("schemaVersion", "1");
        metadata.put("eventId", UUID.randomUUID().toString());
        metadata.put("timestamp", System.currentTimeMillis());
    }

    /** 创建子代理开始事件 */
    public static StreamEvent subagentStart(String taskId, String task, String label) {
        return subagentStart(taskId, task, label, null, null, null, 0L);
    }

    public static StreamEvent subagentStart(String taskId, String task, String label,
                                            String rootExecutionId, String parentExecutionId,
                                            String sessionId, long sequence) {
        return subagentStart(taskId, task, label, rootExecutionId, parentExecutionId, sessionId,
                sequence, null, null, 1, null);
    }

    public static StreamEvent subagentStart(String taskId, String task, String label,
                                            String rootExecutionId, String parentExecutionId,
                                            String sessionId, long sequence, String providerName,
                                            String actualModel, int attempt, String retryOf) {
        Map<String, Object> metadata = subagentMetadata(taskId, "RUNNING", "starting",
                rootExecutionId, parentExecutionId, sessionId, sequence);
        putSource(metadata, "subagent-settled", "notice");
        metadata.put("label", label != null ? label : "");
        putSubagentModel(metadata, providerName, actualModel, attempt, retryOf);
        return new StreamEvent(EventType.SUBAGENT_START, task, metadata);
    }

    /** 创建子代理内容事件 */
    public static StreamEvent subagentContent(String taskId, String content) {
        return subagentContent(taskId, content, null, null, null, 0L);
    }

    public static StreamEvent subagentContent(String taskId, String content,
                                              String rootExecutionId, String parentExecutionId,
                                              String sessionId, long sequence) {
        return subagentContent(taskId, content, rootExecutionId, parentExecutionId, sessionId,
                sequence, null, null, 1, null);
    }

    public static StreamEvent subagentContent(String taskId, String content,
                                              String rootExecutionId, String parentExecutionId,
                                              String sessionId, long sequence, String providerName,
                                              String actualModel, int attempt, String retryOf) {
        Map<String, Object> metadata = subagentMetadata(taskId, "RUNNING", "model_request",
                rootExecutionId, parentExecutionId, sessionId, sequence);
        putSource(metadata, "agent-message", "relay");
        putSubagentModel(metadata, providerName, actualModel, attempt, retryOf);
        return new StreamEvent(EventType.SUBAGENT_CONTENT, content, metadata);
    }

    /** 创建子代理结束事件 */
    public static StreamEvent subagentEnd(String taskId, String result, boolean success) {
        return subagentEnd(taskId, result, success, null, null, null, 0L);
    }

    public static StreamEvent subagentEnd(String taskId, String result, boolean success,
                                          String rootExecutionId, String parentExecutionId,
                                          String sessionId, long sequence) {
        return subagentEnd(taskId, result, success, rootExecutionId, parentExecutionId, sessionId,
                sequence, null, null, 1, null);
    }

    public static StreamEvent subagentEnd(String taskId, String result, boolean success,
                                          String rootExecutionId, String parentExecutionId,
                                          String sessionId, long sequence, String providerName,
                                          String actualModel, int attempt, String retryOf) {
        Map<String, Object> metadata = subagentMetadata(taskId,
                success ? "SUCCEEDED" : "FAILED", success ? "completed" : "failed",
                rootExecutionId, parentExecutionId, sessionId, sequence);
        putSource(metadata, "subagent-settled", "notice");
        metadata.put("success", success);
        putSubagentModel(metadata, providerName, actualModel, attempt, retryOf);
        return new StreamEvent(EventType.SUBAGENT_END, result, metadata);
    }

    private static void putSubagentModel(Map<String, Object> metadata, String providerName,
                                         String actualModel, int attempt, String retryOf) {
        metadata.put("providerName", providerName != null ? providerName : "");
        metadata.put("actualModel", actualModel != null ? actualModel : "");
        metadata.put("attempt", Math.max(1, attempt));
        metadata.put("retryOf", retryOf != null ? retryOf : "");
        // 历史投影里的 attemptId 形如 "<taskId>:attempt-<n>"，实时事件必须给出同一个键，
        // 否则前端只有刷新之后才能把重试归并到同一次执行。
        String taskId = metadata.get("taskId") instanceof String value ? value : "";
        if (!taskId.isBlank()) {
            metadata.put("attemptId", taskId + ":attempt-" + Math.max(1, attempt));
        }
    }

    private static void putSource(Map<String, Object> metadata, String sourceKind, String sourceForm) {
        metadata.put("sourceKind", sourceKind);
        metadata.put("sourceForm", sourceForm);
    }

    private static Map<String, Object> subagentMetadata(String taskId, String state, String phase,
                                                        String rootExecutionId, String parentExecutionId,
                                                        String sessionId, long sequence) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("schemaVersion", "1");
        metadata.put("eventId", UUID.randomUUID().toString());
        metadata.put("taskId", taskId != null ? taskId : "");
        metadata.put("rootExecutionId", rootExecutionId != null ? rootExecutionId : "");
        metadata.put("parentExecutionId", parentExecutionId != null ? parentExecutionId : "");
        metadata.put("sessionId", sessionId != null ? sessionId : "");
        metadata.put("sequence", sequence);
        metadata.put("timestamp", System.currentTimeMillis());
        metadata.put("state", state);
        metadata.put("phase", phase);
        return metadata;
    }

    /** 创建协同开始事件 */
    public static StreamEvent collaborateStart(String mode, String topic) {
        return collaborateStart(mode, topic, null);
    }

    public static StreamEvent collaborateStart(String mode, String topic, String activityId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mode", mode != null ? mode : "");
        if (activityId != null && !activityId.isBlank()) metadata.put("activityId", activityId);
        return new StreamEvent(EventType.COLLABORATE_START, topic, metadata);
    }

    /** 创建协同 Agent 发言事件（完整消息） */
    public static StreamEvent collaborateAgent(String agentName, String content) {
        return new StreamEvent(EventType.COLLABORATE_AGENT, content,
                Map.of("agent", agentName));
    }

    /** 创建协同 Agent 发言增量事件（流式 chunk） */
    public static StreamEvent collaborateAgentChunk(String agentName, String chunk) {
        return new StreamEvent(EventType.COLLABORATE_AGENT_CHUNK, chunk,
                Map.of("agent", agentName));
    }

    /** 创建协同结束事件 */
    public static StreamEvent collaborateEnd(String mode, String result) {
        return collaborateEnd(mode, result, null);
    }

    public static StreamEvent collaborateEnd(String mode, String result, String activityId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mode", mode != null ? mode : "");
        if (activityId != null && !activityId.isBlank()) metadata.put("activityId", activityId);
        return new StreamEvent(EventType.COLLABORATE_END, result, metadata);
    }

    /** 创建协同轮次更新事件 */
    public static StreamEvent collaborateRound(int currentRound, int maxRounds) {
        return new StreamEvent(EventType.COLLABORATE_ROUND, "",
                Map.of("currentRound", currentRound, "maxRounds", maxRounds));
    }

    /** 创建思考过程事件 */
    public static StreamEvent thinking(String content) {
        return new StreamEvent(EventType.THINKING, content, null);
    }

    public static StreamEvent modelInfo(String providerId, String providerDisplayName,
                                        String effectiveModelId, String modelDisplayName,
                                        String modelSource) {
        return modelInfo(providerId, providerDisplayName, effectiveModelId, effectiveModelId,
                modelDisplayName, modelSource, "");
    }

    public static StreamEvent modelInfo(String providerId, String providerDisplayName,
                                        String requestedModel, String effectiveModelId,
                                        String modelDisplayName, String modelSource,
                                        String routingReason) {
        return modelInfo(providerId, providerDisplayName, requestedModel, effectiveModelId,
                modelDisplayName, modelSource, routingReason, "unknown", "not_disclosed", "");
    }

    public static StreamEvent modelInfo(String providerId, String providerDisplayName,
                                        String requestedModel, String effectiveModelId,
                                        String modelDisplayName, String modelSource,
                                        String routingReason, String identityConfidence,
                                        String underlyingDisclosure, String generationAttemptId) {
        return new StreamEvent(EventType.MODEL_INFO, "", Map.of(
                "providerId", providerId != null ? providerId : "",
                "providerDisplayName", providerDisplayName != null ? providerDisplayName : "",
                "requestedModel", requestedModel != null ? requestedModel : "",
                "effectiveModelId", effectiveModelId != null ? effectiveModelId : "",
                "modelDisplayName", modelDisplayName != null ? modelDisplayName : "",
                "modelSource", modelSource != null ? modelSource : "unknown",
                "routingReason", routingReason != null ? routingReason : "",
                "identityConfidence", identityConfidence != null ? identityConfidence : "unknown",
                "underlyingDisclosure", underlyingDisclosure != null ? underlyingDisclosure : "not_disclosed",
                "generationAttemptId", generationAttemptId != null ? generationAttemptId : ""));
    }

    /**
     * 创建本轮思考结果事件。
     *
     * @param status applied / degraded / disabled / cannot_disable / not_requested / unsupported
     */
    public static StreamEvent reasoningInfo(boolean enabled, String requestedLevel, String effectiveLevel,
                                            String protocol, String status, String model, String providerName) {
        return reasoningInfo(enabled, requestedLevel, effectiveLevel, protocol, status, model, providerName, "");
    }

    public static StreamEvent reasoningInfo(boolean enabled, String requestedLevel, String effectiveLevel,
                                            String protocol, String status, String model, String providerName,
                                            String reasoningSource) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("reasoningEnabled", enabled);
        metadata.put("requestedLevel", requestedLevel != null ? requestedLevel : "");
        metadata.put("effectiveLevel", effectiveLevel != null ? effectiveLevel : "");
        metadata.put("protocol", protocol != null ? protocol : "none");
        metadata.put("status", status != null ? status : "");
        metadata.put("model", model != null ? model : "");
        metadata.put("providerName", providerName != null ? providerName : "");
        metadata.put("reasoningSource", reasoningSource != null ? reasoningSource : "");
        return new StreamEvent(EventType.REASONING_INFO, "", metadata);
    }

    /**
     * 创建流式重试状态事件（需求 §11.1）。
     *
     * @param attempt     当前第几次物理尝试
     * @param maxRetries  Provider 配置的最大重试次数
     * @param delayMs     本次退避等待
     * @param reason      重试原因类别（失败类型或 transport_fallback）
     * @param failureKind 结构化失败类别
     */
    public static StreamEvent streamRetry(int attempt, int maxRetries, long delayMs,
                                          String reason, String failureKind) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("attempt", attempt);
        metadata.put("maxRetries", maxRetries);
        metadata.put("delayMs", delayMs);
        metadata.put("reason", reason != null ? reason : "");
        metadata.put("failureKind", failureKind != null ? failureKind : "");
        return new StreamEvent(EventType.STREAM_RETRY, "", metadata);
    }

    /**
     * 创建流式中断事件（需求 §11.3/§11.4）。
     *
     * @param continuable     是否允许手动继续（纯文本、无工具调用、无结构化输出）
     * @param toolAmbiguous   是否处于工具调用不确定状态（此时继续按钮禁用）
     * @param reason          中断原因类别
     * @param messageId       部分消息标识（继续生成时回传）
     * @param contentHash     已输出内容哈希（继续时校验未被新消息覆盖）
     * @param emittedTextLength 已输出的文本长度（不含正文）
     */
    public static StreamEvent streamInterrupted(boolean continuable, boolean toolAmbiguous,
                                                String reason, String messageId, String contentHash,
                                                long emittedTextLength) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("continuable", continuable);
        metadata.put("toolAmbiguous", toolAmbiguous);
        metadata.put("reason", reason != null ? reason : "");
        metadata.put("messageId", messageId != null ? messageId : "");
        metadata.put("contentHash", contentHash != null ? contentHash : "");
        metadata.put("emittedTextLength", emittedTextLength);
        return new StreamEvent(EventType.STREAM_INTERRUPTED, "", metadata);
    }

    /**
     * 创建异步生图任务的阶段事件（需求 §6.3）。
     *
     * @param phase 任务状态机阶段（SUBMITTED / QUEUED / IN_PROGRESS / DOWNLOADING）
     * @param label 中文阶段文案，供前端直接展示
     */
    public static StreamEvent imageProgress(String phase, String label) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("phase", phase != null ? phase : "");
        metadata.put("label", label != null ? label : "");
        return new StreamEvent(EventType.IMAGE_PROGRESS, "", metadata);
    }

    /**
     * 创建上下文压缩阶段事件。
     *
     * <p>常用字段：{@code tokens}/{@code contextWindow}/{@code threshold}（STARTED）、
     * {@code beforeTokens}/{@code afterTokens}/{@code beforeMessages}/{@code afterMessages}/
     * {@code keptMessages}/{@code durationMs}/{@code reason}/{@code message}（终态）。</p>
     */
    public static StreamEvent compaction(String phase, String label, Map<String, Object> metadata) {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("phase", phase != null ? phase : "");
        all.put("label", label != null ? label : "");
        if (metadata != null) all.putAll(metadata);
        return new StreamEvent(EventType.COMPACTION, "", all);
    }

    /**
     * 创建 Token 消耗事件。
     *
     * <p>字段语义（务必区分，避免口径混淆）：</p>
     * <ul>
     *   <li>{@code promptTokens}/{@code completionTokens}/{@code totalTokens}：本次<b>单次</b> LLM 调用
     *       的 Provider usage（保留旧字段兼容）；</li>
     *   <li>{@code requestPromptTokens}：明确表达"最近一次请求上下文输入 Token"，当前场景下等于
     *       {@code promptTokens}；</li>
     *   <li>{@code modelContextWindow}：本次请求所使用模型的上下文窗口；</li>
     *   <li>{@code contextSource}：数据来源，{@code provider_actual} / {@code estimated} / {@code unknown}。</li>
     * </ul>
     *
     * <p>注意：本事件不携带"本轮累计值"。累计是页面当前这一轮的视图状态，
     * 前端按 SSE 事件累加更自然，也不会因多会话/多 SSE 连接串账。</p>
     */
    public static StreamEvent tokenUsage(int promptTokens, int completionTokens, int totalTokens,
                                         int requestPromptTokens, int modelContextWindow, String contextSource) {
        return tokenUsage(promptTokens, completionTokens, totalTokens, requestPromptTokens,
                modelContextWindow, contextSource, "fallback");
    }

    public static StreamEvent tokenUsage(int promptTokens, int completionTokens, int totalTokens,
                                         int requestPromptTokens, int modelContextWindow, String contextSource,
                                         String contextWindowSource) {
        return tokenUsage(promptTokens, completionTokens, totalTokens, requestPromptTokens, modelContextWindow,
                contextSource, contextWindowSource, null);
    }

    public static StreamEvent tokenUsage(int promptTokens, int completionTokens, int totalTokens,
                                         int requestPromptTokens, int modelContextWindow, String contextSource,
                                         String contextWindowSource, Integer cachedTokens) {
        return tokenUsage(promptTokens, completionTokens, totalTokens, requestPromptTokens, modelContextWindow,
                contextSource, contextWindowSource, cachedTokens, null, null);
    }

    /**
     * 带上下文构成的 Token 消耗事件。
     *
     * @param contextSegments 五段构成（已归一化）；为空表示该请求没有分段信息
     * @param contextSegmentsSource {@code estimated_normalized} / {@code estimated}
     */
    public static StreamEvent tokenUsage(int promptTokens, int completionTokens, int totalTokens,
                                         int requestPromptTokens, int modelContextWindow, String contextSource,
                                         String contextWindowSource, Integer cachedTokens,
                                         List<Message.TokenUsage.ContextSegment> contextSegments,
                                         String contextSegmentsSource) {
        var metadata = new java.util.HashMap<String, Object>();
        metadata.put("promptTokens", promptTokens);
        metadata.put("completionTokens", completionTokens);
        metadata.put("totalTokens", totalTokens);
        metadata.put("requestPromptTokens", requestPromptTokens);
        metadata.put("modelContextWindow", modelContextWindow);
        metadata.put("contextSource", contextSource != null ? contextSource : Message.TokenUsage.SOURCE_UNKNOWN);
        metadata.put("contextWindowSource", contextWindowSource != null ? contextWindowSource : "fallback");
        if (cachedTokens != null) metadata.put("cachedTokens", cachedTokens);
        if (contextSegments != null && !contextSegments.isEmpty()) {
            metadata.put("contextSegments", contextSegments);
            metadata.put("contextSegmentsSource",
                    contextSegmentsSource != null ? contextSegmentsSource : "estimated");
        }
        return new StreamEvent(EventType.TOKEN_USAGE, "",
                metadata);
    }

    /**
     * 请求发出前的上下文构成预估。
     *
     * <p>只用于"正在生成"的期间占位：没有任何实测总量，五段就是本地估算的原始值
     * （{@code contextSource=estimated}）。实测 usage 到达后由
     * {@link #tokenUsage} 事件整体覆盖，前端不需要自己合并两份数据。</p>
     *
     * @param estimatedPromptTokens 本地估算的单次请求输入量（五段之和）
     * @param contextSegments       五段构成（估算值，未按实测归一化）
     */
    public static StreamEvent contextEstimate(int estimatedPromptTokens, int modelContextWindow,
                                              String contextWindowSource,
                                              List<Message.TokenUsage.ContextSegment> contextSegments) {
        var metadata = new java.util.HashMap<String, Object>();
        metadata.put("requestPromptTokens", Math.max(0, estimatedPromptTokens));
        metadata.put("modelContextWindow", Math.max(0, modelContextWindow));
        metadata.put("contextSource", Message.TokenUsage.SOURCE_ESTIMATED);
        metadata.put("contextWindowSource", contextWindowSource != null ? contextWindowSource : "fallback");
        if (contextSegments != null && !contextSegments.isEmpty()) {
            metadata.put("contextSegments", contextSegments);
            metadata.put("contextSegmentsSource", "estimated");
        }
        return new StreamEvent(EventType.CONTEXT_ESTIMATE, "", metadata);
    }

    // ==================== Getters ====================
    /**
     * 获取指定 metadata 字段的值
     */
    @SuppressWarnings("unchecked")
    public <T> T getMeta(String key) {
        if (metadata == null) return null;
        return (T) metadata.get(key);
    }

    /**
     * 判断是否为内容类事件（需要显示给用户的文本）
     */
    public boolean isContentEvent() {
        return type == EventType.CONTENT 
                || type == EventType.SUBAGENT_CONTENT 
                || type == EventType.COLLABORATE_AGENT
                || type == EventType.COLLABORATE_AGENT_CHUNK;
    }

    /**
     * 格式化为用户可读的字符串（用于 CLI 显示）
     */
    public String format() {
        return switch (type) {
            case CONTENT -> content;
            case TOOL_START -> {
                Map<String, Object> args = getMeta("args");
                String argsPreview = "";
                if (args != null && !args.isEmpty()) {
                    String argsStr = args.entrySet().stream()
                            .map(e -> e.getKey() + "=" + e.getValue())
                            .reduce((a, b) -> a + ", " + b)
                            .orElse("");
                    if (argsStr.length() > 200) {
                        argsStr = argsStr.substring(0, 200) + "...";
                    }
                    argsPreview = " " + argsStr;
                }
                yield "\n🔧 调用工具: " + content + argsPreview + "\n";
            }
            case TOOL_END -> {
                Boolean success = getMeta("success");
                String icon = Boolean.TRUE.equals(success) ? "✅" : "❌";
                yield icon + " 工具执行完成\n";
            }
            case SUBAGENT_START -> {
                String label = getMeta("label");
                String displayLabel = (label != null && !label.isEmpty()) ? " '" + label + "'" : "";
                yield "\n👤 子代理" + displayLabel + " 开始执行...\n";
            }
            case SUBAGENT_CONTENT -> content;
            case SUBAGENT_END -> {
                Boolean success = getMeta("success");
                String icon = Boolean.TRUE.equals(success) ? "✅" : "❌";
                yield "\n" + icon + " 子代理执行完成\n";
            }
            case COLLABORATE_START -> {
                String mode = getMeta("mode");
                yield "\n🤝 启动多 Agent 协同 [" + mode + "]: " + content + "\n";
            }
            case COLLABORATE_AGENT -> {
                String agent = getMeta("agent");
                yield "\n💬 [" + agent + "]: " + content + "\n";
            }
            case COLLABORATE_AGENT_CHUNK -> content;
            case COLLABORATE_ROUND -> {
                Integer currentRound = getMeta("currentRound");
                Integer maxRounds = getMeta("maxRounds");
                yield "\n🔄 协同轮次: " + currentRound + "/" + maxRounds + "\n";
            }
            case COLLABORATE_END -> "\n🎯 协同完成\n";
            case THINKING -> "💭 " + content + "\n";
            case TOKEN_USAGE -> {
                Integer prompt = getMeta("promptTokens");
                Integer completion = getMeta("completionTokens");
                Integer total = getMeta("totalTokens");
                yield "📊 Token: " + prompt + " in + " + completion + " out = " + total + " total\n";
            }
            case MODEL_INFO -> "";
            case MODEL_ROUTE -> {
                String from = getMeta("fromModel");
                String to = getMeta("toModel");
                yield "\n🔁 主模型不可用，已切换到备选模型: " + from + " → " + to + "\n";
            }
            case REASONING_INFO -> {
                String status = getMeta("status");
                // 只播报"与用户选择不一致"的结果：applied / not_requested 是预期行为，
                // 每轮都往外部渠道推一行思考参数会变成噪声（Web 端也刻意不渲染它们）。
                if (!"degraded".equals(status) && !"cannot_disable".equals(status)
                        && !"unsupported".equals(status)) {
                    yield "";
                }
                String requested = getMeta("requestedLevel");
                String effective = getMeta("effectiveLevel");
                yield "\n🧠 思考参数: " + status
                        + (requested != null && !requested.isBlank() ? " (" + requested : "")
                        + (effective != null && !effective.isBlank() ? " → " + effective + ")" : (requested != null && !requested.isBlank() ? ")" : ""))
                        + "\n";
            }
            case IMAGE -> "\n🖼️ 已生成一张图片\n";
            case VIDEO -> "\n🎬 已生成一段视频\n";
            // 恢复状态属于 Web 端的轻量提示，不往外部渠道正文里插入噪声
            case STREAM_RETRY, STREAM_INTERRUPTED -> "";
            // 压缩状态只给 Web/Desktop 的流式 UI，不往微信/企微等外部渠道正文里插噪声
            case IMAGE_PROGRESS, COMPACTION -> "";
            // 请求前的构成预估只服务于流式 UI 的展开面板，同样不进入外部渠道正文
            case CONTEXT_ESTIMATE -> "";
        };
    }

    /**
     * 序列化为 JSON 字符串，用于 SSE 结构化传输。
     * 前端通过 type 字段区分事件类型，渲染不同 UI 组件。
     *
     * 输出格式示例：
     * {"type":"CONTENT","content":"hello"}
     * {"type":"TOOL_START","content":"write_file","tool":"write_file","args":{"path":"...","content":"..."}}
     * {"type":"TOOL_END","tool":"write_file","success":true,"result":"..."}
     */
    public String toJson() {
        try {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("type", type.name());

            switch (type) {
                case CONTENT -> node.put("content", content != null ? content : "");
                case THINKING -> node.put("content", content != null ? content : "");
                case TOOL_START -> {
                    node.put("tool", content != null ? content : "");
                    String activityId = getMeta("activityId");
                    if (activityId != null) node.put("activityId", activityId);
                    putToolEnvelope(node);
                    Map<String, Object> args = getMeta("args");
                    if (args != null && !args.isEmpty()) {
                        ObjectNode argsNode = MAPPER.createObjectNode();
                        args.forEach((key, value) -> {
                            if (value == null) {
                                argsNode.put(key, "");
                                return;
                            }
                            String strValue = value.toString();
                            // 对超长参数值（如文件内容）做截断，避免单个 SSE 事件过大导致传输异常
                            if (strValue.length() > 500) {
                                strValue = strValue.substring(0, 500) + "…（内容过长已截断）";
                            }
                            argsNode.put(key, strValue);
                        });
                        node.set("args", argsNode);
                    }
                }
                case TOOL_END -> {
                    String toolName = getMeta("tool");
                    Boolean success = getMeta("success");
                    String activityId = getMeta("activityId");
                    node.put("tool", toolName != null ? toolName : "");
                    if (activityId != null) node.put("activityId", activityId);
                    node.put("success", Boolean.TRUE.equals(success));
                    node.put("result", content != null ? content : "");
                    Object deletions = getMeta("workspaceDeletions");
                    if (deletions != null) node.set("workspaceDeletions", MAPPER.valueToTree(deletions));
                    putToolEnvelope(node);
                }
                case SUBAGENT_START -> {
                    String taskId = getMeta("taskId");
                    String label = getMeta("label");
                    node.put("taskId", taskId != null ? taskId : "");
                    node.put("label", label != null ? label : "");
                    node.put("task", content != null ? content : "");
                    putSubagentEnvelope(node);
                }
                case SUBAGENT_CONTENT -> {
                    String taskId = getMeta("taskId");
                    node.put("taskId", taskId != null ? taskId : "");
                    node.put("content", content != null ? content : "");
                    putSubagentEnvelope(node);
                }
                case SUBAGENT_END -> {
                    String taskId = getMeta("taskId");
                    Boolean success = getMeta("success");
                    node.put("taskId", taskId != null ? taskId : "");
                    node.put("success", Boolean.TRUE.equals(success));
                    node.put("result", content != null ? content : "");
                    putSubagentEnvelope(node);
                }
                case COLLABORATE_START -> {
                    String mode = getMeta("mode");
                    String activityId = getMeta("activityId");
                    if (activityId != null) node.put("activityId", activityId);
                    node.put("mode", mode != null ? mode : "");
                    node.put("topic", content != null ? content : "");
                }
                case COLLABORATE_AGENT -> {
                    String agent = getMeta("agent");
                    node.put("agent", agent != null ? agent : "");
                    node.put("content", content != null ? content : "");
                }
                case COLLABORATE_AGENT_CHUNK -> {
                    String agent = getMeta("agent");
                    node.put("agent", agent != null ? agent : "");
                    node.put("content", content != null ? content : "");
                }
                case COLLABORATE_ROUND -> {
                    Integer currentRound = getMeta("currentRound");
                    Integer maxRounds = getMeta("maxRounds");
                    node.put("currentRound", currentRound != null ? currentRound : 0);
                    node.put("maxRounds", maxRounds != null ? maxRounds : 0);
                }
                case COLLABORATE_END -> {
                    String mode = getMeta("mode");
                    String activityId = getMeta("activityId");
                    if (activityId != null) node.put("activityId", activityId);
                    node.put("mode", mode != null ? mode : "");
                    node.put("result", content != null ? content : "");
                }
                case TOKEN_USAGE -> {
                    Integer promptTokens = getMeta("promptTokens");
                    Integer completionTokens = getMeta("completionTokens");
                    Integer totalTokens = getMeta("totalTokens");
                    Integer cachedTokens = getMeta("cachedTokens");
                    Integer requestPromptTokens = getMeta("requestPromptTokens");
                    Integer modelContextWindow = getMeta("modelContextWindow");
                    String contextSource = getMeta("contextSource");
                    String contextWindowSource = getMeta("contextWindowSource");
                    node.put("promptTokens", promptTokens != null ? promptTokens : 0);
                    node.put("completionTokens", completionTokens != null ? completionTokens : 0);
                    node.put("totalTokens", totalTokens != null ? totalTokens : 0);
                    if (cachedTokens != null) node.put("cachedTokens", cachedTokens);
                    node.put("requestPromptTokens",
                            requestPromptTokens != null ? requestPromptTokens : (promptTokens != null ? promptTokens : 0));
                    node.put("modelContextWindow", modelContextWindow != null ? modelContextWindow : 0);
                    node.put("contextSource",
                            contextSource != null ? contextSource : Message.TokenUsage.SOURCE_UNKNOWN);
                    node.put("contextWindowSource", contextWindowSource != null ? contextWindowSource : "fallback");
                    putContextSegments(node);
                }
                case CONTEXT_ESTIMATE -> {
                    node.put("requestPromptTokens", intMeta("requestPromptTokens"));
                    node.put("modelContextWindow", intMeta("modelContextWindow"));
                    node.put("contextSource", metaOrEmpty("contextSource"));
                    node.put("contextWindowSource", metaOrEmpty("contextWindowSource"));
                    putContextSegments(node);
                }
                case MODEL_INFO -> {
                    for (String key : new String[]{"providerId", "providerDisplayName", "requestedModel",
                            "effectiveModelId", "modelDisplayName", "modelSource", "routingReason",
                            "identityConfidence", "underlyingDisclosure", "generationAttemptId"}) {
                        String value = getMeta(key);
                        node.put(key, value != null ? value : "");
                    }
                }
                case REASONING_INFO -> {
                    Boolean enabled = getMeta("reasoningEnabled");
                    node.put("reasoningEnabled", Boolean.TRUE.equals(enabled));
                    for (String key : new String[]{"requestedLevel", "effectiveLevel", "protocol",
                            "status", "model", "providerName", "reasoningSource"}) {
                        String value = getMeta(key);
                        node.put(key, value != null ? value : "");
                    }
                }
                case IMAGE -> {
                    String reference = getMeta("imageReference");
                    if (reference == null || reference.isBlank()) {
                        // 兼容旧事件：改造前的 IMAGE 事件把内联地址放在 dataUrl 里
                        reference = getMeta("dataUrl");
                    }
                    node.put("imageReference", reference != null ? reference : "");
                    String model = getMeta("model");
                    node.put("model", model != null ? model : "");
                    Double cost = getMeta("cost") instanceof Double d ? d : null;
                    if (cost != null) node.put("cost", cost);
                }
                case VIDEO -> {
                    node.put("videoReference", metaOrEmpty("videoReference"));
                    node.put("model", metaOrEmpty("model"));
                    Double cost = getMeta("cost") instanceof Double d ? d : null;
                    if (cost != null) node.put("cost", cost);
                    Integer durationSeconds = getMeta("durationSeconds") instanceof Number n ? n.intValue() : null;
                    if (durationSeconds != null) node.put("durationSeconds", durationSeconds);
                    Integer fps = getMeta("fps") instanceof Number n ? n.intValue() : null;
                    if (fps != null) node.put("fps", fps);
                }
                case IMAGE_PROGRESS -> {
                    node.put("phase", metaOrEmpty("phase"));
                    node.put("label", metaOrEmpty("label"));
                }
                case COMPACTION -> {
                    node.put("phase", metaOrEmpty("phase"));
                    node.put("label", metaOrEmpty("label"));
                    // PRE_TURN（采样前）与 MID_TURN（工具循环途中）前端渲染策略不同：
                    // 后者不能清空正在输出的正文分段。
                    node.put("stage", metaOrEmpty("stage"));
                    node.put("tokens", intMeta("tokens"));
                    node.put("contextWindow", intMeta("contextWindow"));
                    node.put("threshold", intMeta("threshold"));
                    node.put("beforeTokens", intMeta("beforeTokens"));
                    node.put("afterTokens", intMeta("afterTokens"));
                    node.put("beforeMessages", intMeta("beforeMessages"));
                    node.put("afterMessages", intMeta("afterMessages"));
                    int keptMessages = intMeta("keptMessages");
                    node.put("keptMessages", keptMessages != 0 ? keptMessages : intMeta("afterMessages"));
                    node.put("durationMs", longMeta("durationMs"));
                    node.put("reason", metaOrEmpty("reason"));
                    node.put("message", metaOrEmpty("message"));
                }
                case STREAM_RETRY -> {
                    node.put("attempt", intMeta("attempt"));
                    node.put("maxRetries", intMeta("maxRetries"));
                    node.put("delayMs", longMeta("delayMs"));
                    node.put("reason", metaOrEmpty("reason"));
                    node.put("failureKind", metaOrEmpty("failureKind"));
                    node.put("resetThinking", Boolean.TRUE.equals(getMeta("resetThinking")));
                }
                case MODEL_ROUTE -> {
                    node.put("status", metaOrEmpty("status"));
                    node.put("attempt", intMeta("attempt"));
                    node.put("maxAttempts", intMeta("maxAttempts"));
                    node.put("fromModel", metaOrEmpty("fromModel"));
                    node.put("toModel", metaOrEmpty("toModel"));
                    node.put("reason", metaOrEmpty("reason"));
                    node.put("recoveryMode", metaOrEmpty("recoveryMode"));
                    node.put("lossy", Boolean.TRUE.equals(getMeta("lossy")));
                    node.put("toolReplayPossible", Boolean.TRUE.equals(getMeta("toolReplayPossible")));
                }
                case STREAM_INTERRUPTED -> {
                    node.put("continuable", Boolean.TRUE.equals(getMeta("continuable")));
                    node.put("toolAmbiguous", Boolean.TRUE.equals(getMeta("toolAmbiguous")));
                    node.put("reason", metaOrEmpty("reason"));
                    node.put("messageId", metaOrEmpty("messageId"));
                    node.put("contentHash", metaOrEmpty("contentHash"));
                    node.put("emittedTextLength", longMeta("emittedTextLength"));
                }
            }

            return MAPPER.writeValueAsString(node);
        } catch (Exception e) {
            // 序列化失败时降级为纯文本内容，保证流不中断
            return "{\"type\":\"CONTENT\",\"content\":" + escapeJsonString(content) + "}";
        }
    }

    /**
     * 写入五段构成。TOKEN_USAGE 与 CONTEXT_ESTIMATE 共用同一份字段形状，
     * 前端因此可以用一个归一化函数读取两种事件，不必区分来源。
     */
    private void putContextSegments(ObjectNode node) {
        Object segments = getMeta("contextSegments");
        if (!(segments instanceof List<?> list) || list.isEmpty()) return;
        var array = node.putArray("contextSegments");
        for (Object item : list) {
            if (!(item instanceof Message.TokenUsage.ContextSegment segment)) continue;
            var segNode = array.addObject();
            segNode.put("key", segment.getKey());
            segNode.put("tokens", segment.getTokens());
        }
        String segmentsSource = getMeta("contextSegmentsSource");
        node.put("contextSegmentsSource", segmentsSource != null ? segmentsSource : "estimated");
    }

    private String metaOrEmpty(String key) {
        String value = getMeta(key);
        return value != null ? value : "";
    }

    private int intMeta(String key) {
        Object value = getMeta(key);
        return value instanceof Number n ? n.intValue() : 0;
    }

    private long longMeta(String key) {
        Object value = getMeta(key);
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private static String escapeJsonString(String value) {
        if (value == null) return "\"\"";
        return "\"" + value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t")
                + "\"";
    }

    /**
     * 工具事件的输出信封。
     *
     * <p>{@code semanticPhase} 此前只写进 metadata、从不输出，导致前端
     * "指引已加载"的状态只在刷新后（走历史接口）才出现，实时一直是"完成"。</p>
     */
    private void putToolEnvelope(ObjectNode node) {
        for (String key : new String[]{"schemaVersion", "eventId", "timestamp"}) {
            Object value = getMeta(key);
            if (value == null) continue;
            if (value instanceof Number number) node.put(key, number.longValue());
            else node.put(key, String.valueOf(value));
        }
        String semanticPhase = getMeta("semanticPhase");
        if (semanticPhase != null && !semanticPhase.isBlank()) node.put("semanticPhase", semanticPhase);
    }

    private void putSubagentEnvelope(ObjectNode node) {
        for (String key : new String[]{"schemaVersion", "eventId", "rootExecutionId", "parentExecutionId",
                "sessionId", "sequence", "timestamp", "state", "phase",
                "providerName", "actualModel", "attemptId", "retryOf", "sourceKind", "sourceForm"}) {
            Object value = getMeta(key);
            if (value == null) continue;
            if (value instanceof Number number) node.put(key, number.longValue());
            else node.put(key, String.valueOf(value));
        }
    }

    @Override
    public String toString() {
        return "StreamEvent{type=" + type + ", content='" + 
                (content != null && content.length() > 50 ? content.substring(0, 50) + "..." : content) + "'}";
    }
}
