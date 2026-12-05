package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.channels.WebhookServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.GatewayConfig;
import com.zl.ai.gladosclaw.cron.CronService;
import com.zl.ai.gladosclaw.evolution.DreamingScheduler;
import com.zl.ai.gladosclaw.evolution.EvolutionScheduler;
import com.zl.ai.gladosclaw.evolution.EvolutionConfig;
import com.zl.ai.gladosclaw.team.TeamCoAuthorService;
import com.zl.ai.gladosclaw.heartbeat.HeartbeatService;
import com.zl.ai.gladosclaw.multiagent.MultiAgentService;
import com.zl.ai.gladosclaw.tools.CronTool;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.skills.SkillsLoader;
import com.zl.ai.gladosclaw.update.UpdateService;
import com.zl.ai.gladosclaw.voice.AliyunTranscriber;
import com.zl.ai.gladosclaw.voice.Transcriber;
import com.zl.ai.gladosclaw.web.WebConsoleServer;
import lombok.Getter;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 网关服务启动器，负责编排和管理所有服务的生命周期。
 * <p>
 * 核心职责：
 * - 初始化和启动所有服务组件（通道、定时任务、AI 主动检查、Web 控制台等）
 * - 管理服务的生命周期（启动、运行、停止）
 * - 提供优雅的关闭机制
 * - 协调各组件之间的依赖关系
 * <p>
 * 服务启动顺序：
 * 1. 通道管理器和语音转写器
 * 2. 定时任务服务
 * 3. AI 主动检查服务
 * 4. Webhook 服务器
 * 5. Web Console 服务器
 * 6. Agent 主循环
 */
public class GatewayBootstrap {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("gateway");

    private static final String HEARTBEAT_SESSION_KEY = "heartbeat:default";

    /** DR-11：AI 主动检查作为系统维护任务的范围名（服务端登记，不可伪造）。 */
    private static final String HEARTBEAT_MAINTENANCE_TASK = "heartbeat";

    // 配置和核心组件
    private final Config config;           // 配置对象
    @Getter
    private final AgentRuntime agentRuntime;     // Agent 主循环
    private final MessageBus bus;          // 消息总线
    private final String workspace;        // 工作空间路径

    // 服务组件
    private ChannelManager channelManager;         // 通道管理器
    private CronService cronService;               // 定时任务服务
    @Getter
    private HeartbeatService heartbeatService;     // AI 主动检查服务（内部兼容名称）
    private EvolutionScheduler evolutionScheduler; // 进化调度器（独立于 AI 主动检查）
    @Getter
    private DreamingScheduler dreamingScheduler;   // 梦境 sweep 托管调度器（FR-DR-R09）
    private WebhookServer webhookServer;           // Webhook 服务器
    private WebConsoleServer webConsoleServer;     // Web 控制台服务器
    private SessionManager sessionManager;         // 会话管理器
    private SkillsLoader skillsLoader;             // 技能加载器
    private UpdateService updateService;           // 在线更新服务
    private Thread agentThread;                    // Agent 线程

    // 生命周期管理
    private final CountDownLatch shutdownLatch = new CountDownLatch(1);  // 关闭信号量
    private boolean started = false;  // 启动状态标识

    /**
     * 构造网关启动器。
     *
     * @param config       配置对象
     * @param agentRuntime Agent 主循环
     * @param bus          消息总线
     */
    public GatewayBootstrap(Config config, AgentRuntime agentRuntime, MessageBus bus) {
        this.config = config;
        this.agentRuntime = agentRuntime;
        this.bus = bus;
        this.workspace = config.getWorkspacePath();
    }

