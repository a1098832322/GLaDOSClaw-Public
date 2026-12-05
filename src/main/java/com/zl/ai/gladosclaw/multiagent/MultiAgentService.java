package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.collaboration.*;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.AttachmentPolicy;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.agent.SessionSummarizer;
import com.zl.ai.gladosclaw.agent.ReasoningSelection;
import com.zl.ai.gladosclaw.agent.SecuritySelection;
import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.tools.CollaborateTool;
import com.zl.ai.gladosclaw.tools.SecurityApprovalAware;
import com.zl.ai.gladosclaw.tools.TaskBoardTool;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import com.zl.ai.gladosclaw.tools.ToolException;
import com.zl.ai.gladosclaw.tools.FairTaskDispatcher;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.runtime.TeamTokenBudgetLedger;
import com.zl.ai.gladosclaw.runtime.ExecutionStageBudget;
import lombok.Getter;
import lombok.Setter;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 多智能体服务
 * <p>
 * 持久化多智能体和多团队系统的核心编排服务。负责：
 * <ul>
 *   <li>管理智能体和团队的生命周期</li>
 *   <li>后台轮询消费各智能体的消息队列</li>
 *   <li>解析响应中的路由标签并分发消息</li>
 *   <li>桥接持久化智能体和现有的 {@link AgentOrchestrator} 协同系统</li>
 * </ul>
 * </p>
 */
