package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.collaboration.AgentOrchestrator;
import com.zl.ai.gladosclaw.config.AgentConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.config.ReasoningLevels;
import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import com.zl.ai.gladosclaw.evolution.EvolutionConfig;
import com.zl.ai.gladosclaw.evolution.EvolutionRunState;
import com.zl.ai.gladosclaw.evolution.FeedbackManager;
import com.zl.ai.gladosclaw.evolution.PromptOptimizer;
import com.zl.ai.gladosclaw.evolution.SoulEvolver;
import com.zl.ai.gladosclaw.evolution.UserProfileManager;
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
import com.zl.ai.gladosclaw.runtime.ExecutionStageBudget;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Provider 管理器，负责 LLM Provider 的初始化、热重载和组件构建。
 *
 * <p>将 Provider 相关的职责从 {@link AgentRuntime} 中抽取出来，
 * 使 AgentRuntime 专注于消息路由和生命周期管理。</p>
 */
class ProviderManager implements com.zl.ai.gladosclaw.tools.VisionModelRouter {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent");

    private ExecutionStageBudget.Limits currentStageBudgetLimits() {
        var harness = config.getAgent().getHarness();
        if (harness == null) return ExecutionStageBudget.Limits.unlimited(0);
        return new ExecutionStageBudget.Limits(harness.getModelMaxRequests(), harness.getModelTokenBudget(),
                harness.getToolMaxCalls(), harness.getToolExecutionBudgetMs(), harness.getRetryMax(),
                harness.getModelRequestTimeoutMs(), harness.getApprovalTimeoutMs(),
                harness.getApprovalTotalBudgetMs());
    }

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
    private final Map<String, LLMProvider> subagentProviders = new ConcurrentHashMap<>();

    /**
     * 识图 Provider 缓存（VRT-05）：按 provider 名缓存，避免每次识图回退都新建连接。
     * 与 {@link #subagentProviders} 同一失效点——识图模型是独立路由，但它的
     * Provider 生命周期跟随同一份 providers 配置，热重载必须一起失效，
     * 否则会复用已关闭的旧实例（LLM provider is closed）。
     */
    private final Map<String, LLMProvider> visionProviders = new ConcurrentHashMap<>();

    /**
     * 主对话按轮次切换模型时复用的 provider 实例缓存。
     *
     * <p>与 {@link #subagentProviders} 同样按 provider 名缓存，避免每次切模型都新建连接；
     * provider 凭据热更新时一并清空。</p>
     */
    private final Map<String, LLMProvider> turnProviders = new ConcurrentHashMap<>();