    /**
     * 初始化所有服务组件。
     * <p>
     * 按依赖顺序初始化各个服务，但不启动它们。
     *
     * @return 当前实例（支持链式调用）
     */
    public GatewayBootstrap initialize() {
        logger.info("Initializing gateway services");

        // 插件必须先完成发现和启用，ChannelManager 才能把官方 OpenClaw
        // channel 注册为 Java Channel；QQ/微信不再走旧的自研协议实现。
        if (agentRuntime.getPluginManager() != null) {
            agentRuntime.getPluginManager().initialize();
        }

        // 1. 初始化通道管理器
        channelManager = new ChannelManager(config, bus,
                agentRuntime.getPluginManager());

        // 将通道管理器注入 AgentRuntime，使其能感知各通道的能力（如流式输出）
        agentRuntime.setChannelManager(channelManager);

        // 2. 初始化语音转写器
        initializeTranscriber();

        // 3. 初始化定时任务服务
        String cronStorePath = Paths.get(workspace, "cron", "jobs.json").toString();
        cronService = new CronService(cronStorePath);
        cronService.setApprovalModeSupplier(() -> config.getAgent().getSecurity().getApprovalMode());
        cronService.setPermissionCeilingSupplier(() -> config.getAgent().getSecurity().getCronPermissionCeiling());
        cronService.setSandboxEnforcementSupplier(() -> {
            com.zl.ai.gladosclaw.security.SandboxCapabilities caps =
                    new com.zl.ai.gladosclaw.security.SystemProcessSandboxProvider()
                            .capabilities(config.getAgent().getSecurity().getSandboxMode());
            return caps.enforcement().name();
        });

        // 设置任务处理器：通过 CronTool 执行定时任务
        CronTool cronTool = new CronTool(cronService, new CronTool.JobExecutor() {
            @Override
            public String processDirectWithChannel(String content, String sessionKey, String channel, String chatId)
                    throws Exception {
                return agentRuntime.processDirectWithChannel(content, sessionKey, channel, chatId);
            }

            @Override
            public String processDirectWithChannel(String content, String sessionKey, String channel, String chatId,
                                                   com.zl.ai.gladosclaw.config.AgentSecurityConfig.ApprovalMode mode)
                    throws Exception {
                return agentRuntime.processDirectWithChannel(content, sessionKey, channel, chatId, mode);
            }
        }, bus);
        cronService.setOnJob(job -> cronTool.executeJob(job));

        // 4. 初始化 AI 主动检查服务
        initializeHeartbeat();

        // 4.1 初始化进化调度器（与 AI 主动检查解耦，独立周期执行进化）
        initializeEvolution();

        // 5. 初始化 Session 和 Skills
        // 复用 AgentRuntime 内部的 SessionManager，确保 Web Console 与 Agent 共享同一内存状态，
        // 避免 AgentRuntime 写入新会话后 WebConsoleServer 因持有独立实例而看不到新会话的问题。
        sessionManager = agentRuntime.getSessionManager();
        skillsLoader = new SkillsLoader(workspace, SkillsLoader.defaultOpenClawGlobalSkillsDir(), null);

        // 直连生图服务（需求 §14）：Web 与通道共用同一实例，保证模型选择、协议分发与
        // 安全边界（落盘/归属/大小/类型）完全一致；通道侧由 /draw 等显式命令触发。
        com.zl.ai.gladosclaw.providers.ImageGenerationService gatewayImageService =
                new com.zl.ai.gladosclaw.providers.ImageGenerationService(
                        config.getModels(), config.getProviders());
        gatewayImageService.setMediaAdapterRuntime(
                new com.zl.ai.gladosclaw.providers.media.MediaAdapterRuntime(
                        new com.zl.ai.gladosclaw.providers.imagetask.TaskHttpClient(),
                        agentRuntime.getPluginManager().getMediaAdapters()));
        // WT-01：通道直连生图也支持按 id 点名已保存的声明式 IMAGE 集成；
        // 没有网络工具持有者时保持原有行为（仅内置/协议模型）。
        if (agentRuntime.getWebToolHolder() != null) {
            gatewayImageService.setMediaGenerationBridge(
                    new com.zl.ai.gladosclaw.webtools.MediaIntegrationService(
                            agentRuntime.getWebToolHolder()));
        }
        channelManager.setImageModeService(new com.zl.ai.gladosclaw.image.DirectImageModeService(
                gatewayImageService,
                new com.zl.ai.gladosclaw.tools.GeneratedImageStore(workspace,
                        com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore.shared(workspace)),
                sessionManager));

        // 6. 初始化 Webhook Server（传入通道配置用于签名校验）
        webhookServer = new WebhookServer(
                config.getGateway().getHost(),
                config.getGateway().getPort(),
                channelManager
        );

        // 6.5 初始化在线更新服务
        updateService = new UpdateService(config);

        // 7. 初始化 Web Console Server
        int webPort = calculateWebConsolePort();
        webConsoleServer = new WebConsoleServer(
                config.getGateway().getHost(),
                webPort,
                config,
                agentRuntime,
                sessionManager,
                cronService,
                skillsLoader,
                channelManager,
                updateService
        );

        // WebConsoleServer 创建后再注入 heartbeatService（此时 initializeHeartbeat 尚未调用，
        // heartbeatService 为 null，在 start() 阶段会重新注入）
        if (heartbeatService != null) {
            webConsoleServer.setHeartbeatService(heartbeatService);
        }

        logger.info("Gateway services initialized");
        return this;
    }

