package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.collaboration.AgentOrchestrator;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.evolution.EvolutionConfig;
import com.zl.ai.gladosclaw.evolution.FeedbackManager;
import com.zl.ai.gladosclaw.evolution.PromptOptimizer;
import com.zl.ai.gladosclaw.evolution.reflection.*;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.memory.MemoryEvolver;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.providers.HTTPProvider;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.ContextWindowAware;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import com.zl.ai.gladosclaw.security.SandboxInvocationPolicy;
import com.zl.ai.gladosclaw.security.SandboxMode;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Provider 管理器，负责 LLM Provider 的初始化、热重载和组件构建。
 *
 * <p>将 Provider 相关的职责从 {@link AgentRuntime} 中抽取出来，
 * 使 AgentRuntime 专注于消息路由和生命周期管理。</p>
 */
class ProviderManager {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent");

    /* ---------- 依赖 ---------- */
    private final Config config;
    private final ContextBuilder contextBuilder;
    private final ToolRegistry tools;
    private final SessionManager sessions;
    private final String workspace;

    /* ---------- Provider 相关字段 ---------- */
    private volatile LLMProvider provider;
    private volatile boolean providerConfigured = false;
    private final Object providerLock = new Object();
    private volatile ProviderComponents components;
    private final AtomicLong contextRevision = new AtomicLong();
    private volatile AgentExecutionContext executionContext;

    /** Hook 调度器，由 {@link AgentRuntime} 注入，供新构造的 ReActExecutor 使用。 */
    private volatile HookDispatcher hookDispatcher = HookDispatcher.noop();
    private volatile SecurityApprovalService securityApprovalService;

    ProviderManager(Config config, ContextBuilder contextBuilder, ToolRegistry tools,
                    SessionManager sessions, String workspace) {
        this.config = config;
        this.contextBuilder = contextBuilder;
        this.tools = tools;
        this.sessions = sessions;
        this.workspace = workspace;
    }

    /**
     * 注入 Hook 调度器。必须在 {@link #setProvider(LLMProvider)} 之前调用才能对首次构造的
     * ReActExecutor 生效；后续 Provider 热重载时会自动沿用当前 dispatcher。
     */
    void setHookDispatcher(HookDispatcher hookDispatcher) {
        this.hookDispatcher = hookDispatcher == null ? HookDispatcher.noop() : hookDispatcher;
        // 若已经存在 ReActExecutor，补注入一次，避免首次调用顺序颠倒时 hook 不生效。
        ProviderComponents current = this.components;
        if (current != null && current.reActExecutor != null) {
            current.reActExecutor.setHookDispatcher(this.hookDispatcher);
        }
    }

    void setSecurityApprovalService(SecurityApprovalService service) {
        this.securityApprovalService = service;
        ProviderComponents current = this.components;
        if (current != null && current.reActExecutor != null) current.reActExecutor.setSecurityApprovalService(service);
    }

    // ==================== Provider 管理 ====================