    /** Hook 调度器，由 {@link AgentRuntime} 注入，供新构造的 ReActExecutor 使用。 */
    private volatile HookDispatcher hookDispatcher = HookDispatcher.noop();
    private volatile SecurityApprovalService securityApprovalService;
    @lombok.Setter
    @lombok.Getter
    private com.zl.ai.gladosclaw.capability.CapabilityPackService capabilityPackService;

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
            // A provider credential/endpoint reload must affect future explicit
            // subagent model resolutions while existing child contexts keep their snapshot.
            subagentProviders.clear();
            turnProviders.clear();
            visionProviders.clear();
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
        if (modelName == null || modelName.isBlank()) {
            // 全新安装/用户清空默认模型：没有模型可解析，保持配置模式而不是报错。
            logger.warn("reloadModel skipped: main model is not configured");
            return false;
        }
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
                config.getAgent().getReadTimeoutSeconds(), providerConfig.resolveStreamRecovery(), modelDef));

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
        ContextWindowInfo confirmed = providerConfirmedWindow(modelName);
        if (confirmed != null) return confirmed;

        ModelsConfig.ModelDefinition definition = config.getModels().getDefinitions().get(modelName);
        ContextWindowInfo configured = configuredWindow(definition);
        if (configured != null) return configured;

        // 文案区分两种情形：模型压根没定义，还是定义了但没配（或配了非法）max_context_size。
        // 此前两种情况都说 "Model not found"，后者会误导排查方向。
        if (definition == null) {
            logger.warn("Model not found in ModelsConfig, using default context window",
                    Map.of("model", modelName, "default", AgentConstants.DEFAULT_CONTEXT_WINDOW));
        } else {
            logger.warn("Model has no usable max_context_size, using default context window",
                    Map.of("model", modelName,
                            "max_context_size", String.valueOf(definition.getMaxContextSize()),
                            "default", AgentConstants.DEFAULT_CONTEXT_WINDOW));
        }
        return new ContextWindowInfo(AgentConstants.DEFAULT_CONTEXT_WINDOW, ContextWindowInfo.Source.FALLBACK);
    }

    /**
     * 按执行上下文快照解析上下文窗口。
     *
     * <p>快照只携带「上游模型 id + 提供商」，不带定义名；而 {@code models.definitions} 是以
     * <b>定义名</b>为键的（用户可以定义 {@code cctq-gpt-6-luna} 指向上游 {@code gpt-6-luna}）。
     * 此前这里直接把上游 id 当键去查，必然 miss，于是每次生成都打一条误导性的
     * "Model not found" 并把来源标成 fallback——而窗口数值本身是对的。</p>
     *
     * <p>这里按 <b>(上游 id, 提供商)</b> 反查定义：该组合在配置内唯一。不能只按上游 id 兜底，
     * 因为同一个上游 id 可被多个定义复用（仅 provider 不同），那样会取到不确定的那个定义。</p>
     */
    private ContextWindowInfo resolveContextWindowInfoFor(AgentExecutionContext ctx) {
        if (ctx == null) {
            return new ContextWindowInfo(AgentConstants.DEFAULT_CONTEXT_WINDOW,
                    ContextWindowInfo.Source.FALLBACK);
        }
        if (ctx.definitionName() != null && !ctx.definitionName().isBlank()) {
            ModelsConfig.ModelDefinition snapshot = config.getModels().getDefinitions().get(ctx.definitionName());
            if (snapshot != null
                    && java.util.Objects.equals(snapshot.getModel(), ctx.actualModel())
                    && java.util.Objects.equals(snapshot.getProvider(), ctx.providerName())) {
                ContextWindowInfo configured = configuredWindow(snapshot);
                if (configured != null) return configured;
            }
        }
        return resolveContextWindowInfoFor(ctx.actualModel(), ctx.providerName());
    }

    /** 按 (上游模型 id, 提供商) 解析；包级可见，便于直接测试这条反查逻辑。 */
    ContextWindowInfo resolveContextWindowInfoFor(String actualModel, String providerName) {
        // 提供商自报的窗口是按请求模型名（即上游 id）记录的，这里保持一致
        ContextWindowInfo confirmed = providerConfirmedWindow(actualModel);
        if (confirmed != null) return confirmed;

        ModelsConfig.ModelDefinition definition =
                findDefinitionByModelAndProvider(actualModel, providerName);
        ContextWindowInfo configured = configuredWindow(definition);
        if (configured != null) return configured;

        logger.warn("No model definition matches the execution snapshot, using default context window",
                Map.of("model", String.valueOf(actualModel),
                        "provider", String.valueOf(providerName),
                        "default", AgentConstants.DEFAULT_CONTEXT_WINDOW));
        return new ContextWindowInfo(AgentConstants.DEFAULT_CONTEXT_WINDOW,
                ContextWindowInfo.Source.FALLBACK);
    }

    /** 提供商自报（如响应头）的窗口；没有时返回 null。 */
    private ContextWindowInfo providerConfirmedWindow(String modelName) {
        LLMProvider currentProvider = provider;
        if (currentProvider instanceof ContextWindowAware aware) {
            java.util.OptionalInt confirmed = aware.getKnownContextWindow(modelName);
            if (confirmed.isPresent() && confirmed.getAsInt() > 0) {
                return new ContextWindowInfo(confirmed.getAsInt(),
                        ContextWindowInfo.Source.PROVIDER_CONFIRMED);
            }
        }
        return null;
    }

    /**
     * 定义里配置的窗口；定义缺失或 {@code max_context_size} 不可用时返回 null。
     *
     * <p>要求 {@code > 0}：{@link ContextWindowInfo} 会把非正值悄悄夹到默认值，
     * 若这里放行 0，就会得到"数值是默认值、来源却标成 configured"的失真标注。</p>
     */
    private ContextWindowInfo configuredWindow(ModelsConfig.ModelDefinition definition) {
        if (definition == null) return null;
        Integer configured = definition.getMaxContextSize();
        if (configured == null || configured <= 0) return null;
        return new ContextWindowInfo(configured, ContextWindowInfo.Source.CONFIGURED);
    }

    /** 按 (上游模型 id, 提供商) 反查定义；两者共同定位，组合在配置内唯一。 */
    private ModelsConfig.ModelDefinition findDefinitionByModelAndProvider(String actualModel,
                                                                        String providerName) {
        if (actualModel == null || actualModel.isBlank()
                || providerName == null || providerName.isBlank()) {
            return null;
        }
        for (ModelsConfig.ModelDefinition definition : config.getModels().getDefinitions().values()) {
            if (actualModel.equals(definition.getModel())
                    && providerName.equals(definition.getProvider())) {
                return definition;
            }
        }
        return null;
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

    /** Resolves request-scoped context budgeting from the selected model definition. */
    int resolveContextWindowFor(ModelSelection selection) {
        if (selection == null || selection.model() == null || selection.model().isBlank()) {
            return captureExecutionContext().modelContextWindow();
        }
        ModelsConfig.ModelDefinition definition = config.getModels().getDefinitions().get(selection.model());
        return definition != null && definition.getMaxContextSize() != null && definition.getMaxContextSize() > 0
                ? definition.getMaxContextSize() : AgentConstants.DEFAULT_CONTEXT_WINDOW;
    }

    /** Resolves request-scoped output reservation from the selected model definition. */
    int resolveMaxOutputTokensFor(ModelSelection selection) {
        AgentExecutionContext current = captureExecutionContext();
        if (selection == null || selection.model() == null || selection.model().isBlank()) {
            return current.maxTokens();
        }
        ModelsConfig.ModelDefinition definition = config.getModels().getDefinitions().get(selection.model());
        return definition == null ? current.maxTokens() : definition.effectiveMaxOutputTokens(current.maxTokens());
    }

    /** Resolves the configured subagent model once, preserving the child authority snapshot. */
    AgentExecutionContext resolveSubagentExecutionContext(AgentExecutionContext child) {
        String requested = config.getAgent().getSubagentModel() == null
                ? "" : config.getAgent().getSubagentModel().trim();
        String targetName = requested.isBlank() ? config.getAgent().getModel() : requested;
        ModelsConfig.ModelDefinition definition = config.getModels().getDefinitions().get(targetName);
        // VRT-02：快照必须带登记名——按登记名命中时键就是 targetName；
        // 按实际模型 ID 反查命中时登记名是 definitions 的 key，不能丢
        String definitionName = definition != null ? targetName : "";
        if (definition == null && targetName != null) {
            var matched = config.getModels().getDefinitions().entrySet().stream()
                    .filter(entry -> targetName.equals(entry.getValue().getModel()))
                    .findFirst().orElse(null);
            if (matched != null) {
                definition = matched.getValue();
                definitionName = matched.getKey();
            }
        }
        if (definition == null) definitionName = "";
        if (requested.isBlank() && definition == null) return applySubagentPackReasoning(child);
        if (definition == null || definition.getProvider() == null || definition.getProvider().isBlank()
                || definition.getModel() == null || definition.getModel().isBlank()) {
            throw new IllegalStateException("子代理模型未配置或无效：" + requested);
        }
        // 模型分流门禁（需求 FR-02）：子代理同样不能使用仅生图模型
        if (!definition.isChatCapable()) {
            throw new IllegalStateException("子代理模型 '" + targetName
                    + "' 是仅生图模型（type=image），不能用于对话；请选择 text/multimodal 模型");
        }
        String providerName = definition.getProvider();
        ModelsConfig.ModelDefinition selectedDefinition = definition;
        LLMProvider selected = providerName.equals(child.providerName())
                && (!(child.provider() instanceof HTTPProvider) || definition.getModel().equals(child.actualModel()))
                && routeMatches(child.provider(), definition)
                ? child.provider()
                : subagentProviders.computeIfAbsent(routeKey(targetName, definition),
                        ignored -> createConfiguredProvider(providerName, selectedDefinition));
        int contextWindow = definition.getMaxContextSize() != null && definition.getMaxContextSize() > 0
                ? definition.getMaxContextSize() : AgentConstants.DEFAULT_CONTEXT_WINDOW;
        int maxTokens = definition.effectiveMaxOutputTokens(child.maxTokens());
        boolean thinking = config.getAgent().isSubagentThinkingEnabledEffective()
                && !definition.getThinkingLevels().isEmpty();
        String reasoningLevel = definition.resolveThinkingLevel(
                config.getAgent().getEffectiveSubagentThinkingLevel());
        if (selected == child.provider()
                && providerName.equals(child.providerName())
                && definition.getModel().equals(child.actualModel())
                && maxTokens == child.maxTokens()
                && thinking == child.thinkingEnabled()
                && definition.getThinkingProtocol() == child.reasoningProtocol()
                && reasoningLevel.equals(child.reasoningLevel())) {
            return applySubagentPackReasoning(child);
        }
        AgentExecutionContext resolved = new AgentExecutionContext(selected, providerName, definition.getModel(), child.maxIterations(),
                maxTokens, contextWindow, thinking, child.temperature(), child.maxParallelToolCalls(),
                child.tokenUsageStore(), child.hookDispatcher(), child.revision(), child.cancellationToken(),
                child.toolInvocationPolicy(), child.executionId(), child.parentExecutionId(), child.rootExecutionId(),
                child.actorId(), child.tenantId(), child.projectId(), child.sessionId(),
                definition.getThinkingProtocol(), reasoningLevel,
                definition.getThinkingLevels(), definition.resolveThinkingDisableValue(), child.teamId(),
                definitionName, definition.isSupportsVision(), child.sessionWorkspace());
        return applySubagentPackReasoning(resolved);
    }

    private AgentExecutionContext applySubagentPackReasoning(AgentExecutionContext child) {
        if (capabilityPackService == null) return child;
        var suggestion = com.zl.ai.gladosclaw.capability.ThinkingPreferenceResolver.forModel(
                com.zl.ai.gladosclaw.capability.ThinkingPreferenceResolver.highest(
                        com.zl.ai.gladosclaw.capability.CapabilityPackScope.current().loadedPacks()),
                child.reasoningProtocol(), child.reasoningLevels());
        if (suggestion == null) return child;
        return new AgentExecutionContext(child.provider(), child.providerName(), child.actualModel(), child.maxIterations(),
                child.maxTokens(), child.modelContextWindow(), suggestion.enabled(), child.temperature(),
                child.maxParallelToolCalls(), child.tokenUsageStore(), child.hookDispatcher(), child.revision(),
                child.cancellationToken(), child.toolInvocationPolicy(), child.executionId(), child.parentExecutionId(),
                child.rootExecutionId(), child.actorId(), child.tenantId(), child.projectId(), child.sessionId(),
                child.reasoningProtocol(), suggestion.level(), child.reasoningLevels(), child.reasoningDisableValue(),
                child.teamId(), child.definitionName(), child.supportsVision(), child.sessionWorkspace());
    }

    // ==================== 识图模型独立路由（VRT-04/05/06） ====================

    /**
     * 按识图模型登记名解析它的<b>独立</b>路由：登记名 → ModelDefinition → 该模型自己的
     * Provider + 实际模型 ID。绝不返回主对话/本轮 modelSelection 的 Provider——
     * 「GPT 端点 + DeepSeek 识图模型名」的 503 就是串路由的直接后果。
     *
     * <p>与 {@link #applyModelSelection} 同口径：只按登记名匹配，不按实际模型 ID
     * 模糊回退。失败抛 {@link IllegalStateException}，消息为服务端生成的人话说明
     * （不含凭据），由调用方原样转给用户。</p>
     */
    @Override
    public com.zl.ai.gladosclaw.tools.VisionModelRouter.VisionRoute resolve(String visionModelName) {
        String name = visionModelName == null ? "" : visionModelName.trim();
        if (name.isEmpty()) {
            throw new IllegalStateException("未配置识图模型（agent.visionModel）");
        }
        ModelsConfig.ModelDefinition definition = config.getModels().getDefinitions().get(name);
        if (definition == null) {
            throw new IllegalStateException("识图模型 " + name + " 未在模型管理登记，请检查「设置 → 识图模型」");
        }
        if (definition.getModel() == null || definition.getModel().isBlank()
                || definition.getProvider() == null || definition.getProvider().isBlank()) {
            throw new IllegalStateException("识图模型 " + name + " 的模型定义不完整（缺少模型 ID 或提供商）");
        }
        // 仅生图模型没有对话能力，不能当识图模型用（与模型分流门禁 FR-02 同口径）
        if (!definition.isChatCapable()) {
            throw new IllegalStateException("识图模型 " + name + " 是仅生图模型（type=image），不能用于识图转述");
        }
        String providerName = definition.getProvider();
        ProvidersConfig.ProviderConfig providerConfig = config.getProviders().getByName(providerName);
        if (providerConfig == null || !providerConfig.isValid()) {
            throw new IllegalStateException("识图模型的提供商未配置或未授权：" + providerName);
        }
        if (!definition.isSupportsVision()) {
            // 配置错误不阻断（转述由上游能力决定），但必须让问题在日志里可见
            logger.warn("Vision model is not marked supports_vision", Map.of(
                    "vision_model", name, "provider", providerName));
        }
        LLMProvider provider = visionProviders.computeIfAbsent(routeKey(name, definition),
                ignored -> new HTTPProvider(providerConfig.getApiKey(),
                        providerConfig.getApiBaseOrDefault(ProvidersConfig.getDefaultApiBase(providerName)),
                        providerName, config.getAgent().getReadTimeoutSeconds(),
                        providerConfig.resolveStreamRecovery(), definition));
        return new com.zl.ai.gladosclaw.tools.VisionModelRouter.VisionRoute(
                provider, name, definition.getModel());
    }

    private static boolean routeMatches(LLMProvider provider, ModelsConfig.ModelDefinition definition) {
        return !(provider instanceof HTTPProvider http) || http.matchesRoute(definition);
    }

    private static String routeKey(String name, ModelsConfig.ModelDefinition definition) {
        return name + "|" + definition.getProvider() + "|" + definition.getModel()
                + "|" + definition.getChatProtocol() + "|" + definition.isSupportsThinking() + "|" + definition.isResponsesStateful()
                + "|" + definition.getUnsupportedParams();
    }

    private LLMProvider createConfiguredProvider(String providerName, ModelsConfig.ModelDefinition definition) {
        return createConfiguredProvider(providerName, definition, config.getAgent().getReadTimeoutSeconds());
    }

    private LLMProvider createConfiguredProvider(String providerName, ModelsConfig.ModelDefinition definition,
                                                 int readTimeoutSeconds) {
        var providerConfig = config.getProviders().getByName(providerName);
        if (providerConfig == null || !providerConfig.isValid()) {
            throw new IllegalStateException("子代理模型的提供商未配置：" + providerName);
        }
        return new HTTPProvider(providerConfig.getApiKey(),
                providerConfig.getApiBaseOrDefault(ProvidersConfig.getDefaultApiBase(providerName)),
                providerName, readTimeoutSeconds,
                providerConfig.resolveStreamRecovery(), definition);
    }

    /**
     * 解析本轮的模型覆盖，返回一个只改模型绑定的执行上下文。
     *
     * <p>与 {@link #resolveSubagentExecutionContext} 使用同一套解析规则：按模型定义反查
     * provider、按需创建并缓存 provider、按新模型重算上下文窗口与思考协议/档位。
     * 与子代理的区别是：这里只作用于当前顶层轮次，不读取也不写入任何全局配置。</p>
     *
     * @param base      当前配置代捕获的上下文；为空选择时原样返回
     * @param selection 请求体声明的模型名（须已在 ModelsConfig 登记）
     * @return 绑定了所选模型的执行上下文；选择为空时返回 {@code base}
     * @throws IllegalArgumentException 模型未登记
     * @throws IllegalStateException    模型定义不完整，或其提供商未配置/未授权
     */
    AgentExecutionContext applyModelSelection(AgentExecutionContext base, ModelSelection selection) {
        return applyModelSelection(base, selection, null);
    }

    AgentExecutionContext applyModelSelection(AgentExecutionContext base, ModelSelection selection,
                                               Integer readTimeoutSeconds) {
        if (selection == null || selection.model() == null || selection.model().isBlank()) {
            return base;
        }
        String requested = selection.model();
        ModelsConfig.ModelDefinition definition = config.getModels().getDefinitions().get(requested);
        if (definition == null) {
            // 只按登记名匹配：不按实际模型名模糊回退，避免用户误选到别的路由。
            throw new IllegalArgumentException("模型未登记：" + requested);
        }
        // 模型分流门禁（需求 FR-02）：仅生图模型不得走对话链路
        if (!definition.isChatCapable()) {
            throw new IllegalArgumentException("模型 '" + requested
                    + "' 是仅生图模型（type=image），不能用于对话；请在图片生成入口使用，或选择对话模型");
        }
        if (definition.getProvider() == null || definition.getProvider().isBlank()
                || definition.getModel() == null || definition.getModel().isBlank()) {
            throw new IllegalStateException("模型定义不完整：" + requested);
        }
        String providerName = definition.getProvider();
        ProvidersConfig.ProviderConfig providerConfig = config.getProviders().getByName(providerName);
        if (providerConfig == null || !providerConfig.isValid()) {
            throw new IllegalStateException("所选模型的提供商未配置或未授权：" + providerName);
        }
        // 与当前代相同 provider 时复用已捕获实例，避免每次切换都新建连接。
        boolean useBaseProvider = readTimeoutSeconds == null
                || readTimeoutSeconds == config.getAgent().getReadTimeoutSeconds();
        LLMProvider selected = useBaseProvider && providerName.equals(base.providerName())
                && (!(base.provider() instanceof HTTPProvider) || definition.getModel().equals(base.actualModel()))
                && routeMatches(base.provider(), definition)
                ? base.provider()
                : turnProviders.computeIfAbsent(routeKey(requested, definition)
                                + "|timeout=" + (readTimeoutSeconds == null ? "default" : readTimeoutSeconds),
                        ignored -> createConfiguredProvider(providerName, definition,
                                readTimeoutSeconds == null ? config.getAgent().getReadTimeoutSeconds() : readTimeoutSeconds));

        int contextWindow = definition.getMaxContextSize() != null && definition.getMaxContextSize() > 0
                ? definition.getMaxContextSize() : AgentConstants.DEFAULT_CONTEXT_WINDOW;
        int maxTokens = definition.effectiveMaxOutputTokens(base.maxTokens());
        // 思考能力属于模型路由：换模型必须重算，不能沿用上一个模型的协议与档位。
        boolean thinking = definition.isSupportsThinking()
                && !definition.getThinkingLevels().isEmpty()
                && config.getAgent().isThinkingEnabled();
        String reasoningLevel = definition.resolveThinkingLevel(config.getAgent().getThinkingLevel());

        if (selected == base.provider()
                && requested.equals(base.definitionName())
                && providerName.equals(base.providerName())
                && definition.getModel().equals(base.actualModel())
                && contextWindow == base.modelContextWindow()
                && maxTokens == base.maxTokens()
                && thinking == base.thinkingEnabled()
                && definition.getThinkingProtocol() == base.reasoningProtocol()
                && reasoningLevel.equals(base.reasoningLevel())) {
            return base;
        }
        return new AgentExecutionContext(selected, providerName, definition.getModel(), base.maxIterations(),
                maxTokens, contextWindow, thinking, base.temperature(), base.maxParallelToolCalls(),
                base.tokenUsageStore(), base.hookDispatcher(), base.revision(), base.cancellationToken(),
                base.toolInvocationPolicy(), base.executionId(), base.parentExecutionId(), base.rootExecutionId(),
                base.actorId(), base.tenantId(), base.projectId(), base.sessionId(),
                definition.getThinkingProtocol(), reasoningLevel,
                definition.getThinkingLevels(), definition.resolveThinkingDisableValue(), base.teamId(),
                // VRT-02：登记名与视觉能力快照来自同一条模型定义，与 actualModel 绑定不可拆
                requested, definition.isSupportsVision(), base.sessionWorkspace());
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
        int maxTokens = modelDef == null
                ? config.getAgent().getMaxTokens()
                : modelDef.effectiveMaxOutputTokens(config.getAgent().getMaxTokens());
        String providerName = resolveProviderName(modelName);
        ContextWindowInfo contextWindowInfo = resolveContextWindowInfoFor(actualModelName, providerName);
        int contextWindow = contextWindowInfo.tokens();

        // 同步上下文窗口到 ContextBuilder，用于计算记忆 token 预算
        contextBuilder.setContextWindow(contextWindow);
        contextBuilder.setMaxOutputTokens(maxTokens);

        MemoryStore memoryStore = contextBuilder.getMemoryStore();
        String dreamingTimezone = config.getDreaming() == null ? "" : config.getDreaming().getTimezone();
        MemoryEvolver memoryEvolver = new MemoryEvolver(memoryStore, newProvider, actualModelName, dreamingTimezone,
                config.getDreaming().getPhases().getDeep(), config.getDreaming(), sessions);

        TokenUsageStore tokenUsageStore = new TokenUsageStore(workspace);
        ReActExecutor reActExecutor = new ReActExecutor(newProvider, tools, sessions, actualModelName, providerName, maxIterations, maxTokens);
        // 通用能力门按动作解析资源时需要工作空间：主链路没有 SubagentManager 那样的
        // 工作空间绑定，这里显式注入，否则审批卡上的规范化路径会退化成空。
        reActExecutor.setExecutionWorkspace(workspace);
        reActExecutor.setDefaultWorkspace(workspace);
        reActExecutor.setMaxParallelToolCalls(config.getAgent().getMaxParallelToolCalls());
        reActExecutor.setRequestIntervalMillis(config.getAgent().getLlmRequestIntervalMillis());
        reActExecutor.setModelContextWindow(contextWindow);  // 设置模型的上下文窗口，用于上下文截断和记忆预算计算
        reActExecutor.setContextWindowSource(contextWindowInfo.source().wireValue());
        // 设置思考过程开关：需同时满足「用户启用」和「模型支持」
        boolean modelSupportsThinking = modelDef != null && !modelDef.getThinkingLevels().isEmpty();
        reActExecutor.setThinkingEnabled(config.getAgent().isThinkingEnabled() && modelSupportsThinking);
        reActExecutor.setReasoningProtocol(modelDef == null
                ? ReasoningProtocol.NONE : modelDef.getThinkingProtocol());
        reActExecutor.setReasoningLevel(modelDef == null
                ? ReasoningLevels.DEFAULT : modelDef.resolveThinkingLevel(config.getAgent().getThinkingLevel()));
        reActExecutor.setReasoningLevels(modelDef == null ? List.of() : modelDef.getThinkingLevels());
        reActExecutor.setReasoningDisableValue(modelDef == null ? null : modelDef.resolveThinkingDisableValue());
        // 设置采样温度（来自 AgentConfig，配置保存后随 reloadModel 热更新）
        reActExecutor.setTemperature(config.getAgent().getTemperature());
        reActExecutor.setTokenUsageStore(tokenUsageStore);
        reActExecutor.setHookDispatcher(hookDispatcher);
        reActExecutor.setSecurityApprovalService(securityApprovalService);

        SessionSummarizer summarizer = new SessionSummarizer(
                sessions, newProvider, actualModelName, contextWindow, memoryStore, memoryEvolver,
                config.getAgent().getCompressRetainCount(), config.getAgent().getCompressIntensity(),
                config.getAgent().getCompressTokenPercentage());
        summarizer.configureMode(config.getAgent().isSyncCompression());
        summarizer.configureTimeoutSeconds(config.getAgent().getCompressionTimeoutSeconds());
        // MidTurn 开关动态读取 config：配置页保存后无需重建组件即可生效；
        // async 回退模式或关闭自动压缩时一并关闭，保持与 PreTurn 一致。
        MidTurnCompactor midTurnCompactor = new MidTurnCompactor(
                summarizer, contextWindow, maxTokens,
                AgentConfig.DEFAULT_MID_TURN_TRIGGER_PERCENTAGE,
                () -> config.getAgent().isCompressionEnabled()
                        && config.getAgent().isSyncCompression()
                        && config.getAgent().isCompressionMidTurnEnabled());
        reActExecutor.setMidTurnCompactor(midTurnCompactor);

        ProviderComponents previousComponents = this.components;
        this.components = buildOptionalComponents(
                newProvider, actualModelName, maxIterations, maxTokens, reActExecutor, summarizer,
                midTurnCompactor, memoryEvolver, tokenUsageStore);
        retireComponents(previousComponents);

        var securityConfig = config.getAgent().getSecurity();
        // v3：网络行为不再由独立网络开关决定，统一按模式与操作分类判定（§3.2）。
        boolean networkAllowed = true;
        var invocationPolicy = new ToolInvocationPolicy(java.util.Set.of(), java.util.Set.of(),
                networkAllowed, true,
                new SandboxInvocationPolicy(securityConfig.getEffectiveSandboxMode(),
                        java.nio.file.Path.of(workspace), networkAllowed, "agent", false),
                securityConfig.getApprovalMode(),
                securityConfig.getFileAccess(),
                securityApprovalService == null ? "" : securityApprovalService.getPolicyVersion());
        AgentExecutionContext context = new AgentExecutionContext(newProvider, providerName, actualModelName,
                maxIterations, maxTokens, contextWindow,
                config.getAgent().isThinkingEnabled() && modelSupportsThinking,
                config.getAgent().getTemperature(), config.getAgent().getMaxParallelToolCalls(),
                tokenUsageStore, hookDispatcher, contextRevision.incrementAndGet(),
                new com.zl.ai.gladosclaw.runtime.CancellationToken(), invocationPolicy, "", "", "",
                "local:default", "instance:default", projectIdentity(workspace), "",
                modelDef == null ? ReasoningProtocol.NONE : modelDef.getThinkingProtocol(),
                modelDef == null ? ReasoningLevels.DEFAULT
                        : modelDef.resolveThinkingLevel(config.getAgent().getThinkingLevel()),
                modelDef == null ? List.of() : modelDef.getThinkingLevels(),
                modelDef == null ? null : modelDef.resolveThinkingDisableValue(), "",
                // VRT-02：modelName 即登记名（definitions 的查找键），与 actualModelName 同源
                modelName, modelDef != null && modelDef.isSupportsVision(), "");
        reActExecutor.setExecutionContext(context);
        reActExecutor.setModelSnapshot(context.definitionName(), context.supportsVision());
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
            MidTurnCompactor midTurnCompactor, MemoryEvolver memoryEvolver,
            TokenUsageStore tokenUsageStore) {

        FeedbackManager feedbackManager = null;
        PromptOptimizer promptOptimizer = null;
        SoulEvolver soulEvolver = null;
        UserProfileManager userProfileManager = null;
        AgentOrchestrator orchestrator = null;

        // 进化组件（反馈收集 + Prompt 优化 + 灵魂进化 + 用户画像）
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
            // DR-01：灵魂/画像随 Provider 代创建，热重载后自动取得新 Provider；
            // 冷却从持久化状态恢复，换代不重置运行历史。
            com.zl.ai.gladosclaw.evolution.EvolutionRunState evoState =
                    com.zl.ai.gladosclaw.evolution.EvolutionRunState.load(workspace);
            soulEvolver = new SoulEvolver(workspace, newProvider, model, evoState.lastSoulRunAtMs());
            userProfileManager = new UserProfileManager(workspace, newProvider, model,
                    evoState.lastProfileRunAtMs());
            logger.info("Soul evolver and user profile manager initialized");
        } else {
            logger.debug("Evolution features disabled");
        }

        // 协同组件（多 Agent 编排）
        if (config.getAgent().isCollaborationEnabled()) {
            orchestrator = new AgentOrchestrator(newProvider, tools, workspace, model, maxIterations, maxTokens,
                    config.getModels());

            // 注入会话管理器，使协同结论可回流到主会话历史
            orchestrator.setCallerSessionManager(sessions);
            // 注入安全审批服务，使协同子代理的越界/敏感工具调用能弹出用户审批窗口
            orchestrator.setSecurityApprovalService(securityApprovalService);
            orchestrator.setStageBudget(new ExecutionStageBudget(currentStageBudgetLimits()));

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

        return new ProviderComponents(newProvider, model, reActExecutor, summarizer, midTurnCompactor, memoryEvolver,
                tokenUsageStore, feedbackManager, promptOptimizer, soulEvolver, userProfileManager,
                orchestrator, recorder, logStore, healthAggregator, failureDetector,
                patternMiner, reflectionEngine, repairApplier);
    }

    // ==================== Getter 方法 ====================

    LLMProvider getProvider() {
        return provider;
    }

    AgentExecutionContext captureExecutionContext() {
        AgentExecutionContext context = executionContext;
        if (context == null) throw new IllegalStateException(notConfiguredMessage());
        return context;
    }

    /**
     * 未配置可用模型时的用户可读提示。
     *
     * <p>全新安装不再预置 Provider/模型，首次对话就会走到这里，所以不能回
     * {@code LLM provider is not configured} 这种只对开发者有意义的英文。</p>
     */
    private static String notConfiguredMessage() {
        return "尚未配置可用的模型：请先在「设置 → 模型」中添加提供商与模型，并设为默认模型";
    }

    /** Acquires one immutable provider generation for a complete top-level turn. */
    ProviderExecution acquireExecution() {
        return acquireExecution(null, null);
    }

    /**
     * Acquires one immutable provider generation for a complete top-level turn.
     *
     * @param maintenanceTask DR-11：非空时该执行标记为系统维护任务，使用预定义能力范围；
     *                        rootExecutionId 由服务端生成并以 {@code maint-} 前缀绑定范围，
     *                        请求体/外部通道无法伪造。
     */
    ProviderExecution acquireExecution(String maintenanceTask) {
        return acquireExecution(maintenanceTask, null);
    }

    /** Acquires one provider generation with an optional request-scoped reasoning preference. */
    ProviderExecution acquireExecution(String maintenanceTask, ReasoningSelection reasoningSelection) {
        return acquireExecution(maintenanceTask, reasoningSelection, null);
    }

    /** Acquires one provider generation with request-scoped security preferences. */
    ProviderExecution acquireExecution(String maintenanceTask, ReasoningSelection reasoningSelection,
                                       SecuritySelection securitySelection) {
        return acquireExecution(maintenanceTask, reasoningSelection, securitySelection, null);
    }

    /**
     * Acquires one provider generation with request-scoped reasoning, security and model preferences.
     *
     * @param modelSelection 本轮对话模型覆盖；为空时沿用环境默认模型，不写回配置。
     */
    ProviderExecution acquireExecution(String maintenanceTask, ReasoningSelection reasoningSelection,
                                       SecuritySelection securitySelection,
                                       ModelSelection modelSelection) {
        return acquireExecution(maintenanceTask, reasoningSelection, securitySelection,
                modelSelection, workspace);
    }

    /**
     * Acquires one provider generation using the conversation workspace for this turn.
     * The global workspace remains the data root; this value only controls tool path
     * resolution and the execution working directory.
     */
    ProviderExecution acquireExecution(String maintenanceTask, ReasoningSelection reasoningSelection,
                                       SecuritySelection securitySelection,
                                       ModelSelection modelSelection,
                                       String conversationWorkspace) {
        return acquireExecution(maintenanceTask, reasoningSelection, securitySelection, modelSelection,
                conversationWorkspace, null);
    }

    ProviderExecution acquireExecution(String maintenanceTask, ReasoningSelection reasoningSelection,
                                       SecuritySelection securitySelection,
                                       ModelSelection modelSelection,
                                       String conversationWorkspace,
                                       Integer routeReadTimeoutSeconds) {
        AgentExecutionContext base;
        ProviderComponents current;
        com.zl.ai.gladosclaw.security.MaintenanceScope maintenanceScope = null;
        synchronized (providerLock) {
            base = captureExecutionContext();
            current = components;
            if (current == null) throw new IllegalStateException(notConfiguredMessage());
            current.retainExecution();
            if (maintenanceTask != null && !maintenanceTask.isBlank()) {
                maintenanceScope = securityApprovalService.getMaintenanceRegistry()
                        .scopeForTask(maintenanceTask);
            }
        }
        // 模型覆盖必须先于思考解析：思考协议/档位属于模型路由，换模型就要按新路由重算。
        EffectiveReasoning reasoning;
        String reasoningSource = "";
        ToolInvocationPolicy turnPolicy;
        try {
            base = applyModelSelection(base, modelSelection, routeReadTimeoutSeconds);
            reasoning = resolveReasoning(base, reasoningSelection);
            if (reasoningSelection == null && capabilityPackService != null) {
                var suggestion = com.zl.ai.gladosclaw.capability.ThinkingPreferenceResolver.forModel(
                        com.zl.ai.gladosclaw.capability.ThinkingPreferenceResolver.highest(
                                com.zl.ai.gladosclaw.capability.CapabilityPackScope.current().loadedPacks()),
                        base.reasoningProtocol(), base.reasoningLevels());
                if (suggestion != null) {
                    reasoning = new EffectiveReasoning(suggestion.enabled(), base.reasoningProtocol(), suggestion.level());
                    reasoningSource = suggestion.source();
                }
            }
            turnPolicy = applySecuritySelection(base.toolInvocationPolicy(), securitySelection);
        } catch (RuntimeException | Error e) {
            current.releaseExecution();
            throw e;
        }
        // DR-11：维护执行的 rootExecutionId 由服务端生成并即时绑定范围，异常路径确保注销。
        String rootExecutionId = (maintenanceScope != null ? "maint-" : "turn-") + UUID.randomUUID();
        boolean rootRegistered = false;
        if (maintenanceScope != null) {
            securityApprovalService.getMaintenanceRegistry().registerRoot(rootExecutionId, maintenanceScope);
            rootRegistered = true;
        }
        try {
            ReActExecutor executor = new ReActExecutor(base.provider(), tools, sessions,
                    base.actualModel(), base.providerName(), base.maxIterations(), base.maxTokens());
            CompactionContext turnCompaction = acquireCompactionContext(modelSelection);
            MidTurnCompactor turnMidTurnCompactor = current.midTurnCompactor;
            if (turnCompaction.summarizer() != current.summarizer && turnCompaction.summarizer() != null) {
                turnMidTurnCompactor = new MidTurnCompactor(
                        turnCompaction.summarizer(), base.modelContextWindow(), base.maxTokens(),
                        AgentConfig.DEFAULT_MID_TURN_TRIGGER_PERCENTAGE,
                        () -> config.getAgent().isCompressionEnabled()
                                && config.getAgent().isSyncCompression()
                                && config.getAgent().isCompressionMidTurnEnabled());
            }
            executor.setExecutionWorkspace(conversationWorkspace == null || conversationWorkspace.isBlank()
                    ? workspace : conversationWorkspace);
            executor.setDefaultWorkspace(workspace);
            // 每轮都会新建 ReActExecutor；必须把 Provider 代的 MidTurn 压缩策略注入到
            // 这个实际执行器，否则只配置 applyProvider 中的模板 executor 不会生效。
            executor.setMidTurnCompactor(turnMidTurnCompactor);
            executor.setMaxParallelToolCalls(base.maxParallelToolCalls());
            executor.setRequestIntervalMillis(config.getAgent().getLlmRequestIntervalMillis());
            executor.setModelContextWindow(base.modelContextWindow());
            // 上下文窗口来源同样按本代快照解析，避免在途请求读到热更新后的模型定义。
            // 按 (上游 id, 提供商) 反查定义：快照不带定义名，直接用上游 id 当键会必然 miss。
            executor.setContextWindowSource(resolveContextWindowInfoFor(base).source().wireValue());
            executor.setThinkingEnabled(reasoning.enabled());
            executor.setReasoningProtocol(reasoning.protocol());
            executor.setReasoningLevel(reasoning.level());
            executor.setReasoningPreferenceSource(reasoningSource);
            executor.setCapabilityPackService(capabilityPackService);
            executor.setReasoningLevels(base.reasoningLevels());
            executor.setReasoningDisableValue(base.reasoningDisableValue());
            executor.setTemperature(base.temperature());
            executor.setTokenUsageStore(base.tokenUsageStore());
            executor.setHookDispatcher(base.hookDispatcher());
            executor.setSecurityApprovalService(securityApprovalService);
            executor.setFeedbackManager(current.feedbackManager);
            executor.setExecutionId(rootExecutionId);
            com.zl.ai.gladosclaw.runtime.CancellationToken turnCancellation =
                    new com.zl.ai.gladosclaw.runtime.CancellationToken();
            AgentExecutionContext turnContext = new AgentExecutionContext(base.provider(), base.providerName(),
                    base.actualModel(), base.maxIterations(), base.maxTokens(), base.modelContextWindow(),
                    reasoning.enabled(), base.temperature(), base.maxParallelToolCalls(),
                    base.tokenUsageStore(), base.hookDispatcher(), base.revision(),
                    turnCancellation, turnPolicy, rootExecutionId, "", rootExecutionId,
                    base.actorId(), base.tenantId(), base.projectId(), rootExecutionId,
                    reasoning.protocol(), reasoning.level(),
                    base.reasoningLevels(), base.reasoningDisableValue(), base.teamId(),
                    base.definitionName(), base.supportsVision(), base.sessionWorkspace());
            executor.setExecutionContext(turnContext);
            executor.setModelSnapshot(turnContext.definitionName(), turnContext.supportsVision());
            if (rootRegistered) {
                return new ProviderExecution(current, executor, securityApprovalService, rootExecutionId,
                        turnCancellation, securityApprovalService.getMaintenanceRegistry(), turnCompaction);
            }
            return new ProviderExecution(current, executor, securityApprovalService, rootExecutionId,
                    turnCancellation, null, turnCompaction);
        } catch (RuntimeException e) {
            if (rootRegistered) {
                securityApprovalService.getMaintenanceRegistry().unregisterRoot(rootExecutionId);
            }
            current.releaseExecution();
            throw e;
        }
    }

    private static ToolInvocationPolicy applySecuritySelection(ToolInvocationPolicy base,
                                                                 SecuritySelection selection) {
        if (selection == null) return base;
        // 来源通道的专用策略必须原样带过去：请求体里的 securitySelection 不能顶掉
        // BOT 通道策略，最终由 MessageRouter 按通道策略重新收敛。
        return new ToolInvocationPolicy(base.allowedTools(), base.deniedTools(), base.networkAllowed(),
                base.processAllowed(), base.sandboxPolicy(),
                selection.approvalMode() == null ? base.approvalMode() : selection.approvalMode(),
                selection.fileAccess() == null ? base.fileAccess() : selection.fileAccess(),
                base.approvalPolicyVersion(), base.channelSecurity());
    }

    private EffectiveReasoning resolveReasoning(AgentExecutionContext base,
                                                ReasoningSelection selection) {
        if (selection == null) {
            return new EffectiveReasoning(base.thinkingEnabled(), base.reasoningProtocol(), base.reasoningLevel());
        }
        if (!selection.enabled()) {
            return new EffectiveReasoning(false, base.reasoningProtocol(), base.reasoningLevel());
        }

        // 档位校验只基于本次执行捕获的不可变快照：热切换模型不得让在途请求用上新模型的协议/档位。
        List<String> supportedLevels = base.reasoningLevels();
        if (base.reasoningProtocol() == ReasoningProtocol.NONE) {
            logger.warn("Request reasoning preference ignored: active model declares no thinking protocol",
                    Map.of("model", base.actualModel() == null ? "" : base.actualModel()));
            return new EffectiveReasoning(false, ReasoningProtocol.NONE, ReasoningLevels.DEFAULT);
        }
        // 协议已声明但没有档位集合（例如二值协议、或模型未配置档位）：仍按请求开启思考，
        // 只是把档位归一到空串。这里不能悄悄丢掉用户的开启意图——否则 UI 显示已开启、
        // 请求里却完全没有思考参数，属于"界面冒充实际效果"。
        if (supportedLevels.isEmpty()) {
            return new EffectiveReasoning(true, base.reasoningProtocol(), "");
        }
        return new EffectiveReasoning(true, base.reasoningProtocol(),
                ReasoningLevels.choose(supportedLevels, selection.level(), base.reasoningLevel()));
    }

    private record EffectiveReasoning(boolean enabled, ReasoningProtocol protocol, String level) {}

    boolean isConfigured() {
        return providerConfigured;
    }

    /**
     * 为进化/梦境后台任务获取当前 Provider 代的轻量租约（DR-01）。
     *
     * <p>与 {@link #acquireExecution()} 不同：不构造 ReActExecutor，只保留当前代
     * 组件快照，使任务执行期间该代 Provider 不会被热更新关闭。Provider 未配置时
     * 返回 {@code null}；若正处退役竞态（retain 时代已 retired）抛出
     * {@link IllegalStateException}，由调用方捕获并跳过本轮。</p>
     */
    EvolutionLease acquireEvolutionLease() {
        synchronized (providerLock) {
            ProviderComponents current = components;
            if (current == null) {
                return null;
            }
            current.retainExecution();
            return new EvolutionLease(current);
        }
    }

    ProviderComponents getComponents() {
        return components;
    }

    private static String projectIdentity(String root) {
        if (root == null || root.isBlank()) return "";
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(java.nio.file.Path.of(root).toAbsolutePath().normalize().toString()
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return "";
        }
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

    /**
     * Returns the compression service bound to the requested turn model.
     * The default route reuses the provider-generation service; an explicit
     * model override gets an isolated service so its context window and
     * summarization provider cannot inherit the global default model.
     */
    CompactionContext acquireCompactionContext(ModelSelection selection) {
        ProviderComponents current = components;
        if (current == null || current.summarizer == null) return new CompactionContext(null, null);
        if (selection == null || selection.model() == null || selection.model().isBlank()) {
            return new CompactionContext(current.summarizer, null);
        }
        AgentExecutionContext base = captureExecutionContext();
        AgentExecutionContext selected = applyModelSelection(base, selection);
        if (selected == base) return new CompactionContext(current.summarizer, null);
        SessionSummarizer route = new SessionSummarizer(
                sessions, selected.provider(), selected.actualModel(), selected.modelContextWindow(),
                contextBuilder.getMemoryStore(), null,
                config.getAgent().getCompressRetainCount(), config.getAgent().getCompressIntensity(),
                config.getAgent().getCompressTokenPercentage());
        route.configureMode(config.getAgent().isSyncCompression());
        route.configureTimeoutSeconds(config.getAgent().getCompressionTimeoutSeconds());
        return new CompactionContext(route, route::shutdown);
    }

    /** Per-turn compression service and its optional lifecycle owner. */
    static final class CompactionContext implements AutoCloseable {
        private final SessionSummarizer summarizer;
        private final AutoCloseable owned;

        private CompactionContext(SessionSummarizer summarizer, AutoCloseable owned) {
            this.summarizer = summarizer;
            this.owned = owned;
        }

        SessionSummarizer summarizer() {
            return summarizer;
        }

        @Override
        public void close() {
            if (owned != null) {
                try {
                    owned.close();
                } catch (Exception ignored) {
                    // 临时压缩线程池关闭失败不应影响主任务。
                }
            }
        }
    }
}