    /**
     * 启动所有服务。
     * <p>
     * 按正确的顺序启动所有服务组件，确保依赖关系正确。
     *
     * @return 当前实例（支持链式调用）
     * @throws IllegalStateException 如果网关已经启动
     */
    public GatewayBootstrap start() {
        if (started) {
            throw new IllegalStateException("Gateway already started");
        }

        logger.info("Starting gateway services");

        // 1. 启动定时任务服务
        startCronService();

        // 2. 启动 AI 主动检查服务
        startHeartbeatService();

        // 2.1 启动进化调度器（独立于 AI 主动检查）
        startEvolutionService();

        // 3. 启动所有通道
        startChannels();

        // 4. 启动 Webhook Server
        startWebhookServer();

        // 5. 启动 Web Console Server
        startWebConsoleServer();

        // 将主动检查服务注入 Web Console，使配置修改能实时更新检查间隔
        if (heartbeatService != null) {
            webConsoleServer.setHeartbeatService(heartbeatService);
        }

        // 将进化调度器注入 Web Console，使配置修改能实时更新进化间隔与启停
        if (evolutionScheduler != null) {
            webConsoleServer.setEvolutionScheduler(evolutionScheduler);
        }
        // 梦境调度器注入 Web Console（FR-DR-R09：配置热更新重排 sweep）
        if (dreamingScheduler != null) {
            webConsoleServer.setDreamingScheduler(dreamingScheduler);
        }
        // FR-TM-R06：运行时与 Web 层共用同一 TeamSessionStore，保证 guest 策略读到最新归属
        agentRuntime.setTeamSessionStore(webConsoleServer.getTeamSessionStore());
        // FR-TM-R07：激活 Git 协作署名服务（开关默认关闭，关闭时 Git 行为不变）
        TeamCoAuthorService.activate(new TeamCoAuthorService(config, webConsoleServer.getTeamSessionStore()));

        // 6. 启动 Agent Loop
        startAgentLoop();

        // 8. 注册关闭钩子
        registerShutdownHook();

        started = true;
        logger.info("Gateway started successfully");
        return this;
    }

    /**
     * 等待关闭信号。
     * <p>
     * 阻塞当前线程直到网关收到关闭信号。
     *
     * @throws InterruptedException 如果等待被中断
     */
    public void awaitShutdown() throws InterruptedException {
        shutdownLatch.await();
    }

