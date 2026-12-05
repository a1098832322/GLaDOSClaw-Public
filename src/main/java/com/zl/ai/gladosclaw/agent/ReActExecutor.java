package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.evolution.FeedbackManager;
import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import com.zl.ai.gladosclaw.config.ReasoningLevels;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.ToolCallRecord;
import com.zl.ai.gladosclaw.session.ExecutionEventRecord;
import com.zl.ai.gladosclaw.providers.*;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.util.StringUtils;
import com.zl.ai.gladosclaw.runtime.ExecutionRun;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.runtime.ExecutionStageBudget;
import com.zl.ai.gladosclaw.multiagent.TeamConcurrencyManager;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import static com.zl.ai.gladosclaw.agent.AgentConstants.DEFAULT_MAX_TOKENS;
import static com.zl.ai.gladosclaw.agent.AgentConstants.DEFAULT_TEMPERATURE;

/**
 * LLM 执行器，负责与 LLM 交互和工具调用迭代。
 * <p>
 * 核心功能：
 * - 管理 LLM 的请求响应循环
 * - 处理工具调用的执行和结果反馈
 * - 支持流式和非流式两种模式
 * - 控制迭代次数避免无限循环
 */
public class ReActExecutor {
    private static final ExecutorService MODEL_TIMEOUT_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "glados-model-timeout");
        thread.setDaemon(true);
        return thread;
    });

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.llm");
    private static final int MAX_EMPTY_RESPONSE_RETRIES = 5;
    private static final int MAX_TOOL_CALL_REPAIR_ATTEMPTS = 2;
    private boolean serialToolCalls;
    private static final int MAX_TOOL_RESULT_CHARS = 32000;
    /** 仅用于解析 spawn 结果 JSON 中的后台任务标识，不做其它用途。 */
    private static final com.fasterxml.jackson.databind.ObjectMapper EVENT_JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private static final int MAX_RECOVERY_ATTEMPTS = 30;
    private static final String EMPTY_RESPONSE_FALLBACK = "抱歉，我暂时无法处理这个请求。请稍后重试，或尝试换一种方式描述你的需求。";
    private static final String RECOVERY_PROMPT_LEVEL1 = "请确保提供完整且有意义的回复内容，不要返回空响应。";
    private static final String RECOVERY_PROMPT_LEVEL2 = "你之前的回复为空。请完整地回答用户的问题，如果无法帮助，请明确说明原因。";
    private static final String RECOVERY_PROMPT_LEVEL3 = "重要：你必须生成有意义的回复内容。禁止返回空响应或最小化内容。";

    private final LLMProvider provider;       // LLM 服务提供者
    private final ToolRegistry tools;         // 工具注册表
    private final SessionManager sessions;    // 会话管理器
    private final String model;               // 使用的模型名称
    private final String providerName;        // 提供商名称（如 dashscope、openai）
    private final int maxIterations;          // 最大迭代次数
    private final int maxTokens;              // 当前模型的最大输出 Token（旧模型回退 AgentConfig）
    @Getter
    @Setter
    private volatile AgentExecutionContext executionContext;

    /**
     * 本执行器镜像的模型路由快照（VRT-02）：与 {@code model}（实际 ID）来自同一条
     * 模型定义，随 setExecutionContext 一起更新，供团队成员回合等派生上下文继承。
     */
    @Getter
    private volatile String definitionName = "";
    @Getter
    private volatile boolean supportsVision;

    /** 更新模型路由快照；必须与 {@link #setExecutionContext(AgentExecutionContext)} 成对调用。 */
    public void setModelSnapshot(String definitionName, boolean supportsVision) {
        this.definitionName = definitionName == null ? "" : definitionName;
        this.supportsVision = supportsVision;
    }

    /**
     * 模型的上下文窗口大小（可选，注入后自动用于覆盖 maxTokens）
     */
    @Getter
    @Setter
    private volatile Integer modelContextWindow;

    /**
     * Evidence for modelContextWindow; never imply a fallback is provider-confirmed.
     *
     * <p>持久化本轮用量时要连同窗口来源一起落盘，否则历史回放只能标成 fallback。</p>
     */
    @Getter
    @Setter
    private volatile String contextWindowSource = ContextWindowInfo.Source.FALLBACK.wireValue();

    /**
     * 是否启用模型思考过程（DeepSeek R1、Qwen3-thinking 等）
     */
    @Setter
    private volatile boolean thinkingEnabled;

    /** Request-side reasoning protocol declared by the active model route. */
    @Setter
    private volatile ReasoningProtocol reasoningProtocol = ReasoningProtocol.NONE;

    /** User-selected level already normalized against the active model route. */
    @Setter
    private volatile String reasoningLevel = "";

    /**
     * 该模型路由声明的支持档位；空列表表示能力未知，此时按协议默认档位处理。
     */
    @Getter
    @Setter
    private volatile List<String> reasoningLevels = List.of();

    /**
     * 该模型路由的显式关闭值；{@code null} 表示不可关闭（固定思考）或协议无法表达关闭。
     * 只有用户在请求里明确关闭时才会发送该值——全局默认关闭仍走"省略参数"路径，
     * 避免让所有存量用户的首个请求多打一次 400。
     */
    @Getter
    @Setter
    private volatile String reasoningDisableValue;

    /** 本轮实际发出的思考参数与结果，供 UI 如实回报（requested / effective / status）。 */
    @Getter
    private volatile ReasoningOutcome reasoningOutcome;
    /** pack:<id> when the implicit reasoning preference came from an enabled pack. */
    @lombok.Getter
    @lombok.Setter
    private volatile String reasoningPreferenceSource = "";
    @Setter
    private volatile com.zl.ai.gladosclaw.capability.CapabilityPackService capabilityPackService;

    /** Request-scoped override used by queued team messages; null keeps executor defaults. */
    private volatile ReasoningSelection requestReasoningOverride;

    /**
     * 采样温度（来自 AgentConfig，可在配置保存后热更新；未注入时使用默认值）
     */
    @Setter
    private volatile double temperature = DEFAULT_TEMPERATURE;

    /**
     * 最大并行工具调用数（默认 1 = 串行，等价改造前行为；仅显式配置 > 1 才并行）
     */
    private volatile int maxParallelToolCalls = 1;

    /**
     * 可由运行时配置热更新的请求间隔；0 表示不做固定客户端限速。
     */
    private volatile long requestIntervalMillis;

    /**
     * 请求级 API key 覆盖（FR-TM-R03 每人 Provider 账号）。
     * 由调用方在获取执行槽后设置、请求结束后清除（与执行上下文相同的串行化约束）。
     */
    @Setter
    private volatile String apiKeyOverride;

    /**
     * 设置最大并行工具调用数。
     *
     * @param v 最大并行度，非法值（<=0）自动归一为 1
     */
    public void setMaxParallelToolCalls(int v) {
        this.maxParallelToolCalls = Math.max(1, v);
    }

    public void setRequestIntervalMillis(long value) {
        this.requestIntervalMillis = Math.max(0, value);
    }

    public void setExecutionWorkspace(String workspace) {
        this.toolInvocationService.setExecutionWorkspace(workspace);
    }

    public void setDefaultWorkspace(String workspace) {
        this.toolInvocationService.setDefaultWorkspace(workspace);
    }

    /** Runs one serialized execution with a request-scoped reasoning preference. */
    public <T> T withReasoningSelection(ReasoningSelection selection, java.util.concurrent.Callable<T> action)
            throws Exception {
        ReasoningSelection previous = requestReasoningOverride;
        requestReasoningOverride = selection;
        try {
            return action.call();
        } finally {
            requestReasoningOverride = previous;
        }
    }

    /**
     * Runs one serialized execution under a request-scoped authoritative context
     * (tool invocation policy + actor + root execution id). Mirrors
     * {@link #withReasoningSelection}; the caller must guarantee single-threaded
     * access to this executor (team member processing is serialized per agent).
     */
    public <T> T withExecutionContext(AgentExecutionContext context, java.util.concurrent.Callable<T> action)
            throws Exception {
        AgentExecutionContext previous = executionContext;
        executionContext = context;
        try {
            return action.call();
        } finally {
            executionContext = previous;
        }
    }

    /**
     * Builds the authoritative per-message execution context for a team member
     * turn. Only the security/authority fields (policy, actor, root id) carry
     * this turn's data; the provider/model bindings mirror this executor.
     */
    public AgentExecutionContext buildTeamTurnContext(ToolInvocationPolicy policy, String actorId,
                                                      String rootExecutionId, String teamId) {
        return new AgentExecutionContext(provider, providerName, model, maxIterations, maxTokens,
                modelContextWindow != null ? modelContextWindow : AgentConstants.DEFAULT_CONTEXT_WINDOW,
                false, DEFAULT_TEMPERATURE, 1,
                tokenUsageStore, hookDispatcher, 0L, new CancellationToken(),
                policy, rootExecutionId, "", rootExecutionId,
                actorId == null || actorId.isBlank() ? "local:default" : actorId,
                "instance:default", "", rootExecutionId,
                ReasoningProtocol.NONE, ReasoningLevels.DEFAULT, List.of(), null,
                teamId == null ? "" : teamId,
                // VRT-02：provider/model 绑定镜像本执行器，快照同样镜像
                definitionName, supportsVision,
                executionContext == null ? "" : executionContext.sessionWorkspace());
    }

    /**
     * Attach the unified execution event projection for this executor.
     */
    public void setExecutionEventSink(Consumer<com.zl.ai.gladosclaw.runtime.ExecutionEvent> sink) {
        this.executionEventSink = sink == null ? ignored -> {
        } : sink;
    }

    /**
     * 当前 LLM 调用中累积的思考过程内容
     */
    private final StringBuilder currentThinkingContent = new StringBuilder();

    /** 本轮已推送给用户的文本（需求 §7.4：流中断时保留部分结果）。 */
    private final StringBuilder currentEmittedText = new StringBuilder();

    /** 同一次执行内只落一条部分中断消息，避免重复持久化。 */
    private boolean partialPersisted;
    private String retryMessageId;
    private Message retryBackup;
    public void setRetryMessageId(String id) { retryMessageId = id; }
    public void setRetryBackup(Message message) { retryBackup = message; retryMessageId = message.getMessageId(); }

    /** 本轮已消耗的自动续写次数（需求 §7.6）。 */
    private int autoContinuationAttempts;

    /**
     * Token 消耗存储（可选，注入后自动记录每次 LLM 调用的 token 数据）
     * -- SETTER --
     * 设置 Token 消耗存储（可选，注入后自动记录每次 LLM 调用的 token 数据）。
     *
     * @param tokenUsageStore Token 消耗存储实例
     */
    private volatile TokenUsageStore tokenUsageStore;
    private volatile String tokenUsageSource = "unknown";

    public void setTokenUsageStore(TokenUsageStore tokenUsageStore) {
        this.tokenUsageStore = tokenUsageStore;
        if (provider instanceof com.zl.ai.gladosclaw.providers.HTTPProvider http) {
            http.setTokenUsageStore(tokenUsageStore);
            http.setTokenUsageSource(tokenUsageSource);
        }
    }

    static String usageSource(String sessionKey) {
        String key = sessionKey == null ? "" : sessionKey.toLowerCase(java.util.Locale.ROOT);
        if (key.startsWith("subagent:")) return "subagent";
        if (key.startsWith("heartbeat:")) return "heartbeat";
        if (key.startsWith("cron:") || key.startsWith("cron-")) return "scheduled";
        if (key.startsWith("channel:") || key.startsWith("qq:") || key.startsWith("qqbot:")
                || key.startsWith("wechat:") || key.startsWith("wecom:") || key.startsWith("dingtalk:")
                || key.startsWith("feishu:") || key.startsWith("telegram:") || key.startsWith("discord:")
                || key.startsWith("slack:")) return "channel";
        return "conversation";
    }

    private void setTokenUsageSource(String sessionKey) {
        setActiveTokenUsageSource(usageSource(sessionKey));
    }

    private void setActiveTokenUsageSource(String source) {
        tokenUsageSource = source == null || source.isBlank() ? "conversation" : source;
        if (provider instanceof com.zl.ai.gladosclaw.providers.HTTPProvider http) http.setTokenUsageSource(tokenUsageSource);
    }

    /**
     * 模型在工具结果写回后发起的下一次请求，单独标记为工具或技能调用。
     * 首轮模型请求仍归入原始会话来源（普通对话、渠道、AI 主动检查、子代理等）。
     */
    static String usageSourceAfterTools(String baseSource, List<com.zl.ai.gladosclaw.providers.ToolCall> toolCalls) {
        if (toolCalls == null || toolCalls.isEmpty()) return baseSource == null || baseSource.isBlank() ? "conversation" : baseSource;
        boolean skill = toolCalls.stream().filter(java.util.Objects::nonNull)
                .anyMatch(call -> "skills".equalsIgnoreCase(call.getName()));
        return skill ? "skill" : "tool";
    }

    /**
     * 反馈管理器（可选，用于进化模块）
     * -- SETTER --
     * 设置反馈管理器（可选，用于进化模块）。
     *
     * @param feedbackManager 反馈管理器实例
     */
    @Setter
    private volatile FeedbackManager feedbackManager;

    /**
     * Hook 调度器（可选，未注入时等价于无 hook 零开销）
     */
    private volatile HookDispatcher hookDispatcher = HookDispatcher.noop();
    /**
     * Tool invocation policy is isolated from the ReAct state machine.
     */
    private final ToolInvocationService toolInvocationService;

    /**
     * 当前会话标识（用于反馈记录）
     */
    private String currentSessionKey;

    /**
     * 当前流式回调（用于传递给子代理和协同工具）
     */
    private volatile LLMProvider.EnhancedStreamCallback currentEnhancedCallback;

    /**
     * MidTurn 压缩器（可空）：工具循环在单轮内把窗口撑大时，对旧消息做摘要并重建本轮请求上下文。
     * 由 ProviderManager 按配置注入；不注入则完全没有 MidTurn 开销。
     */
    @Setter
    private volatile MidTurnCompactor midTurnCompactor;
    /** 每个 turn 最多压缩一次，避免摘要后上下文反复波动。 */
    private boolean midTurnCompactionUsed;
    /** 本轮取消令牌，供 MidTurn 摘要请求定向取消。 */
    private CancellationToken currentTurnToken;

    /** 同一轮内 taskId → 展示标签，SUBAGENT_END 复用 START 的标签，避免终态覆盖成通用名。 */
    private final ConcurrentHashMap<String, String> subagentLabels = new ConcurrentHashMap<>();
    /**
     * 当前协作活动的稳定 activityId，COLLABORATE_START/END 通过它配对。
     */
    private volatile String collaborationActivityId;

    /**
     * 本轮执行累积的出站附件（FR-BOT-M04）。
     *
     * <p>{@code ProviderManager.acquireExecution} 每个顶层轮次都会新建一个
     * {@code ReActExecutor}，因此这里的字段天然是"本轮"作用域，无需额外的轮次清理。
     * 由 {@link MessageRouter} 在回复发布前用 {@link #drainOutboundAttachments()}
     * 取走——取走即清空，避免同一文件在后续轮次重复发送。</p>
     */
    private final java.util.List<com.zl.ai.gladosclaw.bus.OutboundAttachment> turnOutboundAttachments =
            java.util.Collections.synchronizedList(new java.util.ArrayList<>());

    /**
     * 最近一次 LLM 调用的 Token 消耗统计
     */
    @Getter
    private volatile LLMResponse.UsageInfo lastUsage;

    /**
     * 本轮请求的上下文构成估算（由 {@link ContextBuilder} 在构建消息时算好并注入）。
     * 为空表示调用方没有提供分段信息，此时不产出构成，前端按"无分段"降级。
     */
    private volatile ContextComposition contextComposition;

    /** 最近一次请求归一化后的上下文构成；随 assistant 消息持久化，供历史回放。 */
    @Getter
    private volatile List<Message.TokenUsage.ContextSegment> lastContextSegments = List.of();

    /** 构成的来源：{@code estimated_normalized} / {@code estimated}；无构成时为 null。 */
    @Getter
    private volatile String lastContextSegmentsSource;

    /** 工具 schema 的估算缓存：一轮内工具列表不变，只在首次统计时序列化一次。 */
    private volatile int[] toolSchemaTokens;

    /** 注入本轮上下文构成；同时清空 schema 缓存，避免沿用上一轮的估算。 */
    public void setContextComposition(ContextComposition composition) {
        this.contextComposition = composition;
        this.toolSchemaTokens = null;
    }

    /**
     * 获取最近一次 LLM 调用中累积的思考过程内容
     */
    public String getLastThinkingContent() {
        return currentThinkingContent.length() > 0 ? currentThinkingContent.toString() : null;
    }

    /** Model identity captured from this executor's immutable execution binding. */
    public ModelInfo getModelInfo() {
        ModelInfo info = new ModelInfo(providerName, model, "execution_context");
        String selectedName = definitionName == null || definitionName.isBlank() ? model : definitionName;
        info.setRequestedModel(selectedName);
        info.setModelDisplayName(selectedName);
        info.setIdentityConfidence("execution_context");
        info.setUnderlyingDisclosure("provider_not_disclosed");
        info.setGenerationAttemptId(executionId);
        return info;
    }

    /**
     * 中断标志位，用于外部请求中断当前执行循环
     */
    private volatile boolean aborted = false;
    /**
     * 活跃运行表：取消按 runId 定向，兼容旧的 abort() API。
     */
    private final ConcurrentHashMap<String, ExecutionRun> activeRuns = new ConcurrentHashMap<>();
    private volatile ExecutionRun currentRun;
    private volatile Consumer<com.zl.ai.gladosclaw.runtime.ExecutionEvent> executionEventSink = ignored -> {
    };
    @Getter
    @Setter
    private volatile String executionId;
    /** Optional limiter held only while one provider request is in flight. */
    @Setter
    private volatile Semaphore providerCallLimiter;

    /** Shared budget gate used by team runs; null means no execution budget. */
    @Setter
    private volatile TokenBudgetController tokenBudgetController;
    @Getter
    private volatile boolean tokenBudgetExceeded;
    @Getter
    @Setter
    private volatile ExecutionStageBudget stageBudget;
    @Getter
    private volatile String stageBudgetFailure;
    private volatile TokenBudgetController.TokenReservation activeTokenReservation;

    @FunctionalInterface
    public interface TokenBudgetController {
        /**
         * Atomically accounts one provider response. Returning false stops the
         * current ReAct loop before another model/tool round is started.
         */
        boolean tryConsume(long tokens);

        default TokenReservation reserve(long estimatedTokens) { return null; }
        default boolean settle(TokenReservation reservation, long actualTokens) {
            return reservation == null || tryConsume(actualTokens);
        }

        default boolean settle(TokenReservation reservation, long actualTokens, boolean usageKnown) {
            return settle(reservation, actualTokens);
        }
        default void release(TokenReservation reservation) { }

        record TokenReservation(Object handle, boolean accepted, long estimatedTokens) { }
    }

    /**
     * 运行状态标志位，标记当前是否有执行循环正在运行
     * -- GETTER --
     * 检查当前是否有执行循环正在运行。
     *
     * @return 如果正在运行返回 true
     */
    @Getter
    private volatile boolean running = false;
    private final ReentrantLock executionLock = new ReentrantLock(true);

    /**
     * LLM 调用器函数式接口，用于抽象不同执行模式的 LLM 调用行为。
     */
    @FunctionalInterface
    private interface LLMCaller {
        LLMResponse call(List<Message> messages) throws Exception;
    }

    /**
     * 工具执行器函数式接口，用于抽象不同执行模式的工具调用行为。
     */
    @FunctionalInterface
    private interface ToolExecutor {
        void execute(List<Message> messages, List<ToolCall> toolCalls, String sessionKey, int iteration) throws Exception;
    }

    public ReActExecutor(LLMProvider provider, ToolRegistry tools, SessionManager sessions,
                         String model, String providerName, int maxIterations, int maxTokens) {
        this.provider = provider;
        this.tools = tools;
        this.sessions = sessions;
        this.model = model;
        this.providerName = providerName != null ? providerName : "unknown";
        this.maxIterations = maxIterations;
        this.maxTokens = maxTokens;
        this.toolInvocationService = new ToolInvocationService(tools);
    }

    /**
     * 本轮已产生的生成图（generate_image 产出，按产生顺序累积）。
     *
     * <p>提交阶段随工具结果一并收集；轮次结束时由 {@code MessageRouter.persistAndSummarize}
     * 通过 {@link #takeTurnGeneratedImages()} 取走并挂到最终 assistant 消息上持久化。</p>
     */
    private final List<com.zl.ai.gladosclaw.tools.GeneratedImage> turnGeneratedImages = new ArrayList<>();

    /**
     * 本轮已产生的生成视频（generate_video 产出，按产生顺序累积，需求 VGI-16）。
     */
    private final List<com.zl.ai.gladosclaw.tools.GeneratedVideo> turnGeneratedVideos = new ArrayList<>();

    /**
     * 本轮知识库来源的全局编号：<b>身份键</b>（{@code 知识库名 › documentId}，旧 footer
     * 退回 {@code 知识库名 › 标题}）→ 编号，插入保序。
     *
     * <p>按身份键编号（FR-R02）：同一文档的多个分段共用一个编号，同名不同文档各占一个编号。
     * 旧 footer 无身份时身份键等于展示 citation，编号与改造前一致。每轮开始清空，与
     * {@link #turnGeneratedImages} 的生命周期一致。</p>
     */
    private final java.util.LinkedHashMap<String, Integer> turnKnowledgeNumbers =
            new java.util.LinkedHashMap<>();

    /**
     * 身份键 → 展示 citation（与 {@link #turnKnowledgeNumbers} 同 key、同插入顺序）。
     *
     * <p>编号映射按身份键走，但对外暴露的 {@link #getTurnKnowledgeCitations()} 仍需返回
     * 人类可读的展示串（含相对路径），故单独保留一份；顺序即编号顺序。</p>
     */
    private final java.util.LinkedHashMap<String, String> turnKnowledgeDisplayCitations =
            new java.util.LinkedHashMap<>();

    /**
     * 本轮每个来源合并后的原文摘录（与 {@link #turnKnowledgeNumbers} 同 key）。
     * 用于引述兜底：只有正文明确引述摘录内容时才注入编号。
     */
    private final java.util.LinkedHashMap<String, StringBuilder> turnKnowledgeExcerpts =
            new java.util.LinkedHashMap<>();

    /** 单来源摘录合并上限，避免长文档无限累积。 */
    private static final int MAX_TURN_KNOWLEDGE_EXCERPT_CHARS = 8000;

    /**
     * 本轮是否放弃来源兜底：用户中断、Token 预算耗尽或最终内容走 recovery fallback 时，
     * 回答并非检索结果的自然产出，追加"命中来源"会错误宣称已引用（KB-05）。
     */
    private volatile boolean turnCitationFallbackSuppressed;

    /**
     * 本轮命中的知识库来源只读快照（KB-06）。Stop hook 替换回答后，MessageRouter 用它
     * 重新收口引用；被 KB-05 抑制时返回空列表，避免对中断/预算/降级消息补来源。
     */
    public List<String> getTurnKnowledgeCitations() {
        if (turnCitationFallbackSuppressed) {
            return List.of();
        }
        // 按编号顺序返回展示串（旧 footer 下即原来的 citation，行为不变）。
        return List.copyOf(turnKnowledgeDisplayCitations.values());
    }

    /**
     * 本轮命中的知识库来源（编号 + citation + 合并摘录），按编号顺序返回。
     *
     * <p>Stop hook 替换回答后 {@code MessageRouter} 用它重新收口引用；被 KB-05 抑制时
     * 返回空列表，避免对中断/预算/降级消息补来源。</p>
     */
    public List<KnowledgeCitationSupport.Source> getTurnKnowledgeSources() {
        if (turnCitationFallbackSuppressed) {
            return List.of();
        }
        return List.copyOf(turnKnowledgeSources());
    }

    /** 构建本轮来源快照（调用方自行决定是否受 KB-05 抑制）。 */
    private List<KnowledgeCitationSupport.Source> turnKnowledgeSources() {
        List<KnowledgeCitationSupport.Source> sources = new ArrayList<>(turnKnowledgeNumbers.size());
        for (Map.Entry<String, Integer> entry : turnKnowledgeNumbers.entrySet()) {
            String identityKey = entry.getKey();
            String citation = turnKnowledgeDisplayCitations.getOrDefault(identityKey, identityKey);
            StringBuilder excerpt = turnKnowledgeExcerpts.get(identityKey);
            sources.add(new KnowledgeCitationSupport.Source(
                    entry.getValue(), citation, excerpt == null ? "" : excerpt.toString(), identityKey));
        }
        return sources;
    }

    /**
     * 取走本轮累积的生成图（取走即清空，供最终 assistant 消息持久化）。
     */
    public List<com.zl.ai.gladosclaw.tools.GeneratedImage> takeTurnGeneratedImages() {
        if (turnGeneratedImages.isEmpty()) return List.of();
        List<com.zl.ai.gladosclaw.tools.GeneratedImage> images = new ArrayList<>(turnGeneratedImages);
        turnGeneratedImages.clear();
        return images;
    }

    /**
     * 取走本轮累积的生成视频（取走即清空，供最终 assistant 消息持久化）。
     */
    public List<com.zl.ai.gladosclaw.tools.GeneratedVideo> takeTurnGeneratedVideos() {
        if (turnGeneratedVideos.isEmpty()) return List.of();
        List<com.zl.ai.gladosclaw.tools.GeneratedVideo> videos = new ArrayList<>(turnGeneratedVideos);
        turnGeneratedVideos.clear();
        return videos;
    }

    /**
     * 设置用户在本轮触发器中点名的生图模型（请求级覆盖，不写配置；空 = 自动选型）。
     */
    public void setPreferredImageModel(String modelName) {
        this.toolInvocationService.setPreferredImageModel(modelName);
    }

    /** 提交阶段统一收集某次工具调用的生成图，并在流式模式下实时推送 IMAGE 事件。 */
    private void collectGeneratedImages(ToolCall toolCall) {
        List<com.zl.ai.gladosclaw.tools.GeneratedImage> images =
                toolInvocationService.takeGeneratedImages(toolCall.getId());
        if (images.isEmpty()) return;
        turnGeneratedImages.addAll(images);
        if (currentEnhancedCallback != null) {
            for (com.zl.ai.gladosclaw.tools.GeneratedImage image : images) {
                currentEnhancedCallback.onEvent(StreamEvent.imageGenerated(
                        image.imageReference(), image.model(), image.cost()));
            }
        }
    }

    /** 提交阶段统一收集某次工具调用的生成视频，并在流式模式下实时推送 VIDEO 事件。 */
    private void collectGeneratedVideos(ToolCall toolCall) {
        List<com.zl.ai.gladosclaw.tools.GeneratedVideo> videos =
                toolInvocationService.takeGeneratedVideos(toolCall.getId());
        if (videos.isEmpty()) return;
        turnGeneratedVideos.addAll(videos);
        if (currentEnhancedCallback != null) {
            for (com.zl.ai.gladosclaw.tools.GeneratedVideo video : videos) {
                currentEnhancedCallback.onEvent(StreamEvent.videoGenerated(
                        video.videoReference(), video.model(), video.cost(),
                        video.durationSeconds(), video.fps()));
            }
        }
    }

    /**
     * 设置 Hook 调度器，在工具执行前后触发 PreToolUse/PostToolUse 事件。
     *
     * @param hookDispatcher Hook 调度器实例，为 null 时退回 noop
     */
    public void setHookDispatcher(HookDispatcher hookDispatcher) {
        this.hookDispatcher = hookDispatcher == null ? HookDispatcher.noop() : hookDispatcher;
        this.toolInvocationService.setHookDispatcher(this.hookDispatcher);
    }

    public void setSecurityApprovalService(SecurityApprovalService service) {
        this.toolInvocationService.setSecurityApprovalService(service);
    }

    /**
     * 请求中断当前执行循环。
     * 设置中断标志位后，executeLoop 会在下一次迭代开始时检测到并提前退出。
     */
    public void abort() {
        this.aborted = true;
        ExecutionRun run = currentRun;
        if (run != null) {
            run.requestCancel();
            if (provider instanceof LLMProvider.Cancellable cancellable) {
                cancellable.cancel(run.getRunId());
            }
        } else {
            // The session registry can receive an abort between registration and
            // execute().  The fresh execution context token carries that signal
            // into the run created a few instructions later.
            AgentExecutionContext context = executionContext;
            if (context != null) context.cancellationToken().cancel();
        }
    }

    /**
     * 定向取消指定运行；新 API 不会误伤其他请求。
     */
    public boolean abort(String runId) {
        ExecutionRun run = activeRuns.get(runId);
        if (run == null) return false;
        run.requestCancel();
        if (provider instanceof LLMProvider.Cancellable cancellable) {
            cancellable.cancel(runId);
        }
        if (run == currentRun) aborted = true;
        return true;
    }

    private boolean isExecutionCancelled() {
        return aborted || (currentRun != null && currentRun.isCancelled());
    }

    private CancellationToken effectiveCancellationToken(CancellationToken supplied) {
        if (supplied != null) return supplied;
        AgentExecutionContext context = executionContext;
        return context == null ? null : context.cancellationToken();
    }

    /**
     * Propagate shared parent cancellation into this executor's active provider call.
     */
    private CancellationToken.Registration registerCancellation(CancellationToken token) {
        if (token == null) return () -> {
        };
        return token.onCancel(this::abort);
    }

    /**
     * 执行 LLM 迭代循环。
     * <p>
     * 处理流程：
     * 1. 调用 LLM 获取响应
     * 2. 如果没有工具调用请求，返回文本响应
     * 3. 如果有工具调用，执行工具并将结果追加到消息历史
     * 4. 重复上述流程直到达到最大迭代次数或获得最终响应
     *
     * @param messages   完整的对话历史
     * @param sessionKey 会话标识符
     * @return LLM 的最终回答内容
     * @throws Exception 调用 LLM 或执行工具时的异常
     */
    public String execute(List<Message> messages, String sessionKey) throws Exception {
        return execute(messages, sessionKey, null);
    }

    public String execute(List<Message> messages, String sessionKey,
                          CancellationToken cancellationToken) throws Exception {
        executionLock.lockInterruptibly();
        CancellationToken token = effectiveCancellationToken(cancellationToken);
        CancellationToken.Registration cancellationRegistration = () -> {
        };
        try {
            this.currentSessionKey = sessionKey;
            setTokenUsageSource(sessionKey);
            this.midTurnCompactionUsed = false;
            this.currentTurnToken = token;
            this.aborted = false;
            this.tokenBudgetExceeded = false;
            this.running = true;
            this.turnGeneratedImages.clear();
            this.turnGeneratedVideos.clear();
            this.turnKnowledgeNumbers.clear();
            this.turnKnowledgeDisplayCitations.clear();
            this.turnKnowledgeExcerpts.clear();
            this.turnCitationFallbackSuppressed = false;
            this.currentRun = new ExecutionRun(executionId, null, 0, 0,
                token, executionEventSink);
            activeRuns.put(currentRun.getRunId(), currentRun);
            cancellationRegistration = registerCancellation(token);
            String result = executeLoop(messages, sessionKey, null,
                msgs -> callLLM(msgs),
                (msgs, toolCalls, sk, iter) -> executeToolCalls(msgs, toolCalls, sk, iter)
            );
            if (currentRun.isCancelled()) currentRun.markAborted();
            else currentRun.complete();
            return result;
        } catch (Exception e) {
            if (currentRun != null) currentRun.fail();
            throw e;
        } finally {
            cancellationRegistration.close();
            this.running = false;
            if (currentRun != null) activeRuns.remove(currentRun.getRunId());
            this.currentRun = null;
            this.currentTurnToken = null;
            this.currentSessionKey = null;
            executionLock.unlock();
        }
    }

    /**
     * 执行 LLM 流式迭代循环。
     * <p>
     * 与普通迭代循环相同，但支持流式输出响应内容。
     * 适用于需要实时展示 LLM 响应的场景。
     *
     * @param messages   完整的对话历史
     * @param sessionKey 会话标识符
     * @param callback   流式内容回调函数
     * @return LLM 的最终回答内容
     * @throws Exception 调用 LLM 或执行工具时的异常
     */
    public String executeStream(List<Message> messages, String sessionKey,
                                LLMProvider.StreamCallback callback) throws Exception {
        return executeStream(messages, sessionKey, callback, null);
    }

    public String executeStream(List<Message> messages, String sessionKey,
                                LLMProvider.StreamCallback callback,
                                CancellationToken cancellationToken) throws Exception {
        executionLock.lockInterruptibly();
        CancellationToken token = effectiveCancellationToken(cancellationToken);
        CancellationToken.Registration cancellationRegistration = () -> {
        };
        try {
            this.currentSessionKey = sessionKey;
            setTokenUsageSource(sessionKey);
            this.midTurnCompactionUsed = false;
            this.currentTurnToken = token;
            this.aborted = false;
            this.tokenBudgetExceeded = false;
            this.running = true;
            this.turnGeneratedImages.clear();
            this.turnGeneratedVideos.clear();
            this.turnKnowledgeNumbers.clear();
            this.turnKnowledgeDisplayCitations.clear();
            this.turnKnowledgeExcerpts.clear();
            this.turnCitationFallbackSuppressed = false;
            this.currentEnhancedCallback = withActivityRecording(
                    LLMProvider.EnhancedStreamCallback.wrap(callback), sessionKey);
            if (this.currentEnhancedCallback != null) {
                ModelInfo info = getModelInfo();
                this.currentEnhancedCallback.onEvent(StreamEvent.modelInfo(
                        info.getProviderId(), info.getProviderDisplayName(),
                        info.getRequestedModel(), info.getEffectiveModelId(), info.getModelDisplayName(),
                        info.getModelSource(), info.getRoutingReason(), info.getIdentityConfidence(),
                        info.getUnderlyingDisclosure(), info.getGenerationAttemptId()));
            }
            this.currentRun = new ExecutionRun(executionId, null, 0, 0,
                token, executionEventSink);
            activeRuns.put(currentRun.getRunId(), currentRun);
            cancellationRegistration = registerCancellation(token);
            String result = executeLoop(messages, sessionKey, callback,
                msgs -> callLLMStream(msgs, callback),
                (msgs, toolCalls, sk, iter) -> executeToolCallsWithStream(msgs, toolCalls, sk, iter)
            );
            if (currentRun.isCancelled()) currentRun.markAborted();
            else currentRun.complete();
            return result;
        } catch (Exception e) {
            if (currentRun != null) currentRun.fail();
            throw e;
        } finally {
            cancellationRegistration.close();
            this.running = false;
            if (currentRun != null) activeRuns.remove(currentRun.getRunId());
            this.currentRun = null;
            this.currentEnhancedCallback = null;
            this.currentTurnToken = null;
            this.currentSessionKey = null;
            executionLock.unlock();
        }
    }

    /**
     * 统一的 LLM 迭代循环实现。
     * <p>
     * 通过函数式接口参数抽象不同执行模式的差异点，实现 execute() 和 executeStream() 的逻辑复用。
     *
     * @param messages       完整的对话历史
     * @param sessionKey     会话标识符
     * @param streamCallback 流式回调（可选，仅流式模式需要）
     * @param llmCaller      LLM 调用器
     * @param toolExecutor   工具执行器
     * @return LLM 的最终回答内容
     * @throws Exception 调用 LLM 或执行工具时的异常
     */
    private String executeLoop(List<Message> messages, String sessionKey,
                               LLMProvider.StreamCallback streamCallback,
                               LLMCaller llmCaller, ToolExecutor toolExecutor) throws Exception {
        int iteration = 0;
        String finalContent = null;
        int emptyRetries = 0;
        int totalAttempts = 0;
        int maxTotalAttempts = maxIterations + MAX_EMPTY_RESPONSE_RETRIES;
        int recoveryAttempts = 0;
        boolean inRecoveryMode = false;
        String baseUsageSource = tokenUsageSource;
        List<ToolCall> previousToolCalls = null;
        // KB-05：中断、预算耗尽、recovery fallback 都不是检索结果的自然产出，
        // 这些分支不追加"命中来源"，避免错误宣称回答已引用。
        boolean citationFallbackSuppressed = false;
        boolean checklistReminderSent = false;
        int checklistMessageStart = 0;
        int checklistToolStart = 0;
        int checklistEventStart = 0;
        if (sessions != null) {
            var session = sessions.getOrCreate(sessionKey);
            if (session != null) {
                checklistMessageStart = session.getMessages().size();
                checklistToolStart = session.getToolCallRecords().size();
                checklistEventStart = session.getExecutionEvents().size();
            }
        }

        while (iteration < maxIterations) {
            if (tokenBudgetExceeded) {
                finalContent = "⚠️ 团队 Token 预算已用尽，任务在下一轮模型请求前停止。";
                if (streamCallback != null) streamCallback.onChunk(finalContent);
                citationFallbackSuppressed = true;
                break;
            }
            // 检查中断标志
            if (aborted || (currentRun != null && currentRun.isCancelled())) {
                logger.info("LLM execution aborted by user", Map.of(
                    "iteration", iteration,
                    "sessionKey", sessionKey != null ? sessionKey : "unknown"
                ));
                String abortMessage = "⚠️ 任务已被用户中断。";
                if (streamCallback != null) {
                    streamCallback.onChunk(abortMessage);
                }
                finalContent = abortMessage;
                citationFallbackSuppressed = true;
                break;
            }
            totalAttempts++;
            if (totalAttempts > maxTotalAttempts) {
                logger.error("LLM exceeded max total attempts (iterations + empty retries)", Map.of(
                    "totalAttempts", totalAttempts,
                    "maxTotalAttempts", maxTotalAttempts,
                    "iterations", iteration,
                    "emptyRetries", emptyRetries,
                    "recoveryAttempts", recoveryAttempts
                ));
                finalContent = buildRecoveryFallbackMessage(recoveryAttempts);
                if (streamCallback != null) {
                    streamCallback.onChunk(finalContent);
                }
                citationFallbackSuppressed = true;
                break;
            }

            iteration++;
            logger.debug("LLM iteration", Map.of("iteration", iteration, "max", maxIterations));

            if (stageBudget != null && !stageBudget.tryStartModel()) {
                stageBudgetFailure = "MODEL_REQUEST_BUDGET_EXCEEDED";
                finalContent = "模型请求阶段预算已用尽，任务停止继续请求。";
                break;
            }

            // MidTurn 压缩：长工具循环可能在单轮内把窗口撑爆。这里只重建本轮请求上下文
            // （不改写 session 历史），失败也降级为预算裁剪，至少不把必然 400 的请求发给 Provider。
            if (midTurnCompactor != null && !midTurnCompactionUsed
                    && midTurnCompactor.needsCompaction(messages)) {
                MidTurnCompactor.Result compacted = midTurnCompactor.compactIfNeeded(
                        messages, currentTurnToken,
                        currentEnhancedCallback == null ? null : currentEnhancedCallback::onEvent);
                if (compacted != null && compacted.applied() && compacted.messages() != null) {
                    midTurnCompactionUsed = true;
                    messages.clear();
                    messages.addAll(compacted.messages());
                }
            }

            // 在每次 LLM 请求前添加固定间隔（第一次请求除外）
            if (iteration > 1) {
                waitForRequestInterval();
            }

            setActiveTokenUsageSource(usageSourceAfterTools(baseUsageSource, previousToolCalls));

            if (currentRun != null) currentRun.emit(
                com.zl.ai.gladosclaw.runtime.ExecutionEventType.MODEL_REQUESTED,
                Map.of("iteration", iteration, "model", model, "provider", providerName));
            LLMResponse response = callModelWithBudget(llmCaller, messages);
            if (currentRun != null) currentRun.emit(
                com.zl.ai.gladosclaw.runtime.ExecutionEventType.MODEL_RESPONDED,
                Map.of("iteration", iteration, "toolCalls",
                    response.getToolCalls() == null ? 0 : response.getToolCalls().size()));
            // A provider can complete after cancellation.  Its response must not
            // mutate history or advance the run to a successful terminal state.
            if (tokenBudgetExceeded) {
                finalContent = "⚠️ 团队 Token 预算已用尽，任务在下一轮模型请求前停止。";
                if (streamCallback != null) streamCallback.onChunk(finalContent);
                citationFallbackSuppressed = true;
                break;
            }
            if (aborted || (currentRun != null && currentRun.isCancelled())) {
                continue;
            }

            // 没有工具调用，返回最终响应
            if (!response.hasToolCalls()) {
                finalContent = response.getContent();
                if (!checklistReminderSent && capabilityPackService != null && !isEmptyContent(finalContent)) {
                    String reminder = capabilityPackService.checklistReminder(com.zl.ai.gladosclaw.capability.CapabilityPackScope.current(),
                            sessions.getOrCreate(sessionKey), checklistMessageStart, checklistToolStart, checklistEventStart);
                    if (!reminder.isBlank()) {
                        checklistReminderSent = true;
                        messages.add(Message.system(reminder + "\n请继续本轮，补齐可验证证据或如实说明不能完成的项目。"));
                        iteration--;
                        continue;
                    }
                }

                // 空响应保护与恢复机制
                if (isEmptyContent(finalContent)) {
                    if (emptyRetries < MAX_EMPTY_RESPONSE_RETRIES
                            && (stageBudget == null || stageBudget.tryRetry())) {
                        // 层次 1：智能重试
                        emptyRetries++;

                        // 计算梯次延长的延迟时间（第n次重试延迟n秒）
                        long delaySeconds = emptyRetries;
                        logger.warn("LLM returned empty response, will retry after delay",
                            Map.of(
                                "iteration", iteration,
                                "retry", emptyRetries,
                                "max_retries", MAX_EMPTY_RESPONSE_RETRIES,
                                "delay_seconds", delaySeconds
                            ));

                        // 执行延迟等待（可被中断）
                        waitForRetryDelay(delaySeconds);

                        // 注入恢复提示
                        injectRecoveryPrompt(messages, recoveryAttempts);
                        recoveryAttempts++;

                        // 空响应重试不计入工具迭代次数，但受 totalAttempts 保护
                        iteration--;
                        continue;

                    } else {
                        // 层次 3：优雅降级
                        logger.error("All recovery attempts failed, using graceful degradation", Map.of(
                            "sessionKey", sessionKey,
                            "total_retries", emptyRetries,
                            "recovery_attempts", recoveryAttempts
                        ));

                        // 保存会话状态供后续恢复
                        saveSessionForRecovery(sessionKey);

                        finalContent = buildRecoveryFallbackMessage(recoveryAttempts);
                        if (streamCallback != null) {
                            streamCallback.onChunk(finalContent);
                        }
                        citationFallbackSuppressed = true;
                    }
                } else {
                    // 成功响应，退出恢复模式
                    if (inRecoveryMode) {
                        logger.info("Recovery successful", Map.of(
                            "sessionKey", sessionKey,
                            "recovery_attempts_used", recoveryAttempts
                        ));
                        inRecoveryMode = false;
                    }
                }

                logger.info("LLM response without tool calls", Map.of(
                    "iteration", iteration,
                    "content_chars", finalContent != null ? finalContent.length() : 0
                ));

                break;
            }

            // 有工具调用，重置空响应重试计数和恢复状态
            emptyRetries = 0;
            inRecoveryMode = false;

            // 有工具调用，执行工具并继续迭代
            logToolCalls(response.getToolCalls(), iteration);
            previousToolCalls = response.getToolCalls();
            addAssistantMessage(messages, response, sessionKey);
            int resultsStart = messages.size();
            try {
                toolExecutor.execute(messages, response.getToolCalls(), sessionKey, iteration);
            } finally {
                // 结果写回途中抛错（存储失败、附件注入失败等）不能把历史留在
                // "有 tool_calls、无结果"的状态：那会让该会话之后每轮请求都被网关以
                // 400 "No tool output found for function call ..." 拒绝。
                ensureToolResultsPresent(messages, resultsStart, response.getToolCalls(), sessionKey);
            }

            if (aborted || (currentRun != null && currentRun.isCancelled())) {
                continue;
            }

            // Tool progress can be very chatty; coalesce snapshots while retaining the
            // synchronous durability boundary at user input and final assistant reply.
            sessions.saveDeferred(sessions.getOrCreate(sessionKey));
        }

        if (finalContent == null) {
            logger.warn("LLM iteration limit reached without final response", Map.of(
                "maxIterations", maxIterations,
                "totalAttempts", totalAttempts,
                "recoveryAttempts", recoveryAttempts
            ));
            finalContent = buildRecoveryFallbackMessage(recoveryAttempts);
            if (streamCallback != null) {
                streamCallback.onChunk(finalContent);
            }
            citationFallbackSuppressed = true;
        }

        turnCitationFallbackSuppressed = citationFallbackSuppressed;
        if (!citationFallbackSuppressed) {
            // §16 S-1：编号引用兜底（旧式文本标注转数字 + 引述注入 + 末尾编号列表）。
            // 这里直接内部构建来源，避免 public accessor 的 suppressed 判断造成漏追加；
            // 抑制语义由外层 if 统一决定。
            finalContent = KnowledgeCitationSupport.ensureCitations(
                    finalContent, turnKnowledgeSources(),
                    streamCallback == null ? null : streamCallback::onChunk);
        }

        return finalContent;
    }

    private LLMResponse callModelWithBudget(LLMCaller caller, List<Message> messages) throws Exception {
        long timeoutMs = stageBudget == null ? 0 : stageBudget.modelRequestTimeoutMs();
        if (timeoutMs <= 0) return caller.call(messages);
        Future<LLMResponse> future = MODEL_TIMEOUT_EXECUTOR.submit(() -> caller.call(messages));
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            logger.info("Model request cancellation requested", Map.of(
                    "cancel_origin", "budget_timeout", "timeout_ms", timeoutMs,
                    "thread_interrupted", Thread.currentThread().isInterrupted(),
                    "run_id", currentRun == null ? "" : currentRun.getRunId()));
            future.cancel(true);
            stageBudgetFailure = "MODEL_TIMEOUT";
            throw new java.util.concurrent.TimeoutException("model request exceeded " + timeoutMs + "ms");
        }
    }

    /**
     * 获取当前的增强流式回调（用于子代理和协同工具）。
     *
     * @return 当前的增强流式回调，如果不在流式模式则返回 null
     */
    public LLMProvider.EnhancedStreamCallback getEnhancedCallback() {
        return currentEnhancedCallback;
    }

    /**
     * 调用 LLM 进行对话。
     *
     * @param messages 对话消息历史
     * @return LLM 响应
     * @throws Exception 调用失败时抛出异常
     */
    private LLMResponse callLLM(List<Message> messages) throws Exception {
        List<ToolDefinition> toolDefs = capabilityToolDefinitions();
        Map<String, Object> options = buildLLMOptions();
        options.put("_usage_source", tokenUsageSource);
        options.put("_usage_origin", "ReActExecutor.callLLM");
        if (currentSessionKey != null && !currentSessionKey.isBlank()) options.put("prompt_cache_key", currentSessionKey);
        TeamConcurrencyManager.Permit teamPermit = acquireTeamSlot(messages);
        Semaphore providerPermit = providerCallLimiter;
        boolean acquired = false;
        activeTokenReservation = reserveTokenBudget(messages);
        if (activeTokenReservation != null && !activeTokenReservation.accepted()) {
            tokenBudgetExceeded = true;
            if (teamPermit != null) teamPermit.close();
            throw new IllegalStateException("TEAM_TOKEN_BUDGET_EXCEEDED");
        }
        try {
            if (providerPermit != null) {
                providerPermit.acquire();
                acquired = true;
            }
            LLMResponse response;
            try {
                emitContextEstimate(messages);
                response = provider.chat(messages, toolDefs, model, options);
            } catch (Exception failure) {
                response = tryRepairToolCalls(failure, messages, toolDefs, options, null);
                if (response == null) throw failure;
            }
            recordTokenUsage(response, messages);
            return response;
        } finally {
            releaseUnsettledReservation();
            if (acquired) providerPermit.release();
            if (teamPermit != null) teamPermit.close();
        }
    }

    /**
     * 调用 LLM 进行流式对话。
     *
     * @param messages 对话消息历史
     * @param callback 流式内容回调函数
     * @return LLM 响应
     * @throws Exception 调用失败时抛出异常
     */
    private LLMResponse callLLMStream(List<Message> messages,
                                      LLMProvider.StreamCallback callback) throws Exception {
        List<ToolDefinition> toolDefs = capabilityToolDefinitions();
        Map<String, Object> options = buildLLMOptions();
        options.put("_usage_source", tokenUsageSource);
        options.put("_usage_origin", "ReActExecutor.callLLMStream");
        if (currentSessionKey != null && !currentSessionKey.isBlank()) options.put("prompt_cache_key", currentSessionKey);
        currentThinkingContent.setLength(0);
        currentEmittedText.setLength(0);
        LLMProvider.StreamCallback wrappedCallback = new LLMProvider.EnhancedStreamCallback() {
            private boolean resetThinkingOnRecovery;
            private void beginRecoveredOutput() {
                if (resetThinkingOnRecovery) {
                    currentThinkingContent.setLength(0);
                    resetThinkingOnRecovery = false;
                }
            }
            @Override
            public void onEvent(StreamEvent event) {
                if (event.getType() == StreamEvent.EventType.STREAM_RETRY
                        && Boolean.TRUE.equals(event.getMeta("resetThinking"))) resetThinkingOnRecovery = true;
                if (currentEnhancedCallback != null) currentEnhancedCallback.onEvent(event);
            }
            @Override
            public void onChunk(String content) {
                // 需求 §7.4：累积已输出文本，流中断时据此保留部分结果（不重复推送）
                if (content != null && !content.isEmpty()) {
                    beginRecoveredOutput();
                    currentEmittedText.append(content);
                }
                callback.onChunk(content);
            }

            @Override
            public void onThinking(String thinking) {
                beginRecoveredOutput();
                currentThinkingContent.append(thinking);
                if (currentEnhancedCallback != null) {
                    currentEnhancedCallback.onEvent(StreamEvent.thinking(thinking));
                }
                callback.onThinking(thinking);
            }
        };
        TeamConcurrencyManager.Permit teamPermit = acquireTeamSlot(messages);
        Semaphore providerPermit = providerCallLimiter;
        boolean acquired = false;
        activeTokenReservation = reserveTokenBudget(messages);
        if (activeTokenReservation != null && !activeTokenReservation.accepted()) {
            tokenBudgetExceeded = true;
            if (teamPermit != null) teamPermit.close();
            throw new IllegalStateException("TEAM_TOKEN_BUDGET_EXCEEDED");
        }
        try {
            if (providerPermit != null) {
                providerPermit.acquire();
                acquired = true;
            }
            LLMResponse response;
            try {
                emitContextEstimate(messages);
                response = provider.chatStream(messages, toolDefs, model, options, wrappedCallback);
            } catch (Exception streamFailure) {
                // 解析器拒绝的整批调用尚未执行，可以重生成当前请求；此前工具结果原样保留。
                try {
                    LLMResponse repaired = tryRepairToolCalls(streamFailure, messages, toolDefs, options, wrappedCallback);
                    if (repaired != null) {
                        reportReasoningOutcome(repaired);
                        recordTokenUsage(repaired, messages);
                        return repaired;
                    }
                } catch (Exception repairFailure) {
                    streamFailure = repairFailure;
                }
                // 需求 §7.6：仅在显式开启且满足全部安全条件时尝试一次自动续写；
                // 否则保留部分结果并标记中断（§7.4/§7.8）。
                LLMResponse continued = tryAutoContinuation(streamFailure, messages, toolDefs, model,
                        options, wrappedCallback);
                if (continued != null) {
                    reportReasoningOutcome(continued);
                    recordTokenUsage(continued, messages);
                    return continued;
                }
                handleInterruptedStream(streamFailure);
                throw streamFailure;
            }
            reportReasoningOutcome(response);
            recordTokenUsage(response, messages);
            return response;
        } finally {
            releaseUnsettledReservation();
            if (acquired) providerPermit.release();
            if (teamPermit != null) teamPermit.close();
        }
    }

    /** 只恢复本地校验拒绝、尚未交给工具执行器的响应，不重放已执行的工具批次。 */
    private LLMResponse tryRepairToolCalls(Exception failure, List<Message> messages,
                                           List<ToolDefinition> toolDefs, Map<String, Object> options,
                                           LLMProvider.StreamCallback callback) throws Exception {
        LLMStreamException malformed = findStreamFailure(failure);
        if (malformed == null || malformed.kind() != LLMStreamException.Kind.INVALID_TOOL_CALLS
                || toolDefs == null || toolDefs.isEmpty()) return null;
        serialToolCalls = true;
        List<Message> repairMessages = new ArrayList<>(messages);
        repairMessages.add(Message.system("工具调用格式恢复：上一响应的工具调用格式不完整，该批调用尚未执行。"
                + "请继续原任务，仅重新生成尚未执行的工具调用，不要重复已有工具结果所对应的操作。"
                + "每次只调用一个工具；function.name 必须非空且与 tools 中的名称完全一致，"
                + "function.arguments 必须是完整 JSON 对象。不要仅回复计划或声称任务已完成。"));
        Map<String, Object> repairOptions = new HashMap<>(options);
        repairOptions.put("parallel_tool_calls", false);
        Exception lastFailure = failure;
        for (int attempt = 1; attempt <= MAX_TOOL_CALL_REPAIR_ATTEMPTS; attempt++) {
            if (isExecutionCancelled() || Thread.currentThread().isInterrupted()) {
                throw new LLMException("LLM request cancelled", "LLM_CANCELLED");
            }
            if (stageBudget != null && (!stageBudget.tryRetry() || !stageBudget.tryStartModel())) throw lastFailure;
            if (callback instanceof LLMProvider.EnhancedStreamCallback enhanced) {
                enhanced.onEvent(StreamEvent.streamRetry(attempt, MAX_TOOL_CALL_REPAIR_ATTEMPTS, 0,
                        "invalid_tool_calls", "INVALID_TOOL_CALLS"));
            }
            logger.warn("Regenerating unexecuted tool calls", Map.of(
                    "attempt", attempt, "model", model, "provider", providerName));
            if (isExecutionCancelled() || Thread.currentThread().isInterrupted()) {
                throw new LLMException("LLM request cancelled", "LLM_CANCELLED");
            }
            releaseUnsettledReservation();
            activeTokenReservation = reserveTokenBudget(repairMessages);
            if (activeTokenReservation != null && !activeTokenReservation.accepted()) {
                tokenBudgetExceeded = true;
                throw new IllegalStateException("TEAM_TOKEN_BUDGET_EXCEEDED");
            }
            boolean nonStreaming = callback == null || (attempt > 1 && !hasActiveThinking(repairOptions));
            try {
                StringBuilder thinking = new StringBuilder();
                // 修复尝试先缓冲，校验成功后才发布正文，避免重复输出或泄漏再次失败的片段。
                LLMProvider.StreamCallback buffered = new LLMProvider.StreamCallback() {
                    @Override public void onChunk(String content) { }
                    @Override public void onThinking(String content) {
                        if (content != null) thinking.append(content);
                    }
                };
                // 不强制关闭用户的思考参数。兼容网关允许时，第二次回退完整响应避开 SSE 分片。
                LLMResponse repaired = nonStreaming
                        ? provider.chat(repairMessages, toolDefs, model, repairOptions)
                        : provider.chatStream(repairMessages, toolDefs, model, repairOptions, buffered);
                if (repaired == null || !repaired.hasToolCalls()
                        || repaired.getToolCalls().stream().anyMatch(call -> call == null
                        || call.getName() == null || toolDefs.stream().noneMatch(def -> def.getFunction() != null
                        && call.getName().equals(def.getFunction().getName())))) {
                    throw new LLMException(
                            "Tool call repair did not return registered tool calls", malformed, "LLM_INVALID_TOOL_CALLS");
                }
                if (isExecutionCancelled() || Thread.currentThread().isInterrupted()) {
                    throw new LLMException("LLM request cancelled", "LLM_CANCELLED");
                }
                if (callback != null) {
                    String prefix = currentEmittedText.toString();
                    String content = repaired.getContent() == null ? "" : repaired.getContent();
                    String suffix = content.equals(prefix) ? "" : ContinuationDeduplicator.strip(prefix, content).content();
                    repaired.setContent(prefix + suffix);
                    if (!suffix.isEmpty()) callback.onChunk(suffix);
                    String thought = ContinuationDeduplicator.strip(currentThinkingContent.toString(), thinking.toString()).content();
                    if (!thought.isEmpty()) callback.onThinking(thought);
                }
                logger.info("Unexecuted tool calls recovered", Map.of("attempt", attempt, "model", model));
                return repaired;
            } catch (Exception repairFailure) {
                if (callback != null && nonStreaming && (LLMFailureMessages.hasErrorCode(repairFailure, "LLM_HTTP_400")
                        || LLMFailureMessages.hasErrorCode(repairFailure, "LLM_HTTP_404")
                        || LLMFailureMessages.hasErrorCode(repairFailure, "LLM_HTTP_405"))) {
                    // 完整响应模式被网关拒绝，仍属于本次格式恢复未成功，允许候选模型接手。
                    lastFailure = new LLMException("Non-streaming tool call repair unavailable", malformed, "LLM_INVALID_TOOL_CALLS");
                    lastFailure.addSuppressed(repairFailure);
                    continue;
                }
                lastFailure = repairFailure;
                LLMStreamException parsed = findStreamFailure(repairFailure);
                if (parsed == null || parsed.kind() != LLMStreamException.Kind.INVALID_TOOL_CALLS) throw repairFailure;
            }
        }
        throw lastFailure;
    }

    private static boolean hasActiveThinking(Map<String, Object> options) {
        if (Boolean.TRUE.equals(options.get("enable_thinking"))) return true;
        if (options.get("thinking") instanceof Map<?, ?> thinking
                && "enabled".equals(thinking.get("type"))) return true;
        Object effort = options.get("reasoning_effort");
        return effort != null && !"none".equals(String.valueOf(effort));
    }

    /**
     * 纯文本自动续写（需求 §7.6）。
     *
     * <p>只有全部条件满足才尝试：Provider 显式开启 continuation 模式、失败不是工具
     * 不确定、已输出纯文本、本轮没有工具调用、未超过续写次数。续写结果经边界去重后
     * 与已输出内容合并；续写失败则返回 null，由调用方走"部分中断"路径。</p>
     *
     * @return 合并后的完整响应；不可续写或续写失败时返回 null
     */
    private LLMResponse tryAutoContinuation(Exception streamFailure, List<Message> messages,
                                            List<ToolDefinition> toolDefs, String model,
                                            Map<String, Object> options,
                                            LLMProvider.StreamCallback wrappedCallback) {
        if (!(provider instanceof com.zl.ai.gladosclaw.providers.HTTPProvider httpProvider)
                || !httpProvider.textContinuationEnabled()) {
            return null;
        }
        // 需求 §9.2 方案 A：HTTPProvider 会把 LLMStreamException 包装成 LLMException，
        // 必须沿 cause 链解包，否则工具调用中断会被误判为普通文本中断。
        LLMStreamException stream = findStreamFailure(streamFailure);
        if (stream != null && stream.toolCallStarted()) {
            return null;   // 工具调用不确定：绝不自动续写（需求 §7.8）
        }
        // 需求 §9.2 方案 B：自动续写只允许"纯文本、无思考、无工具定义"的场景
        if (currentThinkingContent.length() > 0) {
            return null;   // 已输出思考内容：不自动续写
        }
        if (toolDefs != null && !toolDefs.isEmpty()) {
            return null;   // 本轮带工具定义：不自动续写
        }
        if (currentEmittedText.length() == 0) {
            return null;   // 没有部分内容可续
        }
        if (autoContinuationAttempts >= httpProvider.continuationMaxAttempts()) {
            return null;
        }
        autoContinuationAttempts++;
        String partial = currentEmittedText.toString();
        // 续写上下文：把已生成的部分回复作为 assistant 消息，再追加续写指令
        List<Message> continuationMessages = new ArrayList<>(messages);
        continuationMessages.add(Message.assistant(partial));
        continuationMessages.add(Message.user(AgentRuntime.CONTINUATION_INSTRUCTION));
        int emittedBefore = currentEmittedText.length();
        // 需求 §9.4 方案 B：续写输出先在服务端缓存，去重后再把增量一次性推给前端，
        // 绝不让未经去重的续写 delta 实时展示——否则重复前缀会先出现在用户界面、
        // 合并阶段才被删掉，造成“明显重复前文”的观感。
        StringBuilder continuationBuffer = new StringBuilder();
        LLMProvider.StreamCallback bufferingCallback = new LLMProvider.StreamCallback() {
            @Override
            public void onChunk(String content) {
                if (content != null && !content.isEmpty()) {
                    continuationBuffer.append(content);
                }
            }
        };
        try {
            LLMResponse continued = provider.chatStream(continuationMessages, toolDefs, model, options,
                    bufferingCallback);
            String continuationText = continuationBuffer.length() > 0
                    ? continuationBuffer.toString()
                    : (continued == null || continued.getContent() == null
                        ? "" : continued.getContent());
            // 需求 §7.7：有限边界去重，找不到可靠重叠时不强行删除内容
            ContinuationDeduplicator.Result deduped = ContinuationDeduplicator.strip(partial, continuationText);
            String merged = partial + deduped.content();
            // 去重后的增量一次性推给前端：前端永远看不到重复续写前缀（需求 §9.4 方案 B）
            if (!deduped.content().isEmpty()) {
                wrappedCallback.onChunk(deduped.content());
            }
            logger.info("Stream auto continuation applied", Map.of(
                    "attempt", autoContinuationAttempts,
                    "dedup_applied", deduped.dedupApplied(),
                    "stripped_chars", deduped.strippedChars(),
                    "emitted_before", emittedBefore));
            LLMResponse result = new LLMResponse(merged);
            result.setUsage(continued == null ? null : continued.getUsage());
            result.setToolCalls(continued == null ? null : continued.getToolCalls());
            currentEmittedText.setLength(0);
            currentEmittedText.append(merged);
            return result;
        } catch (Exception continuationFailure) {
            logger.warn("Stream auto continuation failed", Map.of(
                    "attempt", autoContinuationAttempts,
                    "error", continuationFailure.getMessage() == null
                            ? continuationFailure.getClass().getSimpleName()
                            : continuationFailure.getMessage()));
            return null;
        }
    }

    /**
     * 流式中断后的部分结果处理（需求 §7.4/§7.8/§10.5）。
     *
     * <p>失败时持久化带稳定 ID 的 assistant 消息，未生成正文则保留失败占位，
     * 刷新后仍可重试本轮；已有正文提供"继续生成"入口。工具调用已开始的场景标记为
     * {@code tool_ambiguous}，前端必须禁用继续按钮（需求 §7.8/§11.4）。</p>
     */
    /**
     * 沿 cause 链解包 {@link LLMStreamException}（需求 §9.2 方案 A）。
     *
     * <p>{@code HTTPProvider} 会把流失败包装成 {@link LLMException}，Agent 层必须穿透包装
     * 才能读取 {@code toolCallStarted}/{@code kind}/{@code progress}；带深度上限防止循环引用。</p>
     */
    private static LLMStreamException findStreamFailure(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 16; depth++) {
            if (current instanceof LLMStreamException stream) return stream;
            current = current.getCause();
        }
        return null;
    }

    private void handleInterruptedStream(Exception streamFailure) {
        // 需求 §9.2 方案 A：沿 cause 链解包 LLMStreamException，工具中断正确落 tool_ambiguous
        LLMStreamException stream = findStreamFailure(streamFailure);
        boolean toolAmbiguous = stream != null && stream.toolCallStarted()
                && stream.kind() != LLMStreamException.Kind.INVALID_TOOL_CALLS;
        if (currentSessionKey != null) {
            var evidence = sessions.getOrCreate(currentSessionKey);
            var history = evidence.getMessages();
            int lastUser = -1;
            for (int i = 0; i < history.size(); i++) if ("user".equals(history.get(i).getRole())) lastUser = i;
            final int userIndex = lastUser;
            var pending = new java.util.HashSet<String>();
            for (var event : evidence.getExecutionEvents()) {
                if (event.getMessageIndex() < userIndex
                        || !("tool".equals(event.getKind()) || "skill".equals(event.getKind()))) continue;
                String id = event.getActivityId();
                if (id == null || id.isBlank()) {
                    toolAmbiguous = true;
                } else if ("start".equals(event.getPhase())) {
                    pending.add(id);
                } else if ("end".equals(event.getPhase())) {
                    pending.remove(id);
                    String status = event.getStatus() == null ? "" : event.getStatus().toUpperCase(java.util.Locale.ROOT);
                    String result = event.getResultSummary() == null ? "" : event.getResultSummary();
                    if (status.contains("CANCEL") || status.contains("TIMEOUT") || status.contains("UNKNOWN")
                            || result.contains("命令超时") || result.contains("命令已取消")) toolAmbiguous = true;
                } else {
                    toolAmbiguous = true;
                }
            }
            toolAmbiguous |= !pending.isEmpty();
        }
        String reason = stream != null
                ? stream.kind().name() : streamFailure.getClass().getSimpleName();
        long emittedLength = currentEmittedText.length();
        String sessionKey = currentSessionKey;
        String partialContent = currentEmittedText.toString();
        String contentHash = contentHash(partialContent);
        String partialMessageId = null;
        if (sessionKey != null && !partialPersisted) {
            partialPersisted = true;
            try {
                Message partial = new Message("assistant", partialContent);
                partial.setStreamStatus(toolAmbiguous ? Message.STREAM_STATUS_TOOL_AMBIGUOUS
                        : emittedLength > 0 ? Message.STREAM_STATUS_PARTIAL_INTERRUPTED : "failed");
                partial.setStreamInterruptReason(reason);
                partial.setStreamContentHash(contentHash);
                partial.setContinuationAttempt(0);
                if (currentThinkingContent.length() > 0) {
                    partial.setThinkingContent(currentThinkingContent.toString());
                }
                if (retryMessageId != null) {
                    // 重试失败时保留原回复，不丢失用户已经看到的正文。
                    Message previous = sessions.getOrCreate(sessionKey).getMessages().stream()
                            .filter(m -> retryMessageId.equals(m.getMessageId())).findFirst().orElse(retryBackup);
                    if (previous == null) throw new IllegalStateException("原回复不存在");
                    if (toolAmbiguous) previous.setStreamStatus(Message.STREAM_STATUS_TOOL_AMBIGUOUS);
                    var session = sessions.getOrCreate(sessionKey);
                    if (retryBackup != null) session.addFullMessage(previous);
                    else {
                        // 续写失败仍保留这次已到达的新增正文，下一次从合并后的结尾继续。
                        previous.setContent((previous.getContent() == null ? "" : previous.getContent()) + partialContent);
                        previous.setStreamStatus(toolAmbiguous ? Message.STREAM_STATUS_TOOL_AMBIGUOUS
                                : Message.STREAM_STATUS_PARTIAL_INTERRUPTED);
                        previous.setStreamInterruptReason(reason);
                        previous.setStreamContentHash(contentHash(previous.getContent()));
                        if (currentThinkingContent.length() > 0) previous.setThinkingContent(
                                (previous.getThinkingContent() == null ? "" : previous.getThinkingContent()) + currentThinkingContent);
                        session.replaceMessage(retryMessageId, previous);
                    }
                    partial = previous;
                    contentHash = contentHash(previous.getContent() == null ? "" : previous.getContent());
                } else sessions.addFullMessage(sessionKey, partial);
                sessions.save(sessions.getOrCreate(sessionKey));
                // 事件必须带持久化后的消息 ID：前端的"继续生成"要把它回传，
                // 否则只能回查历史补齐（多一次请求，且历史尚未落盘时会失败）。
                partialMessageId = partial.getMessageId();
            } catch (RuntimeException persistFailure) {
                logger.warn("Failed to persist partial stream result", Map.of(
                        "session", sessionKey,
                        "error", persistFailure.getMessage() == null
                                ? persistFailure.getClass().getSimpleName() : persistFailure.getMessage()));
            }
        }
        if (currentEnhancedCallback != null) {
            currentEnhancedCallback.onEvent(StreamEvent.streamInterrupted(
                    emittedLength > 0 && !toolAmbiguous, toolAmbiguous, reason, partialMessageId, contentHash, emittedLength));
        }
        logger.warn("LLM stream interrupted with partial output preserved", Map.of(
                "session", sessionKey == null ? "" : sessionKey,
                "reason", reason,
                "tool_ambiguous", toolAmbiguous,
                "emitted_text_length", emittedLength));
    }

    /** 当前执行的可信 actor（归属登记用）；未注入执行上下文时回退到默认身份。 */
    public String getActorId() {
        AgentExecutionContext context = executionContext;
        return context == null ? "local:default" : context.actorId();
    }

    /** 部分内容哈希：只用于校验部分消息未被覆盖，不含正文（需求 §12.2）。 */
    static String contentHash(String content) {
        if (content == null || content.isEmpty()) return "";
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(content.hashCode());
        }
    }

    /**
     * 获取当前 provider:model 组合的 API 调用槽位。
     * 同 provider+model 串行，不同组合可并行。
     *
     * @return 获取到的信号量，调用完成后需 release()；null 表示跳过并发控制
     */
    private TeamConcurrencyManager.Permit acquireTeamSlot(List<Message> messages) throws InterruptedException {
        TeamConcurrencyManager manager = TeamConcurrencyManager.active();
        if (manager == null) return null;
        TeamConcurrencyManager.Permit permit = manager.acquire(providerName, model);
        if (permit != null && permit.wasQueued()) {
            String reason = permit.getQueueReason() != null ? permit.getQueueReason() : "并发数";
            String queueNotice = "当前模型设置了" + reason + "限制本次请求已进入队列等待： 限制释放后会继续处理。";

            // 先移除已有的所有 system 消息，统一添加一条带排队提示的 system 消息
            // 这样避免多个 system 消息分散导致API报错 “System message must be at the beginning”
            List<Message> filtered = new ArrayList<>();
            for (Message msg : messages) {
                if (!"system".equals(msg.getRole())) {
                    filtered.add(msg);
                }
            }
            messages.clear();
            messages.add(new Message("system", queueNotice));
            messages.addAll(filtered);
        }
        return permit;
    }

    /**
     * 把本轮的思考结果（requested / effective / status）回报给前端。
     *
     * <p>Provider 侧发生参数剔除或兼容重试时以 degraded 覆盖状态：无参数成功
     * 不得被标成"指定档位成功"。</p>
     */
    private void reportReasoningOutcome(LLMResponse response) {
        ReasoningOutcome outcome = reasoningOutcome;
        if (outcome == null) return;
        String providerStatus = response == null ? null : response.getReasoningStatus();
        ReasoningOutcome reported = providerStatus == null || providerStatus.isBlank()
                ? outcome
                : new ReasoningOutcome(outcome.enabled(), outcome.requestedLevel(), "",
                        outcome.protocol(), providerStatus, outcome.model(), outcome.providerName(), outcome.source());
        this.reasoningOutcome = reported;
        if (currentEnhancedCallback != null) {
            currentEnhancedCallback.onEvent(StreamEvent.reasoningInfo(reported.enabled(),
                    reported.requestedLevel(), reported.effectiveLevel(), reported.protocol(),
                    reported.status(), reported.model(), reported.providerName(), reported.source()));
        }
    }

    /**
     * 将本次 LLM 调用的 token 消耗记录到 TokenUsageStore。
     * 仅在 tokenUsageStore 已注入且响应包含 usage 信息时执行。
     *
     * @param response LLM 响应
     */
    private void recordTokenUsage(LLMResponse response, List<Message> messages) {
        LLMResponse.UsageInfo usage = response == null ? null : response.getUsage();
        long total = usage == null
                ? (activeTokenReservation == null ? 0 : activeTokenReservation.estimatedTokens())
                : (usage.getTotalTokens() > 0 ? usage.getTotalTokens()
                : (long) usage.getPromptTokens() + usage.getCompletionTokens());
        if (activeTokenReservation != null && tokenBudgetController != null) {
            if (!tokenBudgetController.settle(activeTokenReservation, total, usage != null)) {
                tokenBudgetExceeded = true;
                aborted = true;
            }
            activeTokenReservation = null;
        } else if (total > 0 && tokenBudgetController != null && !tokenBudgetController.tryConsume(total)) {
            tokenBudgetExceeded = true;
            aborted = true;
        }
        if (usage == null) return;
        this.lastUsage = usage;
        // 构成必须在发事件前算好：实时流与持久化读的是同一份快照，避免两处对不上。
        recordContextSegments(usage.getPromptTokens(), messages);
        if (stageBudget != null) {
            if (!stageBudget.recordModelTokens(total)) {
                stageBudgetFailure = "MODEL_TOKEN_BUDGET_EXCEEDED";
                tokenBudgetExceeded = true;
            }
        }
        if (tokenBudgetController != null) {
            if (tokenBudgetExceeded) {
                tokenBudgetExceeded = true;
                aborted = true;
                logger.warn("LLM request exceeded the shared token budget", Map.of(
                        "provider", providerName, "model", model, "tokens", total));
            }
        }

        // 持久化到 TokenUsageStore
        if (tokenUsageStore != null && !(provider instanceof com.zl.ai.gladosclaw.providers.HTTPProvider)) {
            String protocol = provider instanceof com.zl.ai.gladosclaw.providers.HTTPProvider http
                    ? http.getChatProtocol().name() : "unknown";
            tokenUsageStore.record(providerName, model, protocol, usage, tokenUsageSource, "ReActExecutor.recordTokenUsage");
        }

        // 通过增强回调发送 Token 消耗事件到前端。
        // 事件字段始终表达"单次请求"语义：requestPromptTokens 明确标记最近一次请求的上下文输入，
        // contextSource 明确标记为 Provider 实际返回，绝不把累计值当单请求上下文展示。
        if (currentEnhancedCallback != null) {
            int ctxWindow = modelContextWindow != null ? modelContextWindow : AgentConstants.DEFAULT_CONTEXT_WINDOW;
            currentEnhancedCallback.onEvent(StreamEvent.tokenUsage(
                usage.getPromptTokens(), usage.getCompletionTokens(), usage.getTotalTokens(),
                usage.getPromptTokens(), ctxWindow, Message.TokenUsage.SOURCE_PROVIDER_ACTUAL,
                contextWindowSource, usage.getCachedTokens(),
                lastContextSegments, lastContextSegmentsSource));
        }
    }

    /**
     * 生成"本次请求"的上下文构成。
     *
     * <p>工具 schema 只在执行器里可用（受能力包过滤影响），因此分段基础值由 ContextBuilder 给出、
     * 工具与 MCP 的 schema 在这里补上，最后按 Provider 实测输入量归一化。没有注入构成时保持为空，
     * 前端据此显示"该消息未记录构成明细"，绝不用当前上下文反推历史。</p>
     */
    private void recordContextSegments(int actualPromptTokens, List<Message> messages) {
        ContextComposition full = fullComposition(messages);
        if (full == null) {
            lastContextSegments = List.of();
            lastContextSegmentsSource = null;
            return;
        }
        List<Message.TokenUsage.ContextSegment> segments = full.normalize(actualPromptTokens);
        lastContextSegments = segments;
        lastContextSegmentsSource = segments.isEmpty() ? null
                : actualPromptTokens > 0 ? ContextComposition.SOURCE_NORMALIZED
                : ContextComposition.SOURCE_ESTIMATED;
    }

    /**
     * 合成本次请求的完整构成：构建期分段 + 工具 schema + 当前真正发出去的消息。
     *
     * <p>ReAct 每轮都会把 assistant/tool 消息追加进请求，构建期算好的对话段会偏小；
     * 这里按"本次真正发出去的消息"重算，否则工具输出会被等比摊到系统提示词头上。
     * 实测归一化与请求前预估共用这一份，两个时刻的比例才可比。</p>
     *
     * @return 没有注入构成（或全为 0）时返回 null，调用方据此保持"无构成"状态
     */
    private ContextComposition fullComposition(List<Message> messages) {
        ContextComposition base = contextComposition;
        if (base == null || base.isEmpty()) return null;
        int[] schema = toolSchemaTokenEstimate();
        ContextComposition full = new ContextComposition().merge(base)
                .add(ContextComposition.TOOLS, schema[0])
                .add(ContextComposition.MCP, schema[1]);
        if (messages != null && !messages.isEmpty()) {
            full.replace(ContextComposition.MESSAGES, ContextComposition.estimateMessages(messages, null));
        }
        return full;
    }

    /**
     * 请求发出前推一份构成预估。
     *
     * <p>Provider 的 usage 只在响应里返回，首个请求从发出到返回的这段时间面板没有任何数字，
     * 流式过程中的"上下文"就只能是猜的。这里在调用 Provider 之前按同一套口径先算一份纯估算
     * （{@code contextSource=estimated}），实测到达后由 TOKEN_USAGE 整体覆盖。</p>
     *
     * <p>只用于展示：不写 TokenUsageStore、不占预算、不更新 {@code lastContextSegments}
     * ——持久化只认实测那一份。</p>
     */
    private void emitContextEstimate(List<Message> messages) {
        if (currentEnhancedCallback == null) return;
        ContextComposition full = fullComposition(messages);
        if (full == null) return;
        List<Message.TokenUsage.ContextSegment> segments = full.normalize(0);
        if (segments.isEmpty()) return;
        int ctxWindow = modelContextWindow != null ? modelContextWindow : AgentConstants.DEFAULT_CONTEXT_WINDOW;
        currentEnhancedCallback.onEvent(StreamEvent.contextEstimate(
                full.rawTotal(), ctxWindow, contextWindowSource, segments));
    }

    /** 工具 schema 的原始估算：返回 {内置/子智能体, MCP 与插件}，一轮内只序列化一次。 */
    private int[] toolSchemaTokenEstimate() {
        int[] cached = toolSchemaTokens;
        if (cached != null) return cached;
        int builtin = 0;
        int mcp = 0;
        try {
            for (ToolDefinition definition : capabilityToolDefinitions()) {
                if (definition.getFunction() == null) continue;
                int tokens = StringUtils.estimateTokens(EVENT_JSON.writeValueAsString(definition));
                if (isMcpToolName(definition.getFunction().getName())) mcp += tokens;
                else builtin += tokens;
            }
        } catch (Exception failure) {
            // 估算失败不能影响主流程：退化为"只有文本段"，面板仍可展示。
            logger.debug("Tool schema token estimate skipped", Map.of("reason", String.valueOf(failure.getMessage())));
        }
        int[] result = {builtin, mcp};
        toolSchemaTokens = result;
        return result;
    }

    private boolean isMcpToolName(String name) {
        if (name == null || name.isBlank()) return false;
        if (name.startsWith("mcp_")) return true;
        ToolRegistry registry = this.tools;
        String owner = registry == null ? null : registry.ownerOf(name);
        return owner != null && !ToolRegistry.CORE_OWNER.equals(owner);
    }

    private TokenBudgetController.TokenReservation reserveTokenBudget(List<Message> messages) {
        if (tokenBudgetController == null) return null;
        long promptEstimate = messages == null ? 0 : messages.stream()
                .mapToLong(message -> message == null || message.getContent() == null
                        ? 0 : message.getContent().length() / 4L)
                .sum();
        return tokenBudgetController.reserve(Math.max(1, promptEstimate + Math.max(1, maxTokens)));
    }

    private void releaseUnsettledReservation() {
        TokenBudgetController.TokenReservation reservation = activeTokenReservation;
        if (reservation != null && tokenBudgetController != null) {
            tokenBudgetController.release(reservation);
            activeTokenReservation = null;
        }
    }

    /**
     * 构建 LLM 调用选项。
     * <p>
     * max_tokens 使用当前模型的独立配置值；旧模型未配置时由 ProviderManager
     * 注入 AgentConfig 的兼容默认值。
     * modelContextWindow 仅用于上下文截断和记忆预算计算，不直接传递给 LLM API。
     *
     * @return 包含 max_tokens 和 temperature 的选项映射
     */
    private List<ToolDefinition> capabilityToolDefinitions() {
        List<ToolDefinition> all = tools.getDefinitions();
        if (all.isEmpty()) return all;
        Set<String> hidden = com.zl.ai.gladosclaw.capability.CapabilityPackScope.current().packs().stream()
                .flatMap(entry -> com.zl.ai.gladosclaw.capability.PackMcpDeclaration.read(entry.pack()).stream()
                        .filter(server -> !Boolean.TRUE.equals(entry.mcpConsents().get(server.getName())))
                        .map(server -> server.getName()))
                .flatMap(server -> all.stream().map(definition -> definition.getFunction().getName())
                        .filter(name -> name.startsWith("mcp_" + server + "_")))
                .collect(java.util.stream.Collectors.toSet());
        if (hidden.isEmpty()) return all;
        return all.stream().filter(definition -> !hidden.contains(definition.getFunction().getName())).toList();
    }

    private Map<String, Object> buildLLMOptions() {
        Map<String, Object> options = new HashMap<>();
        if (tools != null && !tools.getDefinitions().isEmpty()
                && (serialToolCalls || (model != null && model.toLowerCase(java.util.Locale.ROOT).contains("qwen")))) {
            options.put("parallel_tool_calls", false);
        }
        if (currentRun != null) {
            options.put("execution_run_id", currentRun.getRunId());
        }

        // 使用当前执行上下文注入的模型级 maxTokens 作为 max_tokens 参数
        // 注意：maxContextWindow 是总上下文窗口（输入+输出），不应直接用作 max_tokens
        options.put("max_tokens", maxTokens);
        options.put("temperature", temperature);
        // FR-TM-R03：请求级 API key 覆盖（每人 Provider 账号）
        if (apiKeyOverride != null && !apiKeyOverride.isBlank()) {
            options.put("api_key_override", apiKeyOverride);
        }

        ReasoningSelection requestOverride = requestReasoningOverride;
        boolean explicitlyDisabled = requestOverride != null && !requestOverride.enabled();
        boolean effectiveThinkingEnabled = requestOverride == null
                ? thinkingEnabled : requestOverride.enabled();
        // 请求覆盖存在时，用户选择的档位就是本轮的"请求档位"，不再回落到配置档位：
        // 否则只带 thinkingEnabled=true 的请求会被记成"使用了配置档位"，而实际发的是它。
        String requestedLevel = requestOverride != null
                ? requestOverride.level()
                : reasoningLevel;
        ReasoningProtocol protocol = reasoningProtocol == null ? ReasoningProtocol.NONE : reasoningProtocol;
        String effectiveLevel = requestedLevel;
        String status;
        if (effectiveThinkingEnabled) {
            switch (protocol) {
                case REASONING_EFFORT -> {
                    // 档位必须落在本模型声明的集合内；不在集合内的请求档位会回退到配置/首个支持档位。
                    List<String> supported = reasoningLevels;
                    effectiveLevel = supported == null || supported.isEmpty()
                            ? ReasoningLevels.normalize(requestedLevel)
                            : ReasoningLevels.choose(supported, requestedLevel, reasoningLevel);
                    if (!effectiveLevel.isBlank()) options.put("reasoning_effort", effectiveLevel);
                    status = effectiveLevel.isBlank()
                            ? ReasoningOutcome.STATUS_NOT_REQUESTED
                            : (effectiveLevel.equals(ReasoningLevels.normalize(requestedLevel))
                                    ? ReasoningOutcome.STATUS_APPLIED : ReasoningOutcome.STATUS_DEGRADED);
                }
                case ENABLE_THINKING -> {
                    options.put("enable_thinking", true);
                    effectiveLevel = "";
                    status = ReasoningOutcome.STATUS_APPLIED;
                }
                case THINKING_OBJECT -> {
                    options.put("thinking", Map.of("type", "enabled"));
                    effectiveLevel = "";
                    status = ReasoningOutcome.STATUS_APPLIED;
                }
                default -> {
                    logger.warn("Thinking is enabled but no reasoning protocol is configured",
                            Map.of("model", model, "provider", providerName));
                    status = ReasoningOutcome.STATUS_UNSUPPORTED;
                    effectiveLevel = "";
                }
            }
        } else if (explicitlyDisabled) {
            // 用户明确要求关闭：只有路由声明了关闭值才发送厂商认可的禁用值，
            // 否则省略参数并如实回报 cannot_disable（不得伪造"关闭成功"）。
            String disableValue = reasoningDisableValue;
            if (protocol != ReasoningProtocol.NONE && disableValue != null && !disableValue.isBlank()) {
                switch (protocol) {
                    case REASONING_EFFORT -> options.put("reasoning_effort", disableValue);
                    case ENABLE_THINKING -> options.put("enable_thinking", Boolean.FALSE);
                    case THINKING_OBJECT -> options.put("thinking", Map.of("type", disableValue));
                    default -> { }
                }
                effectiveLevel = "";
                status = ReasoningOutcome.STATUS_DISABLED;
            } else {
                effectiveLevel = "";
                status = ReasoningOutcome.STATUS_CANNOT_DISABLE;
            }
        } else {
            // 未表达关闭意图（全局默认关闭）：维持省略参数，不猜测厂商禁用值。
            // 但请求覆盖明确表达了"开启且不带档位"时，该请求确实发了思考参数，
            // 只是没带档位——不能记成"未请求"，否则页面会把一次真实生效的思考
            // 显示为"本轮未发送思考参数"。
            effectiveLevel = "";
            status = requestOverride != null && protocol != ReasoningProtocol.NONE
                    ? ReasoningOutcome.STATUS_APPLIED
                    : ReasoningOutcome.STATUS_NOT_REQUESTED;
        }
        this.reasoningOutcome = new ReasoningOutcome(effectiveThinkingEnabled, requestedLevel, effectiveLevel,
                protocol.wireValue(), status, model, providerName, reasoningPreferenceSource);

        return options;
    }

    /**
     * 本轮思考参数的如实回报。
     *
     * @param requestedLevel 用户请求的档位（可能为空）
     * @param effectiveLevel 实际发出的档位（可能为空）
     * @param protocol       使用的请求协议
     * @param status         applied / degraded / disabled / cannot_disable / not_requested / unsupported
     */
    public record ReasoningOutcome(boolean enabled, String requestedLevel, String effectiveLevel,
                                   String protocol, String status, String model, String providerName, String source) {
        public ReasoningOutcome {
            source = source == null ? "" : source;
        }
        public static final String STATUS_APPLIED = "applied";
        public static final String STATUS_DEGRADED = "degraded";
        public static final String STATUS_DISABLED = "disabled";
        public static final String STATUS_CANNOT_DISABLE = "cannot_disable";
        public static final String STATUS_NOT_REQUESTED = "not_requested";
        public static final String STATUS_UNSUPPORTED = "unsupported";
    }

    /**
     * 记录工具调用信息。
     *
     * @param toolCalls 工具调用列表
     * @param iteration 当前迭代次数
     */
    private void logToolCalls(List<ToolCall> toolCalls, int iteration) {
        List<String> toolNames = toolCalls.stream()
            .map(ToolCall::getName)
            .toList();

        logger.info("LLM requested tool calls", Map.of(
            "tools", toolNames,
            "count", toolNames.size(),
            "iteration", iteration
        ));
    }

    /**
     * 添加助手消息到对话历史。
     * <p>
     * 将 LLM 的响应（包括工具调用信息）添加到消息列表和会话存储中。
     *
     * @param messages   对话消息列表
     * @param response   LLM 响应
     * @param sessionKey 会话标识符
     */
    private void addAssistantMessage(List<Message> messages, LLMResponse response, String sessionKey) {
        Message assistantMsg = Message.assistant(response.getContent());
        assistantMsg.setModelInfo(getModelInfo());

        // 复制工具调用信息（getToolCalls() 可能为 null）
        List<ToolCall> rawToolCalls = response.getToolCalls();
        List<ToolCall> processedToolCalls = (rawToolCalls != null ? rawToolCalls.stream() : java.util.stream.Stream.<ToolCall>empty())
            .map(tc -> {
                ToolCall processed = new ToolCall(tc.getId(), tc.getName(), tc.getArguments());
                processed.setType(tc.getType());
                if (!java.util.Objects.equals(tc.getId(), tc.getCallId())) processed.setCallId(tc.getCallId());
                return processed;
            })
            .toList();

        assistantMsg.setToolCalls(processedToolCalls);

        // 存储 Token 消耗信息
        if (response.getUsage() != null) {
            LLMResponse.UsageInfo usage = response.getUsage();
            int ctxWindow = modelContextWindow != null ? modelContextWindow : AgentConstants.DEFAULT_CONTEXT_WINDOW;
            Message.TokenUsage tokenUsage = new Message.TokenUsage(
                usage.getPromptTokens(), usage.getCompletionTokens(), usage.getTotalTokens(), ctxWindow);
            tokenUsage.setCachedTokens(usage.getCachedTokens());
            assistantMsg.setTokenUsage(tokenUsage);
        }

        // 存储思考过程内容
        if (currentThinkingContent.length() > 0) {
            assistantMsg.setThinkingContent(currentThinkingContent.toString());
            currentThinkingContent.setLength(0);
        }

        messages.add(assistantMsg);
        sessions.addFullMessage(sessionKey, assistantMsg);
        // 思考参数的如实回报随消息持久化，刷新后仍能解释"本轮未使用所选档位"。
        ReasoningOutcome outcome = reasoningOutcome;
        if (outcome != null) {
            assistantMsg.setReasoningOutcome(new Message.ReasoningSnapshot(outcome.requestedLevel(),
                    outcome.effectiveLevel(), outcome.protocol(), outcome.status(), outcome.source()),
                    describeReasoningOutcome(outcome));
        }
    }

    private static String describeReasoningOutcome(ReasoningOutcome outcome) {
        return switch (outcome.status()) {
            case ReasoningOutcome.STATUS_DEGRADED -> "本轮未使用所选档位："
                    + (outcome.requestedLevel().isBlank() ? "默认" : outcome.requestedLevel())
                    + " → " + outcome.effectiveLevel();
            case ReasoningOutcome.STATUS_CANNOT_DISABLE -> "当前模型不支持显式关闭思考，本轮沿用模型默认行为";
            case ReasoningOutcome.STATUS_UNSUPPORTED -> "当前模型未声明思考协议，本轮未请求思考参数";
            default -> "";
        };
    }

    /**
     * 执行所有工具调用。
     * <p>
     * 遍历工具调用列表，依次执行每个工具并将结果添加到对话历史中。
     *
     * @param messages   对话消息列表
     * @param toolCalls  工具调用列表
     * @param sessionKey 会话标识符
     * @param iteration  当前迭代次数
     */
    /**
     * 为本次批次里没有写出结果的工具调用补一条错误结果，保证
     * assistant(tool_calls) 与 tool 结果成对落库。
     *
     * <p>只在 {@code resultsStart} 之后追加的消息里查找结果，避免把上一批的结果
     * 误判成本批已答复（同批结果之后还可能追加 view_image 的图片 user 消息）。</p>
     */
    private void ensureToolResultsPresent(List<Message> messages, int resultsStart,
                                          List<ToolCall> toolCalls, String sessionKey) {
        if (toolCalls == null || toolCalls.isEmpty() || resultsStart > messages.size()) return;
        java.util.Set<String> answered = new java.util.HashSet<>();
        for (int i = resultsStart; i < messages.size(); i++) {
            Message message = messages.get(i);
            if ("tool".equals(message.getRole()) && message.getToolCallId() != null) {
                answered.add(message.getToolCallId());
            }
        }
        for (ToolCall toolCall : toolCalls) {
            if (toolCall == null || toolCall.getId() == null || toolCall.getId().isBlank()
                    || answered.contains(toolCall.getId())) continue;
            Message placeholder = Message.tool(toolCall.getId(),
                    "Error: 工具结果不可用（执行在结果写回前中断）");
            messages.add(placeholder);
            sessions.addFullMessage(sessionKey, placeholder);
            logger.warn("Backfilled missing tool result to keep tool_calls paired", Map.of(
                    "tool", toolCall.getName() != null ? toolCall.getName() : "unknown"));
        }
    }

    private void executeToolCalls(List<Message> messages, List<ToolCall> toolCalls,
                                  String sessionKey, int iteration) {
        for (ToolCall toolCall : toolCalls) {
            recordToolActivityStart(sessionKey, toolCall);
            if (currentEnhancedCallback == null && isContainerTool(toolCall.getName())) {
                recordExecutionEvent(sessionKey, activityId(toolCall),
                        "spawn".equals(toolCall.getName()) ? "subagent" : "collaboration",
                        "start", "RUNNING", toolCall.getName(),
                        toolCall.getArguments() != null ? toolCall.getArguments().toString() : "", "");
            }
        }
        // 调度器保证结果按模型顺序返回；单工具执行逻辑（runToolWithHooks）完全不动
        List<String> results = ParallelToolCallScheduler.executeParallel(
            toolCalls,
            tc -> executeToolCall(tc, sessionKey),
            maxParallelToolCalls,
            this::isExecutionCancelled
        );
        // 提交阶段（主线程）统一按模型顺序写入消息与会话存储
        for (int i = 0; i < toolCalls.size(); i++) {
            ToolCall toolCall = toolCalls.get(i);
            String rawResult = isExecutionCancelled()
                ? ParallelToolCallScheduler.ABORTED_RESULT
                : results.get(i);
            // §16 S-1 / KB-01 / KB-03：引用必须从截断前的原始结果提取，否则长结果的
            // 中间条目会在进入模型前丢失；提取后把本地编号重写为全局编号，再移除机器
            // footer 并截断给模型/历史。
            rawResult = collectKnowledgeCitations(toolCall, rawResult);
            String result = isExecutionCancelled()
                ? ParallelToolCallScheduler.ABORTED_RESULT
                : compactToolResult(
                    com.zl.ai.gladosclaw.tools.KnowledgeBaseSearchTool.stripCitationFooter(rawResult));
            boolean success = com.zl.ai.gladosclaw.tools.ToolResults.isSuccess(result);

            // 记录工具调用日志（保持原有格式，按模型顺序）
            String argsPreview = StringUtils.truncate(
                toolCall.getArguments() != null ? toolCall.getArguments().toString() : "",
                200
            );
            logger.info("Tool call", Map.of(
                "tool", toolCall.getName(),
                "iteration", iteration,
                "args_preview", argsPreview
            ));
            if (currentRun != null) currentRun.emit(
                com.zl.ai.gladosclaw.runtime.ExecutionEventType.TOOL_FINISHED,
                Map.of("tool", toolCall.getName(), "success",
                    com.zl.ai.gladosclaw.tools.ToolResults.isSuccess(result)));

            recordToolActivityEnd(sessionKey, toolCall, result, success);
            toolInvocationService.clearPendingDeletions(toolCall.getId());

            // 保存结果
            Message toolResultMsg = Message.tool(toolCall.getId(), result);
            messages.add(toolResultMsg);
            sessions.addFullMessage(sessionKey, toolResultMsg);

        }
        // 图片必须等本批所有 tool 结果写完后再作为 user 消息追加；否则多工具调用
        // 之间插入 user 会破坏 assistant(tool_calls) 与 tool 结果的连续配对。
        for (ToolCall toolCall : toolCalls) {
            collectGeneratedImages(toolCall);
            collectGeneratedVideos(toolCall);
            appendAttachedImages(messages, sessionKey, toolCall);
        }
    }

    /**
     * 收集本轮知识库检索命中的来源，并把工具结果里的本地编号重写为全局编号（§16 S-1）。
     *
     * <p>只认 {@code knowledge_base_search}。解析逻辑复用工具自己的
     * {@link com.zl.ai.gladosclaw.tools.KnowledgeBaseSearchTool#extractCitationEntries}，
     * 避免两处格式规则各自漂移。调用方必须传<b>截断前</b>的工具结果（KB-03），
     * 返回值为重编号后的文本，供后续 strip footer + 截断交给模型。</p>
     *
     * <p>同一<b>身份键</b>在多轮工具调用中复用同一个全局编号，保证正文 {@code [n]} 与
     * 文末来源列表始终一致；旧 footer 无身份时身份键等于展示 citation，编号与改造前相同。</p>
     */
    private String collectKnowledgeCitations(ToolCall toolCall, String rawResult) {
        if (toolCall == null || rawResult == null
                || !com.zl.ai.gladosclaw.tools.KnowledgeBaseSearchTool.NAME.equals(toolCall.getName())) {
            return rawResult;
        }
        try {
            List<com.zl.ai.gladosclaw.tools.KnowledgeBaseSearchTool.CitationEntry> entries =
                    com.zl.ai.gladosclaw.tools.KnowledgeBaseSearchTool.extractCitationEntries(rawResult);
            if (entries.isEmpty()) {
                return rawResult;
            }
            Map<Integer, Integer> localToGlobal = new java.util.HashMap<>();
            for (com.zl.ai.gladosclaw.tools.KnowledgeBaseSearchTool.CitationEntry entry : entries) {
                // 全局编号按身份键分配：同一文档多分段共用一个编号，同名不同文档各占一个（FR-R02）。
                String identityKey = entry.identityKey();
                if (identityKey == null || identityKey.isBlank()) {
                    continue;
                }
                int global = turnKnowledgeNumbers.computeIfAbsent(
                        identityKey, key -> turnKnowledgeNumbers.size() + 1);
                // 展示串只记一次（首次出现的那个），供 getTurnKnowledgeCitations 返回。
                turnKnowledgeDisplayCitations.putIfAbsent(identityKey, entry.citation());
                localToGlobal.put(entry.index(), global);
                StringBuilder excerpt = turnKnowledgeExcerpts.computeIfAbsent(
                        identityKey, key -> new StringBuilder());
                appendKnowledgeExcerpt(excerpt, entry.excerpt());
            }
            return com.zl.ai.gladosclaw.tools.KnowledgeBaseSearchTool
                    .renumberCitationLabels(rawResult, localToGlobal);
        } catch (RuntimeException e) {
            logger.warn("解析知识库来源失败，本轮不做来源兜底", Map.of(
                    "error", e.getMessage() == null ? "" : e.getMessage()));
            return rawResult;
        }
    }

    private static void appendKnowledgeExcerpt(StringBuilder target, String excerpt) {
        if (excerpt == null || excerpt.isEmpty()
                || target.length() >= MAX_TURN_KNOWLEDGE_EXCERPT_CHARS) {
            return;
        }
        if (target.length() > 0) {
            target.append('\n');
        }
        int remaining = MAX_TURN_KNOWLEDGE_EXCERPT_CHARS - target.length();
        if (remaining > 0) {
            target.append(excerpt, 0, Math.min(excerpt.length(), remaining));
        }
    }

    /**
     * 把工具本次回传的图片作为一条 user 消息追加进对话与会话存储。
     *
     * <p>为什么需要单独一条消息：OpenAI 兼容协议的 {@code tool} 角色消息只接受字符串
     * content，图片内容块必须挂在 {@code user} 消息上，因此紧跟在同批 tool 结果之后追加。</p>
     *
     * <p>只有主模型支持多模态时工具才会回传图片——不支持时 {@code view_image} 自己会
     * 改走识图模型转述通路，这里自然拿到空列表。</p>
     */
    private void appendAttachedImages(List<Message> messages, String sessionKey, ToolCall toolCall) {
        List<String> images = toolInvocationService.takeAttachedImages(toolCall.getId());
        // 工具显式登记为"本轮可外发产出物"的附件（FR-BOT-M04）：
        // 与给模型看的图片分开收集，只有支持媒体的通道才会消费。
        List<com.zl.ai.gladosclaw.bus.OutboundAttachment> produced =
                toolInvocationService.takeOutboundAttachments(toolCall.getId());
        if (!produced.isEmpty()) {
            turnOutboundAttachments.addAll(produced);
        }
        if (images.isEmpty()) {
            return;
        }
        // 本轮产生/加载的图片同样可以作为出站附件发给用户（仍需通过媒体安全边界校验）。
        for (String image : images) {
            turnOutboundAttachments.add(com.zl.ai.gladosclaw.bus.OutboundAttachment.builder()
                    .kind(com.zl.ai.gladosclaw.bus.OutboundAttachment.Kind.IMAGE)
                    .fileName(java.nio.file.Paths.get(image).getFileName().toString())
                    .mimeType(com.zl.ai.gladosclaw.security.OutboundMediaPolicy.guessMimeType(image))
                    .workspacePath(image)
                    .caption(toolCall.getName())
                    .build());
        }
        String names = images.stream()
                .map(path -> java.nio.file.Paths.get(path).getFileName().toString())
                .collect(java.util.stream.Collectors.joining("、"));
        // 措辞要"有图没图都读得通"：会话历史重建时 processHistoryImages 会剥掉图片、
        // 只留这段文字（控制上下文体积），届时它读起来仍应是一句完整的陈述。
        // 动词按工具区分：生图是「生成」，看图是「加载」。
        String verb = "generate_image".equals(toolCall.getName()) ? "生成的图片" : "加载的图片";
        // 这段文案是历史展示的识别依据：SessionsHandler 用它把消息标记为
        // origin=tool_media（桌面端据此渲染成助手气泡里的「工具产物」），
        // 桌面端旧数据兜底也按同一格式匹配。改措辞必须同步两处，否则工具图片
        // 会重新变成用户消息。
        Message imageMsg = Message.user("（" + toolCall.getName() + " " + verb + "：" + names + "）", images);
        messages.add(imageMsg);
        sessions.addFullMessage(sessionKey, imageMsg);
        logger.info("Attached tool images to conversation", Map.of(
                "tool", toolCall.getName(),
                "count", String.valueOf(images.size())));
    }

    /**
     * 取走并清空本轮累积的出站附件（FR-BOT-M04）。
     *
     * <p>由 {@link MessageRouter} 在回复发布前调用；未登记过时返回空列表，
     * 纯文本路径因此完全不受影响。</p>
     */
    public List<com.zl.ai.gladosclaw.bus.OutboundAttachment> drainOutboundAttachments() {
        synchronized (turnOutboundAttachments) {
            if (turnOutboundAttachments.isEmpty()) return List.of();
            List<com.zl.ai.gladosclaw.bus.OutboundAttachment> drained =
                    List.copyOf(turnOutboundAttachments);
            turnOutboundAttachments.clear();
            return drained;
        }
    }

    /**
     * 执行所有工具调用（流式版本）。
     * <p>
     * 与普通版本类似，但通过增强回调输出工具调用的过程信息。
     *
     * @param messages   对话消息列表
     * @param toolCalls  工具调用列表
     * @param sessionKey 会话标识符
     * @param iteration  当前迭代次数
     */
    private void executeToolCallsWithStream(List<Message> messages, List<ToolCall> toolCalls,
                                            String sessionKey, int iteration) {
        // Publish placeholders before running tools so the live execution segment can
        // render immediately; the result event later updates the same activity id.
        if (currentEnhancedCallback != null) {
            for (ToolCall toolCall : toolCalls) {
                if (isContainerTool(toolCall.getName())) continue;
                String activityId = activityId(toolCall);
                recordToolActivityStart(sessionKey, toolCall);
                currentEnhancedCallback.onEvent(StreamEvent.toolStart(toolCall.getName(), toolCall.getArguments(), activityId,
                        "skills".equals(toolCall.getName()) ? "loading" : null));
            }
        }
        // 调度器保证结果按模型顺序返回；单工具执行逻辑（runToolWithHooks）完全不动
        List<String> results = ParallelToolCallScheduler.executeParallel(
            toolCalls,
            tc -> executeToolCallWithStream(tc, sessionKey),
            maxParallelToolCalls,
            this::isExecutionCancelled
        );
        // 提交阶段（主线程）统一按模型顺序发送流式事件并写入消息与会话存储
        for (int i = 0; i < toolCalls.size(); i++) {
            ToolCall toolCall = toolCalls.get(i);
            String toolName = toolCall.getName();
            Map<String, Object> args = toolCall.getArguments();
            String rawResult = isExecutionCancelled()
                ? ParallelToolCallScheduler.ABORTED_RESULT
                : results.get(i);
            // §16 S-1 / KB-01 / KB-03：同非流式路径，先从未截断结果提取结构化引用并把
            // 本地编号重写为全局编号，再移除 footer 后截断给模型/历史。并行执行线程只
            // 返回 String，不依赖 ThreadLocal。
            rawResult = collectKnowledgeCitations(toolCall, rawResult);
            String result = isExecutionCancelled()
                ? ParallelToolCallScheduler.ABORTED_RESULT
                : compactToolResult(
                    com.zl.ai.gladosclaw.tools.KnowledgeBaseSearchTool.stripCitationFooter(rawResult));
            boolean success = com.zl.ai.gladosclaw.tools.ToolResults.isSuccess(result);

            // 记录工具调用日志（保持原有格式，按模型顺序）
            String argsPreview = StringUtils.truncate(
                args != null ? args.toString() : "",
                200
            );
            logger.info("Tool call", Map.of(
                "tool", toolName,
                "iteration", iteration,
                "args_preview", argsPreview
            ));
            if (currentRun != null) currentRun.emit(
                com.zl.ai.gladosclaw.runtime.ExecutionEventType.TOOL_FINISHED,
                Map.of("tool", toolName, "success",
                    com.zl.ai.gladosclaw.tools.ToolResults.isSuccess(result)));

            // 通过增强回调输出工具调用开始/结束事件（提交阶段按模型顺序成对发送）
            recordToolActivityEnd(sessionKey, toolCall, result, success);
            if (currentEnhancedCallback != null && !"collaborate".equals(toolName)) {
                // spawn 的 TOOL_END 仍需发出：前端用它识别后台子代理创建并挂活跃任务卡；
                // collaborate 的过程由 COLLABORATE_* 事件完整表达，不再重复发工具事件。
                currentEnhancedCallback.onEvent(StreamEvent.toolEnd(toolName, result, success, activityId(toolCall),
                        semanticPhaseForTool(toolName, success), toolInvocationService.pendingDeletions(toolCall.getId())));
            }
            toolInvocationService.clearPendingDeletions(toolCall.getId());

            // 持久化工具调用记录（摘要信息），用于历史会话回放时重建工具调用卡片
            // 用 session 里实际存储的消息数量 - 1 作为触发本次工具调用的 assistant 消息的绝对位置索引。
            // 注意：不能用 messages.size()-1，因为 messages 是发给 LLM 的上下文（可能被截断），
            // 与 session 里存储的完整历史长度不同。
            String argsSummary = ToolCallRecord.truncate(args != null ? args.toString() : "", 500);
            String resultSummary = ToolCallRecord.truncate(result, 500);
            int messageIndex = sessions.getHistory(sessionKey).size() - 1;
            ToolCallRecord record = new ToolCallRecord(toolName, argsSummary, resultSummary, success, messageIndex);
            sessions.addToolCallRecord(sessionKey, record);

            // 保存结果
            Message toolResultMsg = Message.tool(toolCall.getId(), result);
            messages.add(toolResultMsg);
            sessions.addFullMessage(sessionKey, toolResultMsg);

        }
        // 与非流式路径保持相同的消息协议顺序：assistant(tool_calls) -> 全部 tool -> 图片 user。
        for (ToolCall toolCall : toolCalls) {
            collectGeneratedImages(toolCall);
            collectGeneratedVideos(toolCall);
            appendAttachedImages(messages, sessionKey, toolCall);
        }
    }

    private String activityId(ToolCall toolCall) {
        if (toolCall != null && toolCall.getId() != null && !toolCall.getId().isBlank()) {
            return toolCall.getId();
        }
        String generated = "tool-" + java.util.UUID.randomUUID();
        if (toolCall != null) toolCall.setId(generated);
        return generated;
    }

    private void recordExecutionEvent(String sessionKey, String activityId, String kind, String phase,
                                      String status, String label, String args, String result) {
        recordExecutionEvent(sessionKey, activityId, kind, phase, status, label, args, result, executionId);
    }

    private void recordExecutionEvent(String sessionKey, String activityId, String kind, String phase,
                                      String status, String label, String args, String result,
                                      String parentActivityId) {
        recordExecutionEvent(sessionKey, activityId, kind, phase, status, label, args, result,
                parentActivityId, null, null, null, null, null);
    }

    private void recordExecutionEvent(String sessionKey, String activityId, String kind, String phase,
                                      String status, String label, String args, String result,
                                      String parentActivityId, String providerName, String actualModel,
                                      String attemptId, String retryOf, String semanticPhase) {
        long now = System.currentTimeMillis();
        List<Message> history = sessions.getHistory(sessionKey);
        int messageIndex = history.size() - 1;
        // 一次 assistant 可调用多个工具。结束事件必须仍指向发起调用的 assistant，
        // 不能指向前一个已写入的 tool 结果，否则历史接口会丢掉后续工具的终态。
        if ("tool".equals(kind) || "skill".equals(kind)) {
            for (int i = history.size() - 1; i >= 0; i--) {
                Message message = history.get(i);
                if (message.getToolCalls() != null && message.getToolCalls().stream()
                        .anyMatch(call -> java.util.Objects.equals(activityId, call.getId()))) {
                    messageIndex = i;
                    break;
                }
            }
        }
        // Session assigns the sequence while holding its lock, so parallel tool/subagent
        // callbacks cannot receive the same sequence number.
        ExecutionEventRecord event = new ExecutionEventRecord(activityId, 0L, sessionKey, executionId,
                messageIndex, kind, phase, status, label, args, result);
        if (messageIndex >= 0 && messageIndex < history.size()) {
            event.setMessageId(history.get(messageIndex).getMessageId());
        }
        event.setParentActivityId(parentActivityId);
        event.setProviderName(providerName);
        event.setActualModel(actualModel);
        event.setAttemptId(attemptId);
        event.setRetryOf(retryOf);
        event.setSemanticPhase(semanticPhase);
        if ("end".equals(phase)) event.setWorkspaceDeletions(toolInvocationService.pendingDeletions(activityId));
        if ("write_file".equals(label) || "edit_file".equals(label)) {
            history.stream().filter(message -> message.getToolCalls() != null)
                    .flatMap(message -> message.getToolCalls().stream())
                    .filter(call -> java.util.Objects.equals(activityId, call.getId()))
                    .findFirst().ifPresent(call -> event.setFileChange(
                            com.zl.ai.gladosclaw.session.FileChangeRecord.from(label, call.getArguments())));
        }
        event.setTimestamp(now);
        event.setEndedAt("end".equals(phase) ? now : 0);
        sessions.addExecutionEvent(sessionKey, event);
        sessions.saveDeferred(sessions.getOrCreate(sessionKey));
    }

    /**
     * 工具名 → 统一执行事件分类。skills 工具代表一次技能活动（加载/执行指引），
     * 其余按普通工具记录；spawn 与 collaborate 不走该分类（见 {@link #isContainerTool}）。
     */
    static String executionKindForTool(String toolName) {
        if (toolName == null) return "tool";
        return switch (toolName) {
            case "skills" -> "skill";
            default -> "tool";
        };
    }

    static String semanticPhaseForTool(String toolName, boolean success) {
        if (!"skills".equals(toolName)) return null;
        return success ? "guidance_loaded" : "failed";
    }

    /**
     * spawn/collaborate 是"容器型"调用：同步 spawn 的过程由 SUBAGENT_* 事件表达、
     * 协作由 COLLABORATE_* 事件表达。若再记一条工具事件，同一调用会被统计两次。
     */
    static boolean isContainerTool(String toolName) {
        return "spawn".equals(toolName) || "collaborate".equals(toolName);
    }

    /** 记录一次普通工具/技能活动的 start 占位（spawn/collaborate 除外）。 */
    private void recordToolActivityStart(String sessionKey, ToolCall toolCall) {
        if (isContainerTool(toolCall.getName())) return;
        recordExecutionEvent(sessionKey, activityId(toolCall), executionKindForTool(toolCall.getName()),
                "start", "RUNNING", toolCall.getName(),
                toolCall.getArguments() != null ? toolCall.getArguments().toString() : "", "",
                executionId, null, null, null, null, semanticPhaseForTool(toolCall.getName(), true));
    }

    /**
     * 记录一次普通工具/技能活动的 end 终态。spawn 特殊处理：仅当结果标明创建了
     * 后台子代理时记录一条 subagent 事件（同步 spawn 已由 SUBAGENT_* 事件覆盖，
     * 协作则由 COLLABORATE_* 事件覆盖），避免同一调用出现两条顶层活动。
     */
    private void recordToolActivityEnd(String sessionKey, ToolCall toolCall, String result, boolean success) {
        String toolName = toolCall.getName();
        if ("collaborate".equals(toolName)) {
            if (currentEnhancedCallback == null) {
                recordExecutionEvent(sessionKey, activityId(toolCall), "collaboration", "end",
                        success ? "SUCCEEDED" : "FAILED", toolName, "", result);
            }
            return;
        }
        if ("spawn".equals(toolName)) {
            if (currentEnhancedCallback == null) {
                recordExecutionEvent(sessionKey, activityId(toolCall), "subagent", "end",
                        success ? "SUCCEEDED" : "FAILED", "子代理", "", result);
                return;
            }
            if (success && isBackgroundSpawnResult(result)) {
                String label = backgroundSpawnLabel(result);
                recordExecutionEvent(sessionKey, "spawn-" + backgroundSpawnTaskId(result), "subagent", "end",
                        "SUCCEEDED", label == null || label.isBlank() ? "启动后台子代理" : "启动后台子代理 · " + label,
                        "", result);
            }
            return;
        }
        recordExecutionEvent(sessionKey, activityId(toolCall), executionKindForTool(toolName), "end",
                success ? "SUCCEEDED" : "FAILED", toolName,
                toolCall.getArguments() != null ? toolCall.getArguments().toString() : "", result,
                executionId, null, null, null, null, semanticPhaseForTool(toolName, success));
    }

    /** spawn 结果是否声明为后台模式（仅后台创建在这里补一条事件，活跃卡由前端维护）。 */
    static boolean isBackgroundSpawnResult(String result) {
        return parseSpawnResultField(result, "effectiveMode") != null
                && "background".equals(parseSpawnResultField(result, "effectiveMode"));
    }

    static String backgroundSpawnLabel(String result) {
        return parseSpawnResultField(result, "label");
    }

    static String backgroundSpawnTaskId(String result) {
        String taskId = parseSpawnResultField(result, "taskId");
        return taskId != null ? taskId : String.valueOf(UUID.randomUUID());
    }

    private static String parseSpawnResultField(String result, String field) {
        if (result == null || result.isBlank()) return null;
        try {
            com.fasterxml.jackson.databind.JsonNode node = EVENT_JSON.readTree(result);
            if (node == null || !node.isObject()) return null;
            com.fasterxml.jackson.databind.JsonNode value = node.get(field);
            return value != null && !value.isNull() ? value.asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 在流式回调外层记录子代理/协作活动：SUBAGENT_START、SUBAGENT_END、
     * COLLABORATE_START、COLLABORATE_END 事件在送往 SSE 的同时投影为
     * {@link ExecutionEventRecord}，保证历史与实时使用同一份事件模型。
     */
    private LLMProvider.EnhancedStreamCallback withActivityRecording(LLMProvider.EnhancedStreamCallback delegate,
                                                                     String sessionKey) {
        if (delegate == null) return null;
        return event -> {
            try {
                recordStreamActivity(sessionKey, event);
            } catch (Exception e) {
                logger.warn("Failed to record execution activity", Map.of(
                        "error", e.getMessage() != null ? e.getMessage() : String.valueOf(e)));
            }
            delegate.onEvent(event);
        };
    }

    private void recordStreamActivity(String sessionKey, StreamEvent event) {
        if (event == null) return;
        switch (event.getType()) {
            case SUBAGENT_START -> {
                String taskId = String.valueOf(event.getMeta("taskId"));
                String label = String.valueOf(event.getMeta("label"));
                if (label == null || label.isBlank() || "null".equals(label)) label = "子代理";
                subagentLabels.put(taskId, label);
                recordExecutionEvent(sessionKey, "subagent-" + taskId, "subagent", "start", "RUNNING",
                        label, event.getContent() != null ? event.getContent() : "", "",
                        nonBlankParent(event), event.getMeta("providerName"), event.getMeta("actualModel"),
                        eventAttemptId(event), event.getMeta("retryOf"), "starting");
            }
            case SUBAGENT_END -> {
                String taskId = String.valueOf(event.getMeta("taskId"));
                boolean success = Boolean.TRUE.equals(event.getMeta("success"));
                String label = subagentLabels.getOrDefault(taskId, "子代理");
                recordExecutionEvent(sessionKey, "subagent-" + taskId, "subagent", "end",
                        success ? "SUCCEEDED" : "FAILED", label, "",
                        event.getContent() != null ? event.getContent() : "", nonBlankParent(event),
                        event.getMeta("providerName"), event.getMeta("actualModel"), eventAttemptId(event),
                        event.getMeta("retryOf"), success ? "completed" : "failed");
            }
            case COLLABORATE_START -> {
                String activityId = event.getMeta("activityId");
                collaborationActivityId = activityId == null || activityId.isBlank()
                        ? "collab-" + UUID.randomUUID() : activityId;
                recordExecutionEvent(sessionKey, collaborationActivityId, "collaboration", "start", "RUNNING",
                        "多 Agent 协同", event.getContent() != null ? event.getContent() : "", "", executionId);
            }
            case COLLABORATE_END -> {
                if (collaborationActivityId == null) collaborationActivityId = "collab-" + UUID.randomUUID();
                recordExecutionEvent(sessionKey, collaborationActivityId, "collaboration", "end", "SUCCEEDED",
                        "多 Agent 协同", "", event.getContent() != null ? event.getContent() : "", executionId);
            }
            default -> { }
        }
    }

    private String nonBlankParent(StreamEvent event) {
        String parent = event.getMeta("parentExecutionId");
        return parent == null || parent.isBlank() ? executionId : parent;
    }

    /**
     * 子代理事件的重试标识。
     *
     * <p>优先读实时事件自带的 {@code attemptId}（{@code StreamEvent.putSubagentModel}
     * 已按 {@code taskId + ":attempt-" + n} 生成），只有旧版事件缺这个键时才回退到
     * 用 {@code taskId} + {@code attempt} 现场拼接，保证升级期间历史与实时投影一致。</p>
     */
    private String eventAttemptId(StreamEvent event) {
        String declared = event.getMeta("attemptId");
        if (declared != null && !declared.isBlank()) return declared;
        String taskId = event.getMeta("taskId");
        String attempt = event.getMeta("attempt");
        return taskId == null || taskId.isBlank() ? null : taskId + ":attempt-" + (attempt == null ? "1" : attempt);
    }

    /**
     * 执行单个工具调用（非流式模式）。
     *
     * @param toolCall   工具调用信息
     * @param sessionKey 会话标识符
     * @return 工具执行结果，如果执行失败返回以 "Error:" 开头的错误信息
     */
    private String compactToolResult(String result) {
        if (result == null || result.length() <= MAX_TOOL_RESULT_CHARS) {
            return result;
        }
        int head = MAX_TOOL_RESULT_CHARS * 2 / 3;
        int tail = MAX_TOOL_RESULT_CHARS - head;
        return result.substring(0, head)
            + "\n...[tool result truncated; original length: " + result.length() + "]...\n"
            + result.substring(result.length() - tail);
    }

    private String executeToolCall(ToolCall toolCall, String sessionKey) {
        if (stageBudget != null && !stageBudget.tryStartTool()) {
            stageBudgetFailure = "TOOL_CALL_BUDGET_EXCEEDED";
            return "Error: 工具调用阶段预算已用尽";
        }
        long started = System.currentTimeMillis();
        String result = toolInvocationService.execute(toolCall, sessionKey, null, executionContext,
            feedbackManager, currentSessionKey, stageBudget);
        if (stageBudget != null && !stageBudget.recordToolDuration(System.currentTimeMillis() - started)) {
            stageBudgetFailure = "TOOL_EXECUTION_BUDGET_EXCEEDED";
        }
        return result;
    }

    /**
     * 执行单个工具调用（流式模式）。
     *
     * <p>流式回调与会话上下文由 {@link ToolInvocationService} 在实际调用的 worker
     * 线程中绑定，因此不同会话和同轮并行工具调用不会共享可变上下文。</p>
     *
     * @param toolCall   工具调用信息
     * @param sessionKey 会话标识符
     * @return 工具执行结果，如果执行失败返回以 "Error:" 开头的错误信息
     */
    private String executeToolCallWithStream(ToolCall toolCall, String sessionKey) {
        if (stageBudget != null && !stageBudget.tryStartTool()) {
            stageBudgetFailure = "TOOL_CALL_BUDGET_EXCEEDED";
            return "Error: 工具调用阶段预算已用尽";
        }
        long started = System.currentTimeMillis();
        String result = toolInvocationService.execute(toolCall, sessionKey, currentEnhancedCallback, executionContext,
            feedbackManager, currentSessionKey, stageBudget);
        if (stageBudget != null && !stageBudget.recordToolDuration(System.currentTimeMillis() - started)) {
            stageBudgetFailure = "TOOL_EXECUTION_BUDGET_EXCEEDED";
        }
        return result;
    }

    /**
     * 工具执行的核心实现，统一处理 PreToolUse / PostToolUse 两个 Hook 切点，
     * 供流式/非流式两个入口复用。
     *
     * <p>Hook 语义：</p>
     * <ul>
     *   <li><b>PreToolUse</b>：工具执行前触发。若 Hook 返回 DENY，则不调用工具，直接返回
     *       {@code "Error: blocked by hook: <reason>"}；若返回 modifyInput，则用新参数调用工具。</li>
     *   <li><b>PostToolUse</b>：工具执行后触发。若 Hook 返回 modifyOutput，则用新结果替换原 result。
     *       PostToolUse 的 DENY 在本切点语义下等同于用 reason 覆盖 result，便于把"工具输出不合规"
     *       这一信息反馈给 LLM 继续迭代。</li>
     * </ul>
     *
     * <p>Hook 内部任何异常均由 {@link HookDispatcher} 吞掉并 fail-open，不会影响工具本身的执行。</p>
     */
    /**
     * 判断 LLM 响应内容是否为空。
     *
     * @param content 响应内容
     * @return 内容为 null 或空白字符串时返回 true
     */
    private boolean isEmptyContent(String content) {
        return content == null || content.trim().isEmpty();
    }

    /**
     * 执行梯次延长的重试延迟等待。
     * <p>
     * 延迟时间 = retryCount 秒（第1次重试延迟1秒，第2次延迟2秒，以此类推）
     * 在等待期间会检查中断标志，如果检测到中断则立即退出。
     *
     * @param delaySeconds 延迟秒数
     * @throws InterruptedException 如果等待被中断
     */
    private void waitForRetryDelay(long delaySeconds) throws InterruptedException {
        if (delaySeconds <= 0) {
            return;
        }

        logger.info("Waiting before retry", Map.of(
            "delay_seconds", delaySeconds,
            "reason", "LLM returned empty response"
        ));

        // 将总延迟时间分解为多个小片段，以便能够及时响应中断
        long totalMillis = delaySeconds * 1000;
        long intervalMillis = 100; // 每100毫秒检查一次中断
        long elapsedMillis = 0;

        while (elapsedMillis < totalMillis) {
            // 检查中断标志
            if (aborted) {
                logger.info("Retry delay interrupted by user abort", Map.of(
                    "elapsed_millis", elapsedMillis,
                    "total_millis", totalMillis
                ));
                throw new InterruptedException("Retry aborted by user");
            }

            // 计算本次睡眠时间（不超过剩余时间）
            long remainingMillis = totalMillis - elapsedMillis;
            long sleepMillis = Math.min(intervalMillis, remainingMillis);

            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException e) {
                logger.info("Retry delay thread interrupted", Map.of(
                    "elapsed_millis", elapsedMillis,
                    "total_millis", totalMillis
                ));
                Thread.currentThread().interrupt();
                throw e;
            }

            elapsedMillis += sleepMillis;
        }

        logger.debug("Retry delay completed", Map.of(
            "delay_seconds", delaySeconds
        ));
    }

    /**
     * 执行 LLM 请求之间的可配置最小间隔等待。
     * <p>
     * 在每次 LLM 请求前调用（第一次请求除外），用于控制请求频率，避免过于频繁的 API 调用。
     * 在等待期间会检查中断标志，如果检测到中断则立即退出。
     *
     * @throws InterruptedException 如果等待被中断
     */
    private void waitForRequestInterval() throws InterruptedException {
        long configuredIntervalMillis = requestIntervalMillis;
        if (configuredIntervalMillis <= 0) {
            return;
        }

        logger.debug("Waiting for request interval", Map.of(
            "interval_millis", configuredIntervalMillis
        ));

        // 将总延迟时间分解为多个小片段，以便能够及时响应中断
        long totalMillis = configuredIntervalMillis;
        long intervalMillis = 100; // 每100毫秒检查一次中断
        long elapsedMillis = 0;

        while (elapsedMillis < totalMillis) {
            // 检查中断标志
            if (aborted) {
                logger.info("Request interval interrupted by user abort", Map.of(
                    "elapsed_millis", elapsedMillis,
                    "total_millis", totalMillis
                ));
                throw new InterruptedException("Request interval aborted by user");
            }

            // 计算本次睡眠时间（不超过剩余时间）
            long remainingMillis = totalMillis - elapsedMillis;
            long sleepMillis = Math.min(intervalMillis, remainingMillis);

            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException e) {
                logger.info("Request interval thread interrupted", Map.of(
                    "elapsed_millis", elapsedMillis,
                    "total_millis", totalMillis
                ));
                Thread.currentThread().interrupt();
                throw e;
            }

            elapsedMillis += sleepMillis;
        }

        logger.debug("Request interval completed", Map.of(
            "interval_millis", configuredIntervalMillis
        ));
    }

    /**
     * 注入恢复提示到消息历史。
     * <p>
     * 根据恢复尝试次数选择不同级别的提示，逐步加强语气。
     *
     * @param messages 消息历史列表
     * @param attempt  当前恢复尝试次数
     */
    private void injectRecoveryPrompt(List<Message> messages, int attempt) {
        String recoveryHint = switch (attempt) {
            case 0 -> RECOVERY_PROMPT_LEVEL1;
            case 1 -> RECOVERY_PROMPT_LEVEL2;
            default -> RECOVERY_PROMPT_LEVEL3;
        };

        // 追加恢复提示。必须用 user 角色：该消息会追加在已有
        // user/assistant/tool 消息之后，若用 system 角色会导致消息列表里出现
        // 非开头的 system 消息，被提供商以 "System message must be at the
        // beginning" 拒绝（system 只允许出现在列表开头）。
        messages.add(Message.user(recoveryHint));

        logger.debug("Injected recovery prompt", Map.of(
            "attempt", attempt,
            "prompt_level", attempt + 1,
            "hint_length", recoveryHint.length()
        ));
    }

    /**
     * 构建恢复模式的兜底消息。
     * <p>
     * 根据恢复尝试次数生成更详细的错误提示和恢复建议。
     *
     * @param recoveryAttempts 已使用的恢复尝试次数
     * @return 友好的错误提示消息
     */
    private String buildRecoveryFallbackMessage(int recoveryAttempts) {
        if (recoveryAttempts == 0) {
            // 未尝试恢复，使用简单提示
            return EMPTY_RESPONSE_FALLBACK;
        }

        return String.format(
            "⚠️ 很抱歉，经过 %d 次尝试后，我仍然无法生成合适的回复。\n\n" +
                "可能的原因：\n" +
                "• 问题过于复杂或模糊\n" +
                "• 网络连接不稳定\n" +
                "• LLM 服务暂时异常\n\n" +
                "建议操作：\n" +
                "1. 尝试重新表述您的问题\n" +
                "2. 将复杂问题分解为多个简单问题\n" +
                "3. 稍后再试\n\n" +
                "💡 提示：您的会话已保存，可以随时继续对话。",
            recoveryAttempts
        );
    }

    /**
     * 保存会话状态以供后续恢复。
     * <p>
     * 在降级发生时保存当前会话，确保用户不会丢失对话进度。
     *
     * @param sessionKey 会话标识符
     */
    private void saveSessionForRecovery(String sessionKey) {
        try {
            if (sessionKey != null && sessions != null) {
                sessions.save(sessions.getOrCreate(sessionKey));

                logger.info("Session saved for potential recovery", Map.of(
                    "sessionKey", sessionKey
                ));
            }
        } catch (Exception e) {
            logger.error("Failed to save session for recovery", Map.of(
                "sessionKey", sessionKey,
                "error", e.getMessage()
            ));
        }
    }
}
