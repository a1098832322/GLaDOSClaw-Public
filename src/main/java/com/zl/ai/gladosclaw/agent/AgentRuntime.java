package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.bus.InboundMessage;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.collaboration.AgentOrchestrator;
import com.zl.ai.gladosclaw.collaboration.AgentRole;
import com.zl.ai.gladosclaw.collaboration.RoleModelBinding;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.DesktopModelRoutingConfig;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.evolution.*;
import com.zl.ai.gladosclaw.evolution.reflection.*;
import com.zl.ai.gladosclaw.hooks.*;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.mcp.MCPManager;
import com.zl.ai.gladosclaw.memory.MemoryEvolver;
import com.zl.ai.gladosclaw.plugin.PluginManager;
import com.zl.ai.gladosclaw.security.SecurityGuard;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.HTTPProvider;
import com.zl.ai.gladosclaw.providers.LLMException;
import com.zl.ai.gladosclaw.providers.LLMFailureMessages;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.web.ConversationWorkspaceResolver;
import com.zl.ai.gladosclaw.skills.SkillsLoader;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import com.zl.ai.gladosclaw.tools.Tool;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.tools.FairTaskDispatcher;
import com.zl.ai.gladosclaw.runtime.TeamTokenBudgetLedger;
import com.zl.ai.gladosclaw.runtime.ExecutionStageBudget;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.util.StringUtils;
import lombok.Getter;
import lombok.Setter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * GLaDOS 核心执行引擎，协调消息路由、上下文构建、会话管理与 LLM 交互。
 *
 * <p>将 LLM 调用委托给 {@link ReActExecutor}，会话摘要委托给 {@link SessionSummarizer}，
 * 消息路由委托给 {@link MessageRouter}，自身聚焦于生命周期管理与外部接口。</p>
 */
public class AgentRuntime implements com.zl.ai.gladosclaw.evolution.EvolutionRunAccess {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent");
    private static final String PROVIDER_NOT_CONFIGURED_MSG =
            "⚠️ LLM Provider 未配置，请通过 Web Console 的 Settings -> Models 页面配置 API Key 后再试。";
    private static final String DEFAULT_EMPTY_RESPONSE = "已完成处理但没有回复内容。";
    private static final int LOG_PREVIEW_LENGTH = 80;

    /* ---------- 不可变依赖 ---------- */
    private final MessageBus bus;
    private final String workspace;
    private final SessionManager sessions;
    private final ContextBuilder contextBuilder;
    private final ToolRegistry tools;
    private final Config config;
    @Getter
    private final ProviderManager providerManager;
    /** Capability packs are loaded independently of provider/model configuration. */
    @Getter
    private final com.zl.ai.gladosclaw.capability.CapabilityPackService capabilityPackService;
    private final MessageRouter messageRouter;
    /**
     * 团队会话归属存储（FR-TM-R06 / 需求 §13.6）。
     *
     * <p>由 Gateway 启动时注入；后台日记链路（梦境 sweep 的自动生成）需要它来解析
     * 会话创建者，从而按用户隔离存储作用域。</p>
     */
    private volatile com.zl.ai.gladosclaw.team.TeamSessionStore teamSessionStore;
    private final SessionExecutionScheduler sessionScheduler = new SessionExecutionScheduler();
    private final ActiveExecutionRegistry activeExecutions = new ActiveExecutionRegistry();
    /**
     * PreTurn 同步压缩阶段的取消信号。压缩发生在 acquireExecution 之前，此时还没有
     * ReActExecutor 可以 abort，用户点击"停止"必须能取消这段等待。
     */
    private final Map<String, CancellationToken> preTurnCancellations =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 在进入会话调度队列前占位，避免并发恢复请求被串行执行成两次生成。 */
    private final Set<String> recoveryRequests = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 会话当前执行轮次（turnId / rootExecutionId），供状态栏归属查询与刷新恢复。 */
    @Getter
    private final TurnRegistry turnRegistry;

    /* ---------- 可热更新组件（volatile 保证线程可见性） ---------- */
    private volatile MCPManager mcpManager;
    @Getter
    @Setter
    private volatile com.zl.ai.gladosclaw.evolution.DreamingScheduler dreamingScheduler;

    /**
     * Provider 切换时一次性替换的组件集合，通过 {@link ProviderComponents} 聚合，
     * 避免多个 volatile 字段在并发场景下出现部分更新的中间状态。
     */
    private volatile ProviderComponents components;

    /* ---------- 通道管理器（可选，由 GatewayBootstrap 注入） ---------- */
    private volatile ChannelManager channelManager;

    /**
     * Hook 调度器。构造时从 {@code ~/.glados/hooks.json} 加载；文件不存在或加载失败时
     * 退回为 {@link HookDispatcher#noop()}，保证主流程零开销。
     */
    @Getter
    private final HookDispatcher hookDispatcher;

    /** 插件管理器（OpenClaw 兼容） */
    @Getter
    private volatile PluginManager pluginManager;
    @Getter
    private volatile com.zl.ai.gladosclaw.multiagent.MultiAgentService multiAgentService;
    /** 专家身份解析器（主对话角色身份，§10）；WebConsoleServer 晚绑定 */
    @Getter
    @Setter
    private volatile com.zl.ai.gladosclaw.multiagent.ExpertIdentityService expertIdentityService;
    @Getter
    private final TeamTokenBudgetLedger teamTokenBudgetLedger;

    /** 安全守卫（可热更新 restrictToWorkspace 和 blacklist 配置） */
    @Getter
    private volatile SecurityGuard securityGuard;
    @Getter
    private final SecurityApprovalService securityApprovalService = new SecurityApprovalService();
    /** 问询代理：Agent 向人类提问并阻塞等待作答（ask_user 工具的后端）。 */
    @Getter
    private final UserQuestionService userQuestionService = new UserQuestionService();
    /** 生图/生视频费用确认，与安全权限审批保持独立。 */
    @Getter
    private final MediaGenerationConfirmationService mediaGenerationConfirmationService =
            new MediaGenerationConfirmationService();

    /** 命令执行工具（可热更新超时配置） */
    @Getter
    @Setter
    private volatile com.zl.ai.gladosclaw.tools.ExecTool execTool;

    /**
     * 本地知识库编排服务（2.6.x）：registerTool 捕获 {@code KnowledgeBaseSearchTool} 时写入，
     * 使 WebConsoleServer 的 KnowledgeBaseHandler 复用同一实例而非各自新建，
     * 否则 REST 创建的知识库对 Agent 工具不可见（反之亦然）。
     */
    @Getter
    private volatile com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService knowledgeBaseService;

    /**
     * 网络搜索/抓取提供方容器（2.6.x）：配置热加载时整体替换提供方，工具通过
     * {@code supplier} 读取当前实例。
     */
    @Getter
    @Setter
    private volatile com.zl.ai.gladosclaw.webtools.WebToolHolder webToolHolder;

    /** DR-05：记忆整理运行历史（三个入口汇入同一 runId 历史）。 */
    private final com.zl.ai.gladosclaw.memory.RunHistoryStore runHistory;

    private volatile boolean running = false;

    // ==================== 构造与初始化 ====================

    public AgentRuntime(Config config, MessageBus bus, LLMProvider provider) {
        this.bus = bus;
        this.config = config;
        this.workspace = config.getWorkspacePath();
        var securityConfig = config.getAgent().getSecurity();
        this.securityApprovalService.setApprovalMode(securityConfig.getApprovalMode());
        // N-16：审批暂停阈值来自配置（默认 3），不再是不可配置的硬编码。
        this.securityApprovalService.setMaxPendingPerRoot(
                securityConfig.getMaxPendingApprovalsPerRoot());
        var securityAuditLedger = new com.zl.ai.gladosclaw.security.SecurityAuditLedger(
                this.securityApprovalService.getAuditLedger());
        securityAuditLedger.requirePersistence(true);
        this.securityApprovalService.setSecurityAuditLedger(securityAuditLedger);
        this.securityApprovalService.setAuditAiService(
                new com.zl.ai.gladosclaw.security.SecurityAuditAiService(
                        config, this.securityApprovalService.getSecurityAuditLedger()));
        this.securityApprovalService.setPolicyVersion(
                SecurityApprovalService.runtimePolicyVersion(securityConfig.getApprovalPolicyVersion()));
        new com.zl.ai.gladosclaw.multiagent.TeamConcurrencyManager(null, config.getModels());

        ensureDirectoryExists(workspace);
        this.runHistory = new com.zl.ai.gladosclaw.memory.RunHistoryStore(workspace);
        this.securityApprovalService.setAuditPersistencePath(
                Paths.get(workspace, "state", "approval-audit.jsonl"));
        this.securityApprovalService.setPendingPersistencePath(
                Paths.get(workspace, "state", "pending-approvals.json"));
        this.teamTokenBudgetLedger = TeamTokenBudgetLedger.restore(
                Paths.get(workspace, "state", "team-token-ledger.json"),
                config.getAgent().getHarness().getTeamBudgetTokens());
        this.teamTokenBudgetLedger.setPersistencePath(Paths.get(workspace, "state", "team-token-ledger.json"));

        this.tools = new ToolRegistry();
        this.tools.setEnforceDeclaredCapabilities(true);
        this.turnRegistry = new TurnRegistry(Paths.get(workspace, "state", "active-turns.json"));
        this.sessions = new SessionManager(Paths.get(workspace, "sessions").toString());
        this.capabilityPackService = new com.zl.ai.gladosclaw.capability.CapabilityPackService(config, sessions);
        this.contextBuilder = new ContextBuilder(workspace);
        this.contextBuilder.setKnowledgeBaseSupplier(this::getKnowledgeBaseService);
        this.contextBuilder.setTools(this.tools);
        this.contextBuilder.setPythonExecutablePath(config.getAgent().getPythonExecutablePath());
        this.contextBuilder.setVisionRetentionCount(config.getAgent().getVisionContextRetentionCount());

        // 初始化 Hook 调度器：从默认路径加载，必须在 providerManager.setProvider 之前，
        // 以便 ReActExecutor 首次构造时就能拿到 dispatcher。
        HookRegistry hookRegistry = HookConfigLoader.loadDefault(
                config.getAgent().getHookTimeoutSeconds() * 1000L);
        this.hookDispatcher = new HookDispatcher(hookRegistry);

        // 初始化插件管理器（OpenClaw 兼容）
        this.pluginManager = new PluginManager(workspace, tools, hookDispatcher);
        this.pluginManager.setNodeExecutablePath(config.getAgent().getNodeExecutablePath());

        this.providerManager = new ProviderManager(config, contextBuilder, tools, sessions, workspace);
        this.providerManager.setHookDispatcher(this.hookDispatcher);
        this.providerManager.setSecurityApprovalService(this.securityApprovalService);
        this.providerManager.setCapabilityPackService(this.capabilityPackService);
        this.messageRouter = new MessageRouter(providerManager, bus, sessions, contextBuilder, config,
                activeExecutions);
        // 标题快照需要专家身份服务；该服务由 WebConsoleServer 晚绑定，故用取值函数
        this.messageRouter.setExpertIdentityServiceSupplier(this::getExpertIdentityService);
        this.messageRouter.setHookDispatcher(this.hookDispatcher);
        this.messageRouter.setTurnRegistry(this.turnRegistry);
        if (provider != null) {
            providerManager.setProvider(provider);
            // 灵魂/画像等进化组件由 ProviderManager 在 setProvider/applyProvider 时
            // 随当前 Provider 代创建（DR-01），热重载后自动取得新代实例。

            logger.info("Agent initialized with provider", Map.of(
                    "model", config.getAgent().getModel(),
                    "workspace", workspace,
                    "max_iterations", config.getAgent().getMaxToolIterations(),
                    "hooks_enabled", !hookRegistry.isEmpty()));
        } else {
            logger.info("Agent initialized without provider (configuration mode)", Map.of(
                    "workspace", workspace,
                    "hooks_enabled", !hookRegistry.isEmpty()));
        }

        initializeMCPServers();
    }

    // ==================== Provider 管理 ====================

    /** 动态设置或替换 LLM Provider，线程安全。 */
    public void setProvider(LLMProvider provider) {
        providerManager.setProvider(provider);
    }

    /**
     * 根据当前 config 中的 provider/model 配置热重载 LLM Provider，无需重启即可生效。
     *
     * <p>优先从 ModelsConfig 中通过 model 名称反查对应的 provider，保证 api_base 与 model
     * 始终来自同一个绑定关系，避免 AgentConfig.provider 与 model 手动错配的问题。
     * 若 model 未在 ModelsConfig 中定义，则 fallback 到 AgentConfig.provider。</p>
     *
     * @return true 表示重载成功，false 表示 provider 未配置或无效
     */
    public boolean reloadModel() {
        boolean ok = providerManager.reloadModel();
        // 同步识图模型到团队/多智能体：识图模型配置变更后无需重启即可生效
        if (multiAgentService != null) {
            multiAgentService.setVisionModel(config.getAgent().getVisionModel());
        }
        return ok;
    }

