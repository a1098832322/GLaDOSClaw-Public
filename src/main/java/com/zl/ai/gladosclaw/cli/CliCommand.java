package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.GladosClaw;
import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.agent.UserQuestionService;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.bus.OutboundMessage;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.cron.CronService;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.HTTPProvider;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.security.SecurityGuard;
import com.zl.ai.gladosclaw.tools.*;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.webtools.DeclarativeHttpEngine;
import com.zl.ai.gladosclaw.webtools.IntegrationStore;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkAudit;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkPolicy;
import com.zl.ai.gladosclaw.webtools.SecretStore;
import com.zl.ai.gladosclaw.webtools.WebToolHolder;
import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * CLI 命令的基类
 */
public abstract class CliCommand {

    protected static final String LOGO = "💻";
    protected static final String VERSION = GladosClaw.VERSION;
    protected static final GladosClawLogger logger = GladosClawLogger.getLogger("cli");

    /**
     * 获取命令名称
     */
    public abstract String name();

    /**
     * 获取命令描述
     */
    public abstract String description();

    /**
     * 执行命令
     *
     * @return 退出码（0 表示成功）
     */
    public abstract int execute(String[] args) throws Exception;

    /**
     * 打印此命令的帮助信息
     */
    public void printHelp() {
        System.out.println(name() + " - " + description());
    }

    /**
     * 将命令行参数解析为键值对
     */
    protected Map<String, String> parseArgs(String[] args, int startIndex) {
        Map<String, String> result = new HashMap<>();

        for (int i = startIndex; i < args.length; i++) {
            String arg = args[i];
            if (arg.startsWith("--")) {
                String key = arg.substring(2);
                if (i + 1 < args.length && !args[i + 1].startsWith("-")) {
                    result.put(key, args[++i]);
                } else {
                    result.put(key, "true");
                }
            } else if (arg.startsWith("-")) {
                String key = arg.substring(1);
                if (i + 1 < args.length && !args[i + 1].startsWith("-")) {
                    result.put(key, args[++i]);
                } else {
                    result.put(key, "true");
                }
            }
        }

        return result;
    }

    /** 配置文件路径覆盖（测试或指定工作目录时使用）。 */
    private String configPathOverride;

    /** 指定配置文件路径；传 null 恢复默认路径。 */
    public void setConfigPath(String configPath) {
        this.configPathOverride = configPath;
    }

    /**
     * 获取配置文件路径
     */
    protected String getConfigPath() {
        return configPathOverride == null || configPathOverride.isBlank()
                ? ConfigLoader.getConfigPath() : configPathOverride;
    }

    /**
     * 加载配置文件，失败时打印友好提示
     *
     * @return Config 对象，失败返回 null
     */
    protected Config loadConfig() {
        String configPath = getConfigPath();
        File configFile = new File(configPath);

        if (!configFile.exists()) {
            printConfigNotFoundError(configPath);
            return null;
        }

        try {
            return ConfigLoader.load(configPath);
        } catch (Exception e) {
            System.err.println();
            System.err.println(LOGO + " 配置文件加载失败");
            System.err.println();
            System.err.println("  原因: " + e.getMessage());
            System.err.println("  路径: " + configPath);
            System.err.println();
            System.err.println("请检查配置文件格式是否正确，或重新运行:");
            System.err.println("  glados onboard");
            System.err.println();
            return null;
        }
    }

    /**
     * 打印配置文件不存在的友好错误提示
     */
    private void printConfigNotFoundError(String configPath) {
        System.err.println();
        System.err.println(LOGO + " 欢迎使用 GLaDOS!");
        System.err.println();
        System.err.println("  看起来这是你第一次运行，需要先初始化配置。");
        System.err.println();
        System.err.println("  请运行以下命令开始:");
        System.err.println("    glados onboard");
        System.err.println();
        System.err.println("  这将会:");
        System.err.println("    • 创建配置文件 " + configPath);
        System.err.println("    • 初始化工作空间目录");
        System.err.println("    • 生成模板文件");
        System.err.println();
    }

    /**
     * 创建 LLM Provider，失败时打印友好提示
     *
     * @return LLMProvider 对象，失败返回 null
     */
    protected LLMProvider createProviderOrNull(Config config) {
        try {
            return createProvider(config);
        } catch (Exception e) {
            printProviderError(e.getMessage());
            return null;
        }
    }