    /** 动态设置或替换 LLM Provider，线程安全。 */
    void setProvider(LLMProvider provider) {
        if (provider == null) {
            return;
        }
        synchronized (providerLock) {
            applyProvider(provider);
            logger.info("Provider configured dynamically", Map.of(
                    "model", config.getAgent().getModel()));
        }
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
    boolean reloadModel() {
        String modelName = config.getAgent().getModel();
        ModelsConfig.ModelDefinition modelDef = config.getModels().getDefinitions().get(modelName);
        // 使用实际的模型名称（modelDef.getModel()）而不是配置的 name 作为 LLM 请求的模型参数
        String actualModelName = modelDef != null ? modelDef.getModel() : modelName;
        String providerName = resolveProviderName(modelName);

        if (providerName == null || providerName.isEmpty()) {
            logger.warn("reloadModel skipped: provider name could not be resolved",
                    Map.of("model", modelName, "actualModel", actualModelName));
            return false;
        }

        ProvidersConfig.ProviderConfig providerConfig = config.getProviders().getByName(providerName);
        if (providerConfig == null || !providerConfig.isValid()) {
            logger.warn("reloadModel skipped: provider not configured or invalid",
                    Map.of("provider", providerName, "model", modelName, "actualModel", actualModelName));
            return false;
        }

        String apiBase = providerConfig.getApiBaseOrDefault(ProvidersConfig.getDefaultApiBase(providerName));
        // 重建 provider 时同步 readTimeoutSeconds，避免热更新后超时被还原为默认值
        setProvider(new HTTPProvider(providerConfig.getApiKey(), apiBase, providerName,
                config.getAgent().getReadTimeoutSeconds()));

        logger.info("Model reloaded successfully", Map.of("provider", providerName, "model", modelName, "actualModel", actualModelName));
        return true;
    }

    /**
     * 从 ModelsConfig 中反查 model 对应的 provider 名称。
     * 若 model 未在 ModelsConfig 中定义，则 fallback 到 AgentConfig.provider。
     */
    private String resolveProviderName(String modelName) {
        ModelsConfig.ModelDefinition modelDef = config.getModels().getDefinitions().get(modelName);
        if (modelDef != null) {
            return modelDef.getProvider();
        }
        String fallback = config.getAgent().getProvider();
        logger.warn("reloadModel: model not found in ModelsConfig, falling back to agent config provider",
                Map.of("model", modelName, "fallback_provider", fallback != null ? fallback : ""));
        return fallback;
    }

    /**
     * 从 ModelsConfig 中解析当前模型的上下文窗口大小。
     *
     * 优先使用 ModelsConfig 中配置的 maxContextSize，
     * 若模型未在配置中定义则 fallback 到 DEFAULT_CONTEXT_WINDOW。
     *
     * @param modelName 模型名称（配置的 name）
     * @return 上下文窗口 token 数
     */
    private ContextWindowInfo resolveContextWindowInfo(String modelName) {
        LLMProvider currentProvider = provider;
        if (currentProvider instanceof ContextWindowAware aware) {
            java.util.OptionalInt confirmed = aware.getKnownContextWindow(modelName);
            if (confirmed.isPresent() && confirmed.getAsInt() > 0) {
                return new ContextWindowInfo(confirmed.getAsInt(), ContextWindowInfo.Source.PROVIDER_CONFIRMED);
            }
        }
        ModelsConfig.ModelDefinition definition = config.getModels().getDefinitions().get(modelName);
        if (definition != null && definition.getMaxContextSize() != null) {
            return new ContextWindowInfo(definition.getMaxContextSize(), ContextWindowInfo.Source.CONFIGURED);
        }
        logger.warn("Model not found in ModelsConfig, using default context window",
                Map.of("model", modelName, "default", AgentConstants.DEFAULT_CONTEXT_WINDOW));
        return new ContextWindowInfo(AgentConstants.DEFAULT_CONTEXT_WINDOW, ContextWindowInfo.Source.FALLBACK);
    }

    private int resolveContextWindow(String modelName) {
        return resolveContextWindowInfo(modelName).tokens();
    }

    /**
     * 获取当前模型的上下文窗口大小（公开方法，供外部组件查询）。
     *
     * @return 当前模型的上下文窗口 token 数
     */
    public int getModelContextWindow() {
        return resolveContextWindow(config.getAgent().getModel());
    }

    public ContextWindowInfo getModelContextWindowInfo() {
        return resolveContextWindowInfo(config.getAgent().getModel());
    }

    /**
     * 将 provider 及其派生组件一次性赋值，消除构造器与 setProvider 之间的重复逻辑。
     * 调用方需自行保证线程安全（构造器天然安全，setProvider 通过 providerLock 保护）。
     */
    private void applyProvider(LLMProvider newProvider) {
        this.provider = newProvider;

        String modelName = config.getAgent().getModel();
        ModelsConfig.ModelDefinition modelDef = config.getModels().getDefinitions().get(modelName);
        // 使用实际的模型名称（modelDef.getModel()）而不是配置的 name 作为 LLM 请求的模型参数
        String actualModelName = modelDef != null ? modelDef.getModel() : modelName;
        
        int maxIterations = config.getAgent().getMaxToolIterations();
        int maxTokens = config.getAgent().getMaxTokens();
        ContextWindowInfo contextWindowInfo = resolveContextWindowInfo(modelName);
        int contextWindow = contextWindowInfo.tokens();
        String providerName = resolveProviderName(modelName);

        // 同步上下文窗口到 ContextBuilder，用于计算记忆 token 预算
        contextBuilder.setContextWindow(contextWindow);
        contextBuilder.setMaxOutputTokens(maxTokens);

        MemoryStore memoryStore = contextBuilder.getMemoryStore();
        MemoryEvolver memoryEvolver = new MemoryEvolver(memoryStore, newProvider, actualModelName);

        TokenUsageStore tokenUsageStore = new TokenUsageStore(workspace);
        ReActExecutor reActExecutor = new ReActExecutor(newProvider, tools, sessions, actualModelName, providerName, maxIterations, maxTokens);
        reActExecutor.setMaxParallelToolCalls(config.getAgent().getMaxParallelToolCalls());
        reActExecutor.setRequestIntervalMillis(config.getAgent().getLlmRequestIntervalMillis());
        reActExecutor.setModelContextWindow(contextWindow);  // 设置模型的上下文窗口，用于上下文截断和记忆预算计算
        reActExecutor.setContextWindowSource(contextWindowInfo.source().wireValue());
        // 设置思考过程开关：需同时满足「用户启用」和「模型支持」
        boolean modelSupportsThinking = modelDef != null && modelDef.isSupportsThinking();
        reActExecutor.setThinkingEnabled(config.getAgent().isThinkingEnabled() && modelSupportsThinking);
        // 设置采样温度（来自 AgentConfig，配置保存后随 reloadModel 热更新）
        reActExecutor.setTemperature(config.getAgent().getTemperature());
        reActExecutor.setTokenUsageStore(tokenUsageStore);
        reActExecutor.setHookDispatcher(hookDispatcher);
        reActExecutor.setSecurityApprovalService(securityApprovalService);

        SessionSummarizer summarizer = new SessionSummarizer(
                sessions, newProvider, actualModelName, contextWindow, memoryStore, memoryEvolver,
                config.getAgent().getCompressMessageThreshold(),
                config.getAgent().getCompressTokenPercentage());

        ProviderComponents previousComponents = this.components;
        this.components = buildOptionalComponents(
                newProvider, actualModelName, maxIterations, maxTokens, reActExecutor, summarizer, memoryEvolver, tokenUsageStore);
        retireComponents(previousComponents);

        var securityConfig = config.getAgent().getSecurity();
        boolean networkAllowed = securityConfig.getNetworkPolicy()
                != com.zl.ai.gladosclaw.config.AgentSecurityConfig.NetworkPolicy.DISABLED;
        var invocationPolicy = new ToolInvocationPolicy(java.util.Set.of(), java.util.Set.of(),
                networkAllowed, true,
                new SandboxInvocationPolicy(securityConfig.getEffectiveSandboxMode(),
                        java.nio.file.Path.of(workspace), networkAllowed, "agent", false));
        AgentExecutionContext context = new AgentExecutionContext(newProvider, providerName, actualModelName,
                maxIterations, maxTokens, contextWindow,
                config.getAgent().isThinkingEnabled() && modelSupportsThinking,
                config.getAgent().getTemperature(), config.getAgent().getMaxParallelToolCalls(),
                tokenUsageStore, hookDispatcher, contextRevision.incrementAndGet(),
                new com.zl.ai.gladosclaw.runtime.CancellationToken(), invocationPolicy, "", "");
        reActExecutor.setExecutionContext(context);
        this.executionContext = context;

        this.providerConfigured = true;
    }

    /**
     * 构建完整的 {@link ProviderComponents}，包含核心组件与可选的进化/协同组件。
     *
     * <p>将各可选功能的初始化逻辑收敛在此处，使 {@link #applyProvider} 保持高层编排视角，
     * 不感知各组件的构造细节。</p>
     */
    private ProviderComponents buildOptionalComponents(
            LLMProvider newProvider, String model, int maxIterations, int maxTokens,
            ReActExecutor reActExecutor, SessionSummarizer summarizer,
            MemoryEvolver memoryEvolver, TokenUsageStore tokenUsageStore) {

        FeedbackManager feedbackManager = null;
        PromptOptimizer promptOptimizer = null;
        AgentOrchestrator orchestrator = null;

        // 进化组件（反馈收集 + Prompt 优化）
        EvolutionConfig evolutionConfig = config.getAgent().getEvolution();
        if (evolutionConfig != null && evolutionConfig.isAnyEvolutionEnabled()) {
            if (evolutionConfig.isFeedbackEnabled()) {
                feedbackManager = new FeedbackManager(workspace, evolutionConfig);
                reActExecutor.setFeedbackManager(feedbackManager);
                logger.info("Feedback collection enabled");
            }
            if (evolutionConfig.isPromptOptimizationEnabled() && feedbackManager != null) {
                promptOptimizer = new PromptOptimizer(
                        newProvider, model, workspace, feedbackManager, evolutionConfig);
                contextBuilder.setPromptOptimizer(promptOptimizer);
                logger.info("Prompt optimization enabled");
            }
        } else {
            logger.debug("Evolution features disabled");
        }

        // 协同组件（多 Agent 编排）
        if (config.getAgent().isCollaborationEnabled()) {
            orchestrator = new AgentOrchestrator(newProvider, tools, workspace, model, maxIterations, maxTokens,
                    config.getModels());

            // 注入会话管理器，使协同结论可回流到主会话历史
            orchestrator.setCallerSessionManager(sessions);

            // 注入反馈管理器（如果已启用），使协同结果可驱动 Agent 自我进化
            if (feedbackManager != null) {
                orchestrator.setFeedbackManager(feedbackManager);
            }

            logger.info("Collaboration features enabled",
                    Map.of("supportedModes", "debate,team,roleplay,consensus,hierarchy"));
        } else {
            logger.debug("Collaboration features disabled");
        }

        // Reflection 2.0 组件（工具级自我调试）
        ToolCallRecorder recorder = null;
        ToolCallLogStore logStore = null;
        ToolHealthAggregator healthAggregator = null;
        FailureDetector failureDetector = null;
        PatternMiner patternMiner = null;
        ReflectionEngine reflectionEngine = null;
        RepairApplier repairApplier = null;

        if (evolutionConfig != null) {
            ReflectionConfig reflectionConfig = evolutionConfig.getReflection();
            if (reflectionConfig != null && reflectionConfig.isEnabled()) {
                logStore = new ToolCallLogStore(workspace);
                healthAggregator = new ToolHealthAggregator();
                failureDetector = new FailureDetector(reflectionConfig, healthAggregator,
                        java.nio.file.Paths.get(workspace, "evolution", "reflection"));
                recorder = new ToolCallRecorder(logStore, healthAggregator);
                patternMiner = new PatternMiner(logStore);
                repairApplier = new RepairApplier(workspace);

                reflectionEngine = new ReflectionEngine(
                        newProvider, model, reflectionConfig,
                        logStore, patternMiner, healthAggregator, tools);

                // 连接 FailureDetector 到 ToolCallRecorder 的事件流
                recorder.setFailureDetector(failureDetector);

                // 注入到 ToolRegistry，使每次 execute() 自动记录事件
                tools.setRecorder(recorder);
                tools.setRepairApplier(repairApplier);

                logger.info("Reflection 2.0 enabled (tool-level self-debugging)");
            }
        }

        return new ProviderComponents(newProvider, reActExecutor, summarizer, memoryEvolver, tokenUsageStore,
                feedbackManager, promptOptimizer, orchestrator,
                recorder, logStore, healthAggregator, failureDetector,
                patternMiner, reflectionEngine, repairApplier);
    }

    // ==================== Getter 方法 ====================

    LLMProvider getProvider() {
        return provider;
    }

    AgentExecutionContext captureExecutionContext() {
        AgentExecutionContext context = executionContext;
        if (context == null) throw new IllegalStateException("LLM provider is not configured");
        return context;
    }

    /** Acquires one immutable provider generation for a complete top-level turn. */
    ProviderExecution acquireExecution() {
        AgentExecutionContext base;
        ProviderComponents current;
        synchronized (providerLock) {
            base = captureExecutionContext();
            current = components;
            if (current == null) throw new IllegalStateException("LLM provider is not configured");
            current.retainExecution();
        }
        try {
            ReActExecutor executor = new ReActExecutor(base.provider(), tools, sessions,
                    base.actualModel(), base.providerName(), base.maxIterations(), base.maxTokens());
            executor.setMaxParallelToolCalls(base.maxParallelToolCalls());
            executor.setRequestIntervalMillis(config.getAgent().getLlmRequestIntervalMillis());
            executor.setModelContextWindow(base.modelContextWindow());
            executor.setContextWindowSource(resolveContextWindowInfo(config.getAgent().getModel()).source().wireValue());
            executor.setThinkingEnabled(base.thinkingEnabled());
            executor.setTemperature(base.temperature());
            executor.setTokenUsageStore(base.tokenUsageStore());
            executor.setHookDispatcher(base.hookDispatcher());
            executor.setSecurityApprovalService(securityApprovalService);
            executor.setFeedbackManager(current.feedbackManager);
            executor.setExecutionContext(new AgentExecutionContext(base.provider(), base.providerName(),
                    base.actualModel(), base.maxIterations(), base.maxTokens(), base.modelContextWindow(),
                    base.thinkingEnabled(), base.temperature(), base.maxParallelToolCalls(),
                    base.tokenUsageStore(), base.hookDispatcher(), base.revision(),
                    new com.zl.ai.gladosclaw.runtime.CancellationToken(), base.toolInvocationPolicy(),
                    base.executionId(), base.parentExecutionId()));
            return new ProviderExecution(current, executor);
        } catch (RuntimeException e) {
            current.releaseExecution();
            throw e;
        }
    }

    boolean isConfigured() {
        return providerConfigured;
    }

    ProviderComponents getComponents() {
        return components;
    }

    void shutdown() {
        ProviderComponents current = components;
        if (current != null && current.markClosed()) closeComponentsNow(current);
    }

    private void retireComponents(ProviderComponents value) {
        if (value != null) value.retire(() -> closeComponentsGracefully(value));
    }

    private void closeComponentsGracefully(ProviderComponents value) {
        if (value == null) return;
        if (value.summarizer != null) {
            value.summarizer.shutdownGracefully(() -> closeResources(value));
        } else {
            closeResources(value);
        }
    }

    private void closeComponentsNow(ProviderComponents value) {
        if (value == null) return;
        if (value.summarizer != null) value.summarizer.shutdown();
        closeResources(value);
    }

    private void closeResources(ProviderComponents value) {
        if (value.recorder != null) {
            try {
                value.recorder.close();
            } catch (Exception e) {
                logger.warn("Failed to close ToolCallRecorder", Map.of("error", e.getMessage()));
            }
        }
        if (value.failureDetector != null) {
            value.failureDetector.close();
        }
        if (value.provider instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                logger.warn("Failed to close LLM provider", Map.of("error", e.getMessage()));
            }
        }
    }

    public SessionSummarizer getSummarizer() {
        ProviderComponents c = components;
        return c != null ? c.summarizer : null;
    }
}
