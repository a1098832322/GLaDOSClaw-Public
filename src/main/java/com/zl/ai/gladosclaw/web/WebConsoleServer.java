package com.zl.ai.gladosclaw.web;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.cron.CronService;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.skills.MarketplaceConfigManager;
import com.zl.ai.gladosclaw.skills.SkillCategoriesManager;
import com.zl.ai.gladosclaw.skills.SkillsLoader;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import com.zl.ai.gladosclaw.update.UpdateService;
import com.zl.ai.gladosclaw.plugin.PluginManager;
import com.zl.ai.gladosclaw.web.handler.*;

import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.HTTPProvider;
import com.zl.ai.gladosclaw.config.ProvidersConfig;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/**
 * Web 控制台服务器，提供基于 HTTP 的 Web 管理界面。
 *
 * 职责：HTTP 服务生命周期管理 + API 路由注册。
 * 各业务逻辑已拆分至 handler/ 子包及 SecurityMiddleware / WebUtils 中。
 */
public class WebConsoleServer {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    private static final int MIN_HTTP_WORKERS = 8;
    private static final int MAX_HTTP_WORKERS = 32;
    private static final int QUEUED_REQUESTS_PER_WORKER = 32;
    private static final int SERVER_STOP_DELAY = 2;

    private final String host;
    private final int port;
    private final Config config;
    private final AgentRuntime agentRuntime;
    private final SessionManager sessionManager;
    private final CronService cronService;
    private final SkillsLoader skillsLoader;
    private final MarketplaceConfigManager marketplaceConfigManager;
    private final SkillCategoriesManager skillCategoriesManager;
    private final ChannelManager channelManager;
    private final UpdateService updateService;
    private volatile com.zl.ai.gladosclaw.heartbeat.HeartbeatService heartbeatService;
    private ConfigHandler configHandler;
    private HttpServer httpServer;
    private ExecutorService httpExecutor;
    private volatile com.zl.ai.gladosclaw.harness.HarnessService harnessService;
    private volatile com.zl.ai.gladosclaw.web.session.AuthSessionStore sessionStore;

    /** 注入心跳服务，使配置修改后能实时更新心跳间隔 */
    public void setHeartbeatService(com.zl.ai.gladosclaw.heartbeat.HeartbeatService heartbeatService) {
        this.heartbeatService = heartbeatService;
        if (configHandler != null) {
            configHandler.setHeartbeatService(heartbeatService);
        }
    }

    /** 注入进化调度器，使配置修改后能实时更新进化间隔与启停 */
    public void setEvolutionScheduler(com.zl.ai.gladosclaw.evolution.EvolutionScheduler evolutionScheduler) {
        if (configHandler != null) {
            configHandler.setEvolutionScheduler(evolutionScheduler);
        }
    }

    public WebConsoleServer(String host, int port, Config config, AgentRuntime agentRuntime,
                            SessionManager sessionManager,
                            CronService cronService, SkillsLoader skillsLoader,
                            ChannelManager channelManager, UpdateService updateService) {
        this.host = host;
        this.port = port;
        this.config = config;
        this.agentRuntime = agentRuntime;
        this.sessionManager = sessionManager;
        this.cronService = cronService;
        this.skillsLoader = skillsLoader;
        this.marketplaceConfigManager = new MarketplaceConfigManager(config.getWorkspacePath());
        this.skillCategoriesManager = new SkillCategoriesManager(config.getWorkspacePath());
        this.channelManager = channelManager;
        this.updateService = updateService;
        // 不再自动创建默认技能，等待用户从市场同步
    }