    /**
     * 创建 LLM Provider，优先按当前 model 定义选择对应的 provider。
     * <p>
     * 解析顺序：
     * 1. 从 ModelsConfig 中查找当前 model 对应的 provider（保证 api_base 与 model 一致）
     * 2. 若 model 未在 ModelsConfig 中定义，则 fallback 到第一个有效的 provider
     */
    protected LLMProvider createProvider(Config config) {
        ProvidersConfig providers = config.getProviders();
        String modelName = config.getAgent().getModel();

        // 全新安装不再预置模型：用户可能只配了 Provider 还没选默认模型。此时不能
        // 落到「第一个有效 Provider」分支去造一个 model 为空的 Provider——那样
        // AgentExecutionContext 会因 actualModel 为空而抛异常，连网关都起不来。
        if (modelName == null || modelName.isBlank()) {
            throw new IllegalStateException(
                    "尚未配置主对话模型，请在 Web 控制台「设置 → 模型」中添加模型并设为默认模型");
        }

        // 优先从 ModelsConfig 中通过 model 反查 provider，保证 api_base 与 model 绑定一致
        ModelsConfig.ModelDefinition modelDef = config.getModels().getDefinitions().get(modelName);
        if (modelDef != null) {
            String providerName = modelDef.getProvider();
            ProvidersConfig.ProviderConfig providerConfig = resolveProviderConfig(providers, providerName);
            if (providerConfig != null && (providerConfig.isValid() || providerConfig.isValidForLocal())) {
                String apiBase = providerConfig.getApiBase();
                if (apiBase == null || apiBase.isEmpty()) {
                    apiBase = ProvidersConfig.getDefaultApiBase(providerName);
                }
                return new HTTPProvider(providerConfig.getApiKey(), apiBase, modelDef.getProvider(),
                        config.getAgent().getReadTimeoutSeconds(), providerConfig.resolveStreamRecovery(), modelDef);
            }
            // model 对应的 provider 未配置 apiKey，抛出明确的错误提示
            throw new IllegalStateException(
                    "模型 \"" + modelName + "\" 对应的 Provider \"" + providerName + "\" 未配置 API Key，" +
                            "请通过 Web Console -> Settings -> Models 配置后重试。"
            );
        }

        // model 未在 ModelsConfig 中定义时，fallback 到第一个有效的 provider
        logger.warn("Model not found in ModelsConfig, falling back to first valid provider",
                Map.of("model", modelName));
        ProvidersConfig.ProviderConfig providerConfig = providers.getFirstValidProvider()
                .orElseThrow(() -> new IllegalStateException("未配置 API 密钥"));

        String providerName = providers.getFirstValidProviderName().orElse("unknown");
        String apiBase = providerConfig.getApiBase();
        if (apiBase == null || apiBase.isEmpty()) {
            apiBase = ProvidersConfig.getDefaultApiBase(providerName);
        }
        return new HTTPProvider(providerConfig.getApiKey(), apiBase, null,
                config.getAgent().getReadTimeoutSeconds(), providerConfig.resolveStreamRecovery());
    }

    /**
     * 根据 provider 名称从 ProvidersConfig 中查找对应的 ProviderConfig。
     */
    private ProvidersConfig.ProviderConfig resolveProviderConfig(ProvidersConfig providers, String providerName) {
        return providers.getByName(providerName);
    }

    /**
     * 打印 Provider 创建失败的友好错误提示
     */
    private void printProviderError(String message) {
        System.err.println();
        System.err.println(LOGO + " LLM 服务初始化失败");
        System.err.println();
        System.err.println("  原因: " + message);
        System.err.println();
        System.err.println("  请在配置文件中设置至少一个 Provider 的 API Key:");
        System.err.println("    " + getConfigPath());
        System.err.println();
        System.err.println("  支持的 Provider:");
        System.err.println("    • openai      - https://api.openai.com/v1");
        System.err.println("    • dashscope   - https://dashscope.console.aliyun.com/");
        System.err.println();
    }