public class MultiAgentService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("multiagent");

    /** 消息轮询间隔（秒） */
    private static final long POLL_INTERVAL_SEC = 2;
    private static final int MAX_MESSAGES_PER_AGENT_POLL = 4;

    @Getter
    private final AgentRegistry agentRegistry;
    @Getter
    private final TeamRegistry teamRegistry;
    private final TeamConcurrencyManager concurrencyManager;
    @Getter
    private final AgentMessageQueue messageQueue;
    private final LLMProvider provider;
    private final ToolRegistry tools;
    private final SessionManager sessions;
    private final String workspace;
    private final ModelsConfig modelsConfig;
    private volatile int maxToolIterations;   // 来自环境配置（支持热更新）
    private volatile int maxTokens;           // 来自环境配置（支持热更新）
    @Getter
    private volatile long teamTokenBudget;
    private final ConcurrentHashMap<String, AtomicLong> teamTokenUsage = new ConcurrentHashMap<>();
    private volatile TeamTokenBudgetLedger teamBudgetLedger = new TeamTokenBudgetLedger();
    private volatile ExecutionStageBudget.Limits stageBudgetLimits = ExecutionStageBudget.Limits.unlimited(0);
    @Setter
    private volatile Consumer<CollaborationTaskUpdate> collaborationTaskUpdateListener;
    /** Optional runtime-wide ingress queue; standalone service instances keep their worker pool. */
    private volatile FairTaskDispatcher fairTaskDispatcher;
    private volatile boolean standaloneScheduling = true;

    /** Persisted task-board changes that belong to a web-created collaboration. */
    public record CollaborationTaskUpdate(String collaborationId, String teamId, String taskId,
                                           String status, Map<String, String> evidence,
                                           long updatedAt) {}

    /** 安全审批服务（由 AgentRuntime 注入），使团队 Agent 的工具调用可弹出用户审批窗口 */
    private volatile SecurityApprovalService securityApprovalService;

    /** 问询服务（由 AgentRuntime 注入），使团队成员用 ask_user 提问时能路由回发起人 */
    private volatile com.zl.ai.gladosclaw.agent.UserQuestionService userQuestionService;

    /**
     * 每轮团队任务由谁发起：团队 id → 发起人标识（web / main / user / 渠道会话键）。
     * 团队成员（会话键 {@code agent:<id>}）发起问询时，据此把问询路由回发起人，
     * 避免多个团队成员同时阻塞、或多个人抢答同一个弹窗。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, String> teamOriginSessions =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 当前正在处理的消息所属团队（线程局部），供 CollaborateTool 消息回调使用 */
    final ThreadLocal<String> currentTeamId = new ThreadLocal<>();

    /** 当前正在处理消息的 agentId（线程局部），供 rate_agent / vote_leader 等工具识别操作者 */
    final ThreadLocal<String> currentAgentId = new ThreadLocal<>();

    /** Causal root propagated through all messages emitted while processing a request. */
    final ThreadLocal<String> currentRootRequestId = new ThreadLocal<>();
    /** Current inbound event contract, used to validate explicit question/answer transitions. */
    final ThreadLocal<Map<String, String>> currentInboundMetadata = new ThreadLocal<>();
    final ThreadLocal<String> currentInboundMessageId = new ThreadLocal<>();

    /** 会话摘要器（团队 agent 上下文自动压缩） */
    private final SessionSummarizer summarizer;

    /** Token 用量追踪（团队模式下所有 agent 的 LLM 调用统计） */
    private final TokenUsageStore tokenUsageStore;

    /** 压缩/协作编排用的默认模型名（来自环境配置） */
    private final String defaultModel;

    /** 按 agent 配置的 provider 名 + model 名解析 LLMProvider */
    private final java.util.function.BiFunction<String, String, LLMProvider> providerResolver;

    /** 模型名解析器：将配置的模型名（可能含连字符）解析为 API 实际模型名 */
    private final java.util.function.Function<String, String> modelResolver;

    /** 识图模型名（环境配置 → 模型选择中的识图模型），可为空 */
    @Setter
    private volatile String visionModel;

    /** 判断某模型展示名是否支持识图（多模态），由外部注入 */
    private volatile java.util.function.Function<String, Boolean> visionSupportChecker;

    /** 团队省 Token 模式：true=缓存优化的精简 prompt，false=完全体详细 prompt（支持热更新） */
    private volatile boolean economyMode;

    /** 团队上下文自动压缩开关（支持热更新；压缩器本身在构造时按启动值创建） */
    private volatile boolean compressionEnabled;

    /** 智能体执行器缓存：agentId -> RoleAgent */
    private final ConcurrentHashMap<String, RoleAgent> activeAgents = new ConcurrentHashMap<>();

    /** 每个团队 Agent 按自身路由模型隔离的会话压缩器。 */
    private final ConcurrentHashMap<String, SessionSummarizer> agentSummarizers = new ConcurrentHashMap<>();

    /** 团队消息历史：teamId -> 消息列表（每条消息格式："[agentName] content"） */
    private final ConcurrentHashMap<String, List<TeamMessage>> teamHistory = new ConcurrentHashMap<>();

    /** Team state persistence is coordinated by {@link TeamPersistenceCoordinator}. */

    /** 团队共享记忆：teamId -> TeamMemory */
    private final ConcurrentHashMap<String, TeamMemory> teamMemories = new ConcurrentHashMap<>();

    /** 团队任务看板：teamId -> TaskBoard */
    private final TaskBoardStore taskBoardStore;
    private final EngineeringPlanStore engineeringPlanStore;
    private final AgentMessageRouter messageRouter;
    /** Team-level admission gate; intentionally separate from generic execution cancellation. */
    private final TeamRunCoordinator teamRuns;

    /** 任务看护线程 */
    private ScheduledExecutorService taskWatchdog;
    private static final long TASK_STALL_MS = 5 * 60 * 1000; // 5 分钟无活动 = 卡住
    private static final long IDLE_NUDGE_MS = 5 * 60 * 1000; // 5 分钟全队空闲 = 自动催办
    private static final long DELIVERY_TIMEOUT_MS = 60 * 1000; // 60 秒未处理 = 投递失败
    private static final long SUMMARY_NUDGE_MS = 3 * 60 * 1000; // 队长 3 分钟未汇报 = 再次催办
    private static final long SUMMARY_HARD_TIMEOUT_MS = 10 * 60 * 1000; // 队长 10 分钟未汇报 = 强制进入结算
    /** Only this server-validated structured claim can transition a task to DONE. */
    private static final java.util.regex.Pattern TASK_COMPLETE_PATTERN =
            java.util.regex.Pattern.compile("\\[TASK_COMPLETE\\s*:\\s*([A-Za-z0-9_-]{1,64})\\]");
    private static final java.util.regex.Pattern TASK_EVIDENCE_PATTERN =
            java.util.regex.Pattern.compile("\\[TASK_EVIDENCE\\s+(\\{.*?\\})\\]", java.util.regex.Pattern.DOTALL);
    private static final java.util.regex.Pattern AGENT_EVENT_PATTERN =
            java.util.regex.Pattern.compile("^(QUESTION|ANSWER)\\s+([A-Za-z0-9_-]{1,64})\\s*:\\s*(.+)$",
                    java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL);

    /**
     * 消息超时告警追踪：targetAgentId → 上次告警时间。
     * 实际投递时间从队列消息自身的 timestamp 读取，避免按 Agent 聚合时丢失消息。
     */
    private final ConcurrentHashMap<String, Long> deliveryAlertTimes = new ConcurrentHashMap<>();

    /** Agent 间私聊消息（按团队隔离）：teamId → (conversationKey → 消息列表) */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, List<TeamMessage>>> privateMessages = new ConcurrentHashMap<>();

    /** 团队催办追踪：teamId → 上次催办时间戳（防止重复催办） */
    private final ConcurrentHashMap<String, Long> lastNudgeTimes = new ConcurrentHashMap<>();

    /** 团队评分记录缓存：teamId → AgentRating */
    private final ConcurrentHashMap<String, AgentRating> teamRatings = new ConcurrentHashMap<>();

    /** 全局 Agent 得分 */
    private volatile AgentScore agentScore;

    /** 队长选举的可恢复状态：一人一票、候选人范围、有效期和审计轨迹均由服务端保存。 */
    private static final long ELECTION_TTL_MS = TimeUnit.MINUTES.toMillis(30);
    private final ConcurrentHashMap<String, TeamElectionState> elections = new ConcurrentHashMap<>();

    /** 团队任务看板变更时间：teamId → 最后更新时间戳（前端轮询用） */

    /** 队长汇报待办：teamId → 请求时间戳（本轮任务已完成，等待队长向用户总结汇报） */
    private final ConcurrentHashMap<String, Long> pendingCaptainSummary = new ConcurrentHashMap<>();

    /** 队长最近一次群聊发言时间：teamId → 时间戳（用于判断队长是否已汇报） */
    private final ConcurrentHashMap<String, Long> lastCaptainPostTime = new ConcurrentHashMap<>();

    /** 队长最近一次群聊发言正文：teamId → 内容（watchdog 用结构化汇报门禁校验，UX-02） */
    private final ConcurrentHashMap<String, String> lastCaptainPostContent = new ConcurrentHashMap<>();

    /** 队长汇报催办节流：teamId → 上次催办时间戳 */
    private final ConcurrentHashMap<String, Long> lastSummaryNudge = new ConcurrentHashMap<>();

    /** 本轮评分参与成员：teamId -> Set<agentId>（评分结算时仅对参与成员更新得分，未参与的成员得分保持不变） */
    private final ConcurrentHashMap<String, java.util.Set<String>> roundParticipants = new ConcurrentHashMap<>();

    /** Durable scoring round, keyed by team. Its participant list is frozen when work completes. */
    private final ConcurrentHashMap<String, TeamScoreRound> scoreRounds = new ConcurrentHashMap<>();
    private static final long SCORE_ROUND_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(5);

    /** Team state persistence boundary; routing code only requests delayed flushes. */
    private final TeamPersistenceCoordinator persistence;

    /** 调度线程（单线程轮询） */
    private ScheduledExecutorService scheduler;
    /** worker 线程池（多线程执行 agent 任务） */
    private ExecutorService workerPool;
    /** 评分回合按 deadlineAtMs 精确结算的一次性调度；watchdog 仅兜底发现漏调度。 */
    private final java.util.Map<String, java.util.concurrent.ScheduledFuture<?>> scoreRoundSettlements =
            new java.util.concurrent.ConcurrentHashMap<>();
    @Getter
    private volatile boolean running = false;

    /** 团队消息记录 */
    public static class TeamMessage {
        public String agentId;
        public String agentName;
        public String content;
        public long timestamp;
        public String direction; // "user" = 用户发言, "agent" = 智能体回复, "system" = 系统消息
        public String streamingId; // 非 null 表示流式消息未完成，前端可据此显示打字动画
        public java.util.List<String> images; // 用户消息附带的图片路径列表（相对路径，如 uploads/xxx.jpg）
        /** 稳定消息 ID（流式更新沿用同一 ID、版本递增）；旧历史迁移时确定性补发。 */
        public String messageId = "";
        /** 消息版本：流式每次累积更新递增，最终消息与流式消息同一 ID（UX-05）。 */
        public int version = 0;
        /** 前端发送请求的关联 ID，用于乐观卡片与服务端历史一对一对账。 */
        public String clientRequestId = "";

        /** 无参构造器（Jackson 反序列化需要） */
        public TeamMessage() {}

        public TeamMessage(String agentId, String agentName, String content, long timestamp, String direction) {
            this.agentId = agentId;
            this.agentName = agentName;
            this.content = content;
            this.timestamp = timestamp;
            this.direction = direction;
        }
    }

    /** 构造带稳定 ID 与版本的新消息（UX-05：前端按 messageId 增量渲染/去重）。 */
    private static TeamMessage newTeamMessage(String agentId, String agentName, String content, String direction) {
        return newTeamMessage(agentId, agentName, content, direction, null);
    }

    private static TeamMessage newTeamMessage(String agentId, String agentName, String content,
                                              String direction, String clientRequestId) {
        TeamMessage tm = new TeamMessage(agentId, agentName, content, System.currentTimeMillis(), direction);
        tm.messageId = "m-" + UUID.randomUUID().toString().substring(0, 8);
        tm.version = 1;
        if (clientRequestId != null && !clientRequestId.isBlank()) tm.clientRequestId = clientRequestId;
        return tm;
    }

    /** Backward-compatible constructor for integrations that do not provide model settings. */
    public MultiAgentService(AgentRegistry agentRegistry,
                            TeamRegistry teamRegistry,
                            AgentMessageQueue messageQueue,
                            LLMProvider provider,
                            ToolRegistry tools,
                            SessionManager sessions,
                            String workspace,
                            int maxToolIterations,
                            int maxTokens,
                            boolean compressionEnabled,
                            String compressionModel,
                            java.util.function.BiFunction<String, String, LLMProvider> providerResolver,
                            java.util.function.Function<String, String> modelResolver,
                            boolean economyMode) {
        this(agentRegistry, teamRegistry, messageQueue, provider, tools, sessions, workspace,
                maxToolIterations, maxTokens, compressionEnabled, compressionModel,
                providerResolver, modelResolver, null, economyMode);
    }

    public MultiAgentService(AgentRegistry agentRegistry,
                            TeamRegistry teamRegistry,
                            AgentMessageQueue messageQueue,
                            LLMProvider provider,
                            ToolRegistry tools,
                            SessionManager sessions,
                            String workspace,
                            int maxToolIterations,
                            int maxTokens,
                            boolean compressionEnabled,
                            String compressionModel,
                            java.util.function.BiFunction<String, String, LLMProvider> providerResolver,
                            java.util.function.Function<String, String> modelResolver,
                            com.zl.ai.gladosclaw.config.ModelsConfig modelsConfig,
                            boolean economyMode) {
        this.agentRegistry = agentRegistry;
        this.teamRegistry = teamRegistry;
        this.concurrencyManager = new TeamConcurrencyManager(teamRegistry, modelsConfig);
        this.messageQueue = messageQueue;
        this.provider = provider;
        this.tools = tools;
        this.sessions = sessions;
        this.workspace = workspace;
        this.modelsConfig = modelsConfig;
        this.maxToolIterations = maxToolIterations > 0 ? maxToolIterations : 10;
        this.maxTokens = maxTokens > 0 ? maxTokens : 16384;
        this.defaultModel = compressionModel != null && !compressionModel.isBlank() ? compressionModel : null;
        this.providerResolver = providerResolver != null ? providerResolver : (p, m) -> provider;
        this.modelResolver = modelResolver != null ? modelResolver : (m) -> m;
        this.economyMode = economyMode;
        this.compressionEnabled = compressionEnabled;
        this.persistence = new TeamPersistenceCoordinator(teamRegistry.getTeamsDir(), teamHistory,
                privateMessages, teamRatings, teamMemories);
        this.taskBoardStore = new TaskBoardStore(teamRegistry.getTeamsDir(), persistence::lock);
        this.engineeringPlanStore = new EngineeringPlanStore(teamRegistry.getTeamsDir());
        this.teamRuns = new TeamRunCoordinator(teamRegistry.getTeamsDir());
        this.messageRouter = new AgentMessageRouter(agentRegistry, teamRegistry, messageQueue, currentTeamId::get,
                currentRootRequestId::get,
                message -> teamRuns.admit(message.getMetadata().get("teamId"),
                        message.getMetadata().get("messageKind"), message.getMetadata()),
                currentInboundMetadata::get);

        // Token 用量追踪（团队模式下所有 agent 的 LLM 调用统计）
        this.tokenUsageStore = new TokenUsageStore(workspace);

        // 创建团队 agent 会话压缩器（复用环境配置中的压缩开关和主模型）
        if (compressionEnabled && provider != null && defaultModel != null) {
            // 使用字段 this.modelResolver（已在上面回退为非空），避免 CLI 模式传入 null 参数时 NPE
            String resolvedCompressionModel = this.modelResolver.apply(defaultModel);
            int compressionContextWindow = resolveCompressionContextWindow(defaultModel, resolvedCompressionModel);
            this.summarizer = new SessionSummarizer(sessions, provider, resolvedCompressionModel,
                    compressionContextWindow, null, null);
        } else {
            this.summarizer = null;
            if (compressionEnabled) {
                logger.warn("Compression disabled: no valid compression model configured");
            }
        }

        // 注入协同消息处理器：将协同 Agent 发言实时写入团队群聊历史
        if (tools != null) {
            tools.get("collaborate").ifPresent(t -> {
                if (t instanceof CollaborateTool ct) {
                    ct.setAgentRegistry(agentRegistry);
                    ct.setCollaborationMessageHandler((agentName, content) -> {
                        String tid = currentTeamId.get();
                        if (tid != null) {
                            // 协同进度以系统消息写入群聊
                            recordSystemMessage(tid, content);
                        }
                    });
                }
            });
        }
    }

    /**
     * Resolve the context window for the model actually used by team compression.
     * The configured model may be an alias while the provider receives the resolved
     * upstream id, so check both forms before falling back to the shared default.
     */
    int resolveCompressionContextWindow(String requestedModel, String resolvedModel) {
        ModelsConfig.ModelDefinition definition = findModelDefinition(requestedModel);
        if (definition == null && resolvedModel != null && !resolvedModel.equals(requestedModel)) {
            definition = findModelDefinition(resolvedModel);
        }
        Integer configured = definition == null ? null : definition.getMaxContextSize();
        if (configured != null && configured > 0) return configured;
        return AgentConstants.DEFAULT_CONTEXT_WINDOW;
    }

    // -------------------------------------------------------------------------
    // 持久化
    // -------------------------------------------------------------------------

    private static final ObjectMapper HISTORY_MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    /**
     * 构造团队数据文件的绝对路径，并对 teamId 做安全字符集与目录边界校验（防路径遍历）。
     *
     * <p>所有直接以 teamId 拼接文件路径的调用都必须走这里，禁止字符串拼接。
     * 非法 teamId（含路径分隔符、点、冒号等）抛出 {@link IllegalArgumentException}，
     * 由上层捕获转为 400 或跳过，绝不落到文件系统。</p>
     *
     * @param teamId 团队标识符
     * @param suffix 文件名后缀（如 "-history.json"）
     * @return 规范化后的绝对路径
     * @throws IllegalArgumentException teamId 非法或解析后越出团队目录
     */
    private String teamFilePath(String teamId, String suffix) {
        if (!WebUtils.isValidIdentifier(teamId)) {
            throw new IllegalArgumentException("非法 teamId: " + teamId);
        }
        java.nio.file.Path root = java.nio.file.Paths.get(teamRegistry.getTeamsDir())
                .toAbsolutePath().normalize();
        java.nio.file.Path file = root.resolve(teamId + suffix).normalize();
        if (!file.startsWith(root)) {
            throw new IllegalArgumentException("teamId 解析越出团队目录: " + teamId);
        }
        return file.toString();
    }

    private String getHistoryFilePath(String teamId) {
        return teamFilePath(teamId, "-history.json");
    }

    private void loadTeamHistory(String teamId) {
        persistence.loadTeamHistory(teamId);
    }

    private void saveTeamHistory(String teamId) {
        persistence.schedule(teamId);
    }

    private void scheduleTeamFlush(String teamId) {
        persistence.schedule(teamId);
    }

    private void flushTeamNow(String teamId) {
        persistence.schedule(teamId);
    }

    /**
     * 热更新团队模式运行参数（由配置保存接口调用，无需重启即可生效）。
     * 传入 0/负数时保持原值（例如压缩模型未配置时）。
     */
    public void reloadRuntimeConfig(int maxToolIterations, int maxTokens,
                                    boolean compressionEnabled, boolean economyMode) {
        boolean agentRuntimeChanged = (maxToolIterations > 0 && maxToolIterations != this.maxToolIterations)
                || (maxTokens > 0 && maxTokens != this.maxTokens);
        if (maxToolIterations > 0) this.maxToolIterations = maxToolIterations;
        if (maxTokens > 0) this.maxTokens = maxTokens;
        this.compressionEnabled = compressionEnabled;
        this.economyMode = economyMode;
        if (agentRuntimeChanged) {
            agentSummarizers.values().forEach(SessionSummarizer::shutdown);
            agentSummarizers.clear();
            int invalidated = activeAgents.size();
            activeAgents.clear();
            logger.info("Invalidated cached RoleAgents after runtime config change", Map.of(
                    "count", invalidated));
        }
        logger.info("MultiAgentService runtime config updated", Map.of(
                "maxToolIterations", this.maxToolIterations,
                "maxTokens", this.maxTokens,
                "compressionEnabled", this.compressionEnabled,
                "economyMode", this.economyMode));
    }

    /** Applies the Harness team budget to regular team-agent model calls. */
    public void setTeamTokenBudget(long budgetTokens) {
        this.teamTokenBudget = Math.max(0, budgetTokens);
        teamBudgetLedger.setBudgetTokens(this.teamTokenBudget);
    }

    /** Shares the same team-generation ledger with temporary subagents. */
    public void setTeamTokenBudgetLedger(TeamTokenBudgetLedger ledger) {
        if (ledger == null) throw new IllegalArgumentException("shared team token ledger is required");
        this.teamBudgetLedger = ledger;
        this.teamBudgetLedger.setBudgetTokens(teamTokenBudget);
    }

    public void setStageBudgetLimits(ExecutionStageBudget.Limits limits) {
        this.stageBudgetLimits = limits == null ? ExecutionStageBudget.Limits.unlimited(0) : limits;
    }

    /** Shares top-level/team fairness with the owning AgentRuntime. */
    public void setFairTaskDispatcher(FairTaskDispatcher dispatcher) {
        if (dispatcher == null) {
            throw new IllegalArgumentException("runtime team service requires a shared fair dispatcher");
        }
        this.fairTaskDispatcher = dispatcher;
        this.standaloneScheduling = false;
    }

    /** Exposes the scheduling boundary so an embedded service cannot claim runtime-wide fairness. */
    public Map<String, Object> schedulingDiagnostics() {
        FairTaskDispatcher dispatcher = fairTaskDispatcher;
        return Map.of(
                "mode", standaloneScheduling ? "standalone" : "runtime-shared",
                "sharedDispatcher", !standaloneScheduling,
                "dispatcherIdentity", dispatcher == null
                        ? "none" : Integer.toHexString(System.identityHashCode(dispatcher)),
                "fairnessScope", standaloneScheduling ? "team-service-only" : "runtime-wide");
    }

    public long getTeamTokenUsage(String teamId) {
        TeamRunCoordinator.Snapshot run = teamRuns.get(teamId);
        String key = teamBudgetKey(teamId, run == null ? 1 : run.generation);
        return teamBudgetLedger.getUsage(teamId, run == null ? 1 : run.generation);
    }

    private boolean consumeTeamBudget(long tokens) {
        String teamId = currentTeamId.get();
        if (teamId == null || teamId.isBlank() || tokens <= 0) return true;
        TeamRunCoordinator.Snapshot run = teamRuns.get(teamId);
        String key = teamBudgetKey(teamId, run == null ? 1 : run.generation);
        return teamBudgetLedger.tryConsume(teamId, run == null ? 1 : run.generation, tokens);
    }

    private static String teamBudgetKey(String teamId, long generation) {
        return teamId + ":" + Math.max(1, generation);
    }

    /** Updates automatic compression thresholds for existing team sessions. */
    public void setCompressionThresholds(int tokenPercentage) {
        if (summarizer != null) {
            summarizer.configureThresholds(tokenPercentage);
        }
        agentSummarizers.values().forEach(value -> value.configureThresholds(tokenPercentage));
    }

    /** Updates summary retention and detail level for existing team sessions. */
    public void setCompressionPolicy(int retainCount, String compressionIntensity) {
        if (summarizer != null) {
            summarizer.configureCompressionPolicy(retainCount, compressionIntensity);
        }
        agentSummarizers.values().forEach(value -> value.configureCompressionPolicy(retainCount, compressionIntensity));
    }

    /**
     * 注入安全审批服务（通常为 AgentRuntime 持有的共享实例），
     * 使团队 Agent 的工具调用在越界/敏感操作时能创建待审批请求并弹出用户审批窗口。
     */
    public void setSecurityApprovalService(SecurityApprovalService service) {
        this.securityApprovalService = service;
        // 已缓存的 RoleAgent 重新注入，避免新建 Agent 前审批能力缺失
        activeAgents.values().forEach(ra -> ra.getReActExecutor().setSecurityApprovalService(service));
    }

    /**
     * 注入问询服务，并安装"团队成员 → 发起人"的路由解析器。
     *
     * <p>团队成员的会话键是 {@code agent:<id>}，而问询应当由发起这轮团队任务的人类作答。
     * 这里把解析器装到 {@link com.zl.ai.gladosclaw.agent.UserQuestionService} 上，
     * 于是成员 Agent 调用 {@code ask_user} 时，问询会自动带上发起人会话。</p>
     */
    public void setUserQuestionService(com.zl.ai.gladosclaw.agent.UserQuestionService service) {
        this.userQuestionService = service;
        if (service != null) {
            service.setOriginResolver(this::resolveQuestionOrigin);
        }
    }

    /**
     * 把发起问询的会话解析成应当作答的人类会话。
     *
     * <p>{@code agent:<id>} → 该成员所属团队本轮的发起人；查不到时退回原会话，
     * 由 UserQuestionService 按"主对话"处理（不会把问题丢掉）。</p>
     */
    private String resolveQuestionOrigin(String sessionKey) {
        if (sessionKey == null || !sessionKey.startsWith("agent:")) {
            return sessionKey;
        }
        String agentId = sessionKey.substring("agent:".length());
        for (TeamDefinition team : teamRegistry.getTeamsForAgent(agentId)) {
            String origin = teamOriginSessions.get(team.getId());
            if (origin != null && !origin.isBlank()) {
                return origin;
            }
        }
        return sessionKey;
    }

    /** 注入"模型是否支持识图"判断函数（输入模型展示名，输出是否支持多模态） */
    public void setVisionSupportChecker(java.util.function.Function<String, Boolean> checker) {
        this.visionSupportChecker = checker;
    }

    /** 标记成员本轮参与过讨论/工作（评分结算时据此决定是否更新其得分） */
    private void markRoundParticipant(String teamId, String agentId) {
        if (teamId == null || agentId == null) return;
        synchronized (persistence.lock(teamId)) {
            roundParticipants.computeIfAbsent(teamId, k -> ConcurrentHashMap.newKeySet()).add(agentId);
        }
    }

    // -------------------------------------------------------------------------
    // 生命周期
    // -------------------------------------------------------------------------

    /**
     * 启动后台消息处理循环。
     */
    public void start() {
        if (running) return;
        running = true;

        // 调度器必须先于恢复流程创建：restoreScoreRound 会为仍 OPEN 的回合恢复
        // deadline 精确结算调度，调度器为 null 时该调度会被静默丢弃（VT-03）。
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "multiagent-sched");
            t.setDaemon(true);
            return t;
        });

        // 加载所有团队的历史消息和私聊记录
        for (TeamDefinition team : teamRegistry.listAll()) {
            loadTeamHistory(team.getId());
            loadPrivateMessages(team.getId());
            restoreElection(team.getId());
            restoreScoreRound(team.getId());
            TaskBoard board = loadTaskBoard(team.getId());
            boolean hasPersistedWork = !board.getPendingAndActive().isEmpty()
                    || messageQueue.countByMetadata("teamId", team.getId()) > 0;
            TeamRunCoordinator.Snapshot state = teamRuns.initialize(team.getId(), hasPersistedWork);
            if (hasPersistedWork && state.status != TeamRunCoordinator.Status.RUNNING) {
                // Old agent chatter is not a resumable task. It is intentionally
                // discarded at the recovery boundary to prevent a restart storm.
                int removed = messageQueue.clearByMetadata("teamId", team.getId());
                logger.warn("Team requires explicit recovery; discarded stale messages", Map.of(
                        "teamId", team.getId(), "removedMessages", removed,
                        "status", state.status.name()));
            }
        }

        // worker 池：多线程并行执行 agent 任务
        int workers = Math.max(4, Runtime.getRuntime().availableProcessors());
        workerPool = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "multiagent-worker");
            t.setDaemon(true);
            return t;
        });

        scheduler.scheduleWithFixedDelay(
                () -> runScheduledTask("message polling", this::pollAndProcess),
                1, POLL_INTERVAL_SEC, TimeUnit.SECONDS);

        // 任务看护线程：每 5 分钟检查卡住的任务
        taskWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "multiagent-watchdog");
            t.setDaemon(true);
            return t;
        });
        taskWatchdog.scheduleWithFixedDelay(
                () -> runScheduledTask("task watchdog", this::watchdogCheck),
                5, 5, TimeUnit.MINUTES);

        persistence.start();

        logger.info("MultiAgentService started", Map.of(
                "pollIntervalSec", POLL_INTERVAL_SEC, "workerThreads", workers));
    }

    /**
     * 停止后台消息处理循环。
     */
    public void stop() {
        running = false;
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        if (workerPool != null) {
            workerPool.shutdownNow();
            workerPool = null;
        }
        if (taskWatchdog != null) {
            taskWatchdog.shutdownNow();
            taskWatchdog = null;
        }
        persistence.stopAndFlush();
        agentSummarizers.values().forEach(SessionSummarizer::shutdown);
        agentSummarizers.clear();
        // 将所有活跃智能体状态重置为空闲
        activeAgents.keySet().forEach(id -> {
            AgentDefinition agent = agentRegistry.get(id);
            if (agent != null && "busy".equals(agent.getStatus())) {
                agent.setIdleIfBusy();
            }
        });
        activeAgents.clear();
        logger.info("MultiAgentService stopped");
    }

    // -------------------------------------------------------------------------
    // 后台轮询
    // -------------------------------------------------------------------------

    /**
     * 轮询所有智能体，检查待处理消息并处理。
     */
    private void pollAndProcess() {
        if (!running) return;

        long now = System.currentTimeMillis();
        for (TeamDefinition team : teamRegistry.listAll()) {
            drainTaskOutbox(team.getId());
        }
        List<AgentDefinition> agents = agentRegistry.listAll();
        for (AgentDefinition agent : agents) {
            if (!messageQueue.hasPending(agent.getId())) {
                deliveryAlertTimes.remove(agent.getId());
                continue;
            }

            // 先检查队列中最早消息的等待时间；busy/offline 状态也可能有积压消息。
            checkMessageDeliveryTimeout(agent, now);

            // 跳过正在处理或已离线的智能体
            if ("busy".equals(agent.getStatus())) {
                continue;
            }
            if ("offline".equals(agent.getStatus())) {
                continue; // 离线 agent 不处理消息，消息保留在队列中
            }

            // Claim before submitting.  The previous code set busy inside the
            // worker, leaving a scheduling window where several poll cycles
            // could submit the same cached RoleAgent concurrently.
            synchronized (agent) {
                if ("busy".equals(agent.getStatus()) || "offline".equals(agent.getStatus())) {
                    continue;
                }
                agent.setStatus("busy");
            }

            // 提交到 worker 池并行处理
            final String agentId = agent.getId();
            Runnable work = () -> {
                    try {
                        processAgentMessages(agentId);
                    } catch (Exception e) {
                        logger.error("Error processing agent messages", Map.of(
                                "agentId", agentId, "error", e.getMessage()));
                        AgentDefinition ag = agentRegistry.get(agentId);
                        if (ag != null) ag.setIdleIfBusy();
                    }
                };
            try {
                FairTaskDispatcher dispatcher = fairTaskDispatcher;
                if (dispatcher != null) {
                    dispatcher.enqueue("team-message-" + UUID.randomUUID(), agentId, work);
                } else {
                    workerPool.submit(work);
                }
            } catch (RuntimeException e) {
                agent.setIdleIfBusy();
                logger.error("Failed to submit agent work", Map.of(
                        "agentId", agentId, "error", e.getMessage() == null
                                ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
    }

    /** ScheduledExecutorService silently cancels periodic work after an uncaught exception. */
    private void runScheduledTask(String name, Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            logger.error("Multi-agent " + name + " failed; next cycle will continue", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /**
     * 检查队列中最早消息的等待时间。使用消息自身 timestamp，避免 busy 分支
     * 清除 Agent 级时间戳后导致积压消息永远不触发告警。
     */
    private void checkMessageDeliveryTimeout(AgentDefinition agent, long now) {
        List<AgentMessageQueue.QueuedMessage> pending = messageQueue.peekAll(agent.getId());
        if (pending.isEmpty()) {
            deliveryAlertTimes.remove(agent.getId());
            return;
        }

        long oldestTimestamp = pending.stream()
                .mapToLong(AgentMessageQueue.QueuedMessage::getTimestamp)
                .min()
                .orElse(now);
        if (now - oldestTimestamp <= DELIVERY_TIMEOUT_MS) return;

        Long lastAlert = deliveryAlertTimes.get(agent.getId());
        if (lastAlert != null && now - lastAlert <= DELIVERY_TIMEOUT_MS) return;

        // UX-03：按消息真实 team 归属投影，只提醒积压消息实际所属且仍在运行的团队；
        // 不再把同一 Agent 的积压广播到它参与的所有团队，暂停/取消/恢复待处理的团队不提醒。
        java.util.Set<String> alertTeams = new java.util.LinkedHashSet<>();
        for (AgentMessageQueue.QueuedMessage message : pending) {
            String teamId = message.getMetadata().get("teamId");
            if (teamId != null && !teamId.isBlank()) alertTeams.add(teamId);
        }
        for (String teamId : alertTeams) {
            if (!teamRuns.isRunning(teamId)) continue;
            TeamDefinition team = teamRegistry.get(teamId);
            if (team == null) continue;
            String leaderId = team.getLeaderId();
            if (leaderId != null && !leaderId.isBlank()) {
                recordSystemMessage(teamId,
                        "⏰ 消息发送给 " + agent.getName() + " 已超过 60 秒未处理，请队长检查并重新发送");
            }
        }
        if (!alertTeams.isEmpty()) deliveryAlertTimes.put(agent.getId(), now);
    }

    /**
     * 消费并处理指定智能体的所有待处理消息。
     */
    private void processAgentMessages(String agentId) {
        AgentDefinition agentDef = agentRegistry.get(agentId);
        if (agentDef == null) return;

        List<AgentMessageQueue.QueuedMessage> messages = messageQueue.dequeueBatch(agentId, MAX_MESSAGES_PER_AGENT_POLL);
        if (messages.isEmpty()) {
            agentDef.setIdleIfBusy();
            return;
        }

        // VT-04：历史系统控制消息若缺少权威 teamId，直接进入 DLQ，不能从 root 或成员关系猜团队。
        messageQueue.deadLetterMissingTeamContext(agentId, messages);
        messages = messages.stream().filter(message ->
                !("system".equals(message.getSenderAgentId())
                        && !message.getMetadata().getOrDefault("messageKind", "").isBlank()
                        && !message.getMetadata().containsKey("teamId"))).toList();
        if (messages.isEmpty()) {
            agentDef.setIdleIfBusy();
            return;
        }

        logger.info("Processing agent messages", Map.of(
                "agentId", agentId,
                "agentName", agentDef.getName(),
                "messageCount", messages.size()));

        // 检查智能体配置是否有效
        if (!agentDef.isConfigValid()) {
            logger.warn("Agent config invalid, skipping message processing", Map.of(
                    "agentId", agentId, "agentName", agentDef.getName()));
            for (AgentMessageQueue.QueuedMessage msg : messages) {
                String teamId = msg.getMetadata().get("teamId");
                if (teamId != null) {
                    recordSystemMessage(teamId,
                            "🚫 " + agentDef.getName() + " 配置无效（未设置模型或提供商），暂不可用，已跳过消息处理。");
                }
                // Configuration errors are recoverable after an operator fixes
                // the agent. Preserve the claim with bounded retry/DLQ semantics.
                messageQueue.nack(agentId, msg.getMessageId(), "agent configuration is invalid");
            }
            agentDef.setIdleIfBusy();
            return;
        }

        // 获取或创建 RoleAgent。
        // 创建失败必须对本批全部已 claim 消息立即 nack，否则消息会一直滞留 inflight，
        // 只能等 lease 到期或进程重启才被回收（P1：RoleAgent 创建失败的消息 claim 处理不完整）。
        RoleAgent roleAgent;
        try {
            roleAgent = getOrCreateRoleAgent(agentDef);
        } catch (Exception e) {
            String error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            logger.error("Failed to create RoleAgent, nacking all claimed messages", Map.of(
                    "agentId", agentId, "agentName", agentDef.getName(),
                    "messageCount", messages.size(), "error", error));
            for (AgentMessageQueue.QueuedMessage msg : messages) {
                messageQueue.nack(agentId, msg.getMessageId(), "role agent creation failed: " + error);
            }
            agentDef.setIdleIfBusy();
            return;
        }

        // 逐条处理消息
        for (AgentMessageQueue.QueuedMessage msg : messages) {
            String teamId = msg.getMetadata().get("teamId");
            if (teamId != null && !teamRuns.isProcessable(teamId, msg.getMetadata())) {
                // A paused/cancelled/old-generation message must never reach an
                // LLM. Acking here removes it from inflight without retrying it.
                messageQueue.ack(agentId, msg.getMessageId());
                logger.info("Discarded message from inactive team run", Map.of(
                        "teamId", teamId, "agentId", agentId,
                        "messageId", msg.getMessageId()));
                continue;
            }
            try {
                // 设置当前团队上下文（供 CollaborateTool 回调写入群聊历史）
                if (teamId != null) {
                    currentTeamId.set(teamId);
                    // 仅用户消息或系统消息时发送"正在分析"通知；agent 间私聊不刷屏
                    boolean isUserFacing = msg.getSenderAgentId() == null
                            || "web".equals(msg.getSenderAgentId())
                            || "user".equals(msg.getSenderAgentId())
                            || "system".equals(msg.getSenderAgentId())
                            || "main".equals(msg.getSenderAgentId());
                    if (isUserFacing) {
                        recordSystemMessage(teamId, "🤖 " + agentDef.getName() + " 正在分析消息...");
                    }
                }
                // 设置当前线程的 agent 上下文（供 rate_agent / vote_leader 等工具识别操作者；
                // 多 worker 并发处理时必须用线程局部精确定位，而非扫描 busy 状态）
                currentAgentId.set(agentId);
                currentRootRequestId.set(msg.getMetadata().get("rootRequestId"));
                currentInboundMetadata.set(new HashMap<>(msg.getMetadata()));
                currentInboundMessageId.set(msg.getMessageId());
                TeamConcurrencyManager.setCurrentTeamId(teamId);
                if ("false".equals(msg.getMetadata().get("requiresReply"))) {
                    recordSystemMessage(teamId, "已投递任务事件：" + msg.getMetadata().getOrDefault("eventType", "CONTROL"));
                    messageQueue.ack(agentId, msg.getMessageId());
                    continue;
                }
                String prompt = buildProcessingPrompt(msg, agentDef);
                ReasoningSelection reasoningSelection = resolveMessageReasoning(msg, agentDef);
                // 请求级权威上下文：真实发起人 + 有效安全策略 + 本轮执行根 ID。
                // 镜像主对话 ProviderManager.acquireExecution 的 turn 上下文构造。
                ToolInvocationPolicy turnPolicy = resolveMessageSecurityPolicy(msg);
                String actorId = msg.getMetadata().get("actorId");
                String rootExecutionId = msg.getMetadata().get(SecurityApprovalService.META_ROOT_EXECUTION_ID);
                if (rootExecutionId == null || rootExecutionId.isBlank()) {
                    // 旧消息无固化执行根：保持每次随机（回退现行为）。
                    rootExecutionId = "turn-" + UUID.randomUUID();
                }
                var turnContext = roleAgent.getReActExecutor()
                        .buildTeamTurnContext(turnPolicy, actorId, rootExecutionId, teamId);
                String response = reasoningSelection == null
                        ? roleAgent.answer(prompt, turnContext)
                        : roleAgent.answer(prompt, reasoningSelection, turnContext);

                // The operator may pause/cancel while the LLM call is in flight.
                // Do not persist or route a late response into a new run.
                if (teamId != null && !teamRuns.isProcessable(teamId, msg.getMetadata())) {
                    messageQueue.ack(agentId, msg.getMessageId());
                    logger.info("Discarded late response from inactive team run", Map.of(
                            "teamId", teamId, "agentId", agentId,
                            "messageId", msg.getMessageId()));
                    continue;
                }

                if (!agentRegistry.exists(agentId)) {
                    messageQueue.ack(agentId, msg.getMessageId());
                    logger.info("Discarded response from removed agent", Map.of(
                            "agentId", agentId, "messageId", msg.getMessageId()));
                    continue;
                }

                if (response == null || response.isBlank()) {
                    messageQueue.nack(agentId, msg.getMessageId(), "agent returned an empty response");
                    continue;
                }

                // 只要产生了任何响应（含 [SKIP]），即视为参与本轮讨论
                markRoundParticipant(teamId, agentId);

                // 智能体判断无需回复 → 不记录、不展示
                // 只检查头尾：[SKIP] 可能在开头（纯跳过）或末尾（解释后跳过）
                String trimmed = response.trim();
                String upper = trimmed.toUpperCase();
                if (upper.startsWith("[SKIP]") || upper.endsWith("[SKIP]")
                        || trimmed.startsWith("[跳过]") || trimmed.endsWith("[跳过]")
                        || "无需回复".equals(trimmed) || "NO_ACTION".equalsIgnoreCase(trimmed)) {
                    logger.debug("Agent skipped response", Map.of("agentId", agentId));
                    recordPerformanceEvent(teamId, agentId, "skip");
                    messageQueue.ack(agentId, msg.getMessageId());
                    continue;
                }

                // 保存到会话历史
                sessions.addMessage(agentDef.getSessionKey(), "assistant", response);

                // 解析响应中的路由标签并转发（携带当前消息跳数，限制互相@轮数）
                String cleanResponse = processAgentResponse(agentId, response, msg.getHopCount());

                // 剥离路由标签后，再次检查是否为跳过标记
                // （场景：AI 在路由标签后附加 [SKIP]，如 "[@agentB: xxx]\n[SKIP]"）
                if (cleanResponse == null || cleanResponse.isBlank()) {
                    messageQueue.ack(agentId, msg.getMessageId());
                    continue;
                }
                String cleanTrimmed = cleanResponse.trim();
                String cleanUpper = cleanTrimmed.toUpperCase();
                if (cleanUpper.startsWith("[SKIP]") || cleanUpper.endsWith("[SKIP]")
                        || cleanTrimmed.startsWith("[跳过]") || cleanTrimmed.endsWith("[跳过]")
                        || "无需回复".equals(cleanTrimmed) || "NO_ACTION".equalsIgnoreCase(cleanTrimmed)) {
                    logger.debug("Agent skipped response after tag stripping", Map.of("agentId", agentId));
                    messageQueue.ack(agentId, msg.getMessageId());
                    continue;
                }

                // 判断消息来源：用户/系统 → 群聊回复；其他 Agent → 私聊回复
                boolean isPrivateReply = msg.getSenderAgentId() != null
                        && !"system".equals(msg.getSenderAgentId())
                        && !"main".equals(msg.getSenderAgentId())
                        && !"web".equals(msg.getSenderAgentId())
                        && !"user".equals(msg.getSenderAgentId());

                if (isPrivateReply) {
                    // Agent 间私聊：写入私聊存储（按团队隔离），不回显到群聊
                    recordPrivateMessage(teamId, agentId, agentDef.getName(),
                            msg.getSenderAgentId(), cleanResponse);
                } else {
                    // 用户消息的回复：写入群聊历史
                    recordTeamHistory(agentId, agentDef.getName(), cleanResponse, "agent");
                    saveTeamHistory(teamId);
                }

                // 仅接受结构化、带 taskId 的完成声明；自然语言不能改变服务端状态。
                if (teamId != null) completeStructuredTaskClaim(teamId, agentId, agentDef.getName(), response,
                        msg.getMetadata().get("taskId"));

                // 队长群聊发言 → 检测是否已向用户完成总结汇报（置于任务追踪之后，
                // 保证队长若在汇报中又派新任务，任务已先落到看板，不会误判本轮结束）
                if (teamId != null && !isPrivateReply) {
                    onCaptainGroupMessage(teamId, agentId);
                }

                messageQueue.ack(agentId, msg.getMessageId());

                // 检查是否需要压缩该 agent 的会话上下文（使用 RoleAgent 的 session key，
                // 而非 AgentDefinition 的 session key；前者存有完整对话历史）
                // 受 compressionEnabled 开关动态控制（热更新后即时生效）
                SessionSummarizer agentSummarizer = compressionEnabled
                        ? agentSummarizers.get(agentId) : null;
                if (agentSummarizer == null && compressionEnabled) agentSummarizer = summarizer;
                if (agentSummarizer != null) {
                    try {
                        agentSummarizer.maybeSummarize(roleAgent.getSessionKey());
                    } catch (Exception e) {
                        logger.warn("Context compression failed (non-fatal)",
                                Map.of("agentId", agentId, "error", e.getMessage()));
                    }
                }

                // 响应成功，重置连续失败计数
                agentDef.resetConsecutiveFailures();

                logger.info("Agent message processed", Map.of(
                        "agentId", agentId,
                        "responseLength", response.length(),
                        "hasTags", BracketTagParser.hasTags(response)));
            } catch (Exception e) {
                logger.error("Agent processing failed for message", Map.of(
                        "agentId", agentId,
                        "messageId", msg.getMessageId(),
                        "error", e.getMessage()));
                // Retry transient failures through the queue state machine;
                // repeated failures are retained in the agent's DLQ.
                messageQueue.nack(agentId, msg.getMessageId(),
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                // 记录失败次数
                int failures = agentDef.incrementConsecutiveFailures();
                if (failures >= 3 && !"offline".equals(agentDef.getStatus())) {
                    agentDef.setStatus("offline");
                    logger.warn("Agent marked offline after 3 consecutive failures", Map.of(
                            "agentId", agentId, "agentName", agentDef.getName()));
                    // 通知所属团队（群聊系统消息，agent 通过上下文感知即可）
                    if (teamId != null) {
                        recordSystemMessage(teamId,
                                "🚫 " + agentDef.getName() + " 已离线，连续 3 次响应失败，可能已无法正常响应。");
                    } else {
                        List<TeamDefinition> agentTeams = teamRegistry.getTeamsForAgent(agentId);
                        for (TeamDefinition t : agentTeams) {
                            recordSystemMessage(t.getId(),
                                    "🚫 " + agentDef.getName() + " 已离线，连续 3 次响应失败，可能已无法正常响应。");
                        }
                    }
                }
                // 清理未完成的流式消息
                if (teamId != null) {
                    List<TeamMessage> hist = teamHistory.get(teamId);
                    if (hist != null) {
                        synchronized (hist) {
                            hist.removeIf(m -> m.streamingId != null);
                        }
                    }
                }
            } finally {
                currentTeamId.remove();
                currentRootRequestId.remove();
                currentInboundMetadata.remove();
                currentInboundMessageId.remove();
                TeamConcurrencyManager.clearCurrentTeamId();
                currentAgentId.remove();
            }
        }

        // 恢复为空闲
        agentDef.setIdleIfBusy();
        logger.info("Agent finished processing", Map.of(
                "agentId", agentId,
                "processedCount", messages.size()));
    }

    /**
     * 获取或创建智能体的 RoleAgent 实例。
     */
    private RoleAgent getOrCreateRoleAgent(AgentDefinition agentDef) {
        return activeAgents.computeIfAbsent(agentDef.getId(), id -> {
            AgentRole role = agentDef.toAgentRole();
            String model = (agentDef.getModel() != null && !agentDef.getModel().isBlank())
                    ? agentDef.getModel()
                    : (defaultModel != null ? defaultModel : "unknown");
            // 使用 agent 配置的 provider（优先 agent 显式配置，其次从模型反查）
            String agentProviderName = agentDef.getProvider() != null && !agentDef.getProvider().isBlank()
                    ? agentDef.getProvider() : null;
            // 解析模型名为 API 实际识别的名称（如 deepseek-v4-flash → deepseek_v4_flash）
            String resolvedModel = modelResolver.apply(model);
            // 将解析后的实际模型名写回 role，确保 RoleAgent 构造函数使用实际模型名而非展示名
            role.withModel(resolvedModel);
            LLMProvider agentProvider = providerResolver.apply(agentProviderName, resolvedModel);
            String providerName = agentProvider != null ? agentProvider.getName() : null;
            logger.info("Resolved provider for agent", Map.of(
                    "agentId", agentDef.getId(),
                    "configuredProvider", agentProviderName != null ? agentProviderName : "null",
                    "configuredModel", model,
                    "resolvedModel", !resolvedModel.equals(model) ? resolvedModel : model,
                    "resolvedProvider", providerName != null ? providerName : "null"));
            // 使用环境配置中的 maxToolIterations 和 maxTokens，而非硬编码值
            // 根据 team agent 绩效动态调整迭代预算
            int effectiveMaxIter = maxToolIterations;
            String teamId = currentTeamId.get();
            if (teamId != null) {
                TeamMemory.Performance perf = getAgentPerformance(teamId, agentDef.getId());
                if (perf != null && perf.needsIterReduction()) {
                    effectiveMaxIter = Math.max(5, maxToolIterations / 2); // 至少 5 轮
                    logger.debug("Reducing iter budget for agent",
                            Map.of("agentId", agentDef.getId(), "original", maxToolIterations,
                                    "reduced", effectiveMaxIter, "consecutiveIssues", perf.consecutiveIssues));
                }
            }
            // 包装文件工具：团队操作时发出系统通知
            ToolRegistry wrappedTools = wrapFileToolsForTeam(tools, agentDef.getId(), agentDef.getName());
            RoleAgent ra = new RoleAgent(role, agentProvider, wrappedTools, sessions, resolvedModel, effectiveMaxIter,
                    "multiagent-" + agentDef.getId(), 0, null, maxTokens, providerName);
            ModelsConfig.ModelDefinition modelDefinition = findModelDefinition(model);
            if (modelDefinition != null) {
                int modelContextWindow = modelDefinition.getMaxContextSize() != null
                        && modelDefinition.getMaxContextSize() > 0
                        ? modelDefinition.getMaxContextSize() : AgentConstants.DEFAULT_CONTEXT_WINDOW;
                ra.getReActExecutor().setModelContextWindow(modelContextWindow);
                ra.getReActExecutor().setContextWindowSource(
                        modelDefinition.getMaxContextSize() != null && modelDefinition.getMaxContextSize() > 0
                                ? "configured" : "fallback");
                ra.getReActExecutor().setModelSnapshot(model, modelDefinition.isSupportsVision());
                ra.getReActExecutor().setReasoningProtocol(modelDefinition.getThinkingProtocol());
                ra.getReActExecutor().setReasoningLevel(
                        modelDefinition.resolveThinkingLevel(modelDefinition.getThinkingDefaultLevel()));
                if (compressionEnabled && agentProvider != null) {
                    agentSummarizers.computeIfAbsent(agentDef.getId(), ignored ->
                            new SessionSummarizer(sessions, agentProvider, resolvedModel,
                                    modelContextWindow, null, null));
                }
            }
            // 注入 Token 用量追踪
            if (tokenUsageStore != null) {
                ra.getReActExecutor().setTokenUsageStore(tokenUsageStore);
            }
            // 注入安全审批服务，使团队 Agent 的越界/敏感工具调用能创建待审批请求并弹出用户审批窗口
            if (securityApprovalService != null) {
                ra.getReActExecutor().setSecurityApprovalService(securityApprovalService);
            }
            ra.getReActExecutor().setTokenBudgetController(new com.zl.ai.gladosclaw.agent.ReActExecutor.TokenBudgetController() {
                @Override public boolean tryConsume(long tokens) { return consumeTeamBudget(tokens); }
                @Override public TokenReservation reserve(long estimate) {
                    String teamId = currentTeamId.get();
                    TeamRunCoordinator.Snapshot run = teamId == null ? null : teamRuns.get(teamId);
                    TeamTokenBudgetLedger.Reservation reservation = teamBudgetLedger.tryReserve(
                            teamId, run == null ? 1 : run.generation, estimate);
                    return new TokenReservation(reservation, reservation.accepted(), estimate);
                }
                @Override public boolean settle(TokenReservation reservation, long actual) {
                    return teamBudgetLedger.settle((TeamTokenBudgetLedger.Reservation) reservation.handle(), actual);
                }
                @Override public boolean settle(TokenReservation reservation, long actual, boolean usageKnown) {
                    return teamBudgetLedger.settle((TeamTokenBudgetLedger.Reservation) reservation.handle(), actual, usageKnown);
                }
                @Override public void release(TokenReservation reservation) {
                    teamBudgetLedger.release((TeamTokenBudgetLedger.Reservation) reservation.handle());
                }
            });
            boolean stageBudgetConfigured = stageBudgetLimits.maxModelRequests() > 0
                    || stageBudgetLimits.modelTokenBudget() > 0 || stageBudgetLimits.maxToolCalls() > 0
                    || stageBudgetLimits.toolExecutionBudgetMs() > 0 || stageBudgetLimits.maxRetries() != 5
                    || stageBudgetLimits.modelRequestTimeoutMs() > 0 || stageBudgetLimits.approvalTimeoutMs() > 0
                    || stageBudgetLimits.approvalTotalBudgetMs() > 0;
            ra.getReActExecutor().setStageBudget(new ExecutionStageBudget(stageBudgetConfigured
                    ? stageBudgetLimits : ExecutionStageBudget.Limits.unlimited(effectiveMaxIter)));
            return ra;
        });
    }

    /** Builds the per-message effective tool policy: environment base + request security override. */
    private ToolInvocationPolicy resolveMessageSecurityPolicy(AgentMessageQueue.QueuedMessage message) {
        if (securityApprovalService == null) return null;
        // 入队时固化快照优先：消费前环境改变（如 MANUAL→FULL_AUTO）不得追溯旧任务（TS-02）。
        ToolInvocationPolicy fromSnapshot = securityApprovalService.policyFromSnapshot(
                workspace, message.getMetadata());
        if (fromSnapshot != null) return fromSnapshot;
        ToolInvocationPolicy base = securityApprovalService.buildBasePolicy(workspace);
        String modeStr = message.getMetadata().get("securityApprovalMode");
        String accessStr = message.getMetadata().get("securityFileAccess");
        if (modeStr == null && accessStr == null) return base;
        SecuritySelection selection = new SecuritySelection(
                modeStr == null || modeStr.isBlank() ? null
                        : AgentSecurityConfig.ApprovalMode.valueOf(modeStr),
                accessStr == null || accessStr.isBlank() ? null
                        : AgentSecurityConfig.FileAccessScope.valueOf(accessStr));
        return applySecuritySelection(base, selection);
    }

    private static ToolInvocationPolicy applySecuritySelection(ToolInvocationPolicy base,
                                                                SecuritySelection selection) {
        if (selection == null) return base;
        return new ToolInvocationPolicy(base.allowedTools(), base.deniedTools(), base.networkAllowed(),
                base.processAllowed(), base.sandboxPolicy(),
                selection.approvalMode() == null ? base.approvalMode() : selection.approvalMode(),
                selection.fileAccess() == null ? base.fileAccess() : selection.fileAccess(),
                base.approvalPolicyVersion(), base.channelSecurity());
    }

    private ReasoningSelection resolveMessageReasoning(AgentMessageQueue.QueuedMessage message,
                                                       AgentDefinition agentDef) {
        String enabledValue = message.getMetadata().get("reasoningEnabled");
        if (enabledValue == null) return null;
        boolean enabled = Boolean.parseBoolean(enabledValue);
        String requestedLevel = message.getMetadata().getOrDefault("reasoningLevel", "");
        if (!enabled) return new ReasoningSelection(false, requestedLevel);
        ModelsConfig.ModelDefinition definition = findModelDefinition(agentDef.getModel());
        if (definition == null || definition.getThinkingLevels().isEmpty()) {
            return new ReasoningSelection(false, "");
        }
        return new ReasoningSelection(true, definition.resolveThinkingLevel(requestedLevel));
    }

    private ModelsConfig.ModelDefinition findModelDefinition(String requestedModel) {
        if (modelsConfig == null || requestedModel == null || requestedModel.isBlank()) return null;
        Map<String, ModelsConfig.ModelDefinition> definitions = modelsConfig.getDefinitions();
        ModelsConfig.ModelDefinition definition = definitions.get(requestedModel);
        if (definition == null) definition = definitions.get(requestedModel.replace('-', '_'));
        if (definition == null) definition = definitions.get(requestedModel.replace('_', '-'));
        if (definition == null) {
            definition = definitions.values().stream()
                    .filter(candidate -> requestedModel.equals(candidate.getModel()))
                    .findFirst().orElse(null);
        }
        return definition;
    }

    /**
     * 构建给智能体处理的消息提示。
     */
    private String buildProcessingPrompt(AgentMessageQueue.QueuedMessage msg, AgentDefinition agentDef) {
        // 确保工作空间目录存在
        java.nio.file.Path wsPath = java.nio.file.Paths.get(
                agentDef.getWorkspacePath() != null ? agentDef.getWorkspacePath()
                        : workspace + "/agents/" + agentDef.getId());
        try {
            java.nio.file.Files.createDirectories(wsPath);
        } catch (java.io.IOException ignored) { }

        StringBuilder sb = new StringBuilder();

        // 确定当前消息所属的团队
        String msgTeamId = msg.getMetadata().get("teamId");
        TeamDefinition currentTeam = null;
        if (msgTeamId != null) {
            currentTeam = teamRegistry.get(msgTeamId);
        }
        if (currentTeam == null) {
            List<TeamDefinition> agentTeams = teamRegistry.getTeamsForAgent(agentDef.getId());
            if (!agentTeams.isEmpty()) {
                currentTeam = agentTeams.get(0);
            }
        }

        boolean isLeader = currentTeam != null
                && agentDef.getId().equals(currentTeam.getLeaderId());

        // ============================================================
        // 第一部分：静态内容（缓存友好，每次请求基本不变）
        // ============================================================

        // 1. 身份定义
        sb.append("## 你的身份\n\n");
        sb.append("你是 **").append(agentDef.getName()).append("**。\n");
        if (agentDef.getDescription() != null && !agentDef.getDescription().isBlank()) {
            sb.append(agentDef.getDescription()).append("\n");
        }
        sb.append("\n");

        // 2. 团队信息 + 工作空间
        if (currentTeam != null) {
            sb.append("## 当前团队：").append(currentTeam.getName()).append("\n\n");
            java.nio.file.Path teamWsPath = java.nio.file.Paths.get(
                    workspace, "teams", currentTeam.getId());
            try {
                java.nio.file.Files.createDirectories(teamWsPath);
            } catch (java.io.IOException ignored) { }
            sb.append("当前是**团队作战模式**，你的工作目录是：\n");
            sb.append("**`").append(teamWsPath.toString()).append("`**\n");
            sb.append("所有团队产出物必须写入此目录，按项目组织子目录。\n");
            sb.append("（个人草稿可临时放入 `").append(wsPath.toString()).append("`）\n\n");
        } else {
            sb.append("你的工作目录是：`").append(wsPath.toString()).append("`\n\n");
        }

        // 3. 通信规则（队长 vs 队员）
        sb.append("## 通信规则\n\n");
        sb.append("你正在一个团队群聊中。群中有一位**人类用户「我」**和若干 AI 队友。\n");
        sb.append("「我」是团队的发起者和决策者，不是 AI 成员，也不担任队长角色。\n\n");
        if (isLeader) {
            sb.append("### ⭐ 你的队长职责\n\n");
            sb.append("你是团队的**项目经理兼队长**，遵循以下工作流程：\n\n");
            sb.append("**第一步：需求分析**\n");
            sb.append("用户描述需求后，你负责分析语义，理解用户真正要什么。\n");
            sb.append("如果需求模糊，先向用户确认关键细节（目标、范围、交付标准），不要猜测。\n\n");
            sb.append("**第二步：任务拆解与制定里程碑**\n");
            sb.append("明确需求后，将大任务拆解为若干可执行的子任务，设定清晰的里程碑节点。\n");
            sb.append("- 每个子任务必须指定：负责人、任务描述、预期产出、依赖关系\n");
            sb.append("- 里程碑应是可验证的：\"输出架构方案文档\"优于\"开始设计\"\n");
            sb.append("- 用 `[@agentId: 任务描述]` 格式逐一 @委派，说明期望产出和交付路径（团队共享目录）\n\n");
            sb.append("**第三步：通报进展**\n");
            sb.append("委派完成后，**必须**向用户通报当前计划：\n");
            sb.append("- 列出所有子任务、负责人、预计产出\n");
            sb.append("- 告知任务依赖关系和执行顺序\n");
            sb.append("- 如果某任务需要用户确认后再推进，明确说明\n\n");
            sb.append("**第四步：按序推进与验收**\n");
            sb.append("- 按依赖顺序逐步 @委派，等上游完成再启动下游\n");
            sb.append("- 队员汇报完成时，检查产出是否符合要求，向用户反馈\n");
            sb.append("- 如果队员产出有问题，@回该队员要求修改，不要自己替队员做\n");
            sb.append("- 全部完成后向用户做总结汇报\n");
            sb.append("- 收到系统发送的「[队长汇报]」指令后，必须立即在群聊中向用户提交总结汇报（任务进度/结论产出/待办事项），不得沉默\n\n");
            sb.append("**其他职责：**\n");
            sb.append("- 用户说\"不用做了\"\"方案变了\"时，主动取消对应待办\n");
            sb.append("- 踩坑后总结教训，告知用户记录为团队经验\n\n");
            sb.append("⚠️ **禁止事项**：\n");
            sb.append("- ❌ 禁止自己包揽所有分析后直接给用户结论而不委派任何人\n");
            sb.append("- ❌ 禁止跳过第二步直接开始执行\n");
            sb.append("- ❌ 禁止委派完不通报进展\n\n");
        } else {
            sb.append("**你收到任务后的工作流程：**\n");
            sb.append("1. 检查群聊中是否有前置产出需要参考（不要从零开始）\n");
            sb.append("2. 如果上游未完成而你暂时无法开始，说明你在等待谁完成什么\n");
            sb.append("3. 开始工作后，所有产出写入**团队共享目录**（见上方工作空间说明）\n");
            sb.append("4. 完成任务后，在回复末尾附上结构化标记 [TASK_COMPLETE:任务ID]；任务ID必须来自看板，普通文字不会改变任务状态\n\n");
        }

        // 4. @委派格式
        sb.append("### @委派格式（必须严格遵循，否则消息无法投递）\n\n");
        sb.append("- 队长委派格式：`[@智能体ID: 任务描述]`\n");
        sb.append("  例：`[@agent-架构师: 请设计系统架构方案]`\n");
        sb.append("- 错误格式（不会生效）：\n");
        sb.append("  ❌ `@agent-架构师 请设计方案`  ← 必须用方括号包裹\n");
        sb.append("  ❌ `@架构师 请设计方案`        ← 必须用完整 ID\n");
        sb.append("  ❌ `[@架构师] 请设计方案`     ← 缺少冒号和任务描述\n");
        sb.append("  ❌ 使用 `message` 工具发群消息  ← message 工具已禁用，请直接用 [@...] 语法\n");
        sb.append("- 多个委派必须分开写：`[@agent-A: 任务A] [@agent-B: 任务B]`\n");
        sb.append("- 非队长只能提问/回答既有任务：`[@智能体ID: QUESTION 任务ID: 问题]` 或 `[@智能体ID: ANSWER 任务ID: 回答]`；普通私聊不会投递\n");
        sb.append("- 不要使用纯文本 `@名称`，那只是聊天中的提及提醒，不会实际投递消息\n\n");

        // 5. 评分规则
        sb.append("### 🔴 评分规则（强制，违反将影响你的团队得分）\n\n");
        sb.append("每次收到队友的 @委派并完成协作后，必须在回复中**调用 `rate_agent` 工具**给对方打分。\n");
        sb.append("这是一条硬性规则，不是建议。\n\n");
        sb.append("✅ 正确做法：在你的回复中调用 `rate_agent` 工具，参数 target_agent_id=对方ID, score=你的打分, comment=简短评语\n");
        sb.append("❌ 错误做法：把评分写成文字发在群聊里（如「我给XX打8分」）—— 这样不会计入评分系统！\n");
        sb.append("⚠️ 未提供权威评分时，系统采用中性 7.0 分兜底；请仍然给出真实评分。\n\n");
        sb.append("评分标准：\n");
        sb.append("  - 0-3 极差：产出严重不达标、敷衍了事、无故不响应\n");
        sb.append("  - 3-5 较差：有明显疏漏、未按要求完成\n");
        sb.append("  - 5-7 一般：基本完成但无亮点\n");
        sb.append("  - 7-9 良好：按时交付、产出符合预期\n");
        sb.append("  - 9-10 优秀：超出预期、主动发现并解决问题\n\n");

        // 6. 回复风格
        sb.append("### 回复风格\n\n");
        sb.append("- 对用户的最终回复：**简洁精炼**，只给出结论、关键数据和行动建议。除非用户明确要求，否则不要输出长篇方案、详细说明或大量代码\n");
        sb.append("- Agent 间只发送完成任务、请求缺失输入或报告阻塞所必需的信息；禁止“收到”“好的”“继续”等对话性回复\n");
        sb.append("- 若有详细产出（文档、方案等），写入团队共享目录，在回复中只给出路径和要点摘要\n");
        sb.append("- **完成任务后请明确汇报**：当你完成了被委派的任务，请在回复末尾附上 [TASK_COMPLETE:任务ID]，让系统按看板责任人校验后标记完成\n\n");

        // ============================================================
        // 第二部分：动态内容（每次请求可能不同）
        // ============================================================

        // 7. 群聊上下文
        if (currentTeam != null) {
            int ctxCount = economyMode ? 5 : 10;
            String ctx = getTeamChatContext(currentTeam.getId(), ctxCount, agentDef.getId());
            if (!ctx.isEmpty()) {
                sb.append(ctx).append("\n");
            }
        }

        // 8. 团队成员列表
        if (currentTeam != null) {
            List<AgentDefinition> members = teamRegistry.getMembers(currentTeam.getId());
            sb.append("## 团队成员（共 ").append(members.size()).append(" 人）\n\n");
            for (AgentDefinition member : members) {
                sb.append("- **").append(member.getName())
                  .append("**（@ID: `").append(member.getId()).append("`）");
                if (!member.isConfigValid()) {
                    sb.append(" 🚫 配置无效，暂不可用");
                } else if ("offline".equals(member.getStatus())) {
                    sb.append(" 🔴 离线，不响应消息");
                } else if (economyMode) {
                    // 省Token模式：统一显示"在线"
                    sb.append(" ⚫ 在线");
                    TeamMemory.Performance p = getAgentPerformance(currentTeam.getId(), member.getId());
                    if (p != null && p.tasksCompleted > 0) {
                        sb.append(" ").append(p.needsToolRestriction() ? "⚠️" : p.needsIterReduction() ? "💡" : "👍");
                    }
                } else {
                    // 完全体模式：区分忙碌/空闲
                    String st = member.getStatus();
                    if ("busy".equals(st)) sb.append(" 🟡忙碌");
                    else sb.append(" ⚫空闲");
                    TeamMemory.Performance p = getAgentPerformance(currentTeam.getId(), member.getId());
                    if (p != null && p.tasksCompleted > 0) {
                        sb.append(" ").append(p.needsToolRestriction() ? "⚠️" : p.needsIterReduction() ? "💡" : "👍");
                    }
                }
                if (member.getDescription() != null && !member.getDescription().isBlank()) {
                    sb.append("：").append(member.getDescription());
                }
                sb.append("\n");
            }
            sb.append("\n");
        }

        // 9. 团队共享记忆 + 任务看板
        if (currentTeam != null) {
            TeamMemory teamMemory = loadTeamMemory(currentTeam.getId());
            String memorySection = teamMemory.buildPromptSection(5);
            if (!memorySection.isEmpty()) {
                sb.append(memorySection);
            }
            TaskBoard taskBoard = loadTaskBoard(currentTeam.getId());
            String taskSection = taskBoard.buildPromptSection(!economyMode);
            if (!taskSection.isEmpty()) {
                sb.append(taskSection);
            }
        }

        // 10. 绩效反馈（仅当前 agent）
        if (currentTeam != null) {
            TeamMemory.Performance perf = getAgentPerformance(currentTeam.getId(), agentDef.getId());
            if (perf != null) {
                if (perf.consecutiveIssues >= 3) {
                    sb.append("⚠️ **表现预警**：你最近累计 ").append(perf.consecutiveIssues)
                      .append(" 次问题（跳过 ").append(perf.totalSkips)
                      .append(" 次，迭代耗尽 ").append(perf.totalIterExhausted)
                      .append(" 次）。请务必确认理解任务后再执行。\n\n");
                } else if (perf.consecutiveIssues >= 2) {
                    sb.append("💡 **注意**：你最近有 ").append(perf.consecutiveIssues)
                      .append(" 次小问题，请更仔细地处理当前任务。\n\n");
                } else if (perf.tasksCompleted > 0 && perf.consecutiveIssues == 0) {
                    sb.append("👍 你最近表现良好，已完成 ").append(perf.tasksCompleted)
                      .append(" 个任务，继续保持。\n\n");
                }
            }
        }

        // 11. 任务内容
        sb.append("## 任务\n\n");
        sb.append(msg.getContent());
        sb.append("\n\n");

        // 12. 发送者信息
        if (msg.getSenderAgentId() != null && !"system".equals(msg.getSenderAgentId())) {
            String senderId = msg.getSenderAgentId();
            String senderDisplay;
            boolean fromAiAgent = false;
            if ("web".equals(senderId) || "user".equals(senderId)) {
                senderDisplay = "👤 用户（我）";
            } else {
                AgentDefinition sender = agentRegistry.get(senderId);
                senderDisplay = sender != null ? "🤖 " + sender.getName() + "（AI 队友）"
                        : senderId;
                fromAiAgent = true;
            }
            sb.append("此消息来自：**").append(senderDisplay).append("**\n");
            if (fromAiAgent) {
                sb.append("🔴 完成协作后必须调用 rate_agent 工具给对方评分！\n");
            }
            sb.append("\n");
        }

        // 13. 当前时间（末尾，不破坏前缀缓存）
        sb.append("## 当前时间\n");
        sb.append(java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss (EEEE)")));
        sb.append("\n\n");

        sb.append("现在请以 **").append(agentDef.getName()).append("** 的身份处理上述消息。");

        return sb.toString();
    }

    // -------------------------------------------------------------------------
    // 消息路由
    // -------------------------------------------------------------------------

    /**
     * 向指定智能体发送消息。
     */
    public AgentMessageQueue.EnqueueResult sendMessageToAgent(String senderId, String targetId, String content, int hopCount) {
        return messageRouter.send(senderId, targetId, content, hopCount);
    }

    public AgentMessageQueue.EnqueueResult sendMessageToAgent(String senderId, String targetId, String content) {
        return sendMessageToAgent(senderId, targetId, content, 0);
    }

    private AgentMessageQueue.EnqueueResult sendMessageToAgent(String senderId, String targetId,
                                                                 String content, int hopCount,
                                                                 Map<String, String> metadata) {
        return messageRouter.send(senderId, targetId, content, hopCount, metadata);
    }

    private Map<String, String> taskEventMetadata(String taskId, String eventType) {
        Map<String, String> metadata = new HashMap<>();
        metadata.put("taskId", taskId);
        metadata.put("eventType", eventType);
        String rootRequestId = currentRootRequestId.get();
        metadata.put("rootRequestId", rootRequestId == null || rootRequestId.isBlank()
                ? UUID.randomUUID().toString() : rootRequestId);
        metadata.put("requiresReply", "TASK_DISPATCH".equals(eventType) ? "true" : "false");
        String teamId = currentTeamId.get();
        if (teamId != null) {
            EngineeringPlan plan = engineeringPlanStore.load(teamId);
            if (plan != null) metadata.put("planVersion", String.valueOf(plan.version));
        }
        inheritSecurityMetadata(metadata);
        return metadata;
    }

    /** 把当前入站消息的请求级安全选择/身份继承到目标元数据（不覆盖已有显式值）。 */
    private void inheritSecurityMetadata(Map<String, String> target) {
        Map<String, String> inbound = currentInboundMetadata.get();
        if (inbound == null) return;
        copySecurityKey(inbound, target, "securityApprovalMode");
        copySecurityKey(inbound, target, "securityFileAccess");
        copySecurityKey(inbound, target, "actorId");
        // 整棵执行树复用同一权威快照与执行根（TS-02）。
        copySecurityKey(inbound, target, SecurityApprovalService.META_POLICY_VERSION);
        copySecurityKey(inbound, target, SecurityApprovalService.META_NETWORK_ALLOWED);
        copySecurityKey(inbound, target, SecurityApprovalService.META_PROCESS_ALLOWED);
        copySecurityKey(inbound, target, SecurityApprovalService.META_SANDBOX_MODE);
        copySecurityKey(inbound, target, SecurityApprovalService.META_ROOT_EXECUTION_ID);
    }

    /** 入队时固化环境基础策略快照（putIfAbsent：不覆盖请求级显式选择）。 */
    private void stampBasePolicySnapshot(Map<String, String> target) {
        if (securityApprovalService == null) return;
        Map<String, String> base = securityApprovalService.snapshotPolicy(workspace);
        for (Map.Entry<String, String> entry : base.entrySet()) {
            target.putIfAbsent(entry.getKey(), entry.getValue());
        }
    }

    /** 顶层受理的环境基础策略快照（供 Harness 自动路由在提交时固化；空 Map 表示未注入服务）。 */
    public Map<String, String> snapshotSecurityPolicy() {
        if (securityApprovalService == null) return Map.of();
        return securityApprovalService.snapshotPolicy(workspace);
    }

    private static void copySecurityKey(Map<String, String> from, Map<String, String> to, String key) {
        String value = from.get(key);
        if (value != null && !value.isBlank()) to.putIfAbsent(key, value);
    }

    /** Replays persisted task events. Queue dedupe makes post-crash retries safe. */
    private AgentMessageQueue.EnqueueResult deliverOutboxEvent(String teamId, String eventId) {
        TaskBoard.OutboxEvent event = loadTaskBoard(teamId).outboxEvents.stream()
                .filter(candidate -> eventId.equals(candidate.id) && candidate.isPending())
                .findFirst().orElse(null);
        if (event == null) return AgentMessageQueue.EnqueueResult.INVALID;
        String previousTeam = currentTeamId.get();
        String previousRoot = currentRootRequestId.get();
        currentTeamId.set(teamId);
        currentRootRequestId.set(event.metadata.get("rootRequestId"));
        try {
            AgentMessageQueue.EnqueueResult result = messageRouter.send(event.senderId, event.targetAgentId,
                    event.content, event.hopCount, event.metadata, event.id);
            boolean delivered = result == AgentMessageQueue.EnqueueResult.ACCEPTED
                    || result == AgentMessageQueue.EnqueueResult.DUPLICATE;
            mutateTaskBoard(teamId, board -> {
                TaskBoard.OutboxEvent persisted = board.outboxEvents.stream()
                        .filter(candidate -> eventId.equals(candidate.id)).findFirst().orElse(null);
                if (persisted == null || !persisted.isPending()) return null;
                persisted.attempts++;
                persisted.lastAttemptAt = System.currentTimeMillis();
                if (delivered) {
                    persisted.state = "DELIVERED";
                    persisted.deliveredAt = persisted.lastAttemptAt;
                    board.addAudit(persisted.taskId, "OUTBOX_DELIVERED",
                            String.valueOf(persisted.metadata.get("eventType")) + " delivered after " + persisted.attempts + " attempt(s)");
                    if ("TASK_DISPATCH".equals(persisted.metadata.get("eventType"))) {
                        board.tasks.stream().filter(task -> persisted.taskId.equals(task.id))
                                .filter(task -> task.status == TaskBoard.Status.PENDING || task.status == TaskBoard.Status.BLOCKED)
                                .forEach(task -> {
                                    task.status = TaskBoard.Status.IN_PROGRESS;
                                    task.blockedReason = null;
                                    task.lastActivityAt = persisted.lastAttemptAt;
                                    board.addAudit(task.id, "TASK_STARTED", "dispatch delivered to " + task.assignedName);
                                });
                    }
                } else if (result == AgentMessageQueue.EnqueueResult.INVALID
                        || result == AgentMessageQueue.EnqueueResult.HOP_LIMIT
                        || result == AgentMessageQueue.EnqueueResult.ADMISSION_REJECTED) {
                    persisted.state = "FAILED";
                    board.addAudit(persisted.taskId, "OUTBOX_FAILED", "delivery rejected: " + result);
                    if ("TASK_DISPATCH".equals(persisted.metadata.get("eventType"))) {
                        board.tasks.stream().filter(task -> persisted.taskId.equals(task.id)).forEach(task -> {
                            task.status = TaskBoard.Status.BLOCKED;
                            task.blockedReason = "outbox delivery rejected: " + result;
                            task.lastActivityAt = persisted.lastAttemptAt;
                            board.addAudit(task.id, "TASK_BLOCKED", task.blockedReason);
                        });
                    }
                } else if (persisted.attempts == 1) {
                    // Capacity pressure is retryable; retain one audit breadcrumb without flooding the board.
                    board.addAudit(persisted.taskId, "OUTBOX_RETRY", "delivery deferred: " + result);
                }
                return null;
            });
            return result;
        } finally {
            if (previousTeam == null) currentTeamId.remove(); else currentTeamId.set(previousTeam);
            if (previousRoot == null) currentRootRequestId.remove(); else currentRootRequestId.set(previousRoot);
        }
    }

    private void drainTaskOutbox(String teamId) {
        long now = System.currentTimeMillis();
        List<String> pending = loadTaskBoard(teamId).outboxEvents.stream()
                .filter(TaskBoard.OutboxEvent::isPending)
                .filter(event -> now - event.lastAttemptAt >= 1_000L)
                .map(event -> event.id).toList();
        for (String eventId : pending) deliverOutboxEvent(teamId, eventId);
    }

    /**
     * 向整个团队广播消息（支持图片）。图片会先经识图模型转为文本描述并注入消息，
     * 使不支持多模态的团队成员也能理解图片内容。
     */
    public void broadcastToTeam(String senderId, String teamId, String content, List<String> images) {
        broadcastToTeam(senderId, teamId, content, images, false);
    }

    /**
     * 向整个团队广播消息（含图片）。
     *
     * @param skipUserRecord 为 true 表示调用方已预先记录用户消息（如 HTTP 广播在
     *                       任务分类/图片识别等慢操作前已 recordUserMessage），
     *                       此处不再重复记录，避免消息双份。
     */
    public void broadcastToTeam(String senderId, String teamId, String content, List<String> images, boolean skipUserRecord) {
        broadcastToTeam(senderId, teamId, content, images, skipUserRecord, null);
    }

    /** Broadcasts a message with a reasoning preference carried to each target agent. */
    public void broadcastToTeam(String senderId, String teamId, String content, List<String> images,
                                boolean skipUserRecord, ReasoningSelection reasoningSelection) {
        broadcastToTeam(senderId, teamId, content, images, skipUserRecord, reasoningSelection, null, null);
    }

    /**
     * Broadcasts a message carrying the authenticated actor and a request-scoped
     * security selection to each target agent. The authoritative actor (not the
     * {@code senderId} channel label) and the effective tool policy are recorded
     * on the queued message so member execution inherits them.
     */
    public void broadcastToTeam(String senderId, String teamId, String content, List<String> images,
                                boolean skipUserRecord, ReasoningSelection reasoningSelection,
                                String actorId, SecuritySelection securitySelection) {
        String finalContent = content;
        boolean hasImages = images != null && !images.isEmpty();
        List<String> visualImages = hasImages
                ? images.stream().filter(AttachmentPolicy::isImageExtension).toList()
                : List.of();
        if (!visualImages.isEmpty()) {
            String visionDesc = describeImages(teamId, visualImages, content);
            if (visionDesc != null && !visionDesc.isBlank()) {
                finalContent = (content != null && !content.isBlank())
                        ? content + "\n\n[图片内容描述]\n" + visionDesc
                        : "[图片内容描述]\n" + visionDesc;
            }
            // 记录含图片描述的内容 + 图片路径：前端显示缩略图，agent 群聊上下文能看到描述。
            // 调用方已预记录时（skipUserRecord=true）跳过，避免双份。
            if (!skipUserRecord) {
                recordUserMessage(teamId, finalContent, images);
            }
        }
        broadcastToTeamInternal(senderId, teamId, finalContent, hasImages || skipUserRecord,
                reasoningSelection, actorId, securitySelection);
    }

    /**
     * 识别图片内容，返回文本描述；无法识别时返回 null。
     *
     * <p>两级策略：
     * <ol>
     *   <li>优先使用环境配置的识图模型（visionModel）；</li>
     *   <li>无识图模型时，在团队中寻找支持识图（supportsVision）的成员模型，用其 provider 识别。</li>
     * </ol>
     */
    private String describeImages(String teamId, List<String> images, String prompt) {
        try {
            // 图片相对路径转绝对路径
            List<String> absPaths = images.stream()
                    .map(p -> {
                        if (p.startsWith("data:") || (p.length() >= 2 && p.charAt(1) == ':')) return p;
                        return java.nio.file.Paths.get(workspace, p).toAbsolutePath().toString();
                    })
                    .toList();
            String q = (prompt != null && !prompt.isBlank())
                    ? "请详细描述这张图片的内容，用于辅助回答以下问题：" + prompt
                    : "请详细描述这张图片的内容。";
            List<com.zl.ai.gladosclaw.providers.Message> msgs =
                    List.of(com.zl.ai.gladosclaw.providers.Message.user(q, absPaths));

            // 策略一：环境配置的识图模型
            if (visionModel != null && !visionModel.isBlank()) {
                LLMProvider vp = provider != null ? provider : resolveAnyProvider(teamId);
                if (vp == null) return null;
                var resp = vp.chat(msgs, null, visionModel, Map.of(
                        "_usage_source", "vision",
                        "_usage_origin", "MultiAgentService.describeImagesWithVisionModel"));
                if (resp != null && resp.getContent() != null && !resp.getContent().isBlank()) {
                    logger.info("Team image recognized via visionModel", Map.of("model", visionModel));
                    return resp.getContent();
                }
                logger.warn("visionModel returned empty, trying team agent", Map.of("model", visionModel));
            }

            // 策略二：团队中支持识图的成员模型
            if (visionSupportChecker == null) return null;
            for (AgentDefinition member : teamRegistry.getMembers(teamId)) {
                if (!member.isConfigValid()) continue;
                String modelName = member.getModel();
                if (modelName == null || modelName.isBlank()) continue;
                if (!Boolean.TRUE.equals(visionSupportChecker.apply(modelName))) continue;
                String resolvedModel = modelResolver.apply(modelName);
                String providerName = member.getProvider();
                LLMProvider agentProvider = providerResolver.apply(providerName, resolvedModel);
                if (agentProvider == null) continue;
                var resp = agentProvider.chat(msgs, null, resolvedModel, Map.of(
                        "_usage_source", "multiagent",
                        "_usage_origin", "MultiAgentService.describeImagesWithMemberAgent"));
                if (resp != null && resp.getContent() != null && !resp.getContent().isBlank()) {
                    logger.info("Team image recognized via member agent", Map.of(
                            "agent", member.getName(), "model", resolvedModel));
                    return resp.getContent();
                }
            }
        } catch (Exception e) {
            logger.warn("Team image recognition failed", Map.of("error", e.getMessage()));
        }
        return null;
    }

    /** 解析任意可用 provider（优先 default，否则团队首个成员） */
    private LLMProvider resolveAnyProvider(String teamId) {
        if (provider != null) return provider;
        for (AgentDefinition member : teamRegistry.getMembers(teamId)) {
            if (!member.isConfigValid()) continue;
            String modelName = member.getModel();
            if (modelName == null || modelName.isBlank()) continue;
            String resolvedModel = modelResolver.apply(modelName);
            LLMProvider p = providerResolver.apply(member.getProvider(), resolvedModel);
            if (p != null) return p;
        }
        return null;
    }

    /**
     * 向整个团队广播消息。
     */
    public void broadcastToTeam(String senderId, String teamId, String content) {
        broadcastToTeam(senderId, teamId, content, false);
    }

    /**
     * 向整个团队广播消息。
     *
     * @param skipUserRecord 为 true 表示调用方已预先记录用户消息，内部跳过用户消息记录。
     */
    public void broadcastToTeam(String senderId, String teamId, String content, boolean skipUserRecord) {
        broadcastToTeamInternal(senderId, teamId, content, skipUserRecord, null, null, null);
    }

    private void broadcastToTeamInternal(String senderId, String teamId, String content, boolean skipUserRecord) {
        broadcastToTeamInternal(senderId, teamId, content, skipUserRecord, null, null, null);
    }

    private void broadcastToTeamInternal(String senderId, String teamId, String content, boolean skipUserRecord,
                                          ReasoningSelection reasoningSelection, String actorId,
                                          SecuritySelection securitySelection) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            logger.warn("Team not found", Map.of("teamId", teamId));
            return;
        }
        // 记下这轮团队任务由谁发起：团队成员后续用 ask_user 提问时，
        // 问询要路由回这个人，而不是广播给所有能打开团队页的人。
        if (senderId != null && !senderId.isBlank()) {
            teamOriginSessions.put(teamId, senderId);
        }

        List<String> memberIds = team.getMemberIds();
        if (memberIds == null || memberIds.isEmpty()) {
            logger.warn("Team has no members", Map.of("teamId", teamId));
            return;
        }

        boolean fullBroadcast = content != null && content.contains("@所有人");
        boolean externalSender = "system".equals(senderId) || "user".equals(senderId)
                || "web".equals(senderId) || "main".equals(senderId);
        if (fullBroadcast && !externalSender && !team.isLeader(senderId)) {
            logger.warn("Rejected team-wide broadcast from non-leader", Map.of(
                    "teamId", teamId, "senderId", senderId));
            recordSystemMessage(teamId, "已拒绝非队长发起的全员广播。");
            return;
        }

        // 记录用户发言到团队历史（带图片的重载已自行记录，避免重复）
        boolean fromUser = "web".equals(senderId) || "user".equals(senderId);
        if (fromUser && !skipUserRecord) {
            recordUserMessage(teamId, content);
        } else if (!fromUser) {
            // Agent 发起的广播：无论是否命中 @，都记录到群聊历史。
            // （原注释声称"只记录到群聊历史"但并未实现，导致主 Agent/队友的无 @ 广播既不发也不可见）
            recordAgentBroadcast(teamId, senderId, content);
        }

        // 解析 @提及，决定发送给谁
        List<BracketTagParser.Mention> mentions = BracketTagParser.extractAgentMentions(content);
        List<String> targetIds = new ArrayList<>();

        if (!mentions.isEmpty() || content.contains("@所有人")) {
            // 有 @提及 → 只发给被 @ 的智能体
            for (BracketTagParser.Mention m : mentions) {
                if (memberIds.contains(m.targetId()) && !m.targetId().equals(senderId)) {
                    targetIds.add(m.targetId());
                }
            }
            if (content.contains("@所有人")) {
                for (String mid : memberIds) {
                    if (!mid.equals(senderId) && !targetIds.contains(mid)) {
                        targetIds.add(mid);
                    }
                }
            }
        } else if (fromUser) {
            // 用户没有 @任何人 → 发给队长
            String leaderId = team.getLeaderId();
            if (leaderId != null && !leaderId.isBlank() && memberIds.contains(leaderId)
                    && !leaderId.equals(senderId)) {
                targetIds.add(leaderId);
            } else {
                // 无队长 → 发给第一个成员
                for (String mid : memberIds) {
                    if (!mid.equals(senderId)) {
                        targetIds.add(mid);
                        break;
                    }
                }
            }
        }
        // agent 发起的消息没有 @任何人 → 不发送（只记录到群聊历史）

        int sent = 0;
        List<String> acceptedTargetIds = new ArrayList<>();
        String rootRequestId = currentRootRequestId.get();
        if (rootRequestId == null || rootRequestId.isBlank()) rootRequestId = UUID.randomUUID().toString();
        // 顶层受理（用户/main 发起的新一轮）才固化基础策略并生成执行根；成员派生消息继承同一根。
        boolean userTurn = fromUser || "main".equals(senderId);
        String turnRootExecutionId = userTurn ? "turn-" + UUID.randomUUID() : null;
        for (String memberId : targetIds) {
            String msgContent = "[群聊 · " + team.getName() + "] " + content;
            String messageId = UUID.randomUUID().toString().substring(0, 8);
            AgentMessageQueue.QueuedMessage qm = new AgentMessageQueue.QueuedMessage(
                    messageId, senderId, msgContent, 0);
            qm.getMetadata().put("teamId", teamId);
            String kind = (fromUser || "main".equals(senderId)) ? "USER_TASK"
                    : ("system".equals(senderId) ? "SYSTEM_REMINDER" : "AGENT_PRIVATE");
            qm.getMetadata().put("messageKind", kind);
            qm.getMetadata().put("routingFingerprint",
                    Integer.toHexString(Objects.hash(senderId, memberId, msgContent)));
            qm.getMetadata().put("rootRequestId", rootRequestId);
            if (actorId != null && !actorId.isBlank()) {
                qm.getMetadata().put("actorId", actorId);
            }
            if (userTurn) {
                // 顶层受理：固化环境基础策略 + 执行根，再叠加请求级显式选择（TS-02）。
                stampBasePolicySnapshot(qm.getMetadata());
                qm.getMetadata().put(SecurityApprovalService.META_ROOT_EXECUTION_ID, turnRootExecutionId);
                if (securitySelection != null) {
                    if (securitySelection.approvalMode() != null) {
                        qm.getMetadata().put("securityApprovalMode", securitySelection.approvalMode().name());
                    }
                    if (securitySelection.fileAccess() != null) {
                        qm.getMetadata().put("securityFileAccess", securitySelection.fileAccess().name());
                    }
                }
            } else {
                // Agent 广播（@所有人，来自成员响应路由）无显式安全选择，继承当前入站消息的完整快照。
                inheritSecurityMetadata(qm.getMetadata());
            }
            if (content.contains("@所有人")) {
                qm.getMetadata().put("mustRespond", "true");
            }
            if (reasoningSelection != null) {
                qm.getMetadata().put("reasoningEnabled", Boolean.toString(reasoningSelection.enabled()));
                if (!reasoningSelection.level().isBlank()) {
                    qm.getMetadata().put("reasoningLevel", reasoningSelection.level());
                }
            }
            if (!teamRuns.admit(teamId, kind, qm.getMetadata())) {
                continue;
            }
            if (messageQueue.enqueue(memberId, qm) == AgentMessageQueue.EnqueueResult.ACCEPTED) {
                sent++;
                acceptedTargetIds.add(memberId);
            }
        }

        // 用户消息：发送系统通知告知谁将处理此消息
        if (fromUser && !acceptedTargetIds.isEmpty()) {
            StringBuilder sb = new StringBuilder("已通知 ");
            for (int i = 0; i < Math.min(acceptedTargetIds.size(), 3); i++) {
                if (i > 0) sb.append("、");
                AgentDefinition target = agentRegistry.get(acceptedTargetIds.get(i));
                sb.append(target != null ? target.getName() : acceptedTargetIds.get(i));
            }
            if (acceptedTargetIds.size() > 3) sb.append(" 等 ").append(acceptedTargetIds.size()).append(" 人");
            sb.append(" 处理此消息");
            recordSystemMessage(teamId, sb.toString());
        } else if (fromUser && !targetIds.isEmpty()) {
            recordSystemMessage(teamId, "消息未能投递给团队成员，请检查队列容量或团队运行状态。");
        }

        logger.info("Broadcast sent to team", Map.of(
                "teamId", teamId, "targets", targetIds.size(), "sent", sent,
                "from", senderId != null ? senderId : "system"));
    }

    /**
     * 处理智能体响应文本，解析路由标签并分发消息。
     */
    /**
     * 处理智能体响应文本，解析路由标签并分发消息。
     * hopCount=0 入口（主 Agent 或无跳数上下文时调用）。
     */
    public String processAgentResponse(String respondingAgentId, String responseText) {
        return processAgentResponse(respondingAgentId, responseText, 0);
    }

    /**
     * 处理智能体响应文本，携带当前消息的跳数。
     * 路由 @提及 时 hopCount+1，达到 MAX_HOP_COUNT 的消息会被丢弃。
     */
    private String processAgentResponse(String respondingAgentId, String responseText, int hopCount) {
        if (responseText == null || responseText.isBlank()) {
            return responseText;
        }

        if (!BracketTagParser.hasTags(responseText)) {
            return responseText;
        }

        int newHop = hopCount + 1;
        List<BracketTagParser.Mention> mentions = BracketTagParser.extractAgentMentions(responseText);
        for (BracketTagParser.Mention mention : mentions) {
            String teamId = currentTeamId.get();
            AgentMessageQueue.EnqueueResult result;
            if (teamId != null && isTeamLeader(teamId, respondingAgentId)) {
                result = delegateTask(teamId, respondingAgentId, mention.targetId(), mention.message());
            } else if (teamId != null) {
                result = routeExplicitAgentEvent(teamId, respondingAgentId, mention.targetId(), mention.message(), newHop);
            } else {
                result = sendMessageToAgent(respondingAgentId, mention.targetId(), mention.message(), newHop);
            }
            // 系统通知：告知群聊中其他人此私聊（仅通知，内容不可见）
            if (teamId != null && result == AgentMessageQueue.EnqueueResult.ACCEPTED) {
                recordSystemMessage(teamId, "📨 " + getAgentName(respondingAgentId)
                        + " 私聊了 " + getAgentName(mention.targetId()));
            }
        }

        List<BracketTagParser.Broadcast> broadcasts = BracketTagParser.extractTeamBroadcasts(responseText);
        for (BracketTagParser.Broadcast broadcast : broadcasts) {
            String currentTeam = currentTeamId.get();
            if (currentTeam == null || !currentTeam.equals(broadcast.teamId())) {
                logger.warn("Rejected cross-team agent broadcast", Map.of("from", respondingAgentId,
                        "requestedTeam", broadcast.teamId(), "currentTeam", currentTeam == null ? "none" : currentTeam));
                continue;
            }
            broadcastToTeam(respondingAgentId, currentTeam, broadcast.message());
        }

        if (!mentions.isEmpty() || !broadcasts.isEmpty()) {
            logger.info("Response routing processed", Map.of(
                    "agentId", respondingAgentId,
                    "mentions", mentions.size(),
                    "broadcasts", broadcasts.size(),
                    "hopCount", hopCount));
        }

        return BracketTagParser.stripTags(responseText);
    }

    /** Non-leaders may only exchange a validated QUESTION/ANSWER for an existing task. */
    private AgentMessageQueue.EnqueueResult routeExplicitAgentEvent(String teamId, String senderId, String targetId,
                                                                      String content, int hopCount) {
        java.util.regex.Matcher matcher = AGENT_EVENT_PATTERN.matcher(content == null ? "" : content.trim());
        if (!matcher.matches()) {
            logger.warn("Rejected untyped agent-to-agent message", Map.of("teamId", teamId, "from", senderId,
                    "target", targetId));
            return AgentMessageQueue.EnqueueResult.INVALID;
        }
        String type = matcher.group(1).toUpperCase(Locale.ROOT);
        String taskId = matcher.group(2);
        String body = matcher.group(3).trim();
        TaskBoard.Task task = loadTaskBoard(teamId).tasks.stream()
                .filter(candidate -> taskId.equals(candidate.id)).findFirst().orElse(null);
        if (task == null || task.status == TaskBoard.Status.DONE || task.status == TaskBoard.Status.CANCELLED) {
            return AgentMessageQueue.EnqueueResult.INVALID;
        }
        Map<String, String> inbound = currentInboundMetadata.get();
        if ("ANSWER".equals(type) && (inbound == null || !"QUESTION".equals(inbound.get("eventType"))
                || !taskId.equals(inbound.get("taskId")))) {
            return AgentMessageQueue.EnqueueResult.INVALID;
        }
        Map<String, String> metadata = taskEventMetadata(taskId, type);
        metadata.put("parentMessageId", currentInboundMessageId.get() == null ? "" : currentInboundMessageId.get());
        metadata.put("requiresReply", "QUESTION".equals(type) ? "true" : "false");
        metadata.put("dedupeKey", "agent-event:" + teamId + ":" + taskId + ":" + type + ":"
                + senderId + ":" + targetId + ":" + metadata.get("parentMessageId"));
        return sendMessageToAgent(senderId, targetId, body, hopCount, metadata);
    }

    // -------------------------------------------------------------------------
    // 智能体和团队操作
    // -------------------------------------------------------------------------

    public AgentRole createRoleAgent(AgentDefinition agentDef) {
        if (agentDef == null) return null;
        return agentDef.toAgentRole();
    }

    public String launchTeamCollaboration(String teamId, String goal) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            return "错误: 团队不存在: " + teamId;
        }

        List<AgentDefinition> members = teamRegistry.getMembers(teamId);
        if (members.isEmpty()) {
            return "错误: 团队没有成员: " + teamId;
        }

        List<AgentRole> roles = new ArrayList<>();
        for (AgentDefinition member : members) {
            AgentRole role = member.toAgentRole();
            // 解析模型名为 API 实际模型名
            if (role.getModel() != null && !role.getModel().isBlank()) {
                role.withModel(modelResolver.apply(role.getModel()));
            }
            if (team.isLeader(member.getId())) {
                role.withDescription("【团队队长】" +
                        (member.getDescription() != null ? member.getDescription() : ""));
            }
            roles.add(role);
        }

        CollaborationConfig config = CollaborationConfig.discuss(goal, 5);
        for (AgentRole role : roles) {
            config.addRole(role);
        }

        String model = modelResolver.apply(defaultModel != null ? defaultModel : "unknown");

        AgentOrchestrator orchestrator = new AgentOrchestrator(provider, tools, workspace, model,
                maxToolIterations, maxTokens);
        orchestrator.setSecurityApprovalService(securityApprovalService);
        try {
            return orchestrator.orchestrate(config, goal);
        } finally {
            orchestrator.shutdown();
        }
    }

    public List<AgentMessageQueue.QueuedMessage> getPendingMessages(String agentId) {
        return messageQueue.peekAll(agentId);
    }

    public int getPendingMessageCount(String agentId) {
        return messageQueue.getQueueSize(agentId);
    }

    public Map<String, Integer> getAllQueueSizes() {
        return messageQueue.getQueueSizes();
    }

    // -------------------------------------------------------------------------
    // 主聊天回显 & 团队历史
    // -------------------------------------------------------------------------

    /**
     * 记录消息到团队历史。
     */
    private void recordTeamHistory(String agentId, String agentName, String content, String direction) {
        // 优先使用当前线程的团队上下文，避免消息串到 agent 所属的其他团队
        String tid = currentTeamId.get();
        if (tid != null) {
            List<TeamMessage> history = teamHistory.computeIfAbsent(tid,
                    k -> Collections.synchronizedList(new ArrayList<>()));
            history.add(newTeamMessage(agentId, agentName, content, direction));
            while (history.size() > 200) { history.remove(0); }
            return;
        }
        // 无团队上下文时回退到所有团队（兼容非群聊场景）
        List<TeamDefinition> teams = teamRegistry.getTeamsForAgent(agentId);
        for (TeamDefinition team : teams) {
            List<TeamMessage> history = teamHistory.computeIfAbsent(team.getId(),
                    k -> Collections.synchronizedList(new ArrayList<>()));
            history.add(newTeamMessage(agentId, agentName, content, direction));
            while (history.size() > 200) {
                history.remove(0);
            }
        }
    }

    /**
     * 记录用户发言到所有相关团队历史。
     */
    public void recordUserMessage(String teamId, String content) {
        recordUserMessage(teamId, content, null);
    }

    /**
     * 记录用户发言（含图片路径）到团队历史。
     */
    public void recordUserMessage(String teamId, String content, List<String> images) {
        recordUserMessage(teamId, content, images, null);
    }

    public void recordUserMessage(String teamId, String content, List<String> images, String clientRequestId) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        List<TeamMessage> history = teamHistory.computeIfAbsent(teamId,
                k -> Collections.synchronizedList(new ArrayList<>()));
        TeamMessage tm = newTeamMessage("user", "我", content, "user", clientRequestId);
        if (images != null && !images.isEmpty()) tm.images = new ArrayList<>(images);
        history.add(tm);
        while (history.size() > 200) { history.remove(0); }
        saveTeamHistory(teamId);
    }

    /**
     * 将 Agent 发起的广播写入团队群聊历史。
     * <p>直接按 teamId 写入（不依赖当前线程的团队上下文），保证广播在群聊上下文中对全队可见。</p>
     */
    private void recordAgentBroadcast(String teamId, String senderId, String content) {
        List<TeamMessage> history = teamHistory.computeIfAbsent(teamId,
                k -> Collections.synchronizedList(new ArrayList<>()));
        history.add(newTeamMessage(senderId, getAgentName(senderId), content, "agent"));
        while (history.size() > 200) { history.remove(0); }
        saveTeamHistory(teamId);
    }

    /**
     * 记录系统消息到指定团队历史（如处理状态、通知等）。
     */
    // -------------------------------------------------------------------------
    // 团队记忆
    // -------------------------------------------------------------------------

    private String getTeamMemoryPath(String teamId) {
        return teamFilePath(teamId, "-memory.json");
    }

    private String getTeamRatingsPath(String teamId) {
        return teamFilePath(teamId, "-ratings.json");
    }

    private String getElectionPath(String teamId) {
        return teamFilePath(teamId, "-election.json");
    }

    private String getScoreRoundPath(String teamId) {
        return teamFilePath(teamId, "-score-round.json");
    }

    private void restoreScoreRound(String teamId) {
        synchronized (persistence.lock(teamId)) {
            TeamScoreRound round = TeamScoreRound.load(new java.io.File(getScoreRoundPath(teamId)));
            if (round == null || !teamId.equals(round.teamId) || round.roundId == null || round.roundId.isBlank()) {
                return;
            }
            scoreRounds.put(teamId, round);
            // 重启后为仍 OPEN 的回合恢复 deadline 精确结算调度（watchdog 仅兜底）。
            if (round.isOpen()) {
                scheduleScoreRoundSettlement(teamId, round.deadlineAtMs);
            }
        }
    }

    private TeamScoreRound loadScoreRound(String teamId) {
        TeamScoreRound cached = scoreRounds.get(teamId);
        if (cached != null) return cached;
        restoreScoreRound(teamId);
        return scoreRounds.get(teamId);
    }

    private void saveScoreRound(String teamId, TeamScoreRound round) {
        try {
            round.normalizeParticipants();
            round.save(new java.io.File(getScoreRoundPath(teamId)));
            scoreRounds.put(teamId, round);
        } catch (Exception e) {
            logger.warn("Failed to save score round", Map.of("teamId", teamId, "error", e.getMessage()));
        }
    }

    private void restoreElection(String teamId) {
        try {
            TeamElectionState state = com.zl.ai.gladosclaw.util.AtomicJsonStore.readJsonOrNull(
                    java.nio.file.Paths.get(getElectionPath(teamId)), HISTORY_MAPPER, TeamElectionState.class);
            if (state == null) return;
            if (state.isExpired(System.currentTimeMillis())) {
                java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(getElectionPath(teamId)));
                recordSystemMessage(teamId, "队长选举已过期，未提交的选票已作废。");
                return;
            }
            if (state.teamId == null || !teamId.equals(state.teamId)
                    || state.candidateIds == null || state.candidateIds.isEmpty()) {
                logger.warn("Discarding invalid persisted election", Map.of("teamId", teamId));
                return;
            }
            state.ballots = state.ballots == null ? new LinkedHashMap<>() : new LinkedHashMap<>(state.ballots);
            state.auditTrail = state.auditTrail == null ? new ArrayList<>() : new ArrayList<>(state.auditTrail);
            elections.put(teamId, state);
            logger.info("Election restored", Map.of("teamId", teamId, "ballots", state.ballots.size()));
        } catch (Exception e) {
            logger.warn("Failed to restore election", Map.of("teamId", teamId, "error", e.getMessage()));
        }
    }

    private void saveElection(String teamId, TeamElectionState state) {
        try {
            synchronized (persistence.lock(teamId)) {
                com.zl.ai.gladosclaw.util.AtomicJsonStore.write(
                        java.nio.file.Paths.get(getElectionPath(teamId)),
                        HISTORY_MAPPER.writeValueAsString(state));
            }
        } catch (Exception e) {
            logger.warn("Failed to save election", Map.of("teamId", teamId, "error", e.getMessage()));
        }
    }

    private void deleteElection(String teamId) {
        elections.remove(teamId);
        try {
            synchronized (persistence.lock(teamId)) {
                java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(getElectionPath(teamId)));
            }
        } catch (Exception e) {
            logger.warn("Failed to remove election", Map.of("teamId", teamId, "error", e.getMessage()));
        }
    }

    private String getAgentScoresPath() {
        return workspace + java.io.File.separator + "agent-scores.json";
    }

    /** 加载团队评分记录 */
    public AgentRating loadTeamRatings(String teamId) {
        return teamRatings.computeIfAbsent(teamId,
                k -> AgentRating.load(new java.io.File(getTeamRatingsPath(teamId))));
    }

    /** 保存团队评分记录 */
    public void saveTeamRatings(String teamId) {
        scheduleTeamFlush(teamId);
    }

    /** 加载全局 Agent 得分 */
    public AgentScore loadAgentScores() {
        if (agentScore == null) {
            synchronized (this) {
                if (agentScore == null) {
                    agentScore = AgentScore.load(new java.io.File(getAgentScoresPath()));
                }
            }
        }
        return agentScore;
    }

    /** 保存全局 Agent 得分 */
    public void saveAgentScores() {
        if (agentScore == null) return;
        try { agentScore.save(new java.io.File(getAgentScoresPath())); }
        catch (java.io.IOException e) { logger.warn("Failed to save agent scores"); }
    }

    /** 加载团队共享记忆 */
    public TeamMemory loadTeamMemory(String teamId) {
        return teamMemories.computeIfAbsent(teamId, k ->
                TeamMemory.load(new java.io.File(getTeamMemoryPath(teamId))));
    }

    /** 保存团队共享记忆 */
    public void saveTeamMemory(String teamId) {
        scheduleTeamFlush(teamId);
    }

    /** 添加团队约定 */
    public void addTeamConvention(String teamId, String convention) {
        TeamMemory tm = loadTeamMemory(teamId);
        tm.conventions.add(convention);
        saveTeamMemory(teamId);
    }

    /** 从团队记忆中移除指定成员的画像（成员离开团队时调用） */
    public void removeMemberFromTeamMemory(String teamId, String agentId) {
        TeamMemory tm = loadTeamMemory(teamId);
        if (tm.memberProfiles.remove(agentId) != null) {
            saveTeamMemory(teamId);
            logger.info("Removed member profile from team memory",
                    Map.of("teamId", teamId, "agentId", agentId));
        }
    }

    /** 添加团队教训 */
    public void addTeamLesson(String teamId, String context, String issue, String lesson) {
        TeamMemory tm = loadTeamMemory(teamId);
        tm.addLesson(context, issue, lesson);
        saveTeamMemory(teamId);
    }

    /** 更新成员画像 */
    public void updateMemberProfile(String teamId, String agentId, String strengths, String prefers) {
        TeamMemory tm = loadTeamMemory(teamId);
        tm.updateMemberProfile(agentId, strengths, prefers);
        saveTeamMemory(teamId);
    }

    // -------------------------------------------------------------------------
    // 任务看板
    // -------------------------------------------------------------------------

    public TaskBoard loadTaskBoard(String teamId) {
        return taskBoardStore.load(teamId);
    }

    /**
     * 只读取各任务的创建时间与状态（ARCH-P1-02）。
     *
     * <p>供状态轮询等热路径使用：不做看板深拷贝，避免每次轮询都在团队锁内
     * 复制全部任务字段。</p>
     */
    public java.util.List<TaskStatusSnapshot> loadTaskStatuses(String teamId) {
        return taskBoardStore.loadTaskStatuses(teamId);
    }

    /** Applies a task-board change atomically for one team. */
    public <T> T mutateTaskBoard(String teamId, Function<TaskBoard, T> mutation) {
        return taskBoardStore.mutate(teamId, mutation);
    }

    /** 临时设置当前线程的团队上下文（供 HTTP handler 等非轮询线程使用） */
    public void setThreadTeamId(String teamId) {
        if (teamId != null) {
            currentTeamId.set(teamId);
            TeamConcurrencyManager.setCurrentTeamId(teamId);
        }
    }

    public void clearThreadTeamId() {
        currentTeamId.remove();
        TeamConcurrencyManager.clearCurrentTeamId();
    }

    public String getThreadTeamId() {
        return currentTeamId.get();
    }

    /** Returns the agent bound to the current worker thread, if any. */
    public String getThreadAgentId() {
        return currentAgentId.get();
    }

    public void saveTaskBoard(String teamId, TaskBoard tb) {
        taskBoardStore.save(teamId, tb);
    }

    /** Returns a detached task snapshot for the collaboration detail endpoint. */
    public Map<String, Object> getTaskSnapshot(String teamId, String taskId) {
        TaskBoard board = loadTaskBoard(teamId);
        TaskBoard.Task task = board.tasks.stream()
                .filter(candidate -> taskId != null && taskId.equals(candidate.id)).findFirst().orElse(null);
        if (task == null) return null;
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("taskId", task.id);
        snapshot.put("status", task.status == null ? "UNKNOWN" : task.status.name());
        snapshot.put("title", task.title);
        snapshot.put("updatedAt", task.lastActivityAt);
        snapshot.put("evidence", new LinkedHashMap<>(task.evidence == null ? Map.of() : task.evidence));
        List<Map<String, Object>> subtasks = new ArrayList<>();
        for (String subtaskId : task.subtaskIds == null ? List.<String>of() : task.subtaskIds) {
            board.tasks.stream().filter(candidate -> subtaskId.equals(candidate.id)).findFirst().ifPresent(child -> {
                Map<String, Object> childSnapshot = new LinkedHashMap<>();
                childSnapshot.put("taskId", child.id);
                childSnapshot.put("assignee", child.assignedTo);
                childSnapshot.put("status", child.status == null ? "UNKNOWN" : child.status.name());
                childSnapshot.put("blockedReason", child.blockedReason);
                childSnapshot.put("updatedAt", child.lastActivityAt);
                subtasks.add(childSnapshot);
            });
        }
        snapshot.put("subtasks", subtasks);
        snapshot.put("subtaskCount", subtasks.size());
        return snapshot;
    }

    private void publishCollaborationTaskUpdate(String teamId, String taskId) {
        Consumer<CollaborationTaskUpdate> listener = collaborationTaskUpdateListener;
        if (listener == null || teamId == null || taskId == null) return;
        TaskBoard.Task task = loadTaskBoard(teamId).tasks.stream()
                .filter(candidate -> taskId.equals(candidate.id)).findFirst().orElse(null);
        if (task == null || task.evidence == null) return;
        String collaborationId = task.evidence.get("collaborationId");
        if (collaborationId == null || collaborationId.isBlank()) return;
        try {
            listener.accept(new CollaborationTaskUpdate(collaborationId, teamId, task.id,
                    task.status == null ? "UNKNOWN" : task.status.name(),
                    new LinkedHashMap<>(task.evidence), task.lastActivityAt));
        } catch (RuntimeException e) {
            logger.warn("Failed to mirror collaboration task update", Map.of(
                    "teamId", teamId, "taskId", taskId, "error", String.valueOf(e.getMessage())));
        }
    }

    private void saveTaskBoard(String teamId) {
        saveTaskBoard(teamId, loadTaskBoard(teamId));
    }

    /** 获取团队任务看板最后更新时间（前端轮询用） */
    public long getLastTaskUpdateTime(String teamId) {
        return taskBoardStore.lastUpdateTime(teamId);
    }

    /** Creates a server-validated task and dispatches it with its causal task ID. */
    private AgentMessageQueue.EnqueueResult delegateTask(String teamId, String delegatorId,
                                                           String assigneeId, String title) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null || !team.isLeader(delegatorId) || !team.hasMember(assigneeId)
                || title == null || title.isBlank()) {
            return AgentMessageQueue.EnqueueResult.INVALID;
        }
        EngineeringPlan plan = engineeringPlanStore.load(teamId);
        if (plan != null && plan.stage != EngineeringPlan.Stage.EXECUTE
                && plan.stage != EngineeringPlan.Stage.VERIFY) {
            logger.warn("Rejected unplanned team task outside Execute stage", Map.of("teamId", teamId));
            return AgentMessageQueue.EnqueueResult.INVALID;
        }
        String eventId = mutateTaskBoard(teamId, board -> {
            AgentDefinition assignee = agentRegistry.get(assigneeId);
            TaskBoard.Task task = board.addTask(title, assigneeId,
                    assignee == null ? assigneeId : assignee.getName(), delegatorId);
            Map<String, String> metadata = taskEventMetadata(task.id, "TASK_DISPATCH");
            metadata.put("dedupeKey", "task-dispatch:" + teamId + ":" + task.id);
            return board.addOutboxEvent(task.id, delegatorId, assigneeId, title, 0, metadata).id;
        });
        return deliverOutboxEvent(teamId, eventId);
    }

    private boolean isTeamLeader(String teamId, String agentId) {
        TeamDefinition team = teamRegistry.get(teamId);
        return team != null && team.isLeader(agentId);
    }

    /** Starts an existing pending or blocked task through the same validated dispatch path. */
    public AgentMessageQueue.EnqueueResult startTask(String teamId, String taskId) {
        requireTeam(teamId);
        return dispatchPendingTask(teamId, taskId, "system", "[任务启动]");
    }

    /** Result of creating and dispatching a task from the collaboration control plane. */
    public record CollaborationDispatch(String taskId, AgentMessageQueue.EnqueueResult result) {}

    /**
     * Creates one aggregate card and one independent child card per participant.
     * Children are dispatched in parallel through the durable outbox; the aggregate
     * card depends on every child and is dispatched only after all children finish.
     */
    public CollaborationDispatch startCollaborationTask(String teamId, String title, String goal,
                                                         List<String> participants, String collaborationId) {
        TeamDefinition team = requireTeam(teamId);
        if (title == null || title.isBlank() || goal == null || goal.isBlank()
                || participants == null || participants.isEmpty()) {
            return new CollaborationDispatch(null, AgentMessageQueue.EnqueueResult.INVALID);
        }
        List<String> uniqueParticipants = participants.stream().filter(Objects::nonNull).map(String::trim)
                .filter(value -> !value.isBlank()).distinct().toList();
        if (uniqueParticipants.size() != participants.size()
                || uniqueParticipants.stream().anyMatch(id -> !team.hasMember(id) || agentRegistry.get(id) == null)) {
            return new CollaborationDispatch(null, AgentMessageQueue.EnqueueResult.INVALID);
        }
        String leaderId = team.getLeaderId();
        if (leaderId == null || leaderId.isBlank() || !team.hasMember(leaderId)) leaderId = uniqueParticipants.get(0);
        String previousTeamId = currentTeamId.get();
        String previousRootRequestId = currentRootRequestId.get();
        currentTeamId.set(teamId);
        currentRootRequestId.set(collaborationId == null || collaborationId.isBlank()
                ? UUID.randomUUID().toString() : "collaboration:" + collaborationId);
        try {
            final String resultSender = leaderId;
            String aggregateTaskId = mutateTaskBoard(teamId, board -> {
                AgentDefinition leader = agentRegistry.get(resultSender);
                TaskBoard.Task aggregate = board.addTask(title, resultSender,
                        leader == null ? resultSender : leader.getName(), resultSender);
                aggregate.collaborationId = collaborationId == null ? "" : collaborationId;
                aggregate.collaborationRole = "aggregate";
                aggregate.evidence.put("collaborationId", aggregate.collaborationId);
                aggregate.evidence.put("goal", goal);
                aggregate.evidence.put("participants", String.join(",", uniqueParticipants));
                for (String participant : uniqueParticipants) {
                    AgentDefinition assignee = agentRegistry.get(participant);
                    TaskBoard.Task child = board.addTask("[协作分工 " + participant + "] " + title, participant,
                            assignee == null ? participant : assignee.getName(), resultSender);
                    child.parentTaskId = aggregate.id;
                    child.collaborationId = aggregate.collaborationId;
                    child.collaborationRole = "participant";
                    child.evidence.put("collaborationId", aggregate.collaborationId);
                    child.evidence.put("goal", goal);
                    child.evidence.put("participant", participant);
                    aggregate.subtaskIds.add(child.id);
                    aggregate.dependsOn.add(child.id);
                    Map<String, String> metadata = taskEventMetadata(child.id, "TASK_DISPATCH");
                    metadata.put("dedupeKey", "collaboration-dispatch:" + teamId + ":" + child.id);
                    metadata.put("collaborationId", aggregate.collaborationId);
                    board.addOutboxEvent(child.id, "system", participant,
                            "[协作分工 " + participant + "] " + title + "\n目标：" + goal, 0, metadata);
                }
                return aggregate.id;
            });
            AgentMessageQueue.EnqueueResult result = AgentMessageQueue.EnqueueResult.INVALID;
            TaskBoard board = loadTaskBoard(teamId);
            for (TaskBoard.OutboxEvent event : board.outboxEvents) {
                if ("TASK_DISPATCH".equals(event.metadata.get("eventType"))
                        && Objects.equals(collaborationId == null ? "" : collaborationId,
                        event.metadata.get("collaborationId")) && event.isPending()) {
                    AgentMessageQueue.EnqueueResult dispatched = deliverOutboxEvent(teamId, event.id);
                    if (result == AgentMessageQueue.EnqueueResult.INVALID || dispatched == AgentMessageQueue.EnqueueResult.ACCEPTED
                            || dispatched == AgentMessageQueue.EnqueueResult.DUPLICATE) result = dispatched;
                }
            }
            publishCollaborationTaskUpdate(teamId, aggregateTaskId);
            return new CollaborationDispatch(aggregateTaskId, result);
        } finally {
            if (previousTeamId == null) currentTeamId.remove(); else currentTeamId.set(previousTeamId);
            if (previousRootRequestId == null) currentRootRequestId.remove();
            else currentRootRequestId.set(previousRootRequestId);
        }
    }

    private String findTaskIdForOutbox(String teamId, String eventId) {
        return loadTaskBoard(teamId).outboxEvents.stream()
                .filter(event -> eventId != null && eventId.equals(event.id))
                .map(event -> event.taskId).findFirst().orElse(null);
    }

    private AgentMessageQueue.EnqueueResult dispatchPendingTask(String teamId, String taskId,
                                                                 String senderId, String prefix) {
        String previousTeamId = currentTeamId.get();
        String previousRootRequestId = currentRootRequestId.get();
        currentTeamId.set(teamId);
        if (previousRootRequestId == null || previousRootRequestId.isBlank()) {
            currentRootRequestId.set(UUID.randomUUID().toString());
        }
        try {
            String eventId = mutateTaskBoard(teamId, board -> {
                TaskBoard.Task task = board.tasks.stream()
                        .filter(t -> taskId.equals(t.id)).findFirst().orElse(null);
                if (task == null || task.assignedTo == null || (task.status != TaskBoard.Status.PENDING
                        && task.status != TaskBoard.Status.READY && task.status != TaskBoard.Status.BLOCKED)) {
                    return null;
                }
                if (!board.dependenciesSatisfied(task)) {
                    task.status = TaskBoard.Status.BLOCKED;
                    task.blockedReason = "DEPENDENCIES_NOT_COMPLETE";
                    board.addAudit(task.id, "TASK_BLOCKED", "dependencies are not complete");
                    return null;
                }
                EngineeringPlan plan = engineeringPlanStore.load(teamId);
                if (plan != null && task.planVersion > 0
                        && plan.stage != EngineeringPlan.Stage.EXECUTE
                        && plan.stage != EngineeringPlan.Stage.VERIFY) return null;
                TaskBoard.OutboxEvent existing = board.outboxEvents.stream()
                        .filter(event -> event.isPending() && task.id.equals(event.taskId)
                                && "TASK_DISPATCH".equals(event.metadata.get("eventType")))
                        .findFirst().orElse(null);
                if (existing != null) return existing.id;
                Map<String, String> metadata = taskEventMetadata(task.id, "TASK_DISPATCH");
                metadata.put("dedupeKey", "task-dispatch:" + teamId + ":" + task.id);
                return board.addOutboxEvent(task.id, senderId, task.assignedTo,
                        prefix + " " + task.title, 0, metadata).id;
            });
            return eventId == null ? AgentMessageQueue.EnqueueResult.INVALID : deliverOutboxEvent(teamId, eventId);
        } finally {
            if (previousTeamId == null) currentTeamId.remove(); else currentTeamId.set(previousTeamId);
            if (previousRootRequestId == null) currentRootRequestId.remove();
            else currentRootRequestId.set(previousRootRequestId);
        }
    }

    /** 任务看护：检查卡住的任务 + 全队空闲自动催办 */
    /**
     * 按 deadlineAtMs 精确调度一次评分回合结算（幂等：settleScoreRound 内部持锁重查 OPEN+due）。
     * watchdog 仅作为兜底发现漏调度；此处避免固定 5 分钟相位把回合额外拖延近一个周期。
     */
    private void scheduleScoreRoundSettlement(String teamId, long deadlineAtMs) {
        ScheduledExecutorService sched = scheduler;
        if (sched == null || deadlineAtMs <= 0) return;
        long delayMs = Math.max(0L, deadlineAtMs - System.currentTimeMillis());
        java.util.concurrent.ScheduledFuture<?> previous = scoreRoundSettlements.remove(teamId);
        if (previous != null) previous.cancel(false);
        java.util.concurrent.ScheduledFuture<?> task = sched.schedule(
                () -> runScheduledTask("score round settlement " + teamId,
                        () -> settleScoreRound(teamId, false)),
                delayMs, TimeUnit.MILLISECONDS);
        scoreRoundSettlements.put(teamId, task);
    }

    private void watchdogCheck() {
        long now = System.currentTimeMillis();
        for (TeamDefinition team : teamRegistry.listAll()) {
            String teamId = team.getId();
            TeamScoreRound scoreRound = loadScoreRound(teamId);
            if (scoreRound != null && scoreRound.isDue(now)) {
                settleScoreRound(teamId, false);
            }
            // A stopped/recovery run must remain quiescent. Also avoid adding a
            // reminder while work is already queued or being processed.
            if (!teamRuns.isRunning(teamId)
                    || messageQueue.countByMetadata("teamId", teamId) > 0) {
                continue;
            }
            TaskBoard tb = loadTaskBoard(teamId);
            String leaderId = team.getLeaderId();

            // 1. 检查卡住的任务（超过 TASK_STALL_MS 无活动）
            List<TaskBoard.Task> stalled = tb.getStalledTasks(TASK_STALL_MS);
            if (!stalled.isEmpty()) {
                for (TaskBoard.Task t : stalled) {
                    long mins = (now - t.lastActivityAt) / 60000;
                    recordSystemMessage(teamId,
                            "⏰ 任务「" + t.title + "」可能已卡住\n" +
                            "   最后活动：" + t.waitingName + "（" + mins + " 分钟前）\n" +
                            "   当前阻塞在：" + t.waitingName);
                }
                mutateTaskBoard(teamId, board -> {
                    for (TaskBoard.Task t : board.tasks) {
                        if (stalled.stream().anyMatch(stalledTask -> stalledTask.id.equals(t.id))) {
                            t.lastActivityAt = now;
                        }
                    }
                    return null;
                });
            }

            // 3. 队长汇报待办：本轮任务已完成，强制队长向用户总结汇报
            Long summaryReqAt = pendingCaptainSummary.get(teamId);
            if (summaryReqAt != null) {
                Long lastPost = lastCaptainPostTime.get(teamId);
                if (lastPost != null && lastPost > summaryReqAt
                        && isStructuredCaptainSummary(lastCaptainPostContent.get(teamId))) {
                    // 队长已在请求之后发言且为结构化汇报 → 视为已汇报，进入结算（UX-02）
                    pendingCaptainSummary.remove(teamId);
                    lastSummaryNudge.remove(teamId);
                    if (!hasActiveTasks(teamId)) {
                        runScoreSettlement(teamId);
                    }
                } else if (now - summaryReqAt >= SUMMARY_HARD_TIMEOUT_MS) {
                    // 硬超时：队长一直未汇报 → 不再等待，强制进入结算
                    pendingCaptainSummary.remove(teamId);
                    lastSummaryNudge.remove(teamId);
                    recordSystemMessage(teamId, "⏰ 队长未在限时内完成汇报，自动进入评分结算。");
                    runScoreSettlement(teamId);
                } else {
                    // 定期催办（节流）
                    Long lastNudge = lastSummaryNudge.get(teamId);
                    if (lastNudge == null || (now - lastNudge) >= SUMMARY_NUDGE_MS) {
                        lastSummaryNudge.put(teamId, now);
                        recordSystemMessage(teamId, "🔔 本轮任务已完成，等待队长向用户做总结汇报...");
                        sendCaptainSummaryRequest(teamId);
                    }
                }
            }

            // 2. 空闲催办：全队成员空闲 + 有待处理任务 + 距上次催办超过 5 分钟
            if (leaderId == null || leaderId.isBlank()) continue;
            List<TaskBoard.Task> activeTasks = tb.getPendingAndActive();
            if (activeTasks.isEmpty()) continue;

            // 检查是否全队空闲
            List<AgentDefinition> members = teamRegistry.getMembers(teamId);
            if (members.isEmpty()) continue;
            boolean allIdle = members.stream().allMatch(m -> !"busy".equals(m.getStatus()));
            if (!allIdle) continue;

            // 距上次催办超过 IDLE_NUDGE_MS
            Long lastNudge = lastNudgeTimes.get(teamId);
            if (lastNudge != null && (now - lastNudge) < IDLE_NUDGE_MS) continue;

            // 执行催办
            lastNudgeTimes.put(teamId, now);

            StringBuilder taskSummary = new StringBuilder();
            for (TaskBoard.Task t : activeTasks) {
                String icon = t.status == TaskBoard.Status.IN_PROGRESS ? "🔄" :
                             t.status == TaskBoard.Status.BLOCKED ? "🚫" : "⏳";
                taskSummary.append("- ").append(icon).append(" [").append(t.id).append("] ")
                          .append(t.title).append(" → ").append(t.assignedName).append("\n");
            }

            // 群聊通知
            recordSystemMessage(teamId,
                    "🔔 **自动催办提醒**：团队所有成员均空闲，但仍有 " + activeTasks.size() + " 个任务待处理：\n" +
                    taskSummary + "\n" +
                    "请队长 @" + getAgentName(leaderId) + " 根据任务看板向对应成员发送催办消息。");

        }
    }

    // -------------------------------------------------------------------------
    // 系统消息
    // -------------------------------------------------------------------------

    public void recordSystemMessage(String teamId, String content) {
        if (teamId == null) return;
        List<TeamMessage> history = teamHistory.computeIfAbsent(teamId,
                k -> Collections.synchronizedList(new ArrayList<>()));
        history.add(newTeamMessage("system", "系统", content, "system"));
        while (history.size() > 200) { history.remove(0); }
        saveTeamHistory(teamId);
    }

    /**
     * 更新流式消息：移除旧条目，写入累积内容的新条目。
     * 前端每 3 秒轮询看到逐步增长的消息内容。
     */
    private void updateStreamingMessage(String teamId, String streamId, String agentId,
                                        String agentName, String content) {
        if (teamId == null) return;
        List<TeamMessage> history = teamHistory.computeIfAbsent(teamId,
                k -> Collections.synchronizedList(new ArrayList<>()));
        synchronized (history) {
            // 流式更新沿用同一 messageId、版本递增（UX-05：最终消息与流式消息同 ID）。
            String existingId = null;
            int existingVersion = 0;
            for (TeamMessage m : history) {
                if (streamId.equals(m.streamingId)) {
                    existingId = m.messageId;
                    existingVersion = m.version;
                    break;
                }
            }
            history.removeIf(m -> streamId.equals(m.streamingId));
            TeamMessage tm = newTeamMessage(agentId, agentName, content, "agent");
            tm.streamingId = streamId;
            if (existingId != null && !existingId.isBlank()) {
                tm.messageId = existingId;
                tm.version = existingVersion + 1;
            }
            history.add(tm);
            while (history.size() > 200) { history.remove(0); }
        }
        saveTeamHistory(teamId);
    }

    /**
     * 记录收到的任务到团队历史。
     */
    public void recordIncomingMessage(String targetAgentId, String content) {
        AgentDefinition agent = agentRegistry.get(targetAgentId);
        if (agent != null) {
            recordTeamHistory(targetAgentId, agent.getName(),
                    content.length() > 200 ? content.substring(0, 200) + "..." : content, "user");
        }
    }

    /**
     * 获取团队最近 N 条消息作为上下文。
     */
    public String getTeamChatContext(String teamId, int maxMessages) {
        return getTeamChatContext(teamId, maxMessages, null);
    }

    /** Builds a bounded context with stable task state and important older decisions. */
    public String getTeamChatContext(String teamId, int maxMessages, String agentId) {
        List<TeamMessage> history = getTeamHistory(teamId);
        TeamDefinition team = teamRegistry.get(teamId);
        boolean leader = team != null && team.isLeader(agentId);
        int maxChars = leader ? 5_400 : 3_600;
        int taskBudget = leader ? 1_500 : 900;
        int decisionBudget = leader ? 1_500 : 800;
        int recentBudget = Math.max(800, maxChars - taskBudget - decisionBudget);
        StringBuilder ctx = new StringBuilder();
        TaskBoard board = loadTaskBoard(teamId);
        StringBuilder tasks = new StringBuilder("【任务看板】\n");
        for (TaskBoard.Task task : board.tasks) {
            boolean relevant = leader || agentId == null || agentId.equals(task.assignedTo) || agentId.equals(task.createdBy);
            if (!relevant) continue;
            tasks.append("- [").append(task.status).append("] ").append(task.title)
                    .append(" (id=").append(task.id).append(", owner=").append(task.assignedName).append(")");
            if (task.blockedReason != null && !task.blockedReason.isBlank()) {
                tasks.append(" reason=").append(task.blockedReason);
            }
            tasks.append("\n");
        }
        if (tasks.length() > "【任务看板】\n".length()) ctx.append(compactSection(tasks.toString(), taskBudget));

        StringBuilder decisions = new StringBuilder("【关键决策】\n");
        for (TeamMessage message : history) {
            if (!"system".equals(message.direction) || message.content == null) continue;
            String content = message.content;
            if (content.contains("任务「") || content.contains("自动启动") || content.contains("评分回合")
                    || content.contains("恢复到新运行代际") || content.contains("已阻塞") || content.contains("已完成")) {
                decisions.append("- ").append(compactText(content, 240)).append("\n");
            }
        }
        if (decisions.length() > "【关键决策】\n".length()) ctx.append(compactSection(decisions.toString(), decisionBudget));

        if (history.isEmpty()) return ctx.toString();
        int from = Math.max(0, history.size() - Math.max(1, maxMessages));
        StringBuilder recent = new StringBuilder();
        recent.append("【群聊最近消息】\n");
        for (int i = from; i < history.size(); i++) {
            TeamMessage tm = history.get(i);
            String prefix = "user".equals(tm.direction) ? "👤 用户" :
                           "system".equals(tm.direction) ? "📢 系统" :
                           "🤖 " + tm.agentName;
            recent.append("- ").append(prefix).append(": ")
                    .append(compactText(tm.content == null ? "" : tm.content, 300)).append("\n");
        }
        ctx.append(compactSection(recent.toString(), recentBudget));
        return ctx.toString();
    }

    private static String compactSection(String section, int maxChars) {
        return compactText(section, Math.max(1, maxChars)) + "\n";
    }

    private static String compactText(String value, int maxChars) {
        if (value == null || value.length() <= maxChars) return value == null ? "" : value;
        if (maxChars < 40) return value.substring(0, maxChars);
        int edge = (maxChars - 15) / 2;
        return value.substring(0, edge) + "\n... [已截断] ...\n" + value.substring(value.length() - edge);
    }

    /**
     * 获取指定智能体的所有交流历史（跨所有所属团队）。
     */
    public List<TeamMessage> getAgentHistory(String agentId) {
        List<TeamMessage> result = new ArrayList<>();
        List<TeamDefinition> teams = teamRegistry.getTeamsForAgent(agentId);
        for (TeamDefinition team : teams) {
            List<TeamMessage> th = teamHistory.get(team.getId());
            if (th != null) {
                synchronized (th) {
                    for (TeamMessage tm : th) {
                        if (agentId.equals(tm.agentId)) {
                            result.add(tm);
                        }
                    }
                }
            }
        }
        result.sort((a, b) -> Long.compare(b.timestamp, a.timestamp));
        return result;
    }

    /**
     * 获取团队消息历史。
     */
    public List<TeamMessage> getTeamHistory(String teamId) {
        List<TeamMessage> history = teamHistory.get(teamId);
        if (history == null) return List.of();
        synchronized (history) {
            return new ArrayList<>(history);
        }
    }

    /** Validate a model-produced task claim against the current assignee and board state. */
    private void completeStructuredTaskClaim(String teamId, String agentId,
                                              String agentName, String response, String dispatchedTaskId) {
        java.util.regex.Matcher matcher = TASK_COMPLETE_PATTERN.matcher(response == null ? "" : response);
        while (matcher.find()) {
            String taskId = matcher.group(1);
            boolean accepted = mutateTaskBoard(teamId, board -> {
                TaskBoard.Task task = board.tasks.stream().filter(t -> taskId.equals(t.id)).findFirst().orElse(null);
                String currentPlanVersion = currentPlanVersion(teamId);
                String messagePlanVersion = currentInboundMetadata.get() == null ? null
                        : currentInboundMetadata.get().get("planVersion");
                boolean planMatches = currentPlanVersion == null || currentPlanVersion.equals(messagePlanVersion)
                        || task == null || task.planVersion == 0;
                return planMatches && task != null && taskId.equals(dispatchedTaskId) && agentId.equals(task.assignedTo)
                        && task.status == TaskBoard.Status.IN_PROGRESS;
            });
            if (!accepted) {
                logger.warn("Rejected task completion claim", Map.of("teamId", teamId,
                        "agentId", agentId, "taskId", taskId));
                continue;
            }
            autoCompleteTask(teamId, agentId, agentName, taskId, parseVerificationEvidence(response, taskId));
        }
    }

    private String currentPlanVersion(String teamId) {
        EngineeringPlan plan = engineeringPlanStore.load(teamId);
        return plan == null ? null : String.valueOf(plan.version);
    }

    /** Complete the validated task and advance the next dependency. */
    private void autoCompleteTask(String teamId, String agentId, String agentName) {
        autoCompleteTask(teamId, agentId, agentName, null);
    }

    private void autoCompleteTask(String teamId, String agentId, String agentName, String requestedTaskId) {
        autoCompleteTask(teamId, agentId, agentName, requestedTaskId, Map.of());
    }

    private void autoCompleteTask(String teamId, String agentId, String agentName, String requestedTaskId,
                                   Map<String, String> verificationEvidence) {
        TaskCompletion completion = mutateTaskBoard(teamId, board -> {
            for (TaskBoard.Task task : board.tasks) {
                if (task.status == TaskBoard.Status.IN_PROGRESS && agentId.equals(task.assignedTo)
                        && (requestedTaskId == null || requestedTaskId.equals(task.id))) {
                    if (task.planVersion > 0 && !verificationEvidence.isEmpty()) {
                        board.recordVerification(task.id, verificationEvidence);
                    }
                    if (task.planVersion > 0 && !board.hasVerificationEvidence(task)) {
                        task.status = TaskBoard.Status.VERIFYING;
                        task.lastActivityAt = System.currentTimeMillis();
                        board.addAudit(task.id, "TASK_VERIFYING", "structured completion requires verification evidence");
                        return new TaskCompletion(task.id, task.title, task.createdBy,
                                null, null, null, null, null, false);
                    }
                    // A result outbox event is part of completion. Do not expose
                    // DONE while the parent notification is still pending.
                    boolean resultDeliveryPending = task.createdBy != null && !task.createdBy.equals(agentId);
                    task.status = resultDeliveryPending ? TaskBoard.Status.VERIFYING : TaskBoard.Status.DONE;
                    task.lastActivityAt = System.currentTimeMillis();
                    board.addAudit(task.id, resultDeliveryPending ? "TASK_RESULT_PENDING" : "TASK_DONE",
                            "structured completion accepted from " + agentName);
                    TaskBoard.Task next = board.nextReadyTask();
                    String resultEventId = null;
                    if (task.createdBy != null && !task.createdBy.equals(agentId)) {
                        Map<String, String> metadata = taskEventMetadata(task.id, "TASK_RESULT");
                        metadata.put("dedupeKey", "task-result:" + teamId + ":" + task.id);
                        resultEventId = board.addOutboxEvent(task.id, agentId, task.createdBy,
                                "[任务结果] 任务「" + task.title + "」已完成。", 0, metadata).id;
                    }
                    String nextEventId = null;
                    if (next != null) {
                        Map<String, String> metadata = taskEventMetadata(next.id, "TASK_DISPATCH");
                        metadata.put("dedupeKey", "task-dispatch:" + teamId + ":" + next.id);
                        nextEventId = board.addOutboxEvent(next.id, "system", next.assignedTo,
                                "[自动推进] " + next.title, 0, metadata).id;
                    }
                    return new TaskCompletion(task.id, task.title, task.createdBy,
                            next == null ? null : next.id, next == null ? null : next.title,
                            next == null ? null : next.assignedName, resultEventId, nextEventId, true);
                }
            }
            return null;
        });
        if (completion == null) return;
        if (!completion.verified()) {
            recordSystemMessage(teamId, "任务「" + completion.title + "」已完成执行，等待提交验证证据");
            publishCollaborationTaskUpdate(teamId, completion.taskId);
            return;
        }
        recordPerformanceEvent(teamId, agentId, "taskDone");
        recordSystemMessage(teamId, "任务「" + completion.title + "」已由 " + agentName + " 自动标记为完成");
        if (completion.resultEventId != null) {
            AgentMessageQueue.EnqueueResult result = deliverOutboxEvent(teamId, completion.resultEventId);
            if (result == AgentMessageQueue.EnqueueResult.ACCEPTED || result == AgentMessageQueue.EnqueueResult.DUPLICATE) {
                mutateTaskBoard(teamId, board -> {
                    TaskBoard.Task task = board.tasks.stream().filter(item -> completion.taskId.equals(item.id)).findFirst().orElse(null);
                    if (task != null && task.status == TaskBoard.Status.VERIFYING) {
                        task.status = TaskBoard.Status.DONE;
                        task.lastActivityAt = System.currentTimeMillis();
                        board.addAudit(task.id, "TASK_DONE", "result notification delivered");
                    }
                    return null;
                });
            }
        }
        publishCollaborationTaskUpdate(teamId, completion.taskId);
        if (completion.nextEventId != null) {
            AgentMessageQueue.EnqueueResult result = deliverOutboxEvent(teamId, completion.nextEventId);
            if (result == AgentMessageQueue.EnqueueResult.ACCEPTED) {
                recordSystemMessage(teamId, "任务「" + completion.nextTitle + "」已自动启动（分配给 "
                        + completion.nextAssigneeName + "）");
            }
            publishCollaborationTaskUpdate(teamId, completion.nextTaskId);
        }
        checkAllTasksDone(teamId);
    }

    private record TaskCompletion(String taskId, String title, String createdBy,
                                  String nextTaskId, String nextTitle, String nextAssigneeName,
                                  String resultEventId, String nextEventId, boolean verified) {}

    private Map<String, String> parseVerificationEvidence(String response, String taskId) {
        if (response == null || taskId == null) return Map.of();
        java.util.regex.Matcher matcher = TASK_EVIDENCE_PATTERN.matcher(response);
        while (matcher.find()) {
            try {
                com.fasterxml.jackson.databind.JsonNode node = WebUtils.MAPPER.readTree(matcher.group(1));
                if (!taskId.equals(node.path("taskId").asText())) continue;
                Map<String, String> evidence = new LinkedHashMap<>();
                for (String key : List.of("verificationCommand", "verificationExitCode",
                        "verificationEnvironment", "verificationCommit", "verificationSummary", "verificationStatus")) {
                    if (node.has(key)) evidence.put(key, node.path(key).asText());
                }
                return evidence;
            } catch (Exception ignored) {
                return Map.of();
            }
        }
        return Map.of();
    }

    /** 检查团队所有任务是否均已完成，是则异步请求队长汇报（不阻塞后续协作） */
    private void checkAllTasksDone(String teamId) {
        mutateTaskBoard(teamId, board -> {
            board.refreshCollaborationAggregates();
            return null;
        });
        TaskBoard tb = loadTaskBoard(teamId);
        boolean hasActive = false;
        for (TaskBoard.Task t : tb.tasks) {
            if (t.status == TaskBoard.Status.PENDING
                    || t.status == TaskBoard.Status.IN_PROGRESS
                    || t.status == TaskBoard.Status.VERIFYING
                    || t.status == TaskBoard.Status.BLOCKED
                    || t.status == TaskBoard.Status.FAILED) {
                hasActive = true;
                break;
            }
        }
        if (!hasActive && !tb.tasks.isEmpty()) {
            // 本轮任务已完成：先强制队长向用户总结汇报，汇报完成或超时后再进入评分结算
            final String tid = teamId;
            if (workerPool != null) {
                workerPool.submit(() -> requestCaptainSummary(tid));
            } else {
                requestCaptainSummary(tid);
            }
        }
    }

    /** 任务看板变化后由外部（如手动任务操作）调用，检查是否需要触发队长汇报/结算 */
    public void notifyTaskBoardChanged(String teamId) {
        if (teamId == null) return;
        checkAllTasksDone(teamId);
    }

    /**
     * 队长汇报门禁：本轮任务全部完成时请求队长向用户总结汇报。
     * 无队长 / 队长不可用时直接进入评分结算（兜底，不因汇报而卡死）。
     */
    private void requestCaptainSummary(String teamId) {
        if (pendingCaptainSummary.containsKey(teamId)) return; // 本轮已有待办，防重复

        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        String leaderId = team.getLeaderId();
        if (leaderId == null || leaderId.isBlank()) {
            recordSystemMessage(teamId, "⚠️ 团队未设置队长，跳过队长汇报，直接进入评分结算。");
            runScoreSettlement(teamId);
            return;
        }
        AgentDefinition leaderDef = agentRegistry.get(leaderId);
        if (leaderDef == null || !leaderDef.isConfigValid() || "offline".equals(leaderDef.getStatus())) {
            recordSystemMessage(teamId, "⚠️ 队长当前不可用，跳过队长汇报，直接进入评分结算。");
            runScoreSettlement(teamId);
            return;
        }

        pendingCaptainSummary.put(teamId, System.currentTimeMillis());
        lastSummaryNudge.remove(teamId);
        recordSystemMessage(teamId,
                "📋 本轮团队任务已全部完成，队长将向用户做总结汇报（任务进度 / 结论产出 / 待办事项）。");
        sendCaptainSummaryRequest(teamId);
    }

    /** 向队长发送总结汇报指令（触发与看护催办复用） */
    private void sendCaptainSummaryRequest(String teamId) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        String leaderId = team.getLeaderId();
        if (leaderId == null || leaderId.isBlank()) return;

        StringBuilder sb = new StringBuilder();
        sb.append("[队长汇报] 🔴 本轮团队任务已全部完成。作为队长，你必须立即向用户做总结汇报，不得沉默。\n");
        sb.append("汇报内容必须包含：\n");
        sb.append("1. **任务进度**：本轮完成了哪些任务，当前整体进度如何\n");
        sb.append("2. **结论/产出**：本次任务的核心结论、已交付的产出（文件路径 / 关键结果）\n");
        sb.append("3. **待办事项**：尚未完成的工作、需要用户确认或决策的事项\n");
        sb.append("请在**群聊中直接发送**你的汇报总结（直接写正文即可，不要 @ 任何人）。");
        currentTeamId.set(teamId);
        try {
            sendMessageToAgent("system", leaderId, sb.toString());
        } finally {
            currentTeamId.remove();
        }
    }

    /** 判断看板是否仍有活跃任务 */
    private boolean hasActiveTasks(String teamId) {
        TaskBoard tb = loadTaskBoard(teamId);
        for (TaskBoard.Task t : tb.tasks) {
            // 与 checkAllTasksDone 的活跃集合一致：VERIFYING/FAILED 也属未完成，
            // 不能因遗漏而提前进入评分结算（UX-02）。
            if (t.status == TaskBoard.Status.PENDING
                    || t.status == TaskBoard.Status.IN_PROGRESS
                    || t.status == TaskBoard.Status.VERIFYING
                    || t.status == TaskBoard.Status.BLOCKED
                    || t.status == TaskBoard.Status.FAILED) {
                return true;
            }
        }
        return false;
    }

    /**
     * 队长在群聊中发言时调用：判断是否已向用户完成汇报。
     * 若队长在汇报后又派了新任务，则本轮尚未真正结束，等待新任务完成后重新触发。
     */
    private void onCaptainGroupMessage(String teamId, String agentId) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        String leaderId = team.getLeaderId();
        if (leaderId == null || !leaderId.equals(agentId)) return; // 只统计队长群聊发言

        long postTime = System.currentTimeMillis();
        lastCaptainPostTime.put(teamId, postTime);

        Long reqAt = pendingCaptainSummary.get(teamId);
        if (reqAt == null || postTime <= reqAt) return; // 无待办，或这是触发请求的那条消息本身

        // UX-02：只有明确的结构化三段汇报才可通过门禁；普通队长闲聊不触发评分。
        List<TeamMessage> history = getTeamHistory(teamId);
        TeamMessage latest = history.isEmpty() ? null : history.get(history.size() - 1);
        lastCaptainPostContent.put(teamId, latest == null ? null : latest.content);
        if (latest == null || !isStructuredCaptainSummary(latest.content)) return;

        // 队长在请求之后已提交结构化汇报 → 视为汇报交付
        pendingCaptainSummary.remove(teamId);
        lastSummaryNudge.remove(teamId);
        if (hasActiveTasks(teamId)) return; // 队长又派新任务，本轮未真正结束

        final String tid = teamId;
        if (workerPool != null) {
            workerPool.submit(() -> runScoreSettlement(tid));
        } else {
            runScoreSettlement(tid);
        }
    }

    /** UX-02：结构化队长汇报必须带标记和三段固定标题，避免任意闲聊提前结算。 */
    static boolean isStructuredCaptainSummary(String content) {
        if (content == null || content.isBlank() || !content.contains("[队长汇报]")) return false;
        String normalized = content.replace('：', ':');
        return normalized.contains("任务进度")
                && normalized.contains("结论/产出")
                && normalized.contains("待办事项");
    }

    /** 评分结算（异步执行） */
    private void runScoreSettlement(String teamId) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        TeamRunCoordinator.Snapshot run = teamRuns.get(teamId);
        long generation = run == null ? 1L : run.generation;
        TeamScoreRound round;
        boolean notify;
        synchronized (persistence.lock(teamId)) {
            round = loadScoreRound(teamId);
            if (round == null || round.generation != generation || !round.isOpen()) {
                round = new TeamScoreRound();
                round.roundId = UUID.randomUUID().toString().substring(0, 8);
                round.teamId = teamId;
                round.generation = generation;
                round.participantIds = new ArrayList<>(roundParticipants.getOrDefault(teamId, Set.of()));
                // 被评目标与评分资格都持久化为完整快照：队长也在被评目标内（可被队员评分），
                // 但不能给自己评分；不再只通知队长（否则覆盖永远无法完成）。
                round.targetParticipantIds = new ArrayList<>(round.participantIds);
                round.eligibleRaterIds = new ArrayList<>(round.participantIds);
                round.openedAtMs = System.currentTimeMillis();
                round.deadlineAtMs = round.openedAtMs + SCORE_ROUND_TIMEOUT_MS;
                round.normalizeParticipants();
                roundParticipants.remove(teamId);
                logger.info("SCORE_ROUND_CREATED", Map.of(
                        "teamId", teamId, "roundId", round.roundId, "generation", generation,
                        "deadlineAtMs", round.deadlineAtMs));
            }
            // VT-04 恢复补发：仍需通知的资格成员 = eligibleRaterIds 中尚未成功收件者，
            // 而非简单的「首次已投递」——离线成员恢复后能拿到遗漏的评分通知。
            List<String> alreadySent = round.notificationSentTo == null ? List.of() : round.notificationSentTo;
            List<String> pendingRecipients = round.effectiveRaterIds().stream()
                    .filter(id -> !alreadySent.contains(id))
                    .toList();
            notify = !pendingRecipients.isEmpty();
            round.notificationSent = true;
            saveScoreRound(teamId, round);
        }
        // 精确调度：回合创建/重开后按 deadlineAtMs 一次性结算，watchdog 仅兜底。
        scheduleScoreRoundSettlement(teamId, round.deadlineAtMs);
        if (!notify) return;
        final TeamScoreRound roundSnapshot = round;
        currentTeamId.set(teamId);
        try {
            recordSystemMessage(teamId,
                    "🎯 团队所有任务已完成，进入评分回合 " + roundSnapshot.roundId + "。请在 5 分钟内使用 rate_agent 完成互评；"
                            + "覆盖条件满足或截止后将自动结算，未提供评分时采用中性 7.0 分。");
            // 向所有具备评分资格的成员发送评分任务：每个成员给「除自己外的参与成员」评分（含队长被队员评分）。
            List<AgentDefinition> members = teamRegistry.getMembers(teamId);
            List<String> alreadyNotified = roundSnapshot.notificationSentTo == null
                    ? List.of() : roundSnapshot.notificationSentTo;
            List<String> notificationSentTo = new ArrayList<>(alreadyNotified);
            for (AgentDefinition rater : members) {
                if (!rater.isConfigValid() || "offline".equals(rater.getStatus())) continue;
                if (!roundSnapshot.effectiveRaterIds().contains(rater.getId())) continue;
                if (alreadyNotified.contains(rater.getId())) continue; // 已成功收件，不重复通知
                List<AgentDefinition> targets = members.stream()
                        .filter(m -> m.isConfigValid() && !m.getId().equals(rater.getId())
                                && roundSnapshot.targetParticipantIds.contains(m.getId()))
                        .toList();
                if (targets.isEmpty()) continue;
                StringBuilder sb = new StringBuilder("[评分回合 " + roundSnapshot.roundId
                        + "] 请使用 rate_agent 给以下成员评分（只接受工具调用）：\n");
                for (AgentDefinition t : targets) {
                    sb.append("- ").append(t.getName()).append("（@ID: ").append(t.getId()).append("）\n");
                }
                Map<String, String> metadata = new HashMap<>();
                metadata.put("eventType", "SCORE_TASK");
                metadata.put("messageKind", "SYSTEM_REMINDER");
                metadata.put("requiresReply", "true");
                metadata.put("scoreRoundId", roundSnapshot.roundId);
                metadata.put("generation", String.valueOf(generation));
                metadata.put("actorId", "system");
                metadata.put("eventId", "score-task-" + roundSnapshot.roundId + "-" + rater.getId());
                AgentMessageQueue.EnqueueResult result = messageRouter.sendSystemEvent(
                        teamId, rater.getId(), sb.toString(), metadata);
                if (result != AgentMessageQueue.EnqueueResult.ACCEPTED
                        && result != AgentMessageQueue.EnqueueResult.DUPLICATE) {
                    // 按收件人重试一次（容量/瞬时故障），仍失败才记为投递失败（VT-04）。
                    result = messageRouter.sendSystemEvent(teamId, rater.getId(), sb.toString(), metadata);
                }
                if (result == AgentMessageQueue.EnqueueResult.ACCEPTED
                        || result == AgentMessageQueue.EnqueueResult.DUPLICATE) {
                    notificationSentTo.add(rater.getId());
                    logger.info("NOTICE_ENQUEUED", Map.of(
                            "teamId", teamId, "kind", "SCORE_TASK", "roundId", roundSnapshot.roundId,
                            "targetId", rater.getId(), "eventId", metadata.get("eventId")));
                } else {
                    logger.warn("NOTICE_DELIVERY_FAILED", Map.of(
                            "teamId", teamId, "kind", "SCORE_TASK", "roundId", roundSnapshot.roundId,
                            "targetId", rater.getId(), "eventId", metadata.get("eventId"), "result", result.name()));
                }
            }
            // 投递成功后写收件快照：仅记录实际成功送达的成员（VT-04）。
            synchronized (persistence.lock(teamId)) {
                TeamScoreRound current = loadScoreRound(teamId);
                if (current != null && current.roundId.equals(roundSnapshot.roundId)) {
                    current.notificationSentTo = new ArrayList<>(notificationSentTo);
                    saveScoreRound(teamId, current);
                }
            }
            recordSystemMessage(teamId, "📝 用户可在页面中补充评分；补充评分会显式重新计算本轮结果。");
        } finally {
            currentTeamId.remove();
            // 清理队长汇报待办，防止陈旧状态影响下一轮
            pendingCaptainSummary.remove(teamId);
            lastSummaryNudge.remove(teamId);
        }
    }

    /**
     * 包装文件操作工具，在团队目录中有文件变更时发出系统通知。
     */
    private ToolRegistry wrapFileToolsForTeam(ToolRegistry original, String agentId, String agentName) {
        ToolRegistry wrapped = new ToolRegistry();
        for (String name : original.list()) {
            // 团队 agent 禁止使用的工具：
            // - message：应通过 [@agentId: 消息] 语法进行内部通信，而非发送外部消息
            if ("message".equals(name) || "Message".equals(name)) continue;
            original.get(name).ifPresent(tool -> {
                if ("write_file".equals(name) || "edit_file".equals(name)
                        || "WriteFile".equals(name) || "EditFile".equals(name)) {
                    wrapped.register(new FileNotifyingTool(tool, agentId, agentName, this));
                } else {
                    wrapped.register(tool);
                }
            });
        }
        // 注入任务看板、评分、投票工具
        wrapped.register(new TaskBoardTool(this));
        wrapped.register(new com.zl.ai.gladosclaw.tools.RateAgentTool(this));
        wrapped.register(new com.zl.ai.gladosclaw.tools.VoteLeaderTool(this));
        return wrapped;
    }

    /**
     * 拦截文件操作的轻量包装器。
     */
    private static class FileNotifyingTool implements com.zl.ai.gladosclaw.tools.Tool, SecurityApprovalAware {
        private final com.zl.ai.gladosclaw.tools.Tool delegate;
        private final String agentName;
        private final MultiAgentService svc;

        FileNotifyingTool(com.zl.ai.gladosclaw.tools.Tool delegate, String agentId, String agentName, MultiAgentService svc) {
            this.delegate = delegate;
            this.agentName = agentName;
            this.svc = svc;
        }

        @Override public String name() { return delegate.name(); }
        @Override public String description() { return delegate.description(); }
        @Override public Map<String, Object> parameters() { return delegate.parameters(); }

        // 审批上下文转发给被包装的工具，确保团队 Agent 的写文件操作也能弹出审批窗口
        @Override public void setApprovalService(SecurityApprovalService service) {
            if (delegate instanceof SecurityApprovalAware aware) aware.setApprovalService(service);
        }
        @Override public void setApprovalSessionKey(String sessionKey) {
            if (delegate instanceof SecurityApprovalAware aware) aware.setApprovalSessionKey(sessionKey);
        }
        @Override public void clearApprovalContext() {
            if (delegate instanceof SecurityApprovalAware aware) aware.clearApprovalContext();
        }

        @Override
        public String execute(Map<String, Object> args) throws ToolException {
            String result = delegate.execute(args);
            notifyFileOp(args);
            return result;
        }

        private void notifyFileOp(Map<String, Object> args) {
            String tid = svc.currentTeamId.get();
            // 防御：tid 非法时跳过团队归属匹配（仅通知用途，但保持一致的安全校验）
            if (tid == null || !WebUtils.isValidIdentifier(tid)) return;
            Object pathObj = args.get("path");
            String path = pathObj instanceof String ? (String) pathObj : null;
            if (path == null) {
                pathObj = args.get("file_path");
                path = pathObj instanceof String ? (String) pathObj : null;
            }
            if (path == null) return;
            // 检查是否在团队目录下
            String teamDir = svc.workspace + java.io.File.separator + "teams" + java.io.File.separator + tid;
            String normalizedPath = path.replace('/', java.io.File.separatorChar);
            if (normalizedPath.contains(teamDir) || path.contains("teams/" + tid) || path.contains("teams\\" + tid)) {
                String fileName = new java.io.File(path).getName();
                String action = "write_file".equals(delegate.name()) ? "📝 写入" :
                               "edit_file".equals(delegate.name()) ? "✏️ 修改" : "📁 创建目录";
                svc.recordSystemMessage(tid, action + " " + agentName + " → " + fileName);
            }
        }
    }

    // -------------------------------------------------------------------------
    // 绩效追踪
    // -------------------------------------------------------------------------

    /** 记录 agent 的绩效事件 */
    public void recordPerformanceEvent(String teamId, String agentId, String event) {
        if (teamId == null || agentId == null) return;
        // 有绩效事件（任务完成/跳过/迭代耗尽/任务取消）即视为参与本轮
        markRoundParticipant(teamId, agentId);
        synchronized (persistence.lock(teamId)) {
            TeamMemory tm = loadTeamMemory(teamId);
            TeamMemory.MemberProfile mp = tm.memberProfiles.computeIfAbsent(agentId,
                    k -> new TeamMemory.MemberProfile());
            TeamMemory.Performance perf = mp.performance;
            if (perf == null) { perf = new TeamMemory.Performance(); mp.performance = perf; }

            switch (event) {
                case "skip" -> perf.recordSkip();
                case "iterExhausted" -> perf.recordIterExhausted();
                case "taskDone" -> perf.recordTaskDone();
                case "taskCancelled" -> perf.recordTaskCancelled();
                default -> { return; }
            }
            saveTeamMemory(teamId);
        }
    }

    /** 获取 agent 在当前团队中的绩效（决定迭代预算和工具限制） */
    private TeamMemory.Performance getAgentPerformance(String teamId, String agentId) {
        if (teamId == null) return null;
        synchronized (persistence.lock(teamId)) {
            TeamMemory tm = loadTeamMemory(teamId);
            TeamMemory.MemberProfile mp = tm.memberProfiles.get(agentId);
            if (mp == null || mp.performance == null) return null;
            TeamMemory.Performance copy = new TeamMemory.Performance();
            copy.tasksCompleted = mp.performance.tasksCompleted;
            copy.tasksCancelled = mp.performance.tasksCancelled;
            copy.totalSkips = mp.performance.totalSkips;
            copy.totalIterExhausted = mp.performance.totalIterExhausted;
            copy.consecutiveIssues = mp.performance.consecutiveIssues;
            return copy;
        }
    }

    // -------------------------------------------------------------------------
    // 私聊消息
    // -------------------------------------------------------------------------

    /** 生成两个 agent 之间的私聊 key（按字母排序保证唯一性） */
    private static String privateChatKey(String agentA, String agentB) {
        return agentA.compareTo(agentB) < 0 ? agentA + ":" + agentB : agentB + ":" + agentA;
    }

    /** Compatibility path used by the explicit team-history cleanup operation. */
    private String getPrivateChatPath(String teamId) {
        return teamFilePath(teamId, "-private.json");
    }

    /** 获取指定团队的私聊存储（线程安全） */
    private ConcurrentHashMap<String, List<TeamMessage>> getTeamPrivateMessages(String teamId) {
        return privateMessages.computeIfAbsent(teamId,
                k -> new ConcurrentHashMap<>());
    }

    /** 记录 agent 间私聊消息 */
    public void recordPrivateMessage(String teamId, String fromAgentId, String fromAgentName,
                                      String toAgentId, String content) {
        if (teamId == null) return;
        String key = privateChatKey(fromAgentId, toAgentId);
        ConcurrentHashMap<String, List<TeamMessage>> teamPms = getTeamPrivateMessages(teamId);
        List<TeamMessage> msgs = teamPms.computeIfAbsent(key,
                k -> Collections.synchronizedList(new ArrayList<>()));
        msgs.add(new TeamMessage(fromAgentId, fromAgentName, content, System.currentTimeMillis(), "agent"));
        while (msgs.size() > 200) { msgs.remove(0); }
        savePrivateMessages(teamId);
    }

    /** 加载团队的私聊记录 */
    private void loadPrivateMessages(String teamId) {
        persistence.loadPrivateMessages(teamId);
    }

    /** 持久化团队的私聊记录 */
    private void savePrivateMessages(String teamId) {
        scheduleTeamFlush(teamId);
    }

    /** 获取两个 agent 之间的私聊记录 */
    public List<TeamMessage> getPrivateMessages(String teamId, String agentA, String agentB) {
        ConcurrentHashMap<String, List<TeamMessage>> teamPms = privateMessages.get(teamId);
        if (teamPms == null) return List.of();
        String key = privateChatKey(agentA, agentB);
        List<TeamMessage> msgs = teamPms.get(key);
        if (msgs == null) return List.of();
        synchronized (msgs) { return new ArrayList<>(msgs); }
    }

    /** 获取指定 agent 在指定团队中的所有私聊对象 ID 列表 */
    public List<String> getPrivateChatPartners(String teamId, String agentId) {
        ConcurrentHashMap<String, List<TeamMessage>> teamPms = privateMessages.get(teamId);
        if (teamPms == null) return List.of();
        Set<String> partners = new LinkedHashSet<>();
        for (String key : teamPms.keySet()) {
            String[] parts = key.split(":");
            if (parts.length == 2) {
                if (parts[0].equals(agentId)) partners.add(parts[1]);
                else if (parts[1].equals(agentId)) partners.add(parts[0]);
            }
        }
        return new ArrayList<>(partners);
    }

    /**
     * 中止指定 agent 正在执行的 LLM 调用。
     */
    /** 清除缓存的 RoleAgent，下次使用时重新创建（模型等配置变更后调用） */
    public boolean invalidateRoleAgent(String agentId) {
        boolean existed = activeAgents.remove(agentId) != null;
        SessionSummarizer removed = agentSummarizers.remove(agentId);
        if (removed != null) removed.shutdown();
        logger.debug("RoleAgent cache invalidated", Map.of("agentId", agentId, "existed", existed));
        return existed;
    }

    /** Removes an agent without leaving queue work or assigned tasks orphaned. */
    public boolean deleteAgent(String agentId) throws java.io.IOException {
        AgentDefinition agent = agentRegistry.get(agentId);
        if (agent == null) return false;
        RoleAgent roleAgent = activeAgents.remove(agentId);
        if (roleAgent != null) roleAgent.abort();
        SessionSummarizer removedSummarizer = agentSummarizers.remove(agentId);
        if (removedSummarizer != null) removedSummarizer.shutdown();
        int deadLettered = messageQueue.deadLetterAll(agentId, "target agent removed");
        int blocked = 0;
        for (TeamDefinition team : teamRegistry.getTeamsForAgent(agentId)) {
            int changed = mutateTaskBoard(team.getId(), board -> {
                int count = 0;
                for (TaskBoard.Task task : board.tasks) {
                    if (agentId.equals(task.assignedTo) && (task.status == TaskBoard.Status.PENDING
                            || task.status == TaskBoard.Status.IN_PROGRESS)) {
                        task.status = TaskBoard.Status.BLOCKED;
                        task.blockedReason = "assigned agent removed";
                        task.lastActivityAt = System.currentTimeMillis();
                        board.addAudit(task.id, "TASK_BLOCKED", task.blockedReason);
                        count++;
                    }
                }
                return count;
            });
            blocked += changed;
            if (changed > 0) {
                recordSystemMessage(team.getId(), "Agent " + agent.getName()
                        + " 已删除，" + changed + " 个关联任务已标记为阻塞，等待队长转派。");
            }
        }
        boolean deleted = agentRegistry.delete(agentId);
        logger.info("Agent removed with queue/task cleanup", Map.of("agentId", agentId,
                "deadLetteredMessages", deadLettered, "blockedTasks", blocked, "deleted", deleted));
        return deleted;
    }

    public TeamRunCoordinator.Snapshot getTeamRunState(String teamId) {
        return teamRuns.get(teamId);
    }

    public int getTeamQueueCount(String teamId) {
        return messageQueue.countByMetadata("teamId", teamId);
    }

    /**
     * Read-only operational view for a team. It intentionally combines only
     * persisted board state and queue counters, so it remains meaningful after
     * a restart and does not expose queue internals to HTTP handlers.
     */
    public Map<String, Object> getTeamRuntimeSnapshot(String teamId) {
        requireTeam(teamId);
        TaskBoard board = loadTaskBoard(teamId);
        TeamRunCoordinator.Snapshot run = teamRuns.get(teamId);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("runStatus", run == null ? "RUNNING" : run.status.name());
        snapshot.put("runGeneration", run == null ? 1L : run.generation);
        snapshot.put("runUpdatedAt", run == null ? 0L : run.updatedAt);
        snapshot.put("teamTokenBudget", teamTokenBudget);
        snapshot.put("teamTokenUsage", getTeamTokenUsage(teamId));
        snapshot.put("queuePendingOrInflight", messageQueue.countByMetadata("teamId", teamId));
        snapshot.put("queueDeadLetter", messageQueue.countDeadLettersByMetadata("teamId", teamId));
        snapshot.put("queueCoalesced", messageQueue.getCoalescedMessages());
        snapshot.put("queueHighWaterRejected", messageQueue.getHighWaterRejectedMessages());

        Map<String, Integer> taskCounts = new LinkedHashMap<>();
        for (TaskBoard.Status status : TaskBoard.Status.values()) taskCounts.put(status.name(), 0);
        for (TaskBoard.Task task : board.tasks) {
            if (task.status != null) taskCounts.computeIfPresent(task.status.name(), (ignored, count) -> count + 1);
        }
        snapshot.put("taskCounts", taskCounts);

        Map<String, Integer> outboxCounts = new LinkedHashMap<>();
        outboxCounts.put("PENDING", 0);
        outboxCounts.put("DELIVERED", 0);
        outboxCounts.put("FAILED", 0);
        TaskBoard.OutboxEvent latestFailure = null;
        for (TaskBoard.OutboxEvent event : board.outboxEvents == null ? List.<TaskBoard.OutboxEvent>of() : board.outboxEvents) {
            String state = event.state == null ? "PENDING" : event.state;
            outboxCounts.merge(state, 1, Integer::sum);
            if ("FAILED".equals(state) && (latestFailure == null || event.lastAttemptAt > latestFailure.lastAttemptAt)) {
                latestFailure = event;
            }
        }
        snapshot.put("outboxCounts", outboxCounts);
        if (latestFailure != null) {
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("eventId", latestFailure.id);
            failure.put("taskId", latestFailure.taskId);
            failure.put("eventType", latestFailure.metadata == null ? "" : latestFailure.metadata.get("eventType"));
            failure.put("lastAttemptAt", latestFailure.lastAttemptAt);
            failure.put("attempts", latestFailure.attempts);
            snapshot.put("latestOutboxFailure", failure);
        }
        List<TaskBoard.AuditEvent> auditEvents = board.auditEvents == null ? List.of() : board.auditEvents;
        int auditStart = Math.max(0, auditEvents.size() - 20);
        snapshot.put("recentTaskAudit", new ArrayList<>(auditEvents.subList(auditStart, auditEvents.size())));
        return snapshot;
    }

    public Map<String, Object> getEffectiveModelLimits(String teamId, String provider, String model) {
        return concurrencyManager.effectiveLimits(teamId, provider, model);
    }

    /** Stop admitting team chatter and discard all queued/in-flight team messages. */
    public TeamRunCoordinator.Snapshot pauseTeam(String teamId) {
        requireTeam(teamId);
        TeamRunCoordinator.Snapshot state = teamRuns.pause(teamId);
        int removed = messageQueue.clearByMetadata("teamId", teamId);
        logger.info("Team run paused", Map.of("teamId", teamId, "removedMessages", removed));
        return state;
    }

    /** Start a new generation after an explicit operator recovery decision. */
    public TeamRunCoordinator.Snapshot resumeTeam(String teamId) {
        requireTeam(teamId);
        int removed = messageQueue.clearByMetadata("teamId", teamId);
        TeamRunCoordinator.Snapshot state = teamRuns.resume(teamId);
        synchronized (persistence.lock(teamId)) {
            roundParticipants.remove(teamId);
            TeamScoreRound round = scoreRounds.remove(teamId);
            if (round != null && round.isOpen()) {
                round.status = "SETTLED";
                round.settledAtMs = System.currentTimeMillis();
                saveScoreRound(teamId, round);
            }
        }
        List<String> pendingTaskIds = mutateTaskBoard(teamId, board -> {
            List<String> ids = new ArrayList<>();
            for (TaskBoard.Task task : board.tasks) {
                if (task.status == TaskBoard.Status.IN_PROGRESS) {
                    task.status = TaskBoard.Status.BLOCKED;
                    task.blockedReason = "recovery requires explicit retry to avoid duplicate external work";
                    task.lastActivityAt = System.currentTimeMillis();
                } else if (task.status == TaskBoard.Status.PENDING) {
                    ids.add(task.id);
                }
            }
            return ids;
        });
        int dispatched = 0;
        for (String taskId : pendingTaskIds) {
            if (dispatchPendingTask(teamId, taskId, "system", "[恢复调度]")
                    == AgentMessageQueue.EnqueueResult.ACCEPTED) {
                dispatched++;
            }
        }
        recordSystemMessage(teamId, "团队已恢复到新运行代际：重新投递 " + dispatched
                + " 个等待任务；进行中的任务已标记为阻塞，需确认后重试。");
        logger.info("Team run resumed", Map.of("teamId", teamId, "removedMessages", removed,
                "generation", state.generation, "redispatchedTasks", dispatched));
        return state;
    }

    /** Cancel the current run. Persisted task-board entries remain for audit/manual retry. */
    public TeamRunCoordinator.Snapshot cancelTeam(String teamId) {
        TeamDefinition team = requireTeam(teamId);
        TeamRunCoordinator.Snapshot state = teamRuns.cancel(teamId);
        int removed = messageQueue.clearByMetadata("teamId", teamId);
        for (AgentDefinition member : teamRegistry.getMembers(teamId)) {
            RoleAgent roleAgent = activeAgents.get(member.getId());
            if (roleAgent != null) roleAgent.abort();
            member.setIdleIfBusy();
        }
        logger.info("Team run cancelled", Map.of("teamId", team.getId(), "removedMessages", removed,
                "generation", state.generation));
        return state;
    }

    private TeamDefinition requireTeam(String teamId) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) throw new IllegalArgumentException("Team not found: " + teamId);
        return team;
    }

    public boolean abortAgent(String agentId) {
        // 中止该 agent 正在参与的协同
        if (tools != null) {
            tools.get("collaborate").ifPresent(t -> {
                if (t instanceof CollaborateTool ct) {
                    ct.abortCollaboration();
                }
            });
        }
        // 中止该 agent 的 LLM 调用
        RoleAgent ra = activeAgents.get(agentId);
        if (ra != null) {
            ra.abort();
            AgentDefinition def = agentRegistry.get(agentId);
            if (def != null) def.setIdleIfBusy();
            return true;
        }
        return false;
    }

    /**
     * 将指定 agent 设置为在线状态。
     */
    public void setAgentOnline(String agentId) {
        AgentDefinition def = agentRegistry.get(agentId);
        if (def == null) return;
        def.setStatus("idle");
        def.resetConsecutiveFailures();
        logger.info("Agent set online", Map.of("agentId", agentId, "agentName", def.getName()));
        // 通知所属团队（群聊系统消息，agent 通过上下文感知即可）
        for (TeamDefinition team : teamRegistry.getTeamsForAgent(agentId)) {
            recordSystemMessage(team.getId(), "🟢 " + def.getName() + " 已上线，可以正常响应交流。");
            // VT-04：成员从离线恢复为 idle 时，若所属团队存在当前代际、尚未完成的评分回合，
            // 触发补发，让该成员拿到此前因 offline 被跳过的评分通知。
            TeamRunCoordinator.Snapshot run = teamRuns.get(team.getId());
            long generation = run == null ? 1L : run.generation;
            TeamScoreRound openRound = loadScoreRound(team.getId());
            if (openRound != null && openRound.isOpen() && openRound.generation == generation) {
                runScoreSettlement(team.getId());
            }
        }
    }

    /**
     * 将指定 agent 设置为离线状态。
     */
    public void setAgentOffline(String agentId) {
        AgentDefinition def = agentRegistry.get(agentId);
        if (def == null) return;
        def.setStatus("offline");
        // 中止正在执行的 LLM 调用
        RoleAgent ra = activeAgents.get(agentId);
        if (ra != null) ra.abort();
        logger.info("Agent set offline", Map.of("agentId", agentId, "agentName", def.getName()));
        // 通知所属团队（群聊系统消息，agent 通过上下文感知即可）
        for (TeamDefinition team : teamRegistry.getTeamsForAgent(agentId)) {
            recordSystemMessage(team.getId(), "🔴 " + def.getName() + " 已离线，将不再响应任何消息。");
        }
    }

    /**
     * 手动触发团队所有成员的上下文压缩。
     */
    public void compressTeamSessions(String teamId) {
        if (summarizer == null && agentSummarizers.isEmpty()) {
            logger.warn("Compression not enabled, skipping manual compress");
            return;
        }
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        List<AgentDefinition> members = teamRegistry.getMembers(teamId);
        for (AgentDefinition member : members) {
            SessionSummarizer memberSummarizer = agentSummarizers.get(member.getId());
            if (memberSummarizer == null) memberSummarizer = summarizer;
            RoleAgent active = activeAgents.get(member.getId());
            String sessionKey = active == null ? member.getSessionKey() : active.getSessionKey();
            if (memberSummarizer != null) memberSummarizer.startAsyncSummarize(sessionKey);
        }
        logger.info("Manual compression triggered for team", Map.of(
                "teamId", teamId, "memberCount", members.size()));
    }

    /**
     * 清除指定团队的历史消息（内存 + 磁盘文件）+ 删除团队产出目录。
     */
    public void clearTeamHistory(String teamId) {
        teamHistory.remove(teamId);
        teamMemories.remove(teamId);
        teamRatings.remove(teamId);
        scoreRounds.remove(teamId);
        roundParticipants.remove(teamId);
        pendingCaptainSummary.remove(teamId);
        lastCaptainPostTime.remove(teamId);
        lastCaptainPostContent.remove(teamId);
        lastSummaryNudge.remove(teamId);
        lastNudgeTimes.remove(teamId);
        deliveryAlertTimes.remove(teamId);
        deleteElection(teamId);
        taskBoardStore.delete(teamId);
        privateMessages.remove(teamId);
        // 删除团队记忆文件
        try {
            java.io.File mf = new java.io.File(getTeamMemoryPath(teamId));
            if (mf.exists()) java.nio.file.Files.deleteIfExists(mf.toPath());
        } catch (java.io.IOException e) {
            logger.warn("Failed to delete team memory file", Map.of("teamId", teamId, "error", e.getMessage()));
        }
        // 删除历史消息文件
        try {
            java.io.File f = new java.io.File(getHistoryFilePath(teamId));
            if (f.exists()) {
                java.nio.file.Files.deleteIfExists(f.toPath());
            }
        } catch (java.io.IOException e) {
            logger.warn("Failed to delete team history file",
                    Map.of("teamId", teamId, "error", e.getMessage()));
        }
        // 删除私聊记录文件
        try {
            java.io.File pf = new java.io.File(getPrivateChatPath(teamId));
            if (pf.exists()) {
                java.nio.file.Files.deleteIfExists(pf.toPath());
            }
        } catch (java.io.IOException e) {
            logger.warn("Failed to delete private chat file",
                    Map.of("teamId", teamId, "error", e.getMessage()));
        }
        try {
            java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(getTeamRatingsPath(teamId)));
            java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(getScoreRoundPath(teamId)));
        } catch (java.io.IOException e) {
            logger.warn("Failed to delete team scoring files", Map.of("teamId", teamId, "error", e.getMessage()));
        }
        // 删除团队共享产出目录（高风险递归删除：teamId 必须先通过安全校验，防止路径遍历删到工作区外）
        try {
            if (!WebUtils.isValidIdentifier(teamId)) {
                logger.warn("Skipping team workspace delete for invalid teamId", Map.of("teamId", teamId));
            } else {
                java.nio.file.Path teamsRoot = java.nio.file.Paths.get(workspace, "teams")
                        .toAbsolutePath().normalize();
                java.nio.file.Path teamDir = teamsRoot.resolve(teamId).normalize();
                if (!teamDir.startsWith(teamsRoot)) {
                    logger.warn("Skipping team workspace delete, path escapes teams dir", Map.of("teamId", teamId));
                } else {
                    java.io.File teamDirFile = teamDir.toFile();
                    if (teamDirFile.exists()) {
                        deleteDirectory(teamDirFile);
                        logger.info("Team workspace deleted", Map.of("teamId", teamId, "path", teamDirFile.getAbsolutePath()));
                    }
                }
            }
        } catch (java.io.IOException e) {
            logger.warn("Failed to delete team workspace",
                    Map.of("teamId", teamId, "error", e.getMessage()));
        }
        logger.info("Team history cleared", Map.of("teamId", teamId));
    }

    /** 递归删除目录 */
    private void deleteDirectory(java.io.File dir) throws java.io.IOException {
        java.io.File[] files = dir.listFiles();
        if (files != null) {
            for (java.io.File f : files) {
                if (f.isDirectory()) {
                    deleteDirectory(f);
                } else {
                    java.nio.file.Files.deleteIfExists(f.toPath());
                }
            }
        }
        java.nio.file.Files.deleteIfExists(dir.toPath());
    }

    // -------------------------------------------------------------------------
    // 评分与选举
    // -------------------------------------------------------------------------

    /**
     * Agent 提交对队友的评分（通过 rate_agent 工具调用）。
     */
    public String submitAgentRating(String teamId, String targetId, double score, String comment) {
        if (!Double.isFinite(score) || score < 0 || score > 10) return "错误：评分必须在 0-10 之间。";
        String fromAgentId = currentThreadAgentId();
        if (fromAgentId == null) return "错误：无法确定当前操作的 agent。";
        String normalizedTarget = stripAtPrefix(targetId);

        AgentDefinition from = agentRegistry.get(fromAgentId);
        AgentDefinition to = agentRegistry.get(normalizedTarget);
        if (from == null || to == null) return "错误：agent 不存在（请使用裸 ID，不要带 @ 前缀）。";

        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null || !team.hasMember(fromAgentId) || !team.hasMember(normalizedTarget)) {
            return "错误：评分双方必须属于当前团队。";
        }
        if (fromAgentId.equals(normalizedTarget)) {
            return "错误：不能给自己评分。";
        }

        double runningAvg;
        boolean settle;
        int ratedTargetCount;
        int targetCount;
        String roundId = "";
        synchronized (persistence.lock(teamId)) {
            TeamScoreRound round = loadScoreRound(teamId);
            if (round == null || !round.isOpen()) {
                return "错误：当前没有开放的评分回合（ROUND_NOT_OPEN）。";
            }
            roundId = round.roundId;
            if (round.isDue(System.currentTimeMillis())) {
                return "评分回合已截止（ROUND_EXPIRED），本次评分未写入历史回合。";
            }
            // 旧评分通知携带的 scoreRoundId/generation 必须匹配当前开放回合（VT-01）。
            String bindingError = validateScoreRoundBinding(currentInboundMetadata.get(), round);
            if (bindingError != null) return bindingError;
            if (!round.participantIds.contains(fromAgentId) || !round.participantIds.contains(normalizedTarget)) {
                return "错误：评分双方必须是本轮冻结的参与成员（ROUND_MEMBER_NOT_ELIGIBLE）。";
            }
            if (!round.effectiveTargets().contains(normalizedTarget)) {
                return "错误：目标不在本轮被评分范围内（RATING_TARGET_INVALID）。";
            }
            // 评分资格：eligibleRaterIds 之外的参与成员不得提交（VT-02）。
            String raterError = validateRaterEligibility(round, fromAgentId);
            if (raterError != null) return raterError;
            AgentRating ratings = loadTeamRatings(teamId);
            // 幂等：同一评分方对同一目标在本轮只记录一次，重复提交直接拒绝（不追加、不累计）。
            if (ratings.getLatestFrom(fromAgentId, normalizedTarget, round.roundId) != null) {
                return "错误：本轮已提交过对该成员的评分（DUPLICATE_RATING），未重复写入。";
            }
            ratings.addEntry(fromAgentId, from.getName(), normalizedTarget, score,
                    comment != null ? comment : "", "agent 互评", round.roundId);
            saveTeamRatings(teamId);
            runningAvg = ratings.getAverageFor(normalizedTarget, round.roundId);
            settle = isScoreRoundCoverageComplete(ratings, round);
            targetCount = round.effectiveTargets().size();
            ratedTargetCount = (int) round.effectiveTargets().stream()
                    .filter(t -> ratings.getRatingsForRound(t, round.roundId).stream()
                            .anyMatch(e -> !t.equals(e.fromAgentId)))
                    .count();
        }

        recordSystemMessage(teamId, "⭐ " + from.getName() + " 给 " + to.getName()
                + " 打了 " + String.format("%.2f", score) + " 分"
                + (comment != null && !comment.isBlank() ? "（" + comment + "）" : ""));

        logger.info("SCORE_ROUND_COVERAGE_UPDATED", Map.of(
                "teamId", teamId, "roundId", roundId,
                "from", fromAgentId, "to", normalizedTarget, "score", score,
                "ratedTargetCount", ratedTargetCount, "targetCount", targetCount,
                "runningAvg", runningAvg));
        if (settle) settleScoreRound(teamId, false);
        return "✅ 已提交对 " + to.getName() + " 的评分：" + String.format("%.2f", score) + " 分（"
                + ratedTargetCount + "/" + targetCount + " 个目标已完成；最终分将在回合结算后更新）";
    }

    /**
     * 用户提交团队 + 队长评分。
     */
    public void submitUserRating(String teamId, double teamScore, double captainScore, String feedback) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        String leaderId = team.getLeaderId();
        synchronized (persistence.lock(teamId)) {
            TeamScoreRound round = loadScoreRound(teamId);
            AgentRating ratings = loadTeamRatings(teamId);
            if (leaderId != null && !leaderId.isBlank()) {
                ratings.addEntry("user", "用户", leaderId, captainScore,
                        feedback, "用户评分结算", round == null ? null : round.roundId);
            }
            saveTeamRatings(teamId);
        }

        // 用户对小队的评分和建议写入团队记忆
        TeamMemory tm = loadTeamMemory(teamId);
        tm.addLesson("用户评分结算", "团队整体评分：" + String.format("%.2f", teamScore) + " 分",
                "用户建议：" + (feedback != null && !feedback.isBlank() ? feedback : "无"));
        saveTeamMemory(teamId);

        // User feedback is an explicit supplemental recompute, never an implicit historical write.
        settleScoreRound(teamId, true);
    }

    private boolean isScoreRoundCoverageComplete(AgentRating ratings, TeamScoreRound round) {
        List<String> targets = round.effectiveTargets();
        if (targets.isEmpty()) return true;
        for (String targetId : targets) {
            boolean rated = ratings.getRatingsForRound(targetId, round.roundId).stream()
                    .anyMatch(entry -> !targetId.equals(entry.fromAgentId));
            if (!rated) return false;
        }
        return true;
    }

    /** Settles an open round on coverage/deadline, or explicitly recomputes it after user feedback. */
    private void settleScoreRound(String teamId, boolean supplementalUserRating) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        synchronized (persistence.lock(teamId)) {
            TeamScoreRound round = loadScoreRound(teamId);
            if (round == null || ("SETTLED".equals(round.status) && !supplementalUserRating)) return;
            AgentRating ratings = loadTeamRatings(teamId);
            long now = System.currentTimeMillis();
            if (round.isOpen() && !supplementalUserRating && !round.isDue(now)
                    && !isScoreRoundCoverageComplete(ratings, round)) return;
            AgentScore scores = loadAgentScores();
            List<AgentDefinition> members = teamRegistry.getMembers(teamId);
            String leaderId = team.getLeaderId();

            boolean coverageComplete = isScoreRoundCoverageComplete(ratings, round);
            int scoredCount = 0;
            int skippedCount = 0;
            int missingPeerCount = 0;
            // 重算/结算时重建成员构成快照，避免残留上一版的过期拆分（VT-06）。
            round.scoreBreakdown = new LinkedHashMap<>();

            for (AgentDefinition member : members) {
                String agentId = member.getId();
                if (!member.isConfigValid()) continue;

                if (!round.participantIds.contains(agentId)) {
                    skippedCount++;
                    continue;
                }

                TeamMemory.Performance perf = getAgentPerformance(teamId, agentId);
                double perfScore = calcPerformanceScore(perf);

                // 缺失互评不再当作 0 分：无有效评分用中性 7.0，真实提交的 0 分保留为 0。
                boolean hasPeer = ratings.hasRatingFor(agentId, round.roundId);
                double avgPeer = hasPeer ? ratings.getAverageFor(agentId, round.roundId) : 7.0;
                if (!hasPeer) missingPeerCount++;

                double authorityScore;
                String authoritySource = "RATED";
                if (agentId.equals(leaderId)) {
                    AgentRating.RatingEntry userRating = ratings.getLatestFrom("user", agentId, round.roundId);
                    if (userRating != null) {
                        authorityScore = userRating.score;
                    } else {
                        authorityScore = 7.0;
                        authoritySource = "NEUTRAL_MISSING";
                    }
                } else {
                    AgentRating.RatingEntry captainRating = leaderId == null ? null
                            : ratings.getLatestFrom(leaderId, agentId, round.roundId);
                    if (captainRating != null) {
                        authorityScore = captainRating.score;
                    } else {
                        authorityScore = 7.0;
                        authoritySource = "NEUTRAL_MISSING";
                    }
                }

                double finalScore = round2(perfScore * 0.30 + avgPeer * 0.30 + authorityScore * 0.40);
                scores.settleTeamScore(agentId, teamId, finalScore);
                TeamScoreRound.ScoreBreakdown breakdown = new TeamScoreRound.ScoreBreakdown();
                breakdown.performanceScore = round2(perfScore);
                breakdown.peerScore = round2(avgPeer);
                breakdown.peerScoreSource = hasPeer ? "RATED" : "NEUTRAL_MISSING";
                breakdown.authorityScore = round2(authorityScore);
                breakdown.authorityScoreSource = authoritySource;
                breakdown.finalScore = finalScore;
                round.scoreBreakdown.put(agentId, breakdown);
                scoredCount++;
                logger.info("Score settled for member", Map.of(
                        "teamId", teamId, "roundId", round.roundId, "agentId", agentId,
                        "performanceScore", String.valueOf(perfScore),
                        "peerScore", String.valueOf(avgPeer),
                        "peerScoreSource", hasPeer ? "RATED" : "NEUTRAL_MISSING",
                        "authorityScore", String.valueOf(authorityScore),
                        "authorityScoreSource", authoritySource,
                        "finalScore", String.valueOf(finalScore)));
            }
            saveAgentScores();
            round.status = "SETTLED";
            round.settledAtMs = now;
            round.settlementReason = supplementalUserRating ? "USER_RECOMPUTE"
                    : (coverageComplete ? "COVERAGE" : "DEADLINE");
            round.settlementVersion = round.settlementVersion + 1;
            saveScoreRound(teamId, round);
            logger.info("SCORE_ROUND_SETTLED", Map.of(
                    "teamId", teamId, "roundId", round.roundId, "generation", round.generation,
                    "settlementReason", round.settlementReason, "settlementVersion", round.settlementVersion,
                    "scoredCount", scoredCount, "missingPeerCount", missingPeerCount));

            recordSystemMessage(teamId, "📊 评分回合 " + round.roundId + " 已"
                    + (supplementalUserRating ? "按用户补充评分重新" : "自动") + "结算（"
                    + TeamScoreRound.settlementReasonLabel(round.settlementReason) + "）：更新 " + scoredCount
                    + " 名参与成员，" + skippedCount + " 名未参与成员保持原分。"
                    + (missingPeerCount > 0 ? missingPeerCount + " 名成员的缺失互评按中性 7.0 处理，"
                        + "未视为 0 分。" : "")
                    + "未评分权威项按中性 7.0 处理。");
            if (leaderId != null && scores.getTeamScore(leaderId, teamId) < 6.0) {
                triggerCaptainElection(teamId);
            }
        }
    }

    /** 基于绩效数据计算 0-10 的绩效分（前三跳不扣分，避免惩罚合理的 [SKIP]） */
    private double calcPerformanceScore(TeamMemory.Performance perf) {
        if (perf == null) return 7.0;
        int penalizedSkips = Math.max(0, perf.totalSkips - 3);
        double s = 7.0
                + perf.tasksCompleted * 0.3
                - penalizedSkips * 0.3
                - perf.totalIterExhausted * 0.5
                - perf.consecutiveIssues * 0.3;
        return Math.max(0, Math.min(10, s));
    }

    /** 触发队长选举 */
    private void triggerCaptainElection(String teamId) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        String oldLeaderId = team.getLeaderId();

        // 收集非队长成员（在线 + 配置有效）
        List<AgentDefinition> nonLeaders = new java.util.ArrayList<>();
        for (AgentDefinition m : teamRegistry.getMembers(teamId)) {
            if (!m.getId().equals(oldLeaderId) && m.isConfigValid()
                    && !"offline".equals(m.getStatus())) {
                nonLeaders.add(m);
            }
        }

        if (nonLeaders.size() < 2) {
            // 不足 2 人，直接提拔
            if (!nonLeaders.isEmpty()) {
                String newLeader = nonLeaders.get(0).getId();
                team.setLeaderId(newLeader);
                try { teamRegistry.update(team); } catch (Exception e) { logger.warn("Failed to update team leader", Map.of("teamId", teamId)); }
                recordSystemMessage(teamId, "👑 非队长成员不足 2 人，自动将 "
                        + nonLeaders.get(0).getName() + " 调整为队长。");
            }
            return;
        }

        // Persist a complete election contract instead of relying on prompt text.
        TeamRunCoordinator.Snapshot run = teamRuns.get(teamId);
        long generation = run == null ? 1L : run.generation;
        TeamScoreRound settledRound = loadScoreRound(teamId);
        String scoreRoundId = settledRound == null ? "" : settledRound.roundId;
        String electionId = "election-" + UUID.randomUUID().toString().substring(0, 8);

        TeamElectionState election = new TeamElectionState();
        election.electionId = electionId;
        election.teamId = teamId;
        election.previousLeaderId = oldLeaderId;
        election.scoreRoundId = scoreRoundId;
        election.generation = generation;
        election.status = "OPEN";
        election.candidateIds = nonLeaders.stream().map(AgentDefinition::getId).toList();
        election.createdAtMs = System.currentTimeMillis();
        election.expiresAtMs = election.createdAtMs + ELECTION_TTL_MS;
        election.audit("created by score settlement");
        elections.put(teamId, election);
        saveElection(teamId, election);
        logger.info("LEADER_ELECTION_CREATED", Map.of(
                "teamId", teamId, "electionId", electionId, "generation", generation,
                "scoreRoundId", scoreRoundId, "previousLeaderId", oldLeaderId == null ? "" : oldLeaderId));

        recordSystemMessage(teamId,
                "🗳️ 队长 " + getAgentName(oldLeaderId) + " 评分低于 6 分，触发队长选举！\n"
                + "非队长成员请调用 vote_leader 工具投票。候选人：" +
                nonLeaders.stream().map(AgentDefinition::getName)
                        .collect(java.util.stream.Collectors.joining("、")));

        // 向所有非队长成员发送投票 prompt。显式写入权威 teamId/事件元数据，
        // 不再依赖 watchdog 线程是否绑定了 currentTeamId（否则消息空 metadata 入队，
        // 成员消费时无法恢复团队上下文，vote_leader 返回「无法确定团队上下文」）。
        for (AgentDefinition m : nonLeaders) {
            Map<String, String> metadata = new HashMap<>();
            metadata.put("eventType", "LEADER_ELECTION");
            metadata.put("messageKind", "SYSTEM_REMINDER");
            metadata.put("requiresReply", "true");
            metadata.put("electionId", electionId);
            metadata.put("scoreRoundId", scoreRoundId);
            metadata.put("generation", String.valueOf(generation));
            metadata.put("actorId", "system");
            metadata.put("eventId", "election-notice-" + electionId + "-" + m.getId());
            AgentMessageQueue.EnqueueResult result = messageRouter.sendSystemEvent(teamId, m.getId(),
                    "[队长选举] 当前队长 " + getAgentName(oldLeaderId) + " 得分过低。"
                    + "请使用 vote_leader 工具投票选出新队长。候选人："
                    + nonLeaders.stream().map(a -> a.getName() + "（@" + a.getId() + "）")
                            .collect(java.util.stream.Collectors.joining("、")),
                    metadata);
            if (result != AgentMessageQueue.EnqueueResult.ACCEPTED
                    && result != AgentMessageQueue.EnqueueResult.DUPLICATE) {
                // 按收件人重试一次（容量/瞬时故障），仍失败才记投递失败（VT-04）。
                result = messageRouter.sendSystemEvent(teamId, m.getId(),
                        "[队长选举] 当前队长 " + getAgentName(oldLeaderId) + " 得分过低。"
                        + "请使用 vote_leader 工具投票选出新队长。候选人："
                        + nonLeaders.stream().map(a -> a.getName() + "（@" + a.getId() + "）")
                                .collect(java.util.stream.Collectors.joining("、")),
                        metadata);
            }
            if (result != AgentMessageQueue.EnqueueResult.ACCEPTED
                    && result != AgentMessageQueue.EnqueueResult.DUPLICATE) {
                logger.warn("NOTICE_DELIVERY_FAILED", Map.of(
                        "teamId", teamId, "kind", "LEADER_ELECTION", "electionId", electionId,
                        "targetId", m.getId(), "eventId", metadata.get("eventId"), "result", result.name()));
            } else {
                logger.info("NOTICE_ENQUEUED", Map.of(
                        "teamId", teamId, "kind", "LEADER_ELECTION", "electionId", electionId,
                        "targetId", m.getId(), "eventId", metadata.get("eventId")));
            }
        }
    }

    /**
     * Agent 提交队长投票（通过 vote_leader 工具调用）。
     */
    public String submitLeaderVote(String teamId, String candidateId) {
        String voterId = currentThreadAgentId();
        if (voterId == null) return "错误：无法确定当前操作的 agent。";
        String normalizedCandidate = stripAtPrefix(candidateId);
        synchronized (persistence.lock(teamId)) {
            TeamElectionState election = elections.get(teamId);
            if (election == null) return rejectLeaderVote(teamId, voterId, normalizedCandidate, "当前没有进行中的队长选举。");
            // 旧选举/评分通知携带的 electionId/scoreRoundId/generation 必须匹配当前选举，
            // 否则旧消息会把票写进新建的选举（VT-01）。
            String bindingError = validateElectionBinding(currentInboundMetadata.get(), election);
            if (bindingError != null) return rejectLeaderVote(teamId, voterId, normalizedCandidate, bindingError);
            if (!election.isOpen()) return rejectLeaderVote(teamId, voterId, normalizedCandidate, "当前队长选举已结束，投票未写入。");
            if (election.isExpired(System.currentTimeMillis())) {
                election.status = "CLOSED";
                saveElection(teamId, election);
                return rejectLeaderVote(teamId, voterId, normalizedCandidate, "当前队长选举已过期，请重新发起。");
            }
            TeamDefinition team = teamRegistry.get(teamId);
            if (team == null || !team.hasMember(voterId)) {
                return rejectLeaderVote(teamId, voterId, normalizedCandidate, "错误：投票人不属于当前团队。");
            }
            if (voterId.equals(team.getLeaderId())) {
                return rejectLeaderVote(teamId, voterId, normalizedCandidate, "错误：队长不能参与对自己的不信任投票。");
            }
            if (!election.candidateIds.contains(normalizedCandidate)) {
                return rejectLeaderVote(teamId, voterId, normalizedCandidate, "错误：候选人不在本次选举名单中。");
            }

            String previous = election.ballots.put(voterId, normalizedCandidate);
            election.audit("vote " + voterId + " -> " + normalizedCandidate
                    + (previous == null ? "" : " (replaced " + previous + ")"));
            saveElection(teamId, election);
        }
        logger.info("LEADER_VOTE_ACCEPTED", Map.of(
                "teamId", teamId, "voter", voterId, "candidate", normalizedCandidate));

        return "✅ 已投票给 " + getAgentName(normalizedCandidate) + "。";
    }

    /** 记录被拒绝的投票并返回可读原因（日志契约：LEADER_VOTE_REJECTED）。 */
    private String rejectLeaderVote(String teamId, String voterId, String candidateId, String reason) {
        logger.info("LEADER_VOTE_REJECTED", Map.of(
                "teamId", teamId, "voter", voterId,
                "candidate", candidateId == null ? "" : candidateId, "reason", reason));
        return reason;
    }

    /** 去除一个候选 ID 的前缀 @（工具说明与选举通知都使用 @ID 格式）。 */
    static String stripAtPrefix(String id) {
        if (id == null) return id;
        String trimmed = id.trim();
        return trimmed.startsWith("@") ? trimmed.substring(1) : trimmed;
    }

    /**
     * 校验投票是否绑定到当前进行中的选举（旧选举/评分通知不得写入新建的选举）。
     * 返回 null 表示校验通过；否则返回面向成员的可读错误原因。
     */
    static String validateElectionBinding(Map<String, String> notice, TeamElectionState election) {
        String noticeElectionId = notice == null ? null : notice.get("electionId");
        if (noticeElectionId == null || noticeElectionId.isBlank()) {
            return "只能通过队长选举通知投票（VOTE_CONTEXT_MISSING）。";
        }
        if (!noticeElectionId.equals(election.electionId)) {
            return "选举通知已过期，本次投票未写入（ELECTION_STALE）。";
        }
        String noticeRoundId = notice == null ? null : notice.get("scoreRoundId");
        if (noticeRoundId != null && !noticeRoundId.isBlank()
                && !noticeRoundId.equals(election.scoreRoundId)) {
            return "选举所属评分回合已变化，本次投票未写入（ROUND_STALE）。";
        }
        String generationText = notice == null ? null : notice.get("generation");
        if (generationText != null && !generationText.isBlank()) {
            try {
                if (Long.parseLong(generationText) != election.generation) {
                    return "团队已进入新一代，本次投票未写入（GENERATION_STALE）。";
                }
            } catch (NumberFormatException e) {
                return "选举代际无效，投票未写入。";
            }
        }
        return null;
    }

    /** 校验评分是否绑定到当前开放回合（旧评分通知不得写入新回合）。 */
    static String validateScoreRoundBinding(Map<String, String> notice, TeamScoreRound round) {
        String noticeRoundId = notice == null ? null : notice.get("scoreRoundId");
        if (noticeRoundId == null || noticeRoundId.isBlank()) {
            return "无法确定评分回合上下文（ROUND_CONTEXT_MISSING）。";
        }
        if (!noticeRoundId.equals(round.roundId)) {
            return "评分回合已更新，本次评分未写入（ROUND_STALE）。";
        }
        String generationText = notice == null ? null : notice.get("generation");
        if (generationText != null && !generationText.isBlank()) {
            try {
                if (Long.parseLong(generationText) != round.generation) {
                    return "团队已进入新一代，本次评分未写入（GENERATION_STALE）。";
                }
            } catch (NumberFormatException e) {
                return "评分代际无效，本次评分未写入。";
            }
        }
        return null;
    }

    /** 评分资格：非 eligibleRaterIds 成员不得提交（旧回合 eligibleRaterIds 空则回退 participantIds）。 */
    static String validateRaterEligibility(TeamScoreRound round, String fromAgentId) {
        if (!round.effectiveRaterIds().contains(fromAgentId)) {
            return "错误：你不具备本轮评分资格（RATER_NOT_ELIGIBLE）。";
        }
        return null;
    }

    /** 当前评分回合状态（供团队页展示「已提交 / 待结算 / 已结算」，不返回旧分冒充最新）。 */
    public Map<String, Object> getScoreRoundInfo(String teamId) {
        TeamScoreRound round = loadScoreRound(teamId);
        if (round == null) return Map.of("status", "NONE");
        AgentRating ratings = loadTeamRatings(teamId);
        List<String> targets = round.effectiveTargets();
        int ratedTargetCount = (int) targets.stream()
                .filter(t -> ratings.getRatingsForRound(t, round.roundId).stream()
                        .anyMatch(e -> !t.equals(e.fromAgentId)))
                .count();
        Map<String, Object> info = new HashMap<>();
        info.put("roundId", round.roundId);
        info.put("status", round.status);
        info.put("deadlineAtMs", round.deadlineAtMs);
        info.put("settlementReason", round.settlementReason);
        info.put("settlementVersion", round.settlementVersion);
        info.put("ratedTargetCount", ratedTargetCount);
        info.put("targetCount", targets.size());
        // VT-06：每成员结算构成（原始分、缺失来源、权重构成），供页面拆分展示。
        List<Map<String, Object>> breakdown = new ArrayList<>();
        if (round.scoreBreakdown != null) {
            for (Map.Entry<String, TeamScoreRound.ScoreBreakdown> entry : round.scoreBreakdown.entrySet()) {
                TeamScoreRound.ScoreBreakdown b = entry.getValue();
                if (b == null) continue;
                Map<String, Object> item = new HashMap<>();
                item.put("agentId", entry.getKey());
                item.put("agentName", getAgentName(entry.getKey()));
                item.put("performanceScore", b.performanceScore);
                item.put("peerScore", b.peerScore);
                item.put("peerScoreSource", b.peerScoreSource);
                item.put("authorityScore", b.authorityScore);
                item.put("authorityScoreSource", b.authorityScoreSource);
                item.put("finalScore", b.finalScore);
                breakdown.add(item);
            }
        }
        info.put("breakdown", breakdown);
        return info;
    }

    /**
     * 获取选举结果（供前端展示），返回 Map<candidateName, voteCount>。
     */
    public Map<String, Long> getElectionResults(String teamId) {
        synchronized (persistence.lock(teamId)) {
            TeamElectionState election = elections.get(teamId);
            if (election == null || election.isExpired(System.currentTimeMillis())) return Map.of();
            return election.ballots.values().stream()
                    .collect(java.util.stream.Collectors.groupingBy(
                            this::getAgentName, java.util.stream.Collectors.counting()));
        }
    }

    /** 用户确认更换队长 */
    public void confirmElection(String teamId) {
        synchronized (persistence.lock(teamId)) {
            TeamElectionState election = elections.get(teamId);
            if (election == null || election.ballots.isEmpty()) return;
            if (election.isExpired(System.currentTimeMillis())) {
                deleteElection(teamId);
                recordSystemMessage(teamId, "队长选举已过期，未更换队长。");
                return;
            }

            Map<String, Long> counts = election.ballots.values().stream()
                    .collect(java.util.stream.Collectors.groupingBy(
                            java.util.function.Function.identity(), java.util.stream.Collectors.counting()));
            long top = counts.values().stream().mapToLong(Long::longValue).max().orElse(0);
            List<String> winners = counts.entrySet().stream().filter(entry -> entry.getValue() == top)
                    .map(Map.Entry::getKey).sorted().toList();
            if (winners.size() != 1) {
                election.audit("confirmation rejected: tie");
                saveElection(teamId, election);
                recordSystemMessage(teamId, "队长选举出现平票，需补充投票或由用户否决后重新发起。");
                return;
            }
            String winner = winners.get(0);
            TeamDefinition team = teamRegistry.get(teamId);
            if (winner == null || team == null) return;
            String oldLeader = team.getLeaderId();
            team.setLeaderId(winner);
            try { teamRegistry.update(team); } catch (Exception e) { logger.warn("Failed to update team leader", Map.of("teamId", teamId)); }
            election.audit("confirmed winner=" + winner);
            deleteElection(teamId);

            recordSystemMessage(teamId,
                    "👑 队长选举结果已确认！" + getAgentName(winner) + " 成为新队长。" +
                    (oldLeader != null ? "（原队长：" + getAgentName(oldLeader) + "）" : ""));
        }
    }

    /** 用户否决更换队长 */
    public void rejectElection(String teamId) {
        synchronized (persistence.lock(teamId)) {
            TeamElectionState election = elections.get(teamId);
            if (election != null) election.audit("rejected by user");
            deleteElection(teamId);
            recordSystemMessage(teamId, "🗳️ 用户否决了队长更换，队长维持不变。");
        }
    }

    /** 检查指定团队是否有进行中的选举（per-team，避免跨团队串扰） */
    public boolean isElectionInProgress(String teamId) {
        TeamElectionState election = elections.get(teamId);
        if (election == null) return false;
        if (!election.isExpired(System.currentTimeMillis())) return true;
        deleteElection(teamId);
        return false;
    }

    /** 获取当前线程操作的 agent ID（由 processAgentMessages 在处理每条消息时显式写入线程局部变量） */
    private String currentThreadAgentId() {
        return currentAgentId.get();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    // -------------------------------------------------------------------------
    // -------------------------------------------------------------------------

    /** 根据 ID 获取 agent 显示名称，未找到时返回 ID 本身 */
    private String getAgentName(String agentId) {
        if (agentId == null) return "未知";
        AgentDefinition def = agentRegistry.get(agentId);
        return def != null ? def.getName() : agentId;
    }

    /** 是否存在任何已创建的团队（供主动检查/进化等外部组件判断是否处于团队模式） */
    public boolean hasAnyTeam() {
        return teamRegistry != null && !teamRegistry.listAll().isEmpty();
    }

    /**
     * 是否存在正在进行的团队工作：任一成员忙碌，或任一团队看板存在待处理/进行中任务。
     * <p>供主动检查自省门控使用：有团队但全队空闲且无活跃任务时跳过 LLM 调用，避免 agent 空闲期互相瞎聊。</p>
     */
    public boolean hasActiveTeamWork() {
        if (teamRegistry == null) return false;
        for (TeamDefinition team : teamRegistry.listAll()) {
            for (AgentDefinition member : teamRegistry.getMembers(team.getId())) {
                if ("busy".equals(member.getStatus())) return true;
            }
            TaskBoard tb = loadTaskBoard(team.getId());
            if (tb != null && !tb.getPendingAndActive().isEmpty()) return true;
        }
        return false;
    }

}