    /**
     * 启动 Web 服务器。
     */
    public void start() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress(host, port), 0);
        httpExecutor = createHttpExecutor();
        httpServer.setExecutor(httpExecutor);

        // P1-AUTH-01：会话存储（随机不透明 Token，服务端仅存哈希，支持过期/撤销）
        this.sessionStore = new com.zl.ai.gladosclaw.web.session.AuthSessionStore(
                        Math.max(1, config.getGateway().getSessionTimeoutMinutes()) * 60_000L,
                        Math.max(1, config.getGateway().getSessionIdleTimeoutMinutes()) * 60_000L);
        SecurityMiddleware security = new SecurityMiddleware(config, this.sessionStore);
        ProvidersHandler providersHandler = new ProvidersHandler(config, security, agentRuntime);

        registerApiEndpoints(security, providersHandler);
        registerStaticHandler();

        httpServer.start();
        logger.info("Web Console Server started", Map.of("host", host, "port", port));
    }

    /**
     * 停止 Web 服务器。
     */
    public void stop() {
        if (httpServer != null) {
            httpServer.stop(SERVER_STOP_DELAY);
            shutdownExecutor();
            logger.info("Web Console Server stopped");
        }
    }

    private void registerApiEndpoints(SecurityMiddleware security, ProvidersHandler providersHandler) {
        httpServer.createContext("/api/auth",          new AuthHandler(config, security, sessionStore)::handle);
        // The stream endpoint and status polling endpoint must share snapshots for a
        // refreshed page to receive the response that is still being generated.
        ChatHandler chatHandler = new ChatHandler(config, agentRuntime, security, channelManager);
        httpServer.createContext(WebUtils.API_CHAT_STREAM, chatHandler::handle);
        httpServer.createContext(WebUtils.API_CHAT,        chatHandler::handle);
        httpServer.createContext(WebUtils.API_CHAT_ABORT,  chatHandler::handle);
        httpServer.createContext(WebUtils.API_CHAT_STATUS, chatHandler::handle);
        httpServer.createContext("/api/security/approvals",
                new SecurityApprovalHandler(config, security, agentRuntime.getSecurityApprovalService())::handle);
        httpServer.createContext(WebUtils.API_CHANNELS,  new ChannelsHandler(config, security, channelManager)::handle);
        httpServer.createContext(WebUtils.API_SESSIONS,  new SessionsHandler(config, sessionManager, security,
                config.getWorkspacePath(), agentRuntime, channelManager)::handle);
        httpServer.createContext(WebUtils.API_CRON,      new CronHandler(config, cronService, security)::handle);
        httpServer.createContext(WebUtils.API_WORKSPACE, new WorkspaceHandler(config, security)::handle);
        httpServer.createContext(WebUtils.API_SKILLS,    new SkillsHandler(config, skillsLoader, security)::handle);
        httpServer.createContext(WebUtils.API_PROVIDERS, providersHandler::handle);
        httpServer.createContext(WebUtils.API_MODELS,    new ModelsHandler(config, security, providersHandler, agentRuntime)::handle);
        ConfigHandler configHandler = new ConfigHandler(config, security, providersHandler, agentRuntime,
                marketplaceConfigManager);
        this.configHandler = configHandler;
        httpServer.createContext(WebUtils.API_CONFIG,    configHandler::handle);
        httpServer.createContext(WebUtils.API_FEEDBACK,  new FeedbackHandler(config, security,
                com.zl.ai.gladosclaw.GladosClaw.VERSION)::handle);
        httpServer.createContext(WebUtils.API_MCP,       new MCPHandler(config, security)::handle);
        // 插件管理 API（OpenClaw 兼容）
        if (agentRuntime != null && agentRuntime.getPluginManager() != null) {
            PluginHandler pluginHandler = new PluginHandler(config, security, agentRuntime.getPluginManager(),
                    config.getWorkspacePath());
            httpServer.createContext("/api/plugins", pluginHandler::handle);
        }
        // 多模态支持：文件上传和静态文件服务
        httpServer.createContext(WebUtils.API_UPLOAD,    new UploadHandler(config, security)::handle);
        httpServer.createContext(WebUtils.API_FILES,     new FilesHandler(config, security)::handle);
        // Token 消耗统计
        TokenUsageStore tokenUsageStore = new TokenUsageStore(config.getWorkspacePath());
        httpServer.createContext(WebUtils.API_TOKEN_STATS, new TokenStatsHandler(config, tokenUsageStore, security)::handle);

        // Skill Marketplace
        SkillMarketplaceHandler skillMarketplaceHandler = new SkillMarketplaceHandler(
                config, security, marketplaceConfigManager, skillCategoriesManager, config.getWorkspacePath());
        httpServer.createContext("/api/skill-marketplace", skillMarketplaceHandler::handle);

        // Reflection 2.0：工具健康面板 + HITL 审批（仅在组件可用时注册）
        ReflectionHandler reflectionHandler = new ReflectionHandler(config, security, agentRuntime);
        if (agentRuntime != null && agentRuntime.getToolHealthAggregator() != null) {
            reflectionHandler.setComponents(
                    agentRuntime.getToolHealthAggregator(),
                    agentRuntime.getReflectionEngine(),
                    agentRuntime.getRepairApplier());
        }
        httpServer.createContext(WebUtils.API_REFLECTION, reflectionHandler::handle);
        
        // 多Agent协同任务管理
        CollaborationHandler collaborationHandler = new CollaborationHandler(
                config, security, config.getWorkspacePath());
        httpServer.createContext(WebUtils.API_COLLABORATION, collaborationHandler::handle);

        // Online Update
        UpdateHandler updateHandler = new UpdateHandler(config, security, updateService);
        httpServer.createContext("/api/update", updateHandler::handle);

        // Harness 框架：智能选型 + 路由（组件运行时从 AgentRuntime 懒解析）
        if (agentRuntime != null) {
            com.zl.ai.gladosclaw.harness.HarnessService hs =
                    new com.zl.ai.gladosclaw.harness.HarnessService(
                            () -> new com.zl.ai.gladosclaw.harness.HarnessComponents(
                                    agentRuntime.getProvider(),
                                    agentRuntime.getToolRegistry(),
                                    agentRuntime.getSessionManager(),
                                    config.getAgent().getModel(),
                                    config.getWorkspacePath(),
                                    config.getAgent().getMaxToolIterations(),
                                    config.getAgent().getMaxTokens(),
                                    config.getModels(),
                                    agentRuntime.getTokenUsageStore(),
                                    agentRuntime.getMultiAgentService()),
                            new com.zl.ai.gladosclaw.harness.select.LLMAwareHarnessSelector(
                                    agentRuntime.getProvider(), config.getAgent().getModel(),
                                    new com.zl.ai.gladosclaw.harness.select.RuleBasedHarnessSelector(
                                            buildHarnessSelectorConfig(config))));
            this.harnessService = hs;
            httpServer.createContext(WebUtils.API_HARNESS, new HarnessHandler(config, security, hs)::handle);
        }

        // 多智能体/多团队管理（持久化智能体和团队）
        registerMultiAgentEndpoints(security);
    }

    /** 构建选型器配置（应用 config.json → HarnessSettings.selectorWeights 覆盖） */
    private static com.zl.ai.gladosclaw.harness.select.SelectorConfig buildHarnessSelectorConfig(Config config) {
        com.zl.ai.gladosclaw.harness.select.SelectorConfig cfg =
                new com.zl.ai.gladosclaw.harness.select.SelectorConfig();
        var settings = config.getAgent().getHarness();
        if (settings != null) {
            cfg.applyOverrides(settings.getSelectorWeights());
        }
        return cfg;
    }

    /**
     * 注册多智能体和多团队管理的 REST API 端点。
     */
    private void registerMultiAgentEndpoints(SecurityMiddleware security) {
        String workspacePath = config.getWorkspacePath();
        if (workspacePath == null || workspacePath.isBlank()) {
            return;
        }

        try {
            com.zl.ai.gladosclaw.multiagent.AgentRegistry agentRegistry =
                    new com.zl.ai.gladosclaw.multiagent.AgentRegistry(workspacePath);
            agentRegistry.initialize();

            com.zl.ai.gladosclaw.multiagent.TeamRegistry teamRegistry =
                    new com.zl.ai.gladosclaw.multiagent.TeamRegistry(workspacePath, agentRegistry);
            teamRegistry.initialize();

            com.zl.ai.gladosclaw.multiagent.AgentMessageQueue messageQueue =
                    new com.zl.ai.gladosclaw.multiagent.AgentMessageQueue(
                            java.nio.file.Paths.get(workspacePath, "multiagent", "message-queue.json"));

            // 获取 MultiAgentService 所需的组件
            // 按 agent 配置的 provider 名 + model 名解析 LLMProvider
            LLMProvider defaultProvider = agentRuntime != null ? agentRuntime.getProvider() : null;
            java.util.function.BiFunction<String, String, LLMProvider> providerResolver = (providerName, modelName) -> {
                // 1. 优先用 agent 显式配置的 provider 名
                if (providerName != null && !providerName.isBlank()) {
                    if (config.getProviders() != null) {
                        var pc = config.getProviders().getByName(providerName);
                        if (pc != null && pc.isValid()) {
                            String base = pc.getApiBaseOrDefault(
                                    com.zl.ai.gladosclaw.config.ProvidersConfig.getDefaultApiBase(providerName));
                            return new com.zl.ai.gladosclaw.providers.HTTPProvider(pc.getApiKey(), base, providerName);
                        }
                    }
                    // providerName 已配置但无法解析（provider 不存在或无效），偏离用户意图
                    logger.warn("Configured provider not found or invalid, falling back to model lookup",
                            Map.of("configuredProvider", providerName,
                                   "modelName", modelName != null ? modelName : "null"));
                }
                // 2. 从 model 反查 provider（尝试精确匹配 + underscore/hyphen 归一化）
                if (modelName != null && !modelName.isBlank() && config.getModels() != null) {
                    var defs = config.getModels().getDefinitions();
                    var modelDef = defs.get(modelName);
                    // 尝试替换连字符为下划线后匹配
                    if (modelDef == null) {
                        modelDef = defs.get(modelName.replace('-', '_'));
                    }
                    // 尝试替换下划线为连字符后匹配
                    if (modelDef == null) {
                        modelDef = defs.get(modelName.replace('_', '-'));
                    }
                    if (modelDef != null && modelDef.getProvider() != null) {
                        String pn = modelDef.getProvider();
                        if (config.getProviders() != null) {
                            var pc = config.getProviders().getByName(pn);
                            if (pc != null && pc.isValid()) {
                                String base = pc.getApiBaseOrDefault(
                                        com.zl.ai.gladosclaw.config.ProvidersConfig.getDefaultApiBase(pn));
                                return new com.zl.ai.gladosclaw.providers.HTTPProvider(pc.getApiKey(), base, pn);
                            }
                        }
                    }
                    // model 未在 ModelsConfig 中找到或其绑定 provider 无效
                    if (modelDef == null) {
                        logger.warn("Model not found in ModelsConfig definitions, falling back to default provider",
                                Map.of("modelName", modelName));
                    } else {
                        logger.warn("Model's bound provider not found or invalid, falling back to default provider",
                                Map.of("modelName", modelName, "modelProvider", modelDef.getProvider()));
                    }
                }
                // 3. fallback 到默认 provider
                if (defaultProvider != null) {
                    logger.warn("Using default provider as fallback, agent provider configuration was overridden",
                            Map.of("configuredProvider", providerName != null ? providerName : "null",
                                   "modelName", modelName != null ? modelName : "null",
                                   "defaultProvider", defaultProvider.getName()));
                } else {
                    logger.warn("No default provider available, agent will have no LLM provider",
                            Map.of("configuredProvider", providerName != null ? providerName : "null",
                                   "modelName", modelName != null ? modelName : "null"));
                }
                return defaultProvider;
            };

            // 模型名解析器：将用户/agent 配置的模型名（可能含连字符）解析为 API 实际识别的模型名
            java.util.function.Function<String, String> modelResolver = (modelName) -> {
                if (modelName != null && !modelName.isBlank() && config.getModels() != null) {
                    var defs = config.getModels().getDefinitions();
                    var def = defs.get(modelName);
                    if (def == null) def = defs.get(modelName.replace('-', '_'));
                    if (def == null) def = defs.get(modelName.replace('_', '-'));
                    if (def != null && def.getModel() != null && !def.getModel().isBlank()) {
                        String resolved = def.getModel();
                        if (!resolved.equals(modelName)) {
                            logger.info("Model name resolved", Map.of("from", modelName, "to", resolved));
                        }
                        return resolved;
                    }
                }
                return modelName;
            };

            com.zl.ai.gladosclaw.multiagent.MultiAgentService multiAgentService =
                    new com.zl.ai.gladosclaw.multiagent.MultiAgentService(
                            agentRegistry, teamRegistry, messageQueue,
                            defaultProvider,
                            agentRuntime != null ? agentRuntime.getToolRegistry() : null,
                            sessionManager, workspacePath,
                            config.getAgent().getMaxToolIterations(),
                            config.getAgent().getMaxTokens(),
                            config.getAgent().isCompressionEnabled(),
                            config.getAgent().getModel(), // 压缩用模型
                            providerResolver,
                            modelResolver,
                            config.getModels(),
                            config.getAgent().isTeamEconomyMode());
            // 注入识图能力：visionModel + supportsVision 判断（供团队图片识别）
            multiAgentService.setVisionModel(config.getAgent().getVisionModel());
            multiAgentService.setCompressionThresholds(
                    config.getAgent().getCompressMessageThreshold(),
                    config.getAgent().getCompressTokenPercentage());
            multiAgentService.setVisionSupportChecker(modelName -> {
                if (modelName == null || config.getModels() == null) return false;
                var defs = config.getModels().getDefinitions();
                var def = defs.get(modelName);
                if (def == null) def = defs.get(modelName.replace('-', '_'));
                if (def == null) def = defs.get(modelName.replace('_', '-'));
                return def != null && def.isSupportsVision();
            });

            com.zl.ai.gladosclaw.web.handler.AgentHandler agentHandler =
                    new com.zl.ai.gladosclaw.web.handler.AgentHandler(
                            config, security, agentRegistry, multiAgentService);
            httpServer.createContext(WebUtils.API_AGENTS, agentHandler::handle);

            com.zl.ai.gladosclaw.web.handler.TeamHandler teamHandler =
                    new com.zl.ai.gladosclaw.web.handler.TeamHandler(
                            config, security, teamRegistry, multiAgentService);
            teamHandler.setHarnessService(harnessService); // 可选：任务入口自动选型路由
            httpServer.createContext(WebUtils.API_TEAMS, teamHandler::handle);

            // 启动后台消息处理循环（需要 provider、tools、sessions 均可用）
            if (agentRuntime != null && agentRuntime.getProvider() != null
                    && agentRuntime.getToolRegistry() != null) {
                // 团队注册表已就绪后再注册 HarnessTool，使其能读取团队级微内核配置。
                agentRuntime.registerTool(new com.zl.ai.gladosclaw.tools.HarnessTool(harnessService, teamRegistry));
                multiAgentService.start();
                // 同步给 AgentRuntime，启用响应标签路由
                agentRuntime.setMultiAgentService(multiAgentService);
                // 注册团队协作工具（供 LLM 调用），CLI 模式不注册（见 CliCommand.registerTools）
                agentRuntime.getToolRegistry().register(
                        new com.zl.ai.gladosclaw.tools.AgentTool(agentRegistry, multiAgentService));
                agentRuntime.getToolRegistry().register(
                        new com.zl.ai.gladosclaw.tools.TeamTool(teamRegistry, agentRegistry, multiAgentService));
            }

            logger.info("Multi-agent/team endpoints registered", Map.of(
                    "agents", agentRegistry.count(),
                    "teams", teamRegistry.count(),
                    "processing", multiAgentService.isRunning()));
        } catch (Exception e) {
            logger.warn("Failed to register multi-agent endpoints", Map.of("error", e.getMessage()));
        }
    }

    private void registerStaticHandler() {
        httpServer.createContext(WebUtils.PATH_ROOT, new StaticHandler()::handle);
    }

    /**
     * HTTP handlers are mostly short CPU/light-I/O work.  Size workers from the
     * local machine, cap them to avoid unbounded context switching, and keep the
     * queue bounded so overload becomes backpressure instead of heap growth.
     */
    private ExecutorService createHttpExecutor() {
        int workers = Math.max(MIN_HTTP_WORKERS,
                Math.min(MAX_HTTP_WORKERS, Runtime.getRuntime().availableProcessors() * 2));
        AtomicInteger threadIndex = new AtomicInteger();
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "web-http-" + threadIndex.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(
                workers, workers, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(workers * QUEUED_REQUESTS_PER_WORKER),
                threadFactory,
                new ThreadPoolExecutor.CallerRunsPolicy());
    }

    private void shutdownExecutor() {
        if (httpExecutor != null) {
            httpExecutor.shutdown();
            httpExecutor = null;
        }
    }
}