    public boolean isProviderConfigured() {
        return providerManager.isConfigured();
    }

    public LLMProvider getProvider() {
        return providerManager.getProvider();
    }

    /** Captures one atomic provider/model binding for a complete execution. */
    public AgentExecutionContext captureExecutionContext() {
        return providerManager.captureExecutionContext();
    }

    /** Resolves the current subagent model choice without changing the parent turn. */
    public AgentExecutionContext resolveSubagentExecutionContext(AgentExecutionContext child) {
        return providerManager.resolveSubagentExecutionContext(child);
    }

    /** 识图模型独立路由（VRT-04）：ProviderManager 负责按登记名解析与缓存失效。 */
    public com.zl.ai.gladosclaw.tools.VisionModelRouter visionModelRouter() {
        return providerManager;
    }

    /** Creates a collaboration orchestrator bound to an already captured context. */
    public AgentOrchestrator createOrchestrator(AgentExecutionContext context) {
        AgentOrchestrator orchestrator = new AgentOrchestrator(context, tools, workspace, config.getModels(),
                new RoleModelBinding(context.provider(), context.providerName(), context.actualModel(),
                        "caller_context", context.reasoningProtocol(), context.reasoningLevel()),
                this::resolveRoleModelBinding);
        orchestrator.setCallerSessionManager(sessions);
        orchestrator.setSecurityApprovalService(this.securityApprovalService);
        orchestrator.setStageBudget(new ExecutionStageBudget(currentStageBudgetLimits()));
        FeedbackManager feedbackManager = getFeedbackManager();
        if (feedbackManager != null) orchestrator.setFeedbackManager(feedbackManager);
        return orchestrator;
    }

    private RoleModelBinding resolveRoleModelBinding(AgentRole role, RoleModelBinding fallback) {
        String requestedModel = role.getModel();
        if (requestedModel == null || requestedModel.isBlank()) {
            return fallback;
        }

        Map.Entry<String, ModelsConfig.ModelDefinition> definition = findModelDefinition(requestedModel);
        if (definition == null || definition.getValue().getProvider() == null || definition.getValue().getProvider().isBlank()
                || definition.getValue().getModel() == null || definition.getValue().getModel().isBlank()) {
            throw new IllegalArgumentException("Role model override must reference a valid configured model: " + requestedModel);
        }

        String providerName = definition.getValue().getProvider();
        String actualModel = definition.getValue().getModel();
        ProvidersConfig.ProviderConfig providerConfig = config.getProviders().getByName(providerName);
        if (providerConfig == null || !(providerConfig.isValid() || providerConfig.isValidForLocal())) {
            throw new IllegalStateException("Role model provider is unavailable: " + providerName);
        }

        LLMProvider provider = fallback.providerName().equals(providerName)
                && (!(fallback.provider() instanceof HTTPProvider http)
                    || (fallback.actualModel().equals(actualModel) && http.matchesRoute(definition.getValue())))
                ? fallback.provider()
                : new HTTPProvider(providerConfig.getApiKey(),
                        providerConfig.getApiBaseOrDefault(ProvidersConfig.getDefaultApiBase(providerName)),
                        providerName, config.getAgent().getReadTimeoutSeconds(),
                        providerConfig.resolveStreamRecovery(), definition.getValue());
        return new RoleModelBinding(provider, providerName, actualModel,
                "role_model_definition:" + definition.getKey(), definition.getValue().getThinkingProtocol(),
                definition.getValue().resolveThinkingLevel(fallback.reasoningLevel()));
    }

    private Map.Entry<String, ModelsConfig.ModelDefinition> findModelDefinition(String requestedModel) {
        Map<String, ModelsConfig.ModelDefinition> definitions = config.getModels().getDefinitions();
        ModelsConfig.ModelDefinition direct = definitions.get(requestedModel);
        if (direct != null) return Map.entry(requestedModel, direct);
        String underscore = requestedModel.replace('-', '_');
        direct = definitions.get(underscore);
        if (direct != null) return Map.entry(underscore, direct);
        String hyphen = requestedModel.replace('_', '-');
        direct = definitions.get(hyphen);
        if (direct != null) return Map.entry(hyphen, direct);
        return definitions.entrySet().stream()
                .filter(entry -> requestedModel.equals(entry.getValue().getModel()))
                .findFirst()
                .orElse(null);
    }

    /**
     * 注入通道管理器，供 AgentRuntime 在处理消息时查询通道能力（如流式输出支持）。
     * 由 GatewayBootstrap 在初始化完成后调用。
     */
    public void setChannelManager(ChannelManager channelManager) {
        this.channelManager = channelManager;
        this.messageRouter.setChannelManager(channelManager);
    }

    // ==================== 生命周期 ====================

    /** 阻塞式运行 Agent 主循环，持续消费消息总线直到 {@link #stop()} 被调用。 */
    public void run() {
        running = true;
        logger.info("Agent loop started");

        while (running) {
            try {
                InboundMessage message = bus.consumeInbound();
                if (message == null) {
                    continue; // MessageBus 已关闭，poll 返回 null
                }
                sessionScheduler.submit(message.getSessionKey(), () -> {
                    try {
                        return messageRouter.route(message);
                    } finally {
                        // "本轮对话" grants end when this inbound turn finishes.
                        securityApprovalService.revokeSession(message.getSessionKey());
                    }
                }).whenComplete((response, error) -> {
                    if (error != null) {
                        logger.error("Error processing message", Map.of(
                                "error", String.valueOf(error.getMessage()),
                                "session_key", String.valueOf(message.getSessionKey())));
                    }
                });
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                logger.error("Error processing message", Map.of(
                        "error", errorMsg,
                        "exception_type", e.getClass().getSimpleName()));
            }
        }

        logger.info("Agent loop stopped");
    }

    public void stop() {
        running = false;
        shutdownMCPServers();

        // 关闭 Provider 派生的后台组件并同步落盘其可恢复状态。
        providerManager.shutdown();
        tools.get("spawn").ifPresent(tool -> {
            if (tool instanceof com.zl.ai.gladosclaw.tools.SpawnTool spawn) {
                spawn.getManager().shutdown();
            }
        });
        sessionScheduler.close();

        // SessionEnd：通知外部 hook 一次性收尾。hook 返回的决策在此切点不改变行为，仅作通知。
        try {
            hookDispatcher.fire(HookEvent.SESSION_END,
                    HookContext.builder(HookEvent.SESSION_END).build());
        } catch (RuntimeException e) {
            logger.error("SessionEnd hook threw exception, ignored", Map.of("error", e.getMessage()));
        }
    }

    // ==================== 工具注册 ====================

    public void registerTool(Tool tool) {
        if (tool instanceof com.zl.ai.gladosclaw.tools.MediaGenerationConfirmationAware aware) {
            aware.setMediaGenerationConfirmationService(mediaGenerationConfirmationService);
        }
        if (tool instanceof com.zl.ai.gladosclaw.tools.ExecTool execTool) {
            // Keep the approval broker attached regardless of which bootstrap path
            // registered the tool (gateway, CLI, or an embedded runtime).
            execTool.setApprovalService(securityApprovalService);
            this.execTool = execTool;
        }
        if (tool instanceof com.zl.ai.gladosclaw.tools.KnowledgeBaseSearchTool kbTool) {
            this.knowledgeBaseService = kbTool.getService();
        }
        if (tool instanceof com.zl.ai.gladosclaw.tools.SpawnTool spawn) {
            spawn.getManager().setCapabilityPackService(capabilityPackService);
        }
        if (tool instanceof com.zl.ai.gladosclaw.tools.SpawnTool spawn
                && config.getAgent().getHarness() != null) {
            spawn.getManager().setTeamTokenBudgetLedger(teamTokenBudgetLedger);
            spawn.getManager().setStageBudgetLimits(currentStageBudgetLimits());
            spawn.getManager().setResourceConflictPolicy(
                    com.zl.ai.gladosclaw.harness.ResourceConflictPolicy.from(
                            config.getAgent().getHarness().getResourceConflictPolicy()));
            spawn.getManager().setTeamTokenBudget(config.getAgent().getHarness().getTeamBudgetTokens());
        }
        tools.register(tool);
        contextBuilder.setTools(tools);
    }

    /** 获取工具注册表，供外部组件（如 SubagentManager）使用 */
    public ToolRegistry getToolRegistry() {
        return tools;
    }

    /** Runtime-wide fair queue shared by top-level and subagent ingress. */
    public FairTaskDispatcher getFairTaskDispatcher() {
        return sessionScheduler.dispatcher();
    }

    /** Applies hot-updated Harness team scheduling settings to the subagent manager. */
    public void refreshHarnessRuntimeSettings() {
        var multiAgent = getMultiAgentService();
        if (multiAgent != null && config.getAgent().getHarness() != null) {
            multiAgent.setTeamTokenBudgetLedger(teamTokenBudgetLedger);
            multiAgent.setStageBudgetLimits(currentStageBudgetLimits());
            multiAgent.setTeamTokenBudget(config.getAgent().getHarness().getTeamBudgetTokens());
        }
        tools.get("spawn").ifPresent(tool -> {
            if (tool instanceof com.zl.ai.gladosclaw.tools.SpawnTool spawn
                    && config.getAgent().getHarness() != null) {
                spawn.getManager().setTaskTimeoutMinutes(config.getAgent().getSubagentMaxExecutionMinutes());
                spawn.getManager().setResourceConflictPolicy(
                        com.zl.ai.gladosclaw.harness.ResourceConflictPolicy.from(
                        config.getAgent().getHarness().getResourceConflictPolicy()));
                spawn.getManager().setStageBudgetLimits(currentStageBudgetLimits());
                spawn.getManager().setTeamTokenBudget(config.getAgent().getHarness().getTeamBudgetTokens());
            }
        });
    }

    /** Applies the subagent timeout to future tasks without changing running task snapshots. */
    public void refreshSubagentRuntimeSettings() {
        tools.get("spawn").ifPresent(tool -> {
            if (tool instanceof com.zl.ai.gladosclaw.tools.SpawnTool spawn) {
                spawn.getManager().setTaskTimeoutMinutes(config.getAgent().getSubagentMaxExecutionMinutes());
            }
        });
    }

    /** 获取技能加载器实例，供外部组件（如 SkillsTool）共享以保持技能列表一致性 */
    public SkillsLoader getSkillsLoader() {
        return contextBuilder.getSkillsLoader();
    }

    /** 设置多智能体服务，供工具注册后引用 */
    public void setMultiAgentService(com.zl.ai.gladosclaw.multiagent.MultiAgentService service) {
        this.multiAgentService = service;
        if (service != null) {
            service.setFairTaskDispatcher(getFairTaskDispatcher());
            service.setCompressionPolicy(config.getAgent().getCompressRetainCount(),
                    config.getAgent().getCompressIntensity());
            service.setTeamTokenBudgetLedger(teamTokenBudgetLedger);
            service.setStageBudgetLimits(currentStageBudgetLimits());
            if (config.getAgent().getHarness() != null) {
                service.setTeamTokenBudget(config.getAgent().getHarness().getTeamBudgetTokens());
            }
            // 团队成员用 ask_user 提问时，把问询路由回这轮团队任务的发起人
            service.setUserQuestionService(userQuestionService);
        }
    }

    private ExecutionStageBudget.Limits currentStageBudgetLimits() {
        var harness = config.getAgent().getHarness();
        if (harness == null) return ExecutionStageBudget.Limits.unlimited(0);
        return new ExecutionStageBudget.Limits(harness.getModelMaxRequests(), harness.getModelTokenBudget(),
                harness.getToolMaxCalls(), harness.getToolExecutionBudgetMs(), harness.getRetryMax(),
                harness.getModelRequestTimeoutMs(), harness.getApprovalTimeoutMs(), harness.getApprovalTotalBudgetMs());
    }

    /** Explicit A/B evaluation uses independent tasks, never silently alters a real turn. */
    public Map<String, Object> evaluateCapabilityPack(String id,
            List<com.zl.ai.gladosclaw.capability.evaluation.PackAbEvaluator.TaskSpec> tasks,
            boolean confirmed, String actor, Map<String, double[]> scores) {
        var tool = tools.get("spawn").orElse(null);
        if (!(tool instanceof com.zl.ai.gladosclaw.tools.SpawnTool spawn)) throw new IllegalStateException("子代理工具不可用");
        var base = captureExecutionContext();
        return capabilityPackService.evaluateAb(id, tasks, confirmed, actor,
                task -> spawn.getManager().spawnAndWait(task.task(), "A/B 无包", "internal", "ab", actor, base),
                task -> {
                    try (var ignored = com.zl.ai.gladosclaw.capability.CapabilityPackScope.install(
                            capabilityPackService.singlePackSnapshot(id))) {
                        return spawn.getManager().spawnAndWait(task.task(), "A/B 有包", "internal", "ab", actor, base);
                    }
                }, scores);
    }

