package com.zl.ai.gladosclaw.web;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.cron.CronService;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.skills.MarketplaceConfigManager;
import com.zl.ai.gladosclaw.skills.SkillCategoriesManager;
import com.zl.ai.gladosclaw.skills.SkillsLoader;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import com.zl.ai.gladosclaw.tools.SpawnTool;
import com.zl.ai.gladosclaw.update.UpdateService;
import com.zl.ai.gladosclaw.plugin.PluginManager;
import com.zl.ai.gladosclaw.web.handler.*;
import com.zl.ai.gladosclaw.webtools.ApiIntegrationAnalyzer;
import com.zl.ai.gladosclaw.webtools.DeclarativeHttpEngine;
import com.zl.ai.gladosclaw.webtools.IntegrationStore;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkAudit;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkPolicy;
import com.zl.ai.gladosclaw.webtools.SecretStore;
import com.zl.ai.gladosclaw.webtools.WebToolHolder;

import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.HTTPProvider;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.team.TeamPresenceStore;
import lombok.Getter;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Paths;
import java.util.Map;
import java.util.List;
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
    private volatile CollaborationHandler collaborationHandler;
    private volatile SecurityApprovalHandler securityApprovalHandler;
    private HttpServer httpServer;
    private ExecutorService httpExecutor;
    private volatile com.zl.ai.gladosclaw.harness.HarnessService harnessService;
    private volatile com.zl.ai.gladosclaw.web.session.AuthSessionStore sessionStore;
    @Getter
    private final TeamSessionStore teamSessionStore;
    private final TeamPresenceStore teamPresenceStore = new TeamPresenceStore();
    /** 专家身份服务：registerMultiAgentEndpoints 创建 AgentRegistry 后完成晚绑定 */
    private volatile com.zl.ai.gladosclaw.multiagent.ExpertIdentityService expertIdentityService;

    /** 注入主动检查服务，使配置修改后能实时更新检查间隔 */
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

    /** 注入梦境调度器，使配置修改后能实时重排 sweep（FR-DR-R09） */
    public void setDreamingScheduler(com.zl.ai.gladosclaw.evolution.DreamingScheduler dreamingScheduler) {
        if (configHandler != null) {
            configHandler.setDreamingScheduler(dreamingScheduler);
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
        this.teamSessionStore = new TeamSessionStore(config.getWorkspacePath());
        // 不再自动创建默认技能，等待用户从市场同步
    }

    /**
     * 启动 Web 服务器。
     */
    public void start() throws IOException {
        if (!config.isAuthEnabled()) {
            try {
                java.net.InetAddress address = java.net.InetAddress.getByName(host);
                if (!address.isLoopbackAddress()) {
                    throw new IOException("非回环地址监听时必须启用网关认证: " + host);
                }
            } catch (java.net.UnknownHostException e) {
                throw new IOException("无法解析网关监听地址: " + host, e);
            }
        }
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
        // N-02：附件归属登记——聊天/上传/文件/生图四条链路共享同一实例
        //（UploadHandler 与生图工具写，其余读）。
        com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore attachmentOwnership =
                com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore.shared(config.getWorkspacePath());
        // 专家身份服务：会话绑定/解析/预检共用同一实例（AgentRegistry 稍后晚绑定）
        com.zl.ai.gladosclaw.multiagent.ExpertIdentityService expertIdentityService =
                new com.zl.ai.gladosclaw.multiagent.ExpertIdentityService(sessionManager, config);
        this.expertIdentityService = expertIdentityService;
        if (agentRuntime != null) {
            agentRuntime.setExpertIdentityService(expertIdentityService);
            agentRuntime.getCapabilityPackService().configureTools(agentRuntime.getToolRegistry(),
                    () -> skillsLoader.listSkills().stream().map(com.zl.ai.gladosclaw.skills.SkillInfo::getName)
                            .collect(java.util.stream.Collectors.toSet()));
            agentRuntime.getCapabilityPackService().configureModelAvailability(() -> {
                Map<String, List<String>> kinds = new java.util.HashMap<>();
                config.getModels().getDefinitions().forEach((name, definition) -> {
                    if (definition.getSafeImageProtocol() != com.zl.ai.gladosclaw.config.ImageGenerationProtocol.NONE) {
                        kinds.computeIfAbsent("image", ignored -> new java.util.ArrayList<>()).add(name);
                    }
                    if (definition.getSafeVideoProtocol() != com.zl.ai.gladosclaw.config.VideoGenerationProtocol.NONE) {
                        kinds.computeIfAbsent("video", ignored -> new java.util.ArrayList<>()).add(name);
                    }
                });
                return kinds;
            });
        }
        ChatHandler chatHandler = new ChatHandler(config, agentRuntime, security, channelManager,
                teamSessionStore, attachmentOwnership);
        httpServer.createContext(WebUtils.API_CHAT_STREAM, chatHandler::handle);
        httpServer.createContext(WebUtils.API_CHAT,        chatHandler::handle);
        httpServer.createContext(WebUtils.API_CHAT_ABORT,  chatHandler::handle);
        httpServer.createContext(WebUtils.API_CHAT_STATUS, chatHandler::handle);
        // 流式中断后的"继续生成"（需求 §7.5）：与 /api/chat/stream 同属 ChatHandler
        httpServer.createContext(WebUtils.API_CHAT_CONTINUE, chatHandler::handle);
        // 状态栏按会话轮次归属查询；与聊天接口共享同一会话授权语义。
        httpServer.createContext(WebUtils.API_TURNS,
                new TurnHandler(config, agentRuntime, security, teamSessionStore)::handle);
        if (agentRuntime != null) {
            agentRuntime.getToolRegistry().get("spawn").ifPresent(tool -> {
                if (tool instanceof SpawnTool spawnTool && spawnTool.getManager() != null) {
                    httpServer.createContext(WebUtils.API_SUBAGENTS,
                            new SubagentHandler(config, security, spawnTool.getManager())::handle);
                }
            });
        }
        this.securityApprovalHandler =
                new SecurityApprovalHandler(config, security, agentRuntime.getSecurityApprovalService(),
                        agentRuntime.getSecurityGuard());
        SecurityApprovalHandler securityApprovalHandler = this.securityApprovalHandler;
        httpServer.createContext("/api/security/approvals", securityApprovalHandler::handle);
        httpServer.createContext("/api/security/policy", securityApprovalHandler::handle);
        // 审计模型连接测试（/api/security/audit-ai/probe）的前缀撞上 /api/security/audit：
        // HttpServer 按最长前缀匹配，必须注册更长的 context，否则探针会被 SecurityAuditHandler
        // 截走并返回 200 + 审计 findings，前端永远显示“连接失败”。
        httpServer.createContext("/api/security/audit-ai", securityApprovalHandler::handle);
        httpServer.createContext(WebUtils.API_AGENT_QUESTIONS,
                new UserQuestionHandler(config, security, agentRuntime.getUserQuestionService())::handle);
        httpServer.createContext(MediaGenerationConfirmationHandler.API,
                new MediaGenerationConfirmationHandler(config, security,
                        agentRuntime.getMediaGenerationConfirmationService())::handle);
        httpServer.createContext(WebUtils.API_CHANNELS,  new ChannelsHandler(config, security, channelManager)::handle);
        httpServer.createContext("/api/security/audit",
                new SecurityAuditHandler(config, security, channelManager)::handle);
        httpServer.createContext("/api/admin/team-budget",
                new TeamBudgetHandler(config, security, agentRuntime)::handle);
        httpServer.createContext("/api/team/users", new TeamUsersHandler(config, security)::handle);
        httpServer.createContext("/api/team/roles", new TeamUsersHandler(config, security)::handle);
        httpServer.createContext("/api/team/config", new TeamUsersHandler(config, security)::handle);
        httpServer.createContext("/api/team/profile", new TeamUsersHandler(config, security)::handle);
        SessionsHandler sessionsHandler = new SessionsHandler(config, sessionManager, security,
                config.getWorkspacePath(), agentRuntime, channelManager, teamSessionStore, teamPresenceStore);
        sessionsHandler.setExpertIdentityService(expertIdentityService);
        sessionsHandler.setCapabilityPackService(agentRuntime.getCapabilityPackService());
        httpServer.createContext(WebUtils.API_SESSIONS,  sessionsHandler::handle);
        // 专家会话入口：从专家团页面进入主对话（§12.3）
        httpServer.createContext("/api/expert-sessions",
                new com.zl.ai.gladosclaw.web.handler.ExpertSessionHandler(
                        config, security, sessionManager, expertIdentityService,
                        teamSessionStore)::handle);
        httpServer.createContext(WebUtils.API_MEMORY,
                new MemoryHandler(config, security, agentRuntime, teamSessionStore)::handle);
        httpServer.createContext(WebUtils.API_CRON,      new CronHandler(config, cronService, security)::handle);
        // 工作空间文件 API：DREAMS.md 的日记分区按 actor 过滤（需求 §13.6），
        // 与记忆 API 共用同一份团队会话归属。
        httpServer.createContext(WebUtils.API_WORKSPACE,
                new WorkspaceHandler(config, security, teamSessionStore, sessionManager)::handle);
        // 受控本地图片读取：路径不在 /api/workspace 前缀下，必须单独注册，
        // 否则请求进不到 WorkspaceHandler（Markdown 里的 file:/// 图片依赖它）。
        httpServer.createContext(WebUtils.API_LOCAL_FILE,
                new WorkspaceHandler(config, security, teamSessionStore, sessionManager)::handle);
        // 应用内目录选择器（需求：Windows 工作空间选择器卡死，2026-11-13）：
        // 只列一层、限范围、限条目数，供大目录/OneDrive 场景替代系统对话框。
        httpServer.createContext(FsBrowserHandler.API_FS,
                new FsBrowserHandler(config, security)::handle);
        httpServer.createContext(WebUtils.API_SKILLS,    new SkillsHandler(config, skillsLoader, security)::handle);
        httpServer.createContext(CapabilityPackHandler.API,
                new CapabilityPackHandler(config, security, agentRuntime.getCapabilityPackService(), teamSessionStore, agentRuntime)::handle);
        httpServer.createContext(WebUtils.API_PROVIDERS, providersHandler::handle);
        httpServer.createContext(WebUtils.API_MODELS,    new ModelsHandler(config, security, providersHandler, agentRuntime)::handle);
        // 生图入口（需求 §14 FR-09.5）：带 sessionId 时走直连生图模式——落盘、登记归属、
        // 写入同一会话历史，全程不经过主聊天模型/ReAct；不带 sessionId 时保持内联契约。
        TokenUsageStore tokenUsageStore = agentRuntime != null && agentRuntime.getTokenUsageStore() != null
                ? agentRuntime.getTokenUsageStore() : new TokenUsageStore(config.getWorkspacePath());
        var imageGenerationService = new com.zl.ai.gladosclaw.providers.ImageGenerationService(
                config.getModels(), config.getProviders());
        imageGenerationService.setTokenUsageStore(tokenUsageStore);
        var generatedImageStore = new com.zl.ai.gladosclaw.tools.GeneratedImageStore(
                config.getWorkspacePath(), attachmentOwnership);
        var directImageModeService = new com.zl.ai.gladosclaw.image.DirectImageModeService(
                imageGenerationService, generatedImageStore, sessionManager);
        httpServer.createContext(WebUtils.API_IMAGE_GENERATE,
                new com.zl.ai.gladosclaw.web.handler.ImageGenerationHandler(config, security,
                        imageGenerationService, directImageModeService, teamSessionStore)::handle);
        // 统一生图任务 API（需求 §8.2）：任务式提交 + 结构化 IMAGE_* 事件流，
        // 与 /api/image/generate 共用同一直连服务，不经过聊天回路
        var imageTaskRegistry = new com.zl.ai.gladosclaw.image.ImageTaskRegistry(config.getWorkspacePath());
        var imageTaskService = new com.zl.ai.gladosclaw.image.ImageGenerationTaskService(
                directImageModeService, imageGenerationService, imageTaskRegistry,
                config.getWorkspacePath());
        httpServer.createContext(WebUtils.API_IMAGE_TASKS,
                new com.zl.ai.gladosclaw.web.handler.ImageTaskHandler(config, security,
                        directImageModeService, imageTaskService, imageTaskRegistry,
                        teamSessionStore)::handle);
        // 统一视频任务 API（需求 VGI-06）：任务式提交 + 结构化 VIDEO_* 事件流，
        // 复用视频生成服务与落盘存储，与 /api/image/tasks 同构，不经过聊天回路
        var videoGenerationService = new com.zl.ai.gladosclaw.providers.VideoGenerationService(
                config.getModels(), config.getProviders());
        videoGenerationService.setTokenUsageStore(tokenUsageStore);
        var generatedVideoStore = new com.zl.ai.gladosclaw.tools.GeneratedVideoStore(
                config.getWorkspacePath(), attachmentOwnership);
        var directVideoModeService = new com.zl.ai.gladosclaw.image.DirectVideoModeService(
                videoGenerationService, generatedVideoStore, generatedImageStore, sessionManager);
        var videoTaskRegistry = new com.zl.ai.gladosclaw.image.VideoTaskRegistry(config.getWorkspacePath());
        var videoTaskService = new com.zl.ai.gladosclaw.image.VideoGenerationTaskService(
                directVideoModeService, videoGenerationService, videoTaskRegistry);
        httpServer.createContext(WebUtils.API_VIDEO_TASKS,
                new com.zl.ai.gladosclaw.web.handler.VideoTaskHandler(config, security,
                        videoTaskService, videoTaskRegistry, generatedVideoStore,
                        teamSessionStore)::handle);
        // 用户 Prompt 优化（PPO-01~PPO-09）：无状态单次改写，供聊天与生图输入对比确认。
        // 用量记入 AgentRuntime 的共享 TokenUsageStore（与聊天链路同一实例，避免多实例写同一 JSONL），
        // 并发与聊天流式请求共用同一准入额度，避免旁路绕开 §7.5 上限。
        var promptOptimizeService = new com.zl.ai.gladosclaw.web.handler.PromptOptimizeService(
                config, agentRuntime != null ? agentRuntime.getTokenUsageStore() : null);
        var desktopAssistantService = new com.zl.ai.gladosclaw.web.handler.DesktopAssistantService(
                config, agentRuntime != null ? agentRuntime.getTokenUsageStore() : null);
        httpServer.createContext("/api/desktop-assistant", new com.zl.ai.gladosclaw.web.handler.DesktopAssistantHandler(
                config, security, desktopAssistantService, chatHandler.getStreamPermits())::handle);
        ConfigHandler configHandler = new ConfigHandler(config, security, providersHandler, agentRuntime,
                marketplaceConfigManager);
        this.configHandler = configHandler;
        httpServer.createContext(WebUtils.API_CONFIG,    configHandler::handle);
        httpServer.createContext("/api/runtime/execution-environment", configHandler::handle);
        httpServer.createContext(WebUtils.API_FEEDBACK,  new FeedbackHandler(config, security,
                com.zl.ai.gladosclaw.GladosClaw.VERSION)::handle);
        httpServer.createContext(WebUtils.API_MCP,       new MCPHandler(config, security)::handle);
        // 插件管理 API（OpenClaw 兼容）
        if (agentRuntime != null && agentRuntime.getPluginManager() != null) {
            PluginHandler pluginHandler = new PluginHandler(config, security, agentRuntime.getPluginManager(),
                    config.getWorkspacePath());
            httpServer.createContext("/api/plugins", pluginHandler::handle);
        }
        // 多模态支持：文件上传和静态文件服务（共享上方创建的附件归属登记）
        httpServer.createContext(WebUtils.API_UPLOAD,
                new UploadHandler(config, security, attachmentOwnership)::handle);
        httpServer.createContext(WebUtils.API_FILES,
                new FilesHandler(config, security, attachmentOwnership)::handle);
        // Token 消耗统计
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
        this.collaborationHandler = collaborationHandler;
        httpServer.createContext(WebUtils.API_COLLABORATION, collaborationHandler::handle);

        // Online Update
        UpdateHandler updateHandler = new UpdateHandler(config, security, updateService);
        httpServer.createContext("/api/update", updateHandler::handle);

        // 彩蛋：Web 控制台连点版本号徽章触发（歌词时间轴 + ASCII + 本地音频）
        httpServer.createContext("/api/easter-egg", new EasterEggHandler(config)::handle);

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
                                    agentRuntime.getMultiAgentService(),
                                    agentRuntime.getSecurityApprovalService()),
                            new com.zl.ai.gladosclaw.harness.select.LLMAwareHarnessSelector(
                                    agentRuntime.getProvider(), config.getAgent().getModel(),
                                    new com.zl.ai.gladosclaw.harness.select.RuleBasedHarnessSelector(
                                            buildHarnessSelectorConfig(config))),
                            null, () -> config.getAgent().getHarness());
            this.harnessService = hs;
            httpServer.createContext(WebUtils.API_HARNESS, new HarnessHandler(config, security, hs)::handle);
        }

        // 本地知识库与向量库对接（2.6.x）：单引擎 Qdrant + OpenAI 兼容 embedding，
        // 零配置可启动——未配置 store/embedding 时 CRUD 端点自行返回 503，不影响其余功能。
        //
        // 若 registerTools 已注册 KnowledgeBaseSearchTool（store 配置了有效 url），
        // 复用 AgentRuntime 捕获的同一个 KnowledgeBaseService 实例，而不是各自新建——
        // 否则 REST 创建的知识库对 Agent 工具不可见（反之亦然，与知识库注册表单一事实来源同一坑）。
        var knowledgeBaseService = agentRuntime != null ? agentRuntime.getKnowledgeBaseService() : null;
        if (knowledgeBaseService == null) {
            // B3/K6：没有可复用的 AgentRuntime 实例时，Web 侧用同一个工厂独立组装一套——
            // 与 CliCommand 共用 KnowledgeBaseService.create，不再各自直接 new 适配器。
            knowledgeBaseService = com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService.create(config.getKnowledgeBase());
        }
        final var knowledgeBaseServiceRef = knowledgeBaseService;

        // 索引同步检查：与应用同生命周期的守护线程，启动 60 秒后首次检查。
        // knowledgeBase 未配置时 checker 内部会直接返回"服务未就绪"，不会 NPE。
        var syncChecker = new com.zl.ai.gladosclaw.knowledge.KnowledgeBaseSyncChecker(knowledgeBaseServiceRef);
        var syncScheduler = new com.zl.ai.gladosclaw.knowledge.SyncCheckScheduler(
                syncChecker, config.getKnowledgeBase().getSyncCheck());
        try {
            syncScheduler.start();
        } catch (Exception e) {
            // 调度失败不能阻断 Web 控制台启动
        }

        httpServer.createContext(WebUtils.API_KNOWLEDGE_BASE,
                new KnowledgeBaseHandler(config, security, knowledgeBaseServiceRef.embeddingProvider(),
                        knowledgeBaseServiceRef,
                        () -> agentRuntime != null && agentRuntime.getKnowledgeBaseService() != null,
                        syncScheduler, syncChecker)::handle);

        // 网络工具外部 API 接入（2.6.x，需求 §12）：搜索/抓取配置、集成描述符、
        // 干跑与 AI 文档分析。与 CLI 共用同一 dataDir 布局（secrets.json /
        // integrations/ / webtools-audit.log），但仅做 REST 读写，
        // 不在此处注册任何工具。
        String configPath = ConfigLoader.getConfigPath();
        var configPathObj = configPath == null ? null : Paths.get(configPath);
        String webToolsDataDir = configPathObj == null || configPathObj.getParent() == null
                ? "." : configPathObj.getParent().toString();
        final Runnable webToolsConfigSaver = () -> {
            if (configPath == null) {
                return;
            }
            try {
                ConfigLoader.save(configPath, config);
            } catch (Exception e) {
                logger.warn("Failed to save web tools config", Map.of(
                        "error", e.getMessage() == null
                                ? e.getClass().getSimpleName() : e.getMessage()));
            }
        };
        final PrivateNetworkAudit webToolsAudit =
                new PrivateNetworkAudit(Paths.get(webToolsDataDir));
        WebToolHolder webToolHolder = agentRuntime != null
                ? agentRuntime.getWebToolHolder() : null;
        if (webToolHolder == null) {
            PrivateNetworkPolicy webToolsPolicy =
                    new PrivateNetworkPolicy(config, webToolsConfigSaver, webToolsAudit);
            DeclarativeHttpEngine webToolsEngine =
                    new DeclarativeHttpEngine(webToolsPolicy, webToolsAudit);
            webToolHolder = new WebToolHolder(config,
                    new IntegrationStore(Paths.get(webToolsDataDir)),
                    new SecretStore(Paths.get(webToolsDataDir)), webToolsEngine);
            webToolHolder.reload();
            if (agentRuntime != null) {
                agentRuntime.setWebToolHolder(webToolHolder);
            }
        }
        final WebToolHolder searchHolder = webToolHolder;
        var promptOptimizeHandler = new com.zl.ai.gladosclaw.web.handler.PromptOptimizeHandler(
                config, security, promptOptimizeService, chatHandler.getStreamPermits(), searchHolder::searchProvider);
        httpServer.createContext(WebUtils.API_PROMPT_OPTIMIZE, promptOptimizeHandler::handle);
        httpServer.createContext(com.zl.ai.gladosclaw.web.handler.PromptOptimizeHandler.THINKING_RECOMMEND,
                promptOptimizeHandler::handle);
        httpServer.createContext(com.zl.ai.gladosclaw.web.handler.PromptOptimizeHandler.THINKING_PRESETS,
                promptOptimizeHandler::handle);
        // WT-01：把已保存的 IMAGE / VIDEO 声明式集成接到生图/视频服务。
        // 只有模型名显式等于描述符 id 时才执行，不参与默认自动选型。
        var mediaIntegrationService =
                new com.zl.ai.gladosclaw.webtools.MediaIntegrationService(webToolHolder);
        var adapterRuntime = new com.zl.ai.gladosclaw.providers.media.MediaAdapterRuntime(
                new com.zl.ai.gladosclaw.providers.imagetask.TaskHttpClient(),
                agentRuntime != null && agentRuntime.getPluginManager() != null
                        ? agentRuntime.getPluginManager().getMediaAdapters()
                        : new com.zl.ai.gladosclaw.providers.media.MediaAdapterPlugins());
        imageGenerationService.setMediaAdapterRuntime(adapterRuntime);
        videoGenerationService.setMediaAdapterRuntime(adapterRuntime);
        imageGenerationService.setMediaGenerationBridge(mediaIntegrationService);
        videoGenerationService.setMediaGenerationBridge(mediaIntegrationService);

        // §16.1：分析器不持有启动时快照。传 null 让 Handler 每次请求按当前配置
        // 重新解析主对话模型，切换模型后无需重启。
        httpServer.createContext(WebUtils.API_WEB_TOOLS,
                new WebToolsHandler(config, security, webToolHolder,
                        null, webToolsAudit,
                        webToolsConfigSaver)::handle);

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
            // 专家身份解析依赖 AgentRegistry，此处完成晚绑定
            if (expertIdentityService != null) {
                expertIdentityService.setAgentRegistry(agentRegistry);
            }
            agentRegistry.initialize();

            com.zl.ai.gladosclaw.multiagent.TeamRegistry teamRegistry =
                    new com.zl.ai.gladosclaw.multiagent.TeamRegistry(workspacePath, agentRegistry);
            teamRegistry.initialize();
            // 晚绑定：审批/审计查询的团队范围过滤需要团队注册表校验成员可见性。
            if (this.securityApprovalHandler != null) {
                this.securityApprovalHandler.setTeamRegistry(teamRegistry);
            }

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
                            return new com.zl.ai.gladosclaw.providers.HTTPProvider(pc.getApiKey(), base, providerName,
                                    config.getAgent().getReadTimeoutSeconds(), pc.resolveStreamRecovery());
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
                                return new com.zl.ai.gladosclaw.providers.HTTPProvider(pc.getApiKey(), base, pn,
                                        config.getAgent().getReadTimeoutSeconds(), pc.resolveStreamRecovery());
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
            if (this.collaborationHandler != null) this.collaborationHandler.setMultiAgentService(multiAgentService);
            // 注入识图能力：visionModel + supportsVision 判断（供团队图片识别）
            multiAgentService.setVisionModel(config.getAgent().getVisionModel());
            // 注入安全审批服务，使团队 Agent 的越界/敏感工具调用能弹出用户审批窗口
            if (agentRuntime != null) {
                multiAgentService.setSecurityApprovalService(agentRuntime.getSecurityApprovalService());
            }
            multiAgentService.setCompressionThresholds(config.getAgent().getCompressTokenPercentage());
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
            if (agentRuntime.getToolRegistry().get("spawn").orElse(null)
                    instanceof com.zl.ai.gladosclaw.tools.SpawnTool spawnTool) {
                teamHandler.setSubagentManager(spawnTool.getManager());
            }
            httpServer.createContext(WebUtils.API_TEAMS, teamHandler::handle);

            // 启动后台消息处理循环（需要 provider、tools、sessions 均可用）
            if (agentRuntime != null && agentRuntime.getProvider() != null
                    && agentRuntime.getToolRegistry() != null) {
                // 同步给 AgentRuntime，启用响应标签路由
                agentRuntime.setMultiAgentService(multiAgentService);
                // 先注入运行时共享公平队列，再启动团队消息循环，避免首批消息绕过队列。
                multiAgentService.start();
                // 持久化 Agent/Team 只通过管理页面和专用 REST API 使用。
                // 主对话保留 CLI 注册的 SpawnTool，不能自行创建或启动团队协作。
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