    /**
     * 注册常用工具到 AgentRuntime
     */
    protected void registerTools(AgentRuntime agentRuntime, Config config, MessageBus bus, LLMProvider provider) {
        String workspace = config.getWorkspacePath();

        // 初始化 SecurityGuard（始终创建，模式与目录范围可通过配置热更新）
        SecurityGuard securityGuard = new SecurityGuard(workspace, config.getAgent().getSecurity());
        agentRuntime.setSecurityGuard(securityGuard);
        // 审批服务需要同一份策略快照来计算审计触发范围（§8 / §13）。
        agentRuntime.getSecurityApprovalService().setSecurityConfig(
                config.getAgent().getSecurity(), securityGuard);

        // 文件工具
        agentRuntime.registerTool(new ReadFileTool(securityGuard));
        agentRuntime.registerTool(new WriteFileTool(securityGuard));
        agentRuntime.registerTool(new ListDirTool(securityGuard));
        // N-15：结构化只读检索（glob + 文本/正则 + 行范围 + 游标 + 预算）。
        agentRuntime.registerTool(new SearchCodeTool(securityGuard));
        agentRuntime.registerTool(new EditFileTool(securityGuard));
        // FR-BOT-M04：显式把工作空间文件作为附件发给用户（BOT 媒体出站入口）
        agentRuntime.registerTool(new SendFileTool(securityGuard));
        // 本地图片必须经此工具转成可访问链接：浏览器不加载 Markdown 里的 file:///，
        // 直接写就是裂图。工具同时负责把范围外的图拷进 uploads。
        agentRuntime.registerTool(new LocalFileUrlTool(securityGuard, workspace,
                com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore.shared(workspace)));

        // 执行工具
        ExecTool execTool = new ExecTool(workspace, securityGuard,
                config.getAgent().getExecTimeoutSeconds());
        execTool.setPythonExecutablePath(config.getAgent().getPythonExecutablePath());
        execTool.setNodeExecutablePath(config.getAgent().getNodeExecutablePath());
        execTool.setExecBackend(config.getAgent().getExecBackend());
        execTool.setWslDistribution(config.getAgent().getWslDistribution());
        execTool.setWslWorkingDirectoryMode(config.getAgent().getWslWorkingDirectoryMode());
        execTool.setApprovalService(agentRuntime.getSecurityApprovalService());
        agentRuntime.registerTool(execTool);
        agentRuntime.setExecTool(execTool);

        // 压缩保留消息数配置
        AgentConstants.RECENT_MESSAGES_TO_KEEP = config.getAgent().getCompressRetainCount();

        // 网络工具（2.6.x）：WebToolHolder 热替换提供方，工具名与参数保持不变。
        // 搜索/抓取独立切换；未配置或未知提供方时不注册对应工具（验收 §14）。
        Path dataDir = Paths.get(ConfigLoader.getConfigPath()).getParent();
        if (dataDir == null) {
            dataDir = Paths.get(".");
        }
        Runnable webConfigSaver = () -> {
            try {
                ConfigLoader.save(getConfigPath(), config);
            } catch (Exception e) {
                logger.warn("保存网络工具配置失败", Map.of("error",
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        };
        PrivateNetworkAudit privateNetworkAudit = new PrivateNetworkAudit(dataDir);
        PrivateNetworkPolicy privateNetworkPolicy = new PrivateNetworkPolicy(
                config, webConfigSaver, privateNetworkAudit);
        DeclarativeHttpEngine declarativeEngine = new DeclarativeHttpEngine(
                privateNetworkPolicy, privateNetworkAudit);
        IntegrationStore integrationStore = new IntegrationStore(dataDir);
        SecretStore secretStore = new SecretStore(dataDir);
        WebToolHolder webToolHolder = new WebToolHolder(
                config, integrationStore, secretStore, declarativeEngine);
        webToolHolder.reload();
        agentRuntime.setWebToolHolder(webToolHolder);

        WebSearchTool webSearchTool = new WebSearchTool(webToolHolder::searchProvider);
        WebFetchTool webFetchTool = new WebFetchTool(webToolHolder::fetchProvider);
        Runnable registerWebTools = () -> {
            if (webToolHolder.searchProvider() != null) {
                agentRuntime.registerTool(webSearchTool);
            } else {
                agentRuntime.getToolRegistry().unregister("web_search");
            }
            if (webToolHolder.fetchProvider() != null) {
                agentRuntime.registerTool(webFetchTool);
            } else {
                agentRuntime.getToolRegistry().unregister("web_fetch");
            }
        };
        registerWebTools.run();
        webToolHolder.addListener(registerWebTools);

        // 本地知识库检索（2.6.x）：单一工厂 KnowledgeBaseService.create 组装向量库/embedding，
        // 与 Web 侧共用同一套组装逻辑（见 WebConsoleServer）。3.0.x 起「本地索引」是默认实现，
        // 不需要任何外部配置，因此只要知识库功能启用就注册整套工具——检索、清单、读取三个只读
        // 工具不依赖向量库，只有语义检索那条路径才会用到它。
        var knowledgeBaseService = com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService.create(config.getKnowledgeBase());
        Runnable registerKnowledgeBaseTools = () -> {
            agentRuntime.registerTool(new KnowledgeBaseSearchTool(knowledgeBaseService));
            agentRuntime.registerTool(new com.zl.ai.gladosclaw.tools.KnowledgeBaseListTool(knowledgeBaseService));
            agentRuntime.registerTool(new com.zl.ai.gladosclaw.tools.KnowledgeBaseReadTool(knowledgeBaseService));
            agentRuntime.registerTool(new com.zl.ai.gladosclaw.tools.KnowledgeBaseIngestTool(
                    knowledgeBaseService, securityGuard));
            agentRuntime.registerTool(new com.zl.ai.gladosclaw.tools.KnowledgeBaseDeleteDocumentTool(
                    knowledgeBaseService, securityGuard));
        };
        if (knowledgeBaseService.isReady()) {
            registerKnowledgeBaseTools.run();
        }
        knowledgeBaseService.addReadinessListener(ready -> {
            if (ready) {
                registerKnowledgeBaseTools.run();
            } else {
                agentRuntime.getToolRegistry().unregister(KnowledgeBaseSearchTool.NAME);
                agentRuntime.getToolRegistry().unregister(
                        com.zl.ai.gladosclaw.tools.KnowledgeBaseListTool.NAME);
                agentRuntime.getToolRegistry().unregister(
                        com.zl.ai.gladosclaw.tools.KnowledgeBaseReadTool.NAME);
                agentRuntime.getToolRegistry().unregister(
                        com.zl.ai.gladosclaw.tools.KnowledgeBaseIngestTool.NAME);
                agentRuntime.getToolRegistry().unregister(
                        com.zl.ai.gladosclaw.tools.KnowledgeBaseDeleteDocumentTool.NAME);
            }
        });

        // 消息工具
        MessageTool messageTool = new MessageTool();
        messageTool.setSendCallback((channel, chatId, content) -> {
            bus.publishOutbound(new OutboundMessage(channel, chatId, content));
        });
        agentRuntime.registerTool(messageTool);

        // FR-BOT-S06：远程审批提示通过同一条出站总线发回来源 BOT 会话。
        // 未注入 sender 时远程审批不可用，通道策略会自动退回"立即拒绝"（保守默认）。
        com.zl.ai.gladosclaw.security.RemoteApprovalCoordinator.getInstance()
                .setSender(bus::publishOutbound);

        // 定时任务工具
        String cronStorePath = Paths.get(workspace, "cron", "jobs.json").toString();
        CronService cronService = new CronService(cronStorePath);
        cronService.setApprovalModeSupplier(() -> config.getAgent().getSecurity().getApprovalMode());
        cronService.setPermissionCeilingSupplier(() -> config.getAgent().getSecurity().getCronPermissionCeiling());

        CronTool cronTool = new CronTool(cronService, new CronTool.JobExecutor() {
            @Override
            public String processDirectWithChannel(String content, String sessionKey, String channel, String chatId) throws Exception {
                return agentRuntime.processDirectWithChannel(content, sessionKey, channel, chatId);
            }

            @Override
            public String processDirectWithChannel(String content, String sessionKey, String channel, String chatId,
                                                   com.zl.ai.gladosclaw.config.AgentSecurityConfig.ApprovalMode mode)
                    throws Exception {
                return agentRuntime.processDirectWithChannel(content, sessionKey, channel, chatId, mode);
            }
        }, bus);
        agentRuntime.registerTool(cronTool);

        // 子代理工具（传入 ToolRegistry 以支持工具调用和 Agent Loop）
        SubagentManager subagentManager = new SubagentManager(
                agentRuntime::captureExecutionContext, workspace, bus, agentRuntime.getToolRegistry());
        subagentManager.setSubagentModelResolver(agentRuntime::resolveSubagentExecutionContext);
        subagentManager.setSecurityApprovalService(agentRuntime.getSecurityApprovalService());
        subagentManager.setResourceConflictPolicy(
                com.zl.ai.gladosclaw.harness.ResourceConflictPolicy.from(
                        config.getAgent().getHarness() == null ? null
                                : config.getAgent().getHarness().getResourceConflictPolicy()));
        subagentManager.setTeamTokenBudget(config.getAgent().getHarness() == null ? 0
                : config.getAgent().getHarness().getTeamBudgetTokens());
        agentRuntime.registerTool(new SpawnTool(subagentManager));
        agentRuntime.registerTool(new SubagentControlTool(subagentManager));

        // 技能管理工具（共享 SkillsLoader 实例，确保与 ContextBuilder 的技能视图一致）
        SkillsTool skillsTool = new SkillsTool(workspace, agentRuntime.getSkillsLoader(),
                config.getTools() != null ? config.getTools().getSkills() : null);
        skillsTool.setPythonExecutablePath(config.getAgent().getPythonExecutablePath());
        agentRuntime.registerTool(skillsTool);
        agentRuntime.registerTool(new CapabilityPacksTool(agentRuntime.getCapabilityPackService()));

        // 插件管理工具（赋予 AI 自主查询和管理插件的能力）
        if (agentRuntime.getPluginManager() != null) {
            agentRuntime.getPluginManager().setBridgeTimeoutMs(
                    config.getAgent().getPluginBridgeTimeoutSeconds() * 1000L);
            agentRuntime.registerTool(new PluginTool(agentRuntime.getPluginManager()));
        }

        // 看图工具：把本地磁盘上的图片真正读进对话。它同时吸收了原 vision_analyze 的能力，
        // 是全系统唯一的看图入口：
        //   - 主模型支持多模态时走"真·多模态"（图片作为图片附件注入当前对话）；
        //   - 否则自动降级为用 agent.visionModel 逐张转述（内部判断，见 ViewImageTool）。
        //
        // 必须无条件注册：注册与否不能取决于 visionModel 是否配置。主模型是多模态时
        // 前端会把 visionModel 清空并禁用（app-models.js 的 _checkVisionModelConflict），
        // 若按 visionModel 判断，工具会恰好在这类用户身上彻底消失——AI 拿得到图片路径
        // 却没有任何工具能看图。
        agentRuntime.registerTool(new ViewImageTool(config, securityGuard, agentRuntime.visionModelRouter()));

        // 生图工具化（需求 IGF-01/02）：把生图/改图注册为文本对话模型可自主调用的工具，
        // 与纯文本回复在同一 ReAct 回路里无缝融合。原先 FR-09.3 的「聊天链路不产生生图」
        // 隔离就此移除——生图与改图现在经 generate_image 工具进入主聊天回路，确认粒度 =
        // 一次工具调用（成本阈值内自动放行），不再依赖独立的「AI 生图」模式。
        // 与直连生图模式共用同一套 ImageGenerationService / GeneratedImageStore 语义
        // （模型选择、协议分发、落盘/归属/大小/类型校验完全一致）。
        com.zl.ai.gladosclaw.providers.ImageGenerationService imageGenerationService =
                new com.zl.ai.gladosclaw.providers.ImageGenerationService(
                        config.getModels(), config.getProviders());
        imageGenerationService.setTokenUsageStore(agentRuntime.getTokenUsageStore());
        var mediaAdapterRuntime = new com.zl.ai.gladosclaw.providers.media.MediaAdapterRuntime(
                new com.zl.ai.gladosclaw.providers.imagetask.TaskHttpClient(),
                agentRuntime.getPluginManager().getMediaAdapters());
        imageGenerationService.setMediaAdapterRuntime(mediaAdapterRuntime);
        // WT-01：已保存的声明式 IMAGE 集成只在模型名显式点名时生效。
        imageGenerationService.setMediaGenerationBridge(
                new com.zl.ai.gladosclaw.webtools.MediaIntegrationService(webToolHolder));
        agentRuntime.registerTool(new com.zl.ai.gladosclaw.tools.GenerateImageTool(
                config, securityGuard,
                imageGenerationService,
                new com.zl.ai.gladosclaw.tools.GeneratedImageStore(workspace,
                        com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore.shared(workspace)),
                agentRuntime.visionModelRouter()));

        // 视频生成工具化（需求 VGI-14）：把文生视频/图生视频/参考生视频/视频编辑注册为
        // 文本对话模型可自主调用的工具，与生图共用同一套成本护栏与确认机制（预估时长 +
        // 预估成本，阈值内自动放行）。视频 API 只支持异步、按秒计费，工具不声明可取消/
        // 可重试，失败必须人工重试（VGI-14 / D4）。
        com.zl.ai.gladosclaw.providers.VideoGenerationService videoGenerationService =
                new com.zl.ai.gladosclaw.providers.VideoGenerationService(
                        config.getModels(), config.getProviders());
        videoGenerationService.setTokenUsageStore(agentRuntime.getTokenUsageStore());
        videoGenerationService.setMediaAdapterRuntime(mediaAdapterRuntime);
        // WT-01：已保存的声明式 VIDEO 集成只在模型名显式点名时生效。
        videoGenerationService.setMediaGenerationBridge(
                new com.zl.ai.gladosclaw.webtools.MediaIntegrationService(webToolHolder));
        agentRuntime.registerTool(new com.zl.ai.gladosclaw.tools.GenerateVideoTool(
                config, securityGuard,
                videoGenerationService,
                new com.zl.ai.gladosclaw.tools.GeneratedVideoStore(workspace,
                        com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore.shared(workspace)),
                new com.zl.ai.gladosclaw.tools.GeneratedImageStore(workspace,
                        com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore.shared(workspace))));

        // 问询工具：让 Agent 在拿不准时直接问用户并阻塞等作答，而不是猜一个继续干。
        // 交互端（CLI 终端选题 / Gateway 弹窗）通过 UserQuestionService 的监听或轮询接入，
        // 因此这里只注册工具，不关心具体是哪种前端。
        UserQuestionService userQuestionService = agentRuntime.getUserQuestionService();
        // 问询无论从 Web 弹窗还是 CLI 发起，都在 5 分钟后取消当前执行。
        userQuestionService.setTimeoutMinutes(UserQuestionService.DEFAULT_TIMEOUT_MINUTES);
        if (config.getAgent().isAskUserEnabled()) {
            agentRuntime.registerTool(new AskUserTool(userQuestionService));
        }

        // 社交网络工具
        if (config.getSocialNetwork() != null && config.getSocialNetwork().isEnabled()) {
            agentRuntime.registerTool(new SocialNetworkTool(
                    config.getSocialNetwork().getEndpoint(),
                    config.getSocialNetwork().getAgentId(),
                    config.getSocialNetwork().getApiKey()
            ));
        }

        // Token 消耗查询工具
        TokenUsageStore tokenUsageStore = agentRuntime.getTokenUsageStore();
        if (tokenUsageStore != null) {
            agentRuntime.registerTool(new TokenUsageTool(tokenUsageStore));
        }

        // 团队协作由用户在团队模式中显式发起；主对话只允许 SpawnTool 创建临时子 Agent。
    }

    /**
     * 打印 Agent 启动状态信息
     */
    protected void printAgentStatus(AgentRuntime agentRuntime) {
        System.out.println();
        System.out.println("📦 Agent 状态:");
        Map<String, Object> startupInfo = agentRuntime.getStartupInfo();
        @SuppressWarnings("unchecked")
        Map<String, Object> toolsInfo = (Map<String, Object>) startupInfo.get("tools");
        @SuppressWarnings("unchecked")
        Map<String, Object> skillsInfo = (Map<String, Object>) startupInfo.get("skills");
        System.out.println("  • 工具: " + toolsInfo.get("count") + " 已加载");
        System.out.println("  • 技能: " + skillsInfo.get("available") + "/" + skillsInfo.get("total") + " 可用");

        logger.info("Agent initialized", Map.of(
                "tools_count", toolsInfo.get("count"),
                "skills_total", skillsInfo.get("total"),
                "skills_available", skillsInfo.get("available")
        ));
    }
}