    /** 获取消息总线 */
    public com.zl.ai.gladosclaw.bus.MessageBus getMessageBus() {
        return bus;
    }

    /** 获取记忆存储实例，供外部组件（如工具层）访问记忆读写能力 */
    public MemoryStore getMemoryStore() {
        return contextBuilder.getMemoryStore();
    }

    /** 获取会话管理器，供外部组件（如 WebConsoleServer）共享同一实例，避免内存状态不一致 */
    public SessionManager getSessionManager() {
        return sessions;
    }

    /** 获取记忆进化引擎，供记忆整理调度器和管理接口使用 */
    public MemoryEvolver getMemoryEvolver() {
        ProviderComponents comps = providerManager.getComponents();
        return comps != null ? comps.memoryEvolver : null;
    }

    /**
     * 构建当前 Provider 代的对话日记服务（需求 §5）。
     *
     * <p>每次调用都解析当前代的 provider 与模型：模型热重载后新请求自动使用新实例，
     * 与 {@link #getMemoryEvolver()} 的"每次取当前代"约定一致。provider 未配置时
     * 返回的服务仍然可用，只是生成时会落到"模型暂不可用"的失败状态而不是静默成功。</p>
     */
    public com.zl.ai.gladosclaw.memory.diary.DailyDiaryService createDailyDiaryService() {
        return createDailyDiaryService(null, null);
    }

    /**
     * 构建当前 Provider 代、当前请求 actor 的对话日记服务（需求 §5 / §13.6）。
     *
     * <p>actor 与访问策略一起决定来源收集范围、存储作用域与 DREAMS.md 分区标记：
     * 同一个用户在"今天的日记"和"重试同步"里必须落到同一份数据上，因此两者由
     * 调用方（Handler）一次性解析后传入，而不是在服务内部各自推断。</p>
     */
    public com.zl.ai.gladosclaw.memory.diary.DailyDiaryService createDailyDiaryService(
            String actor, com.zl.ai.gladosclaw.memory.diary.DiaryAccessPolicy accessPolicy) {
        ProviderComponents comps = providerManager.getComponents();
        var dreaming = config.getDreaming();
        return new com.zl.ai.gladosclaw.memory.diary.DailyDiaryService(
                getMemoryStore(),
                sessions,
                comps == null ? null : comps.provider,
                comps == null ? null : comps.model,
                dreaming == null ? "" : dreaming.getTimezone(),
                dreaming == null ? null : dreaming.getDiary(),
                dreaming,
                actor,
                accessPolicy);
    }

    /**
     * 按用户名构建日记服务（后台自动日记链路使用，需求 §13.6）。
     *
     * <p>与 HTTP 入口共用同一份策略解析：团队启用时按团队归属判定会话可见性，
     * 因此后台生成的日记与用户在页面上看到的范围一致。</p>
     */
    public com.zl.ai.gladosclaw.memory.diary.DailyDiaryService createDailyDiaryServiceForActor(
            String actor) {
        return createDailyDiaryService(actor,
                com.zl.ai.gladosclaw.web.TeamDiaryAccessPolicy.of(config, teamSessionStore));
    }

    /** Runs a manual candidate promotion against a retained provider generation. */
    public com.zl.ai.gladosclaw.memory.MemoryEvolver.PromotionResult promoteMemoryCandidates(
            int limit, boolean apply, String expectedFingerprint) {        try (EvolutionLease lease = providerManager.acquireEvolutionLease()) {
            if (lease.memoryEvolver() == null) {
                return new com.zl.ai.gladosclaw.memory.MemoryEvolver.PromotionResult(
                        com.zl.ai.gladosclaw.memory.MemoryEvolver.PromotionStatus.NO_CANDIDATES, List.of());
            }
            return lease.memoryEvolver().promoteCandidates(limit, apply, expectedFingerprint);
        }
    }

    /**
     * 只晋升指定 id 的候选（需求 §8.3 记忆确认）。
     *
     * <p>与批量晋升共用同一门槛、版本锁与运行协调器：确认单个候选不会获得比批量
     * 晋升更宽的条件。</p>
     */
    public com.zl.ai.gladosclaw.memory.MemoryEvolver.PromotionResult promoteMemoryCandidatesByIds(
            java.util.Collection<String> ids, boolean apply, String expectedFingerprint) {
        try (EvolutionLease lease = providerManager.acquireEvolutionLease()) {
            if (lease.memoryEvolver() == null) {
                return new com.zl.ai.gladosclaw.memory.MemoryEvolver.PromotionResult(
                        com.zl.ai.gladosclaw.memory.MemoryEvolver.PromotionStatus.NO_CANDIDATES,
                        List.of());
            }
            return lease.memoryEvolver().promoteCandidateIds(ids, apply, expectedFingerprint);
        }
    }

    /**
     * 撤销指定条目的晋升（需求 §5.7 / §8.2.5）。
     *
     * <p>与晋升共用同一 {@code EvolutionLease} 与运行协调器：撤销不会被并发整合
     * 覆盖成半成功状态。</p>
     */
    public com.zl.ai.gladosclaw.memory.MemoryEvolver.PromotionResult unpromoteMemoryEntries(
            java.util.Collection<String> ids) {
        try (EvolutionLease lease = providerManager.acquireEvolutionLease()) {
            if (lease.memoryEvolver() == null) {
                return new com.zl.ai.gladosclaw.memory.MemoryEvolver.PromotionResult(
                        com.zl.ai.gladosclaw.memory.MemoryEvolver.PromotionStatus.NO_CANDIDATES,
                        List.of());
            }
            return lease.memoryEvolver().unpromoteIds(ids);
        }
    }

    /** FR-TM-R06：注入团队会话归属存储，供 guest 工作区策略解析会话创建者。 */
    public void setTeamSessionStore(com.zl.ai.gladosclaw.team.TeamSessionStore teamSessionStore) {
        this.teamSessionStore = teamSessionStore;
        messageRouter.setTeamSessionStore(teamSessionStore);
    }

    public void setSecurityGuard(SecurityGuard securityGuard) {
        this.securityGuard = securityGuard;
        if (mcpManager != null) mcpManager.setSecurityContext(securityApprovalService, securityGuard);
        if (securityGuard != null) {
            securityApprovalService.setSecurityConfig(config.getAgent().getSecurity(), securityGuard);
        }
    }

    /** Apply the configured Python runtime to command execution and prompts. */
    public void setPythonExecutablePath(String path) {
        String configured = path == null ? "" : path.trim();
        contextBuilder.setPythonExecutablePath(configured);
        if (execTool != null) {
            execTool.setPythonExecutablePath(configured);
        }
        tools.get("skills").ifPresent(tool -> {
            if (tool instanceof com.zl.ai.gladosclaw.tools.SkillsTool skillsTool) {
                skillsTool.setPythonExecutablePath(configured);
            }
        });
    }

    public void setNodeExecutablePath(String path) {
        if (execTool != null) execTool.setNodeExecutablePath(path);
    }

    /**
     * 获取当前激活模型的上下文窗口信息（值 + 来源）。
     *
     * <p>供 API 层实时查询当前模型的上下文窗口。前端展示口径已改为优先使用
     * TOKEN_USAGE 里随请求记录的窗口（跟随本轮实际模型），此查询仅作为旧数据
     * 缺窗口时的回退来源。Provider 未配置时回退到模型配置 / 默认值。</p>
     */
    public ContextWindowInfo getModelContextWindowInfo() {
        ProviderManager pm = providerManager;
        if (pm != null) {
            return pm.getModelContextWindowInfo();
        }
        return new ContextWindowInfo(AgentConstants.DEFAULT_CONTEXT_WINDOW, ContextWindowInfo.Source.FALLBACK);
    }

    /** 获取会话摘要器（供 API 层直接触发压缩） */
    public SessionSummarizer getSummarizer() {
        ProviderManager pm = providerManager;
        return pm != null ? pm.getSummarizer() : null;
    }

    /** 获取 Token 消耗存储，供外部组件（如 TokenUsageTool）使用 */
    public TokenUsageStore getTokenUsageStore() {
        ProviderComponents comps = providerManager.getComponents();
        return comps != null ? comps.tokenUsageStore : null;
    }

    /** 获取协同编排器，供外部组件（如 CollaborateTool）使用 */
    public AgentOrchestrator getOrchestrator() {
        ProviderComponents comps = providerManager.getComponents();
        return comps != null ? comps.orchestrator : null;
    }

    public FeedbackManager getFeedbackManager() {
        ProviderComponents comps = providerManager.getComponents();
        return comps != null ? comps.feedbackManager : null;
    }

    /** 获取 Prompt 优化器，供外部组件触发优化 */
    public PromptOptimizer getPromptOptimizer() {
        ProviderComponents comps = providerManager.getComponents();
        return comps != null ? comps.promptOptimizer : null;
    }

    /** 获取 Reflection 2.0 引擎，供外部组件（如 Web Handler）使用 */
    public ReflectionEngine getReflectionEngine() {
        ProviderComponents comps = providerManager.getComponents();
        return comps != null ? comps.reflectionEngine : null;
    }

    /** 获取 Reflection 2.0 健康聚合器，供外部组件使用 */
    public ToolHealthAggregator getToolHealthAggregator() {
        ProviderComponents comps = providerManager.getComponents();
        return comps != null ? comps.healthAggregator : null;
    }

    /** 获取 Reflection 2.0 修复应用器，供外部组件使用 */
    public RepairApplier getRepairApplier() {
        ProviderComponents comps = providerManager.getComponents();
        return comps != null ? comps.repairApplier : null;
    }

    /**
     * 获取用户画像管理器（可选）。
     *
     * @return 用户画像管理器实例，如果未启用进化功能则返回 null
     */
    public UserProfileManager getUserProfileManager() {
        ProviderComponents comps = providerManager.getComponents();
        return comps != null ? comps.userProfileManager : null;
    }