    /**
     * 停止所有服务。
     * <p>
     * 按启动的相反顺序优雅地关闭所有服务组件。
     */
    public void stop() {
        if (!started) {
            return;
        }

        logger.info("Stopping gateway services");

        // 1. 先停止入口层，不再接收新消息
        stopService("Web Console", () -> webConsoleServer.stop(), webConsoleServer != null);
        stopService("Webhook Server", () -> webhookServer.stop(), webhookServer != null);
        stopService("Heartbeat", () -> heartbeatService.stop(), heartbeatService != null);
        stopService("Evolution", () -> evolutionScheduler.stop(), evolutionScheduler != null);
        stopService("Dreaming", () -> dreamingScheduler.stop(), dreamingScheduler != null);
        stopService("Cron", () -> cronService.stop(), cronService != null);

        // 2. 停止 Agent，不再产生新的出站消息
        stopService("Agent Loop", () -> agentRuntime.stop(), agentRuntime != null);

        // 3. 等待出站队列排空后关闭总线（最多等待 5 秒），确保已生成的回复都能发出去
        if (bus != null) {
            try {
                bus.drainAndClose(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                bus.close();
            }
        }

        // 4. 最后停止通道（此时出站队列已排空，通道可以安全关闭）
        stopService("Channels", () -> channelManager.stopAll(), channelManager != null);

        shutdownLatch.countDown();
        started = false;
        logger.info("Gateway stopped");
    }

    /**
     * 获取已启用的通道列表。
     *
     * @return 通道名称列表
     */
    public List<String> getEnabledChannels() {
        return channelManager != null ? channelManager.getEnabledChannels() : new ArrayList<>();
    }

    /**
     * 获取 Webhook 服务地址。
     *
     * @return 可访问的 Webhook URL
     */
    public String getWebhookUrl() {
        String host = normalizeDisplayHost(config.getGateway().getHost());
        return String.format("http://%s:%d", host, config.getGateway().getPort());
    }

    /**
     * 获取 Web Console 服务地址。
     *
     * @return 可访问的 Web Console URL
     */
    public String getWebConsoleUrl() {
        String host = normalizeDisplayHost(config.getGateway().getHost());
        return String.format("http://%s:%d", host, calculateWebConsolePort());
    }

    // ==================== 私有辅助方法 ====================

    /**
     * 规范化显示主机名。
     * <p>
     * 将绑定地址 0.0.0.0 转换为可访问的 127.0.0.1。
     *
     * @param host 原始主机名
     * @return 规范化后的主机名
     */
    private String normalizeDisplayHost(String host) {
        return "0.0.0.0".equals(host) ? GatewayConfig.DEFAULT_ALLOW_HOST : host;
    }

    /**
     * 初始化语音转写器。
     * <p>
     * 优先使用阿里云 DashScope（国内）。
     */
    private void initializeTranscriber() {
        Transcriber transcriber = null;

        // 优先尝试使用阿里云 DashScope。用 getByName 而不是具名访问器：
        // provider 由用户在提供商页面自由增删改名，任何具名访问器都可能在删除后返回 null。
        var dashscope = config.getProviders() == null
                ? null : config.getProviders().getByName("dashscope");
        if (dashscope != null) {
            String dashscopeApiKey = dashscope.getApiKey();
            if (dashscopeApiKey != null && !dashscopeApiKey.isEmpty()) {
                transcriber = new AliyunTranscriber(dashscopeApiKey);
                logger.info("Using Aliyun DashScope for voice transcription");
            }
        }

        // 将转写器附加到支持的通道
        if (transcriber == null) {
            logger.warn("Voice transcription disabled: DashScope API key not configured");
        }
    }

    /**
     * 初始化 AI 主动检查服务。
     * <p>
     * 从配置读取主动检查开关，创建内部 HeartbeatService 实例。
     */
    private void initializeHeartbeat() {
        boolean heartbeatEnabled = config.getAgent() != null
                && config.getAgent().isHeartbeatEnabled();

        int intervalSeconds = config.getAgent().getHeartbeatIntervalMinutes() * 60;

        // DR-11：登记主动检查的维护能力范围（工作区内读 + 维护产物写；禁止 Shell/网络/越界）。
        agentRuntime.getSecurityApprovalService().getMaintenanceRegistry()
                .registerTask(HEARTBEAT_MAINTENANCE_TASK,
                        com.zl.ai.gladosclaw.security.MaintenanceScope.systemMaintenance(
                                HEARTBEAT_MAINTENANCE_TASK, config.getWorkspacePath()));

        heartbeatService = new HeartbeatService(
                workspace,
                prompt -> {
                    try {
                        // 进化已由 EvolutionScheduler 独立调度（团队模式下也不会触发 agent 聊天）。
                        // 主动检查只保留主 Agent 的 LLM 自省；有团队但全队空闲且无活跃任务时跳过，
                        // 避免 agent 在空闲态互相瞎聊浪费 token。
                        if (shouldSkipHeartbeatIntrospection()) {
                            return "HEARTBEAT_SKIPPED: 团队全队空闲且无活跃任务，跳过本轮 LLM 自省。";
                        }
                        // DR-11：以系统维护身份运行，范围内操作自动执行、越界自动拒绝，不打扰用户审批。
                        return agentRuntime.processMaintenance(prompt, HEARTBEAT_SESSION_KEY,
                                HEARTBEAT_MAINTENANCE_TASK);
                    } catch (Exception e) {
                        logger.error("Heartbeat processing error", Map.of("error", e.getMessage()));
                        return null;
                    }
                },
                intervalSeconds,
                heartbeatEnabled
        );
    }

    /**
     * 初始化进化调度器。
     * <p>
     * 与 AI 主动检查解耦：进化（反馈适配、Prompt 优化、Reflection、会话清理）由独立调度器周期执行，
     * 只做本地自维护、不进行任何对话/团队交互，因此在团队模式下也不会触发 agent 互相聊天。
     * </p>
     */
    private void initializeEvolution() {
        boolean evolutionEnabled = config.getAgent() != null
                && config.getAgent().getEvolution() != null
                && config.getAgent().getEvolution().isAnyEvolutionEnabled();
        int intervalHours = config.getAgent() != null
                && config.getAgent().getEvolution() != null
                ? Math.max(1, config.getAgent().getEvolution().getEvolutionIntervalHours())
                : EvolutionConfig.DEFAULT_EVOLUTION_INTERVAL_HOURS;
        evolutionScheduler = new EvolutionScheduler(
                () -> agentRuntime.runEvolutionCycle(),
                intervalHours * 60L,
                evolutionEnabled,
                config.getWorkspacePath(),
                System::currentTimeMillis);

        // FR-DR-R09 / DR-02：梦境 sweep 的唯一托管调度器（cron 驱动，多 Agent 工作区不扇出）。
        // 传入 agentRuntime 作为 EvolutionRunAccess：每次 sweep 实时解析当前 Provider 代的
        // MemoryEvolver，模型热重载后自动使用新实例；provider 未配置时安全 no-op。
        // 团队模式下自动日记按用户各生成一份（需求 §13.6），因此额外传入按 actor 的
        // 工厂与团队用户列表。
        dreamingScheduler = new DreamingScheduler(agentRuntime, config.getDreaming(),
                config.getWorkspacePath(), agentRuntime::createDailyDiaryService,
                agentRuntime::createDailyDiaryServiceForActor, () -> {
                    if (!config.getTeam().isEnabled()) return java.util.List.of();
                    return config.getTeam().getUsers().entrySet().stream()
                            .filter(entry -> entry.getValue() == null || entry.getValue().isEnabled())
                            .map(java.util.Map.Entry::getKey)
                            .toList();
                });
        agentRuntime.setDreamingScheduler(dreamingScheduler);
    }

    /**
     * 主动检查自省门控：有团队但全队空闲且看板无活跃任务时，跳过 LLM 自省调用（零 token）。
     * <p>无团队（纯主对话模式）时照常自省。</p>
     */
    private boolean shouldSkipHeartbeatIntrospection() {
        MultiAgentService mas = agentRuntime.getMultiAgentService();
        if (mas == null) return false;
        if (!mas.hasAnyTeam()) return false;
        return !mas.hasActiveTeamWork();
    }

    /**
     * 计算 Web Console 端口。
     * <p>
     * 默认使用网关端口 + 1，未来可从配置读取。
     *
     * @return Web Console 端口号
     */
    private int calculateWebConsolePort() {
        return config.getGateway().getPort() + 1;
    }

    /**
     * 启动定时任务服务。
     */
    private void startCronService() {
        cronService.start();
        logger.info("Cron service started");
    }

    /**
     * 启动 AI 主动检查服务。
     */
    private void startHeartbeatService() {
        if (heartbeatService != null) {
            try {
                heartbeatService.start();
                logger.info("Heartbeat service started");
            } catch (Exception e) {
                logger.warn("Heartbeat service not started: " + e.getMessage());
            }
        }
    }

    /**
     * 启动进化调度器。
     */
    private void startEvolutionService() {
        if (evolutionScheduler != null) {
            evolutionScheduler.start();
        }
        if (dreamingScheduler != null) {
            dreamingScheduler.start();
        }
    }

    /**
     * 启动所有通道。
     */
    private void startChannels() {
        channelManager.startAll();
        logger.info("Channel services started");
    }

    /**
     * 启动 Webhook 服务器。
     *
     * @throws RuntimeException 如果启动失败
     */
    private void startWebhookServer() {
        try {
            webhookServer.start();
            logger.info("Webhook server started at " + getWebhookUrl());
        } catch (Exception e) {
            logger.error("Failed to start webhook server: " + e.getMessage());
            throw new RuntimeException("Failed to start webhook server", e);
        }
    }

    /**
     * 启动 Web Console 服务器。
     *
     * @throws RuntimeException 如果启动失败
     */
    private void startWebConsoleServer() {
        try {
            webConsoleServer.start();
            logger.info("Web console started at " + getWebConsoleUrl());
        } catch (Exception e) {
            logger.error("Failed to start web console: " + e.getMessage());
            throw new RuntimeException("Failed to start web console", e);
        }
    }

    /**
     * 启动 Agent Loop 线程。
     */
    private void startAgentLoop() {
        agentThread = new Thread(() -> {
            try {
                agentRuntime.run();
            } catch (Exception e) {
                logger.error("Agent loop error", Map.of("error", e.getMessage()));
            }
        }, "agent-loop");
        agentThread.setDaemon(true);
        agentThread.start();
        logger.info("Agent loop started");
    }

    /**
     * 停止单个服务。
     *
     * @param serviceName 服务名称（用于日志）
     * @param stopAction  停止操作
     * @param shouldStop  是否需要停止
     */
    private void stopService(String serviceName, Runnable stopAction, boolean shouldStop) {
        if (shouldStop) {
            try {
                stopAction.run();
            } catch (Exception e) {
                logger.warn("Failed to stop " + serviceName + ": " + e.getMessage());
            }
        }
    }

    /**
     * 注册关闭钩子。
     * <p>
     * 在 JVM 关闭时自动停止所有服务。
     */
    private void registerShutdownHook() {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\n正在关闭...");
            stop();
            System.out.println("✓ 网关已停止");
        }));
    }
}