    /**
     * 实现 {@link EvolutionRunAccess}：在租约保护下解析当前代进化组件并执行。
     *
     * <p>供 DreamingScheduler 等后台任务每次运行实时取当前代（DR-02），
     * Provider 未配置或正处退役竞态时返回 {@code null}。</p>
     */
    @Override
    public <T> T withEvolutionRun(java.util.function.Function<EvolutionSnapshot, T> fn) {
        try (EvolutionLease lease = providerManager.acquireEvolutionLease()) {
            if (lease == null) {
                return null;
            }
            return fn.apply(new EvolutionSnapshot(lease.memoryEvolver(), lease.soulEvolver(),
                    lease.userProfileManager(), lease.model()));
        } catch (IllegalStateException e) {
            logger.warn("Evolution run skipped: provider generation retiring",
                    Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return null;
        }
    }

    /**
     * 执行非 Dreaming 的进化周期。
     *
     * <p>包含：基于反馈的记忆适配、Prompt 优化、会话清理、工具反思、用户画像和
     * Agent 灵魂更新。常规记忆整理 {@code memoryEvolver.evolve()} 只由
     * {@code DreamingScheduler} 调度，避免两个周期重复扫描和整理记忆。
     * 各步骤独立容错，单步失败不影响后续步骤执行。整轮在 Provider 租约内执行，
     * 运行期间模型热重载不会关闭在用连接（DR-01）。</p>
     */
    public void runEvolutionCycle() {
        try (EvolutionLease lease = providerManager.acquireEvolutionLease()) {
            if (lease == null) {
                logger.debug("Evolution cycle skipped: provider not configured");
                return;
            }
            runEvolutionCycleWith(lease);
        } catch (IllegalStateException e) {
            logger.warn("Evolution cycle skipped: provider generation retiring",
                    Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private void runEvolutionCycleWith(EvolutionLease lease) {
        FeedbackManager feedbackManager = lease.feedbackManager();
        MemoryEvolver memoryEvolver = lease.memoryEvolver();
        PromptOptimizer promptOptimizer = lease.promptOptimizer();
        UserProfileManager userProfileManager = lease.userProfileManager();
        SoulEvolver soulEvolver = lease.soulEvolver();
        FailureDetector failureDetector = lease.failureDetector();
        ReflectionEngine reflectionEngine = lease.reflectionEngine();
        ToolCallLogStore logStore = lease.logStore();

        // 1. 基于反馈的智能记忆进化
        if (feedbackManager != null && memoryEvolver != null) {
            safeRun("feedback-based memory evolution", () -> {
                List<EvaluationFeedback> recentFeedbacks = feedbackManager.getRecentAggregatedFeedbacks(1);
                for (EvaluationFeedback feedback : recentFeedbacks) {
                    memoryEvolver.evolveWithFeedback(feedback);
                }
                if (!recentFeedbacks.isEmpty()) {
                    logger.debug("Processed feedback-based memory evolution",
                            Map.of("feedback_count", recentFeedbacks.size()));
                }
            });
        }

        // 2. Prompt 优化（如果启用）
        if (promptOptimizer != null && config.getAgent().isPromptOptimizationEnabled()) {
            safeRun("prompt optimization", () -> {
                String currentPrompt = promptOptimizer.getActiveOptimization();
                String safePrompt = currentPrompt != null ? currentPrompt : "";

                // 如果是 Self-Refine 策略，收集最近的会话历史作为反思素材
                List<String> recentSessionLog = null;
                EvolutionConfig evolutionConfig = config.getAgent().getEvolution();
                if (evolutionConfig != null
                        && evolutionConfig.getOptimizationStrategy()
                            == EvolutionConfig.OptimizationStrategy.SELF_REFINE) {
                    recentSessionLog = collectRecentSessionLogs(
                            evolutionConfig.getSelfRefineSessionCount());
                }

                promptOptimizer.maybeOptimize(safePrompt, recentSessionLog);
            });
        }

        // 4. 清理已结束会话的跟踪数据
        if (feedbackManager != null) {
            feedbackManager.cleanupEndedSessions();
        }

        // 5. Reflection 2.0：工具级自我调试周期
        if (reflectionEngine != null && failureDetector != null) {
            safeRun("reflection 2.0 cycle", () -> {
                // 消费失败检测结果
                List<FailureDetector.DetectionResult> detections = failureDetector.drainDetections();
                if (!detections.isEmpty()) {
                    logger.info("Reflection 2.0: processing detections",
                            Map.of("count", detections.size()));
                    // 触发反思引擎
                    List<RepairProposal> newProposals = reflectionEngine.reflect(detections);
                    // 自动应用已审批的提案
                    if (lease.repairApplier() != null) {
                        for (RepairProposal proposal : newProposals) {
                            if (proposal.getStatus() == RepairProposal.Status.APPROVED) {
                                lease.repairApplier().apply(proposal);
                            }
                        }
                    }
                }
            });

            // 清理过期事件日志
            if (logStore != null) {
                safeRun("reflection event cleanup", () -> {
                    EvolutionConfig evolutionConfig = config.getAgent().getEvolution();
                    if (evolutionConfig != null) {
                        ReflectionConfig reflectionConfig = evolutionConfig.getReflection();
                        if (reflectionConfig != null) {
                            logStore.cleanup(reflectionConfig.getEventRetentionDays());
                        }
                    }
                });
            }
        }

        // 6. 用户画像更新（从最近的会话中提取用户信息）
        if (userProfileManager != null) {
            safeRun("user profile update", () -> {
                String latestSessionKey = findLatestSessionKey();
                if (latestSessionKey != null) {
                    List<Message> history = sessions.getHistory(latestSessionKey);
                    if (history != null && !history.isEmpty()) {
                        // 传入当前会话统计信息
                        UserProfileManager.SessionStats stats = buildSessionStats();
                        userProfileManager.analyzeAndUpdate(history, latestSessionKey, stats);
                    }
                }
            });
        }

        // 7. 灵魂进化（从最近的会话中优化 Agent 个性）
        if (soulEvolver != null) {
            safeRun("soul evolution", () -> {
                String latestSessionKey = findLatestSessionKey();
                if (latestSessionKey != null) {
                    List<Message> history = sessions.getHistory(latestSessionKey);
                    if (history != null && !history.isEmpty()) {
                        soulEvolver.analyzeAndUpdate(history, latestSessionKey);
                    }
                }
            });
        }
    }

    /**
     * 选择用于画像/灵魂分析的"最近会话"（DR-07）。
     *
     * <p>依据最后有效交互时间（会话历史最后一条消息的 updated/created）选择，
     * 而非 session key 中的创建标识；覆盖 web:/cli:/外部渠道，排除
     * heartbeat:/cron:/subagent: 等系统生成会话。空会话不参与竞争。</p>
     */
    String findLatestSessionKey() {
        Set<String> keys = sessions.getSessionKeys();
        if (keys.isEmpty()) return null;
        String best = null;
        long bestActiveAt = Long.MIN_VALUE;
        for (String key : keys) {
            if (key == null || key.isBlank() || isSystemGeneratedSession(key)) continue;
            List<Message> history = sessions.getHistory(key);
            if (history == null || history.isEmpty()) continue;
            Message last = history.get(history.size() - 1);
            long activeAt = last.getCreatedAt();
            if (activeAt > bestActiveAt) {
                bestActiveAt = activeAt;
                best = key;
            }
        }
        return best;
    }

    /** 主动检查/定时/子代理等系统生成的会话不参与"最近会话"分析（不写入共享画像）。 */
    private static boolean isSystemGeneratedSession(String key) {
        return key.startsWith("heartbeat:")
                || key.startsWith("cron:")
                || key.startsWith("subagent:");
    }

    private long extractTimestamp(String key) {
        if (key == null) return 0;
        try {
            String tsPart = key.startsWith("web:") ? key.substring(4) : key.replaceAll("[^0-9]", "");
            return tsPart.isEmpty() ? 0 : Long.parseLong(tsPart);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 构建当前会话统计信息。
     */
    private UserProfileManager.SessionStats buildSessionStats() {
        int totalSessions = 0;
        int totalMessages = 0;
        long latestTimestamp = 0;
        for (String key : sessions.getSessionKeys()) {
            if (key != null && key.startsWith("web:")) {
                totalSessions++;
                List<Message> history = sessions.getHistory(key);
                if (history != null) {
                    totalMessages += history.size();
                }
            }
            long ts = extractTimestamp(key);
            if (ts > latestTimestamp) latestTimestamp = ts;
        }
        return new UserProfileManager.SessionStats(totalSessions, totalMessages, latestTimestamp);
    }

    /**
     * 安全执行一个可能抛出异常的任务，失败时记录错误日志但不中断调用方。
     *
     * @param taskName 任务名称，用于错误日志定位
     * @param task     要执行的任务
     */
    private void safeRun(String taskName, ThrowingRunnable task) {
        try {
            task.run();
        } catch (Exception e) {
            logger.error(taskName + " failed", Map.of("error", e.getMessage()));
        }
    }

    /** 可抛出受检异常的 Runnable，供 {@link #safeRun} 使用。 */
    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    /**
     * 收集最近的会话交互记录，供 Self-Refine 策略进行自我反思。
     *
     * <p>从 SessionManager 中获取最近的 N 个会话，将每个会话的消息历史
     * 格式化为 "role: content" 文本，作为 Self-Refine 的反思素材。</p>
     *
     * @param maxSessionCount 最多收集的会话数量
     * @return 格式化的会话记录列表，每个元素对应一个会话
     */
    private List<String> collectRecentSessionLogs(int maxSessionCount) {
        List<String> sessionLogs = new ArrayList<>();
        Set<String> sessionKeys = sessions.getSessionKeys();

        if (sessionKeys.isEmpty()) {
            return sessionLogs;
        }

        // 取最近的 N 个会话（SessionManager 的 key 集合按插入顺序排列）
        List<String> keyList = new ArrayList<>(sessionKeys);
        int startIndex = Math.max(0, keyList.size() - maxSessionCount);
        List<String> recentKeys = keyList.subList(startIndex, keyList.size());

        for (String sessionKey : recentKeys) {
            List<Message> history = sessions.getHistory(sessionKey);
            if (history == null || history.isEmpty()) {
                continue;
            }

            StringBuilder sessionText = new StringBuilder();
            for (Message message : history) {
                String role = message.getRole() != null ? message.getRole() : "unknown";
                String content = message.getContent() != null ? message.getContent() : "";
                // 截断过长的单条消息，避免上下文爆炸
                if (content.length() > 500) {
                    content = content.substring(0, 500) + "...";
                }
                sessionText.append(role).append(": ").append(content).append("\n");
            }

            if (sessionText.length() > 0) {
                sessionLogs.add(sessionText.toString());
            }
        }

        return sessionLogs;
    }

    // ==================== 公开入口（CLI / 外部调用） ====================

    /** 同步处理单条消息，适用于 CLI 交互模式。 */
    public String processDirect(String content, String sessionKey) throws Exception {
        return processDirect(content, sessionKey, null);
    }

    /** Web entry point with an actor resolved by the authenticated server session. */
    public String processDirect(String content, String sessionKey, String authenticatedActor) throws Exception {
        return processDirect(content, sessionKey, authenticatedActor, null);
    }

    /** Web entry point with an optional reasoning preference for this request. */
    public String processDirect(String content, String sessionKey, String authenticatedActor,
                                ReasoningSelection reasoningSelection) throws Exception {
        return processDirect(content, sessionKey, authenticatedActor, reasoningSelection, null);
    }

    /** Web entry point with request-scoped reasoning and security preferences. */
    public String processDirect(String content, String sessionKey, String authenticatedActor,
                                ReasoningSelection reasoningSelection,
                                SecuritySelection securitySelection) throws Exception {
        return processDirect(content, sessionKey, authenticatedActor, reasoningSelection,
                securitySelection, null);
    }

    /** Web entry point with request-scoped reasoning, security and model preferences. */
    public String processDirect(String content, String sessionKey, String authenticatedActor,
                                ReasoningSelection reasoningSelection,
                                SecuritySelection securitySelection,
                                ModelSelection modelSelection) throws Exception {
        // 专家身份（验收 P1）：非流式 Web 入口与流式入口必须语义一致。
        // 原先这里只由 ChatHandler 做失效预检，随后按普通助手执行——绑定了专家的
        // 会话会拿到普通助手的 Prompt/模型/工具权限。现在两条路径共用同一套解析：
        // 会话未绑定专家或非 Web 会话时 resolveForSession 返回 NO_BINDING，行为不变。
        com.zl.ai.gladosclaw.multiagent.ExpertIdentityService.Resolution expertResolution =
                expertIdentityService != null
                        ? expertIdentityService.resolveForSession(sessionKey, authenticatedActor)
                        : com.zl.ai.gladosclaw.multiagent.ExpertIdentityService.Resolution.NO_BINDING;
        if (expertResolution.unavailable()) {
            throw new com.zl.ai.gladosclaw.multiagent.ExpertIdentityService.ExpertUnavailableException(
                    "当前专家不可用：" + expertResolution.detail() + "。请重新选择角色后再发送。");
        }
        assertExpertModelContract(expertResolution);
        // 模型优先级与流式一致：请求明确覆盖 > 专家指定模型 > 环境默认
        if (expertResolution.available() && expertResolution.expertModel() != null
                && (modelSelection == null || modelSelection.model() == null || modelSelection.model().isBlank())) {
            modelSelection = new ModelSelection(expertResolution.expertModel(),
                    modelSelection == null ? null : modelSelection.imageModel(),
                    modelSelection == null ? null : modelSelection.desktopRouting());
        }

        // Keep the synchronous direct route as CLI: ChatHandler owns the explicit
        // outbound send and must not receive a duplicate bus reply. Memory scope
        // still derives from the exact session key in ContextBuilder.
        InboundMessage message = new InboundMessage("cli", "user", "direct", content);
        message.setSessionKey(sessionKey);
        message.setAuthenticatedActor(authenticatedActor);
        message.setReasoningSelection(reasoningSelection);
        message.setSecuritySelection(securitySelection);
        // 执行快照（§10.3）：ExpertIdentitySection 据此注入专家 Prompt，MessageRouter
        // 据此把专家工具交集落到本轮执行器上。
        // 作用域必须装在实际执行线程上：awaitSession 会把任务投给会话调度线程，
        // 在调用线程上安装 ThreadLocal 对它是不可见的。
        final ModelSelection expertAwareSelection = modelSelection;
        message.setModelSelection(expertAwareSelection);
        return awaitSession(sessionKey, () -> {
            try (com.zl.ai.gladosclaw.agent.context.ExpertIdentityScope.Reclaim ignored =
                         com.zl.ai.gladosclaw.agent.context.ExpertIdentityScope.install(
                                 expertResolution.viewOrNull());
                 com.zl.ai.gladosclaw.capability.CapabilityPackScope.Reclaim ignoredPacks =
                         com.zl.ai.gladosclaw.capability.CapabilityPackScope.install(
                                 capabilityPackService.snapshot(sessionKey))) {
                return messageRouter.route(message);
            } finally {
                securityApprovalService.revokeSession(sessionKey);
            }
        });
    }

    /**
     * DR-11：以系统维护身份处理一条内部维护请求（AI 主动检查等）。
     *
     * <p>服务端在此设置维护任务标记，ProviderManager 会为该执行生成带 {@code maint-}
     * 前缀的服务端 rootExecutionId 并绑定预定义能力范围；范围内的读写自动执行、
     * 不弹审批，越界操作由策略层自动拒绝并审计，不等待交互。请求体/外部通道构造的
     * 消息不会经过本方法，因此无法伪造维护身份。</p>
     *
     * @param maintenanceTask 维护任务名（须已在 MaintenanceRegistry 登记）
     */
    public String processMaintenance(String content, String sessionKey, String maintenanceTask)
            throws Exception {
        InboundMessage message = new InboundMessage("cli", "user", "direct", content);
        message.setSessionKey(sessionKey);
        message.setMaintenanceTask(maintenanceTask);
        return awaitSession(sessionKey, () -> {
            try {
                return messageRouter.route(message);
            } finally {
                securityApprovalService.revokeSession(sessionKey);
            }
        });
    }

    /** 流式处理单条消息，通过回调逐块输出，适用于 CLI 流式模式。 */
    public String processDirectStream(String content, String sessionKey,
                                      LLMProvider.StreamCallback callback) throws Exception {
        return processDirectStream(content, null, sessionKey, callback);
    }

    /** 流式处理单条消息，支持多模态内容（文本+图片）。 */
    public String processDirectStream(String content, List<String> images, String sessionKey,
                                      LLMProvider.StreamCallback callback) throws Exception {
        return processDirectStream(content, images, images, sessionKey, callback);
    }

    /**
     * 流式处理单条消息，支持多模态内容（文本+图片）。
     *
     * <p>模型输入与历史展示可分离：{@code images} 是发送给模型的原始图片路径，
     * 而 {@code displayImages} 是会话历史中保存、供前端刷新后渲染缩略图/附件卡片的路径。
     * 识图描述场景下模型不再收到原图，但历史仍保留原始附件路径，避免刷新后图片丢失。</p>
     *
     * @param content       模型可见的完整文本（含识图描述等注入内容）
     * @param images        发送给模型的原始图片路径列表（识图描述后可清空）
     * @param displayImages 会话历史展示的附件路径列表（原始相对路径，供前端渲染）
     * @param sessionKey    会话标识符
     * @param callback      流式回调
     */
    public String processDirectStream(String content, List<String> images, List<String> displayImages,
                                      String sessionKey, LLMProvider.StreamCallback callback) throws Exception {
        return processDirectStream(content, images, displayImages, sessionKey, callback, null);
    }

    /** Web streaming entry point with an actor resolved by the authenticated server session. */
    public String processDirectStream(String content, List<String> images, List<String> displayImages,
                                      String sessionKey, LLMProvider.StreamCallback callback,
                                      String authenticatedActor) throws Exception {
        return processDirectStream(content, images, displayImages, sessionKey, callback,
                authenticatedActor, null);
    }

    /** Web streaming entry point with an optional reasoning preference for this request. */
    public String processDirectStream(String content, List<String> images, List<String> displayImages,
                                      String sessionKey, LLMProvider.StreamCallback callback,
                                      String authenticatedActor, ReasoningSelection reasoningSelection)
            throws Exception {
        return processDirectStream(content, images, displayImages, sessionKey, callback,
                authenticatedActor, reasoningSelection, null);
    }

    /** Web streaming entry point with request-scoped reasoning and security preferences. */
    public String processDirectStream(String content, List<String> images, List<String> displayImages,
                                      String sessionKey, LLMProvider.StreamCallback callback,
                                      String authenticatedActor, ReasoningSelection reasoningSelection,
                                      SecuritySelection securitySelection) throws Exception {
        return processDirectStream(content, images, displayImages, sessionKey, callback,
                authenticatedActor, reasoningSelection, securitySelection, null);
    }

    /** Web streaming entry point with request-scoped reasoning, security and model preferences. */
    public String processDirectStream(String content, List<String> images, List<String> displayImages,
                                      String sessionKey, LLMProvider.StreamCallback callback,
                                      String authenticatedActor, ReasoningSelection reasoningSelection,
                                      SecuritySelection securitySelection,
                                      ModelSelection modelSelection) throws Exception {
        return processDirectStream(content, images, displayImages, sessionKey, callback,
                authenticatedActor, reasoningSelection, securitySelection, modelSelection, null, null);
    }

    /**
     * Web streaming entry point carrying prompt-optimize metadata (PPO-06).
     *
     * <p>{@code promptOriginal} 是用户确认优化前的原始输入，{@code promptOptimized} 标记最终
     * 发送内容为用户确认过的 AI 优化文案。两者仅在用户显式确认优化后携带，随用户消息持久化，
     * 供刷新后审计区分「原始 / 已优化」。</p>
     */
    public String processDirectStream(String content, List<String> images, List<String> displayImages,
                                      String sessionKey, LLMProvider.StreamCallback callback,
                                      String authenticatedActor, ReasoningSelection reasoningSelection,
                                      SecuritySelection securitySelection,
                                      ModelSelection modelSelection, String promptOriginal,
                                      Boolean promptOptimized) throws Exception {
        return awaitSession(sessionKey,
                () -> processDirectStreamNow(content, images, displayImages, sessionKey, callback,
                        authenticatedActor, reasoningSelection, securitySelection, modelSelection, null,
                        promptOriginal, promptOptimized));
    }

    public void validateRetry(String sessionKey, String messageId) {
        if (isTaskRunning(sessionKey) || recoveryRequests.contains(sessionKey))
            throw new IllegalStateException("该会话仍在生成，请等待完成后再重试");
        RetryTurnGuard.check(sessions.getOrCreate(sessionKey), messageId);
    }

    public String processDirectStreamRetry(String sessionKey, String messageId,
            LLMProvider.StreamCallback callback, String actor, ReasoningSelection reasoning,
            SecuritySelection security, ModelSelection model) throws Exception {
        validateRetry(sessionKey, messageId);
        if (!recoveryRequests.add(sessionKey)) throw new IllegalStateException("该会话已有重试或续写请求");
        try {
            return awaitSession(sessionKey, () -> {
                if (isTaskRunning(sessionKey)) throw new IllegalStateException("该会话仍在生成，请等待完成后再重试");
                var session = sessions.getOrCreate(sessionKey);
                var target = RetryTurnGuard.check(session, messageId);
                if (target.assistant() == null) {
                    Message placeholder = Message.assistant("");
                    placeholder.setStreamStatus("failed");
                    session.addFullMessage(placeholder);
                    target = new RetryTurnGuard.Target(target.user(), placeholder);
                }
                return processDirectStreamNow(target.user().getContent(), target.user().getImages(), target.user().getImages(),
                        sessionKey, callback, actor, reasoning, security, model, null, null, null, target);
            });
        } finally {
            recoveryRequests.remove(sessionKey);
        }
    }

    /** "继续生成"使用的续写指令（需求 §7.5）：显式要求从结尾继续，不重复已有内容。 */
    public static final String CONTINUATION_INSTRUCTION =
            "请从已有回答的结尾继续，不要重复已有内容。";

    /**
     * 流式中断后的手动"继续生成"（需求 §7.5）。
     *
     * <p>与普通轮次的区别：不写入新的用户消息、结果追加到原部分消息上、并在执行前
     * 校验部分消息仍可继续（属于本会话、未被新用户消息覆盖、没有未处理的工具调用）。</p>
     */
    public String processDirectStreamContinuation(String sessionKey, String partialMessageId,
                                                  LLMProvider.StreamCallback callback,
                                                  String authenticatedActor,
                                                  ReasoningSelection reasoningSelection,
                                                  SecuritySelection securitySelection,
                                                  ModelSelection modelSelection) throws Exception {
        validateContinuation(sessionKey, partialMessageId);
        if (!recoveryRequests.add(sessionKey)) throw new IllegalStateException("该会话已有重试或续写请求");
        try {
            return awaitSession(sessionKey, () -> {
                validateContinuation(sessionKey, partialMessageId);
                if (isTaskRunning(sessionKey)) throw new IllegalStateException("该会话仍在生成，请等待完成后再续写");
                return processDirectStreamNow(CONTINUATION_INSTRUCTION, List.of(), List.of(), sessionKey,
                        callback, authenticatedActor, reasoningSelection, securitySelection,
                        modelSelection, partialMessageId, null, null);
            });
        } finally {
            recoveryRequests.remove(sessionKey);
        }
    }

    /**
     * 校验"继续生成"的前置条件（需求 §7.5）。
     *
     * @throws IllegalArgumentException 参数缺失或部分消息不满足继续条件
     */
    public void validateContinuation(String sessionKey, String partialMessageId) {
        validateContinuation(sessionKey, partialMessageId, null);
    }

    /**
     * 校验继续生成；携带 {@code partialContentHash} 时校验客户端持有的部分内容与服务端
     * 一致（需求 §9.2 方案 C）。
     */
    public void validateContinuation(String sessionKey, String partialMessageId, String partialContentHash) {
        if (sessionKey == null || sessionKey.isBlank()) {
            throw new IllegalArgumentException("sessionId 不能为空");
        }
        if (partialMessageId == null || partialMessageId.isBlank()) {
            throw new IllegalArgumentException("partialMessageId 不能为空");
        }
        var decision = ContinuationGuard.check(
                sessions.getOrCreate(sessionKey).getMessages(), partialMessageId, partialContentHash);
        if (decision.allowed()) return;
        // 参数类问题（不存在/角色不对）→ 400；状态类问题（已被覆盖、工具不确定、内容哈希不一致）→ 409
        if (decision.rejection() == ContinuationGuard.Rejection.NOT_FOUND
                || decision.rejection() == ContinuationGuard.Rejection.NOT_ASSISTANT) {
            throw new IllegalArgumentException(decision.message());
        }
        throw new IllegalStateException(decision.message());
    }

    private String processDirectStreamNow(String content, List<String> images, List<String> displayImages,
                                          String sessionKey, LLMProvider.StreamCallback callback,
                                          String authenticatedActor, ReasoningSelection reasoningSelection,
                                          SecuritySelection securitySelection,
                                          ModelSelection modelSelection, String continuationOf,
                                          String promptOriginal, Boolean promptOptimized)
            throws Exception {
        return processDirectStreamNow(content, images, displayImages, sessionKey, callback, authenticatedActor,
                reasoningSelection, securitySelection, modelSelection, continuationOf, promptOriginal, promptOptimized, null);
    }

    private String processDirectStreamNow(String content, List<String> images, List<String> displayImages,
            String sessionKey, LLMProvider.StreamCallback callback, String authenticatedActor,
            ReasoningSelection reasoningSelection, SecuritySelection securitySelection, ModelSelection modelSelection,
            String continuationOf, String promptOriginal, Boolean promptOptimized, RetryTurnGuard.Target retryTarget)
            throws Exception {
        if (!providerManager.isConfigured()) {
            notifyCallback(callback, PROVIDER_NOT_CONFIGURED_MSG);
            return PROVIDER_NOT_CONFIGURED_MSG;
        }

        logIncoming("cli", sessionKey, content);

        // 预处理用户输入中的智能体路由标签：[@agentId: 消息] 直接入队到智能体
        content = preprocessUserTags(content);

        // 专家身份解析（§10.1）：绑定 expertId 的会话必须以有效专家身份执行；
        // 失效时明确报错，不静默降级到普通助手（ChatHandler 已做 HTTP 层预检）。
        com.zl.ai.gladosclaw.multiagent.ExpertIdentityService.Resolution expertResolution =
                expertIdentityService != null
                        ? expertIdentityService.resolveForSession(sessionKey, authenticatedActor)
                        : com.zl.ai.gladosclaw.multiagent.ExpertIdentityService.Resolution.NO_BINDING;
        if (expertResolution.unavailable()) {
            throw new com.zl.ai.gladosclaw.multiagent.ExpertIdentityService.ExpertUnavailableException(
                    "当前专家不可用：" + expertResolution.detail() + "。请重新选择角色后再发送。");
        }
        assertExpertModelContract(expertResolution);

        // 模型优先级（§11.1）：请求明确覆盖 > 专家指定模型 > 环境默认。
        // 前端发送的会话模型覆盖是"请求明确覆盖"的一种，因此只在请求未点名模型时应用专家模型。
        if (expertResolution.available() && expertResolution.expertModel() != null
                && (modelSelection == null || modelSelection.model() == null || modelSelection.model().isBlank())) {
            modelSelection = new ModelSelection(expertResolution.expertModel(),
                    modelSelection == null ? null : modelSelection.imageModel(),
                    modelSelection == null ? null : modelSelection.desktopRouting());
            logger.info("Expert model applied", Map.of(
                    "session", sessionKey,
                    "expert", expertResolution.view().expertId(),
                    "model", expertResolution.expertModel()));
        }

        // 将相对路径转换为绝对路径，确保 HTTPProvider 能读取到图片文件
        List<String> absoluteImagePaths = resolveImagePaths(images);

        String[] origin = directSessionOrigin(sessionKey);
        InboundMessage message = new InboundMessage(origin[0], "user", origin[1], content);
        message.setMedia(absoluteImagePaths);  // 设置图片列表
        message.setAuthenticatedActor(authenticatedActor);
        String response = null;
        // 执行快照（§10.3）：本轮重试/并发/子代理沿用安装时的专家身份；
        // 执行中专家配置变化只影响下一轮新请求。
        try (com.zl.ai.gladosclaw.agent.context.ExpertIdentityScope.Reclaim ignored =
                     com.zl.ai.gladosclaw.agent.context.ExpertIdentityScope.install(expertResolution.viewOrNull());
             com.zl.ai.gladosclaw.capability.CapabilityPackScope.Reclaim ignoredPacks =
                     com.zl.ai.gladosclaw.capability.CapabilityPackScope.install(
                             capabilityPackService.snapshot(sessionKey))) {
            // A pack may have been enabled while this message waited in the session queue.
            // PreTurn 同步压缩：压缩完成（或失败降级）后才构建上下文，因此本轮请求一定
            // 使用压缩后的 summary + 截断历史，且这条用户消息不会被压进摘要。
            // 重试/继续生成走自己的上下文重建路径，不在这里压缩，避免破坏 retryTarget 的历史边界。
            if (continuationOf == null && retryTarget == null) {
                CancellationToken preTurnToken = new CancellationToken();
                preTurnCancellations.put(sessionKey, preTurnToken);
                try {
                    messageRouter.compactBeforeTurn(sessionKey, message, callback, preTurnToken, modelSelection);
                } finally {
                    preTurnCancellations.remove(sessionKey, preTurnToken);
                }
            }
            ContextBuilder.BuiltContext builtContext = retryTarget == null
                    ? messageRouter.buildContextWithImages(sessionKey, message, absoluteImagePaths, modelSelection)
                    : messageRouter.buildRetryContext(sessionKey, message, absoluteImagePaths, retryTarget.user().getMessageId());
            List<Message> messages = builtContext.messages();

            // 保存用户消息（含图片，存储相对路径供前端显示）。
            // 展示用路径与发送给模型的路径分离：识图描述场景下模型不收到原图，
            // 但会话历史仍保留原始附件路径，刷新后缩略图/附件卡片可正常渲染。
            // 继续生成不写入新的用户消息（需求 §7.5：它是恢复动作，不是新提交）。
            if (continuationOf == null && retryTarget == null) {
                Message userMessage = Message.user(content, displayImages);
                // PPO-06：仅当用户确认过 AI 优化文案时才打标，并保留其优化前原文供审计。
                if (Boolean.TRUE.equals(promptOptimized)
                        && promptOriginal != null && !promptOriginal.isBlank()) {
                    userMessage.setPromptOriginal(promptOriginal);
                    userMessage.setPromptOptimized(true);
                }
                sessions.addFullMessage(sessionKey, userMessage);
                sessions.save(sessions.getOrCreate(sessionKey)); // 在 LLM 调用前先持久化用户消息，防止异常时丢失
                // 专家会话首条用户消息固化标题快照（验收 §3 P1）：只写一次，用户改名后不再覆盖
                if (expertIdentityService != null) {
                    expertIdentityService.snapshotTitleIfAbsent(sessionKey, content);
                }
            }

            DesktopModelRoutingConfig routing = modelSelection == null ? null : modelSelection.desktopRouting();
            // 候选顺序即尝试顺序：主模型在前，其后是按配置顺序排列的备选（最多 20 个）。
            // 不再按"单轮最多尝试 N 次"截断候选列表——用户配了 20 个备选却只试前 3 个，
            // 会直接报"已尝试全部 3 个模型"，与配置意图相反。整轮时长由
            // totalTimeoutSeconds 兜底，单模型时长由 perModelTimeoutSeconds 兜底。
            List<String> routeModels = resolveDesktopRouteModels(routing, modelSelection, absoluteImagePaths);
            // 总超时预算是"连续故障时长"，不是"整轮任务时长"：只要某次尝试产生过实质进展
            // （输出过文本或完成过工具调用），就说明链路是通的，故障窗口在此重新起算，
            // 避免长任务里正常的工具调用/生成耗时把故障预算提前耗尽。
            long routeStartedAt = System.nanoTime();
            List<RouteAttemptState> routeStates = new ArrayList<>();
            for (int routeIndex = 0; routeIndex < routeModels.size(); routeIndex++) {
                String routeModel = routeModels.get(routeIndex);
                ModelSelection attemptSelection = routeModel == null
                        ? modelSelection
                        : new ModelSelection(routeModel, modelSelection == null ? null : modelSelection.imageModel());
                RouteAttemptState previousState = routeIndex == 0 ? null : routeStates.get(routeIndex - 1);
                if (previousState != null && (previousState.hasEmittedText() || previousState.hasToolCall())) {
                    // 上一次尝试产生过实质进展，故障窗口在此重新起算。
                    routeStartedAt = System.nanoTime();
                }
                RouteAttemptState attemptState = new RouteAttemptState(
                        previousState == null ? "" : previousState.continuationSnapshot());
                routeStates.add(attemptState);
                LLMProvider.StreamCallback attemptCallback = routeCallback(callback, attemptState);
                if (previousState != null) {
                    prepareDesktopRouteContinuation(messages, previousState);
                }
                ProviderExecution acquired;
                try {
                    acquired = providerManager.acquireExecution(null, reasoningSelection,
                            securitySelection, attemptSelection,
                            ConversationWorkspaceResolver.resolve(config, sessions.getOrCreate(sessionKey)),
                            routing == null || !routing.isEnabled() ? null : routing.getPerModelTimeoutSeconds());
                } catch (Exception | Error failure) {
                    if (routeModels.size() <= routeIndex + 1
                            || !canSwitchDesktopRoute(routing, attemptState, failure, routeStartedAt)) throw failure;
                    String next = routeModels.get(routeIndex + 1);
                    String reason = routeFailureReason(failure);
                    emitRouteEvent(callback, "switching", routeIndex + 1, routeModels.size(),
                            routeModel, next, reason, "REPLAY", false, false);
                    logger.warn("Desktop model route switching", Map.of(
                            "session_key", sessionKey == null ? "" : sessionKey,
                            "from_model", routeModel == null ? "default" : routeModel,
                            "to_model", next, "reason", reason, "recovery_mode", "REPLAY",
                            "emitted_text", false, "tool_replay_possible", false));
                    continue;
                }
                try (ProviderExecution execution = acquired;
                     ActiveExecutionRegistry.Registration ignored2 = activeExecutions.register(sessionKey, execution.executor())) {
                    ReActExecutor executor = execution.executor();
                    // 上下文构成随本轮消息注入；每条备选路由各自归一化，窗口与上限都按实际模型取。
                    executor.setContextComposition(builtContext.composition());
                    if (retryTarget != null) executor.setRetryBackup(retryTarget.assistant());
                    else if (continuationOf != null) executor.setRetryMessageId(continuationOf);
                    applyExpertToolRestriction(executor, expertResolution);
                    turnRegistry.begin(sessionKey, execution.rootExecutionId());
                    try {
                        // 原回复保留在内存备份中；删除后新工具消息保持正常的历史顺序。
                        if (retryTarget != null) sessions.getOrCreate(sessionKey).removeMessagesByIds(
                                java.util.Set.of(retryTarget.assistant().getMessageId()));
                        response = ensureNonBlank(
                                executor.executeStream(messages, sessionKey, attemptCallback), DEFAULT_EMPTY_RESPONSE);
                        attemptState.flushBufferedOutput(callback);
                        response = attemptState.mergedResponse(response);
                        messageRouter.persistAndSummarize(sessionKey, response, executor,
                                execution.components(), continuationOf,
                                retryTarget == null ? null : retryTarget.assistant().getMessageId());
                        turnRegistry.complete(sessionKey, execution.rootExecutionId(), TurnRegistry.STATE_COMPLETED);
                        break;
                    } catch (Exception | Error executionFailure) {
                        String reason = routeFailureReason(executionFailure);
                        if (attemptState.hasEmittedText() || attemptState.hasToolCall()) {
                            // 本次尝试有过实质进展，视为一次新的故障起点，不沿用之前累计的故障时长。
                            routeStartedAt = System.nanoTime();
                        }
                        boolean maySwitch = routeModels.size() > routeIndex + 1
                                && canSwitchDesktopRoute(routing, attemptState, executionFailure,
                                routeStartedAt);
                        turnRegistry.complete(sessionKey, execution.rootExecutionId(),
                                maySwitch ? TurnRegistry.STATE_FAILED : terminalStateFor(execution));
                        restoreRetryBackup(sessionKey, retryTarget);
                        if (!maySwitch) {
                            forwardEvent(callback, attemptState.interruptedEvent);
                            boolean routeExhausted = routeModels.size() > 1 && routeIndex == routeModels.size() - 1
                                    && isDesktopRouteRetryableFailure(executionFailure);
                            if (routeExhausted) {
                                String lastReasonText = LLMFailureMessages.friendlyMessage(reason);
                                if (lastReasonText == null) lastReasonText = reason;
                                throw new LLMException(
                                        "自动路由已尝试全部 " + routeModels.size() + " 个模型（"
                                                + String.join(" → ", routeModels) + "），均失败，最后一次原因："
                                                + lastReasonText,
                                        executionFailure, "LLM_ROUTE_EXHAUSTED");
                            }
                            throw executionFailure;
                        }
                        removeDesktopRoutePartial(sessionKey, attemptState);
                        String next = routeModels.get(routeIndex + 1);
                        String recoveryMode = attemptState.recoveryMode();
                        emitRouteEvent(callback, "switching", routeIndex + 1, routeModels.size(),
                                routeModel, next, reason, recoveryMode,
                                attemptState.hasEmittedText(), attemptState.hasUnknownToolCall());
                        logger.warn("Desktop model route switching", Map.of(
                                "session_key", sessionKey == null ? "" : sessionKey,
                                "from_model", routeModel == null ? "default" : routeModel,
                                "to_model", next,
                                "reason", reason,
                                "recovery_mode", recoveryMode,
                                "emitted_text", attemptState.hasEmittedText(),
                                "tool_replay_possible", attemptState.hasUnknownToolCall()));
                    }
                }
            }
        }
            finally {
                // A session grant is deliberately scoped to this complete AI turn,
                // not to all future messages in the same conversation.
                securityApprovalService.revokeSession(sessionKey);
            }

        return response;
    }

    private List<String> resolveDesktopRouteModels(DesktopModelRoutingConfig routing,
                                                     ModelSelection selection,
                                                     List<String> imagePaths) {
        if (routing == null || !routing.isEnabled()) {
            String selected = selection == null || selection.model() == null || selection.model().isBlank()
                    ? null : selection.model();
            return java.util.Collections.singletonList(selected);
        }
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        String primary = selection != null && selection.model() != null && !selection.model().isBlank()
                ? selection.model() : config.getAgent().getModel();
        if (primary == null || primary.isBlank()) primary = config.getAgent().getModel();
        if (primary != null && !primary.isBlank()) candidates.add(primary.trim());
        List<String> fallbacks = routing.getFallbackModels();
        for (String fallback : fallbacks) {
            if (DesktopModelRoutingConfig.AUTO.equals(fallback)) {
                config.getModels().getDefinitions().entrySet().stream()
                        .sorted(Map.Entry.comparingByKey())
                        .filter(entry -> isEligibleAutoRouteModel(entry.getKey(), entry.getValue(), imagePaths))
                        .map(Map.Entry::getKey)
                        .forEach(candidates::add);
            } else if (fallback != null && !fallback.isBlank()) {
                candidates.add(fallback.trim());
            }
        }
        List<String> resolved = candidates.stream().toList();
        if (resolved.size() <= 1 && fallbacks.stream().anyMatch(value ->
                value != null && !value.isBlank())) {
            logger.warn("Desktop model route has no usable fallback", Map.of(
                    "primary_model", primary == null ? "" : primary,
                    "configured_fallbacks", String.valueOf(routing.getFallbackModels().size())));
        }
        return resolved;
    }

    private boolean isEligibleAutoRouteModel(String name, ModelsConfig.ModelDefinition definition,
                                              List<String> imagePaths) {
        if (definition == null || !definition.isChatCapable()) return false;
        if (imagePaths != null && !imagePaths.isEmpty() && !definition.isSupportsVision()) return false;
        if (definition.getProvider() == null || definition.getProvider().isBlank()
                || config.getProviders().getByName(definition.getProvider()) == null
                || !config.getProviders().getByName(definition.getProvider()).isValid()) return false;
        return name != null && !name.isBlank();
    }

    private boolean canSwitchDesktopRoute(DesktopModelRoutingConfig routing, RouteAttemptState state,
                                          Throwable failure, long startedAt) {
        if (routing == null || !routing.isEnabled() || state == null) return false;
        if (System.nanoTime() - startedAt >= routing.getTotalTimeoutSeconds() * 1_000_000_000L) return false;
        if (failure instanceof java.util.concurrent.CancellationException) return false;
        return isDesktopRouteRetryableFailure(failure);
    }

    static boolean isDesktopRouteRetryableFailure(Throwable failure) {
        if (failure == null || failure instanceof java.util.concurrent.CancellationException) return false;
        if (LLMFailureMessages.hasErrorCode(failure, "LLM_CANCELLED")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_HTTP_401")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_HTTP_403")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_HTTP_404")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_HTTP_405")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_HTTP_400")) return false;
        return LLMFailureMessages.hasErrorCode(failure, "LLM_TIMEOUT")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_DNS")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_NETWORK")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_TLS")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_HTTP_408")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_HTTP_429")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_HTTP_500")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_HTTP_502")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_HTTP_503")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_HTTP_504")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_HTTP_524")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_STREAM_INCOMPLETE")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_STREAM_INTERRUPTED")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_UPSTREAM_ERROR")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_RESPONSE_PARSE")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_INVALID_TOOL_CALLS")
                || LLMFailureMessages.hasErrorCode(failure, "LLM_EMPTY_RESPONSE");
    }

    private String routeFailureReason(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof LLMException llm && llm.getErrorCode() != null) {
                return llm.getErrorCode();
            }
            current = current.getCause();
        }
        return failure == null ? "unknown" : failure.getClass().getSimpleName();
    }

    private static LLMProvider.StreamCallback routeCallback(LLMProvider.StreamCallback callback,
                                                             RouteAttemptState state) {
        return new LLMProvider.EnhancedStreamCallback() {
            @Override public void onEvent(StreamEvent event) {
                if (event == null) return;
                if (event.getType() == StreamEvent.EventType.STREAM_INTERRUPTED) {
                    state.interruptedEvent = event;
                    return;
                }
                switch (event.getType()) {
                    case CONTENT, THINKING, TOOL_START, TOOL_END, IMAGE, VIDEO,
                            SUBAGENT_START, SUBAGENT_CONTENT, SUBAGENT_END,
                            COLLABORATE_START, COLLABORATE_AGENT, COLLABORATE_AGENT_CHUNK,
                            COLLABORATE_ROUND, COLLABORATE_END -> state.mark(event);
                    default -> { }
                }
                if (state.shouldBuffer(event)) return;
                forwardEvent(callback, event);
            }
            @Override public void onChunk(String content) {
                state.markContent(content);
                if (state.shouldBufferContent()) return;
                if (callback != null) callback.onChunk(content);
            }
            @Override public void onThinking(String thinking) {
                state.markThinking(thinking);
                if (state.shouldBufferThinking()) return;
                if (callback != null) callback.onThinking(thinking);
            }
        };
    }

    private static void forwardEvent(LLMProvider.StreamCallback callback, StreamEvent event) {
        if (callback == null || event == null) return;
        if (callback instanceof LLMProvider.EnhancedStreamCallback enhanced) {
            enhanced.onEvent(event);
        } else if (event.getType() == StreamEvent.EventType.CONTENT) {
            callback.onChunk(event.getContent());
        }
    }

    private static void emitRouteEvent(LLMProvider.StreamCallback callback, String status, int attempt,
                                       int maxAttempts, String from, String to, String reason,
                                       String recoveryMode, boolean lossy, boolean toolReplayPossible) {
        if (callback instanceof LLMProvider.EnhancedStreamCallback enhanced) {
            enhanced.onEvent(StreamEvent.modelRoute(status, attempt, maxAttempts, from, to, reason,
                    recoveryMode, lossy, toolReplayPossible));
        }
    }

    private static void prepareDesktopRouteContinuation(List<Message> messages, RouteAttemptState previous) {
        if (messages == null || previous == null) return;
        String text = previous.emittedTextSnapshot();
        if (!text.isBlank()) {
            messages.add(Message.assistant(text));
            messages.add(Message.user(CONTINUATION_INSTRUCTION));
        }
        if (previous.hasUnknownToolCall()) {
            StringBuilder note = new StringBuilder()
                    .append("模型切换恢复提示：上一模型在工具调用过程中中断，以下工具调用的执行结果未知，")
                    .append("可能已经执行，也可能尚未执行。不要假设调用成功；请根据当前任务和已有工具结果决定是否需要重新调用。\n");
            for (RouteAttemptState.ToolSnapshot tool : previous.unknownToolCalls()) {
                note.append("- 工具：").append(tool.name())
                        .append("，参数：").append(tool.arguments()).append('\n');
            }
            messages.add(Message.user(note.toString()));
        }
    }

    private void removeDesktopRoutePartial(String sessionKey, RouteAttemptState state) {
        if (sessionKey == null || state == null) return;
        String partialId = state.interruptedEvent == null ? null : state.interruptedEvent.getMeta("messageId");
        if (!state.hasEmittedText() && !state.hasToolCall() && (partialId == null || partialId.isBlank())) return;
        var session = sessions.getOrCreate(sessionKey);
        List<Message> history = session.getMessages();
        for (int i = history.size() - 1; i >= 0; i--) {
            Message message = history.get(i);
            if (!"assistant".equals(message.getRole())) continue;
            String status = message.getStreamStatus();
            if (!"failed".equals(status)
                    && !Message.STREAM_STATUS_PARTIAL_INTERRUPTED.equals(status)
                    && !Message.STREAM_STATUS_TOOL_AMBIGUOUS.equals(status)) continue;
            String content = message.getContent() == null ? "" : message.getContent();
            if (partialId != null ? partialId.equals(message.getMessageId()) : content.equals(state.emittedTextSnapshot())) {
                session.removeMessagesByIds(Set.of(message.getMessageId()));
                sessions.save(session);
                return;
            }
        }
    }

    private void restoreRetryBackup(String sessionKey, RetryTurnGuard.Target retryTarget) {
        if (retryTarget == null) return;
        var target = retryTarget.assistant();
        var session = sessions.getOrCreate(sessionKey);
        if (session.getMessages().stream().noneMatch(m -> target.getMessageId().equals(m.getMessageId()))) {
            session.addFullMessage(target);
            sessions.save(session);
        }
    }

    private static final class RouteAttemptState {
        private StreamEvent interruptedEvent;
        private boolean output;
        private boolean sideEffect;
        private final String continuationPrefix;
        private final StringBuilder emittedText = new StringBuilder();
        private final StringBuilder bufferedText = new StringBuilder();
        private final StringBuilder bufferedThinking = new StringBuilder();
        private final Map<String, ToolSnapshot> tools = new LinkedHashMap<>();

        private RouteAttemptState(String continuationPrefix) {
            this.continuationPrefix = continuationPrefix == null ? "" : continuationPrefix;
        }

        private void mark(StreamEvent event) {
            if (event.getType() == StreamEvent.EventType.CONTENT) {
                markContent(event.getContent());
            }
            if (event.getType() == StreamEvent.EventType.THINKING) {
                markThinking(event.getContent());
            }
            if (event.getType() == StreamEvent.EventType.TOOL_START
                    || event.getType() == StreamEvent.EventType.TOOL_END
                    || event.getType() == StreamEvent.EventType.IMAGE
                    || event.getType() == StreamEvent.EventType.VIDEO
                    || event.getType() == StreamEvent.EventType.SUBAGENT_START
                    || event.getType() == StreamEvent.EventType.SUBAGENT_END) sideEffect = true;
            if (event.getType() == StreamEvent.EventType.TOOL_START) {
                String activityId = event.getMeta("activityId");
                String key = activityId == null || activityId.isBlank()
                        ? event.getMeta("tool") + "#" + tools.size() : activityId;
                tools.putIfAbsent(key, new ToolSnapshot(
                        Objects.toString(event.getMeta("tool"), "unknown"),
                        Objects.toString(event.getMeta("args"), "{}"), false, ""));
            } else if (event.getType() == StreamEvent.EventType.TOOL_END) {
                String activityId = event.getMeta("activityId");
                String key = activityId == null || activityId.isBlank() ? null : activityId;
                ToolSnapshot existing = key == null ? null : tools.get(key);
                if (existing == null) {
                    key = Objects.toString(event.getMeta("tool"), "unknown") + "#" + tools.size();
                    existing = new ToolSnapshot(Objects.toString(event.getMeta("tool"), "unknown"),
                            "{}", false, "");
                }
                tools.put(key, new ToolSnapshot(existing.name(), existing.arguments(), true,
                        Objects.toString(event.getContent(), "")));
            }
        }

        private void markContent(String content) {
            if (content == null || content.isEmpty()) return;
            output = true;
            emittedText.append(content);
            if (!continuationPrefix.isBlank()) bufferedText.append(content);
        }

        private void markThinking(String thinking) {
            if (thinking == null || thinking.isEmpty()) return;
            output = true;
            if (!continuationPrefix.isBlank()) bufferedThinking.append(thinking);
        }

        private boolean shouldBuffer(StreamEvent event) {
            return !continuationPrefix.isBlank()
                    && (event.getType() == StreamEvent.EventType.CONTENT
                    || event.getType() == StreamEvent.EventType.THINKING);
        }

        private boolean shouldBufferContent() { return !continuationPrefix.isBlank(); }
        private boolean shouldBufferThinking() { return !continuationPrefix.isBlank(); }
        private boolean hasEmittedText() { return emittedText.length() > 0; }
        private boolean hasToolCall() { return !tools.isEmpty(); }
        private boolean hasUnknownToolCall() { return tools.values().stream().anyMatch(tool -> !tool.completed()); }
        private List<ToolSnapshot> unknownToolCalls() {
            return tools.values().stream().filter(tool -> !tool.completed()).toList();
        }
        private String emittedTextSnapshot() { return emittedText.toString(); }
        private String continuationSnapshot() {
            if (continuationPrefix.isBlank()) return emittedTextSnapshot();
            return continuationPrefix + ContinuationDeduplicator.strip(
                    continuationPrefix, emittedTextSnapshot()).content();
        }
        private String recoveryMode() {
            if (hasUnknownToolCall() && hasEmittedText()) return "CONTINUE_TEXT_WITH_TOOL_REPLAY";
            if (hasUnknownToolCall()) return "RETRY_TOOL_CONTEXT";
            if (hasEmittedText()) return "CONTINUE_TEXT";
            return "REPLAY";
        }

        private void flushBufferedOutput(LLMProvider.StreamCallback callback) {
            if (callback == null || continuationPrefix.isBlank()) return;
            String continuation = bufferedText.toString();
            String deduped = continuation;
            if (!continuation.isBlank()) {
                deduped = ContinuationDeduplicator.strip(continuationPrefix, continuation).content();
                if (!deduped.isEmpty()) callback.onChunk(deduped);
            }
            if (!bufferedThinking.isEmpty()) callback.onThinking(bufferedThinking.toString());
        }

        private String mergedResponse(String response) {
            if (continuationPrefix.isBlank()) return response;
            String generated = response == null ? "" : response;
            String continuation = ContinuationDeduplicator.strip(continuationPrefix, generated).content();
            return continuationPrefix + continuation;
        }

        private record ToolSnapshot(String name, String arguments, boolean completed, String result) { }
    }

    /**
     * 专家模型契约校验（验收 §3 P1）。
     *
     * <p>专家的 model 必须引用已登记模型，由模型定义唯一决定 Provider；专家声明的
     * Provider 与模型定义不一致、模型未登记、Provider 未配置/未授权时明确报错，
     * 不静默改用全局默认。校验失败按"专家不可用"处理，返回 409 而不是 500。</p>
     */
    private void assertExpertModelContract(
            com.zl.ai.gladosclaw.multiagent.ExpertIdentityService.Resolution expertResolution) {
        if (!expertResolution.available() || expertIdentityService == null) return;
        String error = expertIdentityService.modelBindingErrorFor(
                expertResolution.view().expertId());
        if (error == null) return;
        logger.warn("Expert model contract violated", Map.of(
                "session_expert", expertResolution.view().expertId(),
                "reason", error));
        throw new com.zl.ai.gladosclaw.multiagent.ExpertIdentityService.ExpertUnavailableException(
                "当前专家的模型配置无效：" + error + "。请修正专家配置或改用其他角色。");
    }

    /**
     * 专家工具交集（§11.2）：专家 allowedTools 只能收紧，不能扩大权限。
     * 实现复用 {@link MessageRouter#expertToolPolicy}。
     */
    private void applyExpertToolRestriction(ReActExecutor executor,
                                            com.zl.ai.gladosclaw.multiagent.ExpertIdentityService.Resolution expertResolution) {
        if (!expertResolution.available() || !expertResolution.view().hasToolRestrictions()
                || executor.getExecutionContext() == null) {
            return;
        }
        MessageRouter.applyExpertToolRestriction(executor, expertResolution);
        logger.info("Expert tool restriction applied", Map.of(
                "expert", expertResolution.view().expertId(),
                "allowedTools", String.join(",", executor.getExecutionContext()
                        .toolInvocationPolicy().allowedTools())));
    }

    /**
     * 把执行异常归类为真实终态：用户主动取消与执行失败必须区分，
     * 否则状态栏会把“已取消”显示成“执行失败”。
     */
    private static String terminalStateFor(ProviderExecution execution) {
        CancellationToken token = execution.cancellationToken();
        return token != null && token.isCancelled()
                ? TurnRegistry.STATE_CANCELLED : TurnRegistry.STATE_FAILED;
    }

    private String[] directSessionOrigin(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank() || sessionKey.startsWith("web:")) {
            return new String[]{"cli", "direct"};
        }
        return MessageRouter.parseOrigin(sessionKey);
    }

    /**
     * 预处理用户输入中的智能体路由标签。
     * 将 [@agentId: 消息] 直接路由到智能体队列，主 Agent 不再处理。
     * [@agentId:] 无消息内容时保留原样，由主 Agent 在对话中处理。
     */
    private String preprocessUserTags(String content) {
        if (multiAgentService == null || content == null || content.isBlank()) {
            return content;
        }
        if (!com.zl.ai.gladosclaw.multiagent.BracketTagParser.hasTags(content)) {
            return content;
        }

        var mentions = com.zl.ai.gladosclaw.multiagent.BracketTagParser.extractAgentMentions(content);
        boolean hasValidMention = false;
        for (var mention : mentions) {
            if (mention.targetId() != null && mention.message() != null
                    && !mention.message().isBlank()
                    && agentRegistryContains(mention.targetId())) {
                multiAgentService.sendMessageToAgent("user", mention.targetId(), mention.message());
                hasValidMention = true;
                logger.info("User @mention routed to agent", Map.of(
                        "target", mention.targetId(), "preview",
                        mention.message().length() > 50
                                ? mention.message().substring(0, 50) + "..." : mention.message()));
            }
        }

        // 提取团队广播
        var broadcasts = com.zl.ai.gladosclaw.multiagent.BracketTagParser.extractTeamBroadcasts(content);
        for (var broadcast : broadcasts) {
            if (broadcast.teamId() != null && broadcast.message() != null
                    && !broadcast.message().isBlank()) {
                multiAgentService.broadcastToTeam("user", broadcast.teamId(), broadcast.message());
                hasValidMention = true;
            }
        }

        if (hasValidMention) {
            // 移除已路由的标签，返回纯净文本给主 Agent
            return com.zl.ai.gladosclaw.multiagent.BracketTagParser.stripTags(content);
        }
        return content;
    }

    private boolean agentRegistryContains(String agentId) {
        return multiAgentService != null
                && multiAgentService.getAgentRegistry() != null
                && multiAgentService.getAgentRegistry().exists(agentId);
    }

    /** 处理带通道信息的消息，适用于定时任务等场景。 */
    public String processDirectWithChannel(String content, String sessionKey,
                                           String channel, String chatId) throws Exception {
        return processDirectWithChannel(content, sessionKey, channel, chatId, null);
    }

    /** Cron entry point with a server-owned task permission snapshot. */
    public String processDirectWithChannel(String content, String sessionKey,
                                           String channel, String chatId,
                                           com.zl.ai.gladosclaw.config.AgentSecurityConfig.ApprovalMode approvalMode)
            throws Exception {
        InboundMessage message = new InboundMessage(channel, "cron", chatId, content);
        message.setSessionKey(sessionKey);
        if (approvalMode != null) {
            message.setSecuritySelection(new SecuritySelection(approvalMode,
                    com.zl.ai.gladosclaw.config.AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY));
        }
        return awaitSession(sessionKey, () -> {
            try {
                return messageRouter.route(message);
            } finally {
                securityApprovalService.revokeSession(sessionKey);
            }
        });
    }

    private <T> T awaitSession(String sessionKey, java.util.concurrent.Callable<T> task) throws Exception {
        try {
            return sessionScheduler.submit(sessionKey, task).get();
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw new RuntimeException(cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    /**
     * 中断当前正在执行的 LLM 任务。
     * 设置 ReActExecutor 的中断标志位，使其在下一次迭代时提前退出。
     *
     * @return 是否成功发送中断信号（true 表示有活跃的执行器可以中断）
     */
    public boolean abortCurrentTask() {
        boolean compactionAborted = cancelOnlyPreTurnCompaction();
        String rootExecutionId = activeExecutions.rootExecutionIdOnlyActiveExecution();
        boolean aborted = activeExecutions.abortOnlyActiveExecution();
        if (aborted) {
            cancelSubagents(rootExecutionId);
            logger.info("Abort signal sent to active execution");
        }
        return aborted || compactionAborted;
    }

    /** Cancels only the active turn for the supplied session. */
    public boolean abortTask(String sessionKey) {
        boolean compactionAborted = cancelPreTurnCompaction(sessionKey);
        String rootExecutionId = activeExecutions.rootExecutionId(sessionKey);
        boolean aborted = activeExecutions.abort(sessionKey);
        if (aborted) {
            cancelSubagents(rootExecutionId);
            logger.info("Abort signal sent to session execution", Map.of("session_key", sessionKey));
        }
        return aborted || compactionAborted;
    }

    /** 压缩发生在执行器注册之前，取消信号必须单独送到这一段等待上。 */
    private boolean cancelPreTurnCompaction(String sessionKey) {
        CancellationToken token = preTurnCancellations.get(sessionKey);
        return token != null && token.cancel();
    }

    private boolean cancelOnlyPreTurnCompaction() {
        if (preTurnCancellations.size() != 1) return false;
        for (CancellationToken token : preTurnCancellations.values()) return token.cancel();
        return false;
    }

    private void cancelSubagents(String rootExecutionId) {
        if (rootExecutionId == null || rootExecutionId.isBlank()) return;
        tools.get("spawn").ifPresent(tool -> {
            if (tool instanceof com.zl.ai.gladosclaw.tools.SpawnTool spawn) {
                int count = spawn.getManager().cancelRootExecution(rootExecutionId);
                if (count > 0) logger.info("Cancelled subagents for aborted turn", Map.of(
                        "root_execution_id", rootExecutionId, "count", count));
            }
        });
    }

    /**
     * 查询当前是否有 LLM 任务正在运行。
     *
     * @return 如果有任务正在运行返回 true
     */
    public boolean isTaskRunning() {
        return activeExecutions.hasActiveExecution();
    }

    /** Returns whether the supplied session currently owns an active turn. */
    public boolean isTaskRunning(String sessionKey) {
        return activeExecutions.isRunning(sessionKey);
    }

    // ==================== 消息分发 ====================
    // 已迁移到 MessageRouter

    // ==================== 启动信息 ====================

    public Map<String, Object> getStartupInfo() {
        return Map.of(
                "tools", Map.of("count", tools.count(), "names", tools.list()),
                "skills", contextBuilder.getSkillsInfo());
    }

    // ==================== MCP 服务器管理 ====================

    private void initializeMCPServers() {
        if (config.getMcpServers() == null || !config.getMcpServers().isEnabled()) {
            return;
        }
        try {
            // SEC-P2-05：把监听地址与认证状态传入，用于按暴露面决定 stdio 启动策略
            mcpManager = new MCPManager(config.getMcpServers(), tools,
                    config.getGateway() == null ? null : config.getGateway().getHost(),
                    config.isAuthEnabled());
            mcpManager.setSecurityContext(securityApprovalService, securityGuard);
            capabilityPackService.configureMcp(mcpManager, userQuestionService);
            mcpManager.initialize();
            int connectedCount = mcpManager.getConnectedCount();
            if (connectedCount > 0) {
                logger.info("MCP servers initialized", Map.of("connected", connectedCount));
            }
        } catch (Exception e) {
            logger.error("Failed to initialize MCP servers", Map.of("error", e.getMessage()));
        }
    }

    private void shutdownMCPServers() {
        if (mcpManager == null) {
            return;
        }
        try {
            mcpManager.shutdown();
        } catch (Exception e) {
            logger.error("Failed to shutdown MCP servers", Map.of("error", e.getMessage()));
        }
    }

    // ==================== 通用工具方法 ====================

    /**
     * 将图片路径列表中的相对路径转换为绝对路径。
     *
     * 上传的图片存储为相对路径（如 "uploads/xxx.jpg"），
     * HTTPProvider 需要绝对路径才能读取文件并转换为 Base64。
     *
     * @param images 原始图片路径列表（可能包含相对路径或已是绝对路径）
     * @return 转换后的绝对路径列表，null 输入返回 null
     */
    private List<String> resolveImagePaths(List<String> images) {
        if (images == null || images.isEmpty()) {
            return images;
        }
        // P1-WEB-03 纵深防御：仅放行 data: URI 或 uploads/ 下的相对/绝对路径，
        // 丢弃任何指向 uploads 之外的绝对路径，防止读取并外发任意本地文件
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String path : images) {
            if (path == null || path.isBlank()) {
                continue;
            }
            if (path.startsWith("data:")) {
                out.add(path);
                continue;
            }
            Path p = Paths.get(path);
            if (p.isAbsolute()) {
                if (isUnderUploads(p)) {
                    out.add(path);
                } else {
                    logger.warn("Dropping image path outside uploads",
                            Map.of("path", path));
                }
                continue;
            }
            if (path.startsWith("/") || path.startsWith("\\") || path.matches("^[a-zA-Z]:.*")) {
                logger.warn("Dropping absolute-style image path",
                        Map.of("path", path));
                continue;
            }
            out.add(Paths.get(workspace, path).toAbsolutePath().toString());
        }
        return out.isEmpty() ? null : out;
    }

    /** 判断绝对路径是否位于 workspace/uploads 真实根目录内（防符号链接逃逸） */
    private boolean isUnderUploads(Path abs) {
        try {
            Path uploadsRoot = Paths.get(workspace, "uploads").toAbsolutePath().normalize();
            if (!abs.normalize().startsWith(uploadsRoot)) {
                return false;
            }
            Path realRoot = uploadsRoot.toRealPath();
            return abs.toRealPath().startsWith(realRoot);
        } catch (IOException e) {
            return false;
        }
    }

    private static String ensureNonBlank(String value, String fallback) {
        return StringUtils.isBlank(value) ? fallback : value;
    }

    private static void ensureDirectoryExists(String path) {
        try {
            Files.createDirectories(Paths.get(path));
        } catch (IOException e) {
            logger.warn("Failed to create directory: " + path + " - " + e.getMessage());
        }
    }

    private static void notifyCallback(LLMProvider.StreamCallback callback, String message) {
        if (callback != null) {
            callback.onChunk(message);
        }
    }

    private void logIncoming(InboundMessage msg) {
        logIncoming(msg.getChannel(), msg.getSessionKey(), msg.getContent(),
                msg.getChatId(), msg.getSenderId());
    }

    private void logIncoming(String channel, String sessionKey, String content) {
        logIncoming(channel, sessionKey, content, null, null);
    }

    private void logIncoming(String channel, String sessionKey, String content,
                             String chatId, String senderId) {
        // 用 Map.of 无法处理可选字段（不允许 null 值），改用 HashMap 构建可选字段
        Map<String, Object> fields = new HashMap<>();
        fields.put("channel", channel);
        fields.put("session_key", sessionKey);
        fields.put("preview", StringUtils.truncate(content, LOG_PREVIEW_LENGTH));
        if (chatId != null) {
            fields.put("chat_id", chatId);
        }
        if (senderId != null) {
            fields.put("sender_id", senderId);
        }
        logger.info("Processing message", fields);
    }

    /**
     * 将模型展示名解析为实际模型名。
     * 在 ModelsConfig.definitions 中查找展示名对应的 ModelDefinition.model。
     */
    private String resolveActualModelName(String displayName) {
        if (displayName == null || displayName.isBlank()) return displayName;
        var defs = config.getModels().getDefinitions();
        if (defs == null) return displayName;
        var def = defs.get(displayName);
        if (def == null) def = defs.get(displayName.replace('-', '_'));
        if (def == null) def = defs.get(displayName.replace('_', '-'));
        if (def != null && def.getModel() != null && !def.getModel().isBlank()) {
            return def.getModel();
        }
        return displayName;
    }
}
