package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseConfig;
import lombok.Getter;
import lombok.Setter;

import java.util.Optional;

/**
 * 主配置类，GLaDOS 系统的根配置。
 * <p>
 * 这是 GLaDOS 系统的根配置类，聚合了所有子系统的配置信息。
 * <p>
 * 配置组成部分：
 * - ModelsConfig：模型配置
 * - AgentConfig：Agent 相关配置（模型、上下文窗口、迭代次数等）
 * - ChannelsConfig：消息通道配置（Telegram、Discord、微信等）
 * - ProvidersConfig：LLM 提供商配置（API 密钥、端点等）
 * - GatewayConfig：网关服务配置
 * - ToolsConfig：工具系统配置（搜索引擎 API 密钥等）
 * - SocialNetworkConfig：社交网络配置
 * <p>
 * 设计特点：
 * - 使用 Jackson 注解支持 JSON 序列化和反序列化
 * - 提供合理的默认值配置
 * - 支持配置的动态更新和热重载
 * - 结构化配置便于管理和维护
 * - 提供 Builder 模式便于流畅构建配置
 * - 包含配置验证机制
 * <p>
 * 加载方式：
 * 1. 从 config.json 文件加载
 * 2. 从环境变量读取敏感信息
 * 3. 提供程序化配置构建方法
 * <p>
 * 使用示例：
 * - 方式1：加载配置文件
 * Config config = ConfigLoader.load("~/.glados/config.json");
 * <p>
 * - 方式2：使用默认配置
 * Config config = Config.defaultConfig();
 * <p>
 * - 方式3：使用 Builder 模式
 * Config config = Config.builder()
 * .workspace("~/my-workspace")
 * .model("gpt-4")
 * .openAiApiKey("sk-...")
 * .maxTokens(4096)
 * .build();
 * <p>
 * - 验证配置
 * config.validate().ifPresent(error -> {
 * System.err.println("配置错误: " + error);
 * });
 */
public class Config {

    @Getter
    @Setter
    private ModelsConfig models;                // 模型配置
    @Getter
    @Setter
    private AgentConfig agent;                  // Agent 配置
    @Getter
    @Setter
    private ChannelsConfig channels;            // 通道配置
    @Getter
    @Setter
    private ProvidersConfig providers;          // Provider 配置
    @Getter
    @Setter
    private GatewayConfig gateway;              // 网关配置
    @Getter
    @Setter
    private ToolsConfig tools;                  // 工具配置
    @Setter
    private SocialNetworkConfig socialNetwork;  // 社交网络配置
    @Setter
    private MCPServersConfig mcpServers;        // MCP 服务器配置
    @Getter
    @Setter
    private UpdateConfig update;                 // 在线更新配置
    @Setter
    private MarketplaceConfig marketplace;      // SKILL 市场配置
    @Setter
    private ExternalServicesConfig externalServices; // 外部服务配置
    @Getter
    private TeamConfig team;                // 可选的人类团队身份与角色配置
    private DreamingConfig dreaming;        // 梦境（记忆整理）调度与安全参数
    private KnowledgeBaseConfig knowledgeBase; // 本地知识库与向量库对接
    private CapabilityPacksConfig capabilityPacks; // 全局能力包默认与不再推荐设置

    /**
     * 构造默认配置。
     * <p>
     * 初始化所有配置对象为默认值。
     */
    public Config() {
        this.models = new ModelsConfig();
        this.agent = new AgentConfig();
        this.channels = new ChannelsConfig();
        this.providers = new ProvidersConfig();
        this.gateway = new GatewayConfig();
        this.tools = new ToolsConfig();
        this.socialNetwork = new SocialNetworkConfig();
        this.mcpServers = new MCPServersConfig();
        this.update = new UpdateConfig();
        this.marketplace = new MarketplaceConfig();
        this.externalServices = new ExternalServicesConfig();
        this.team = new TeamConfig();
        this.dreaming = new DreamingConfig();
        this.knowledgeBase = new KnowledgeBaseConfig();
        this.capabilityPacks = new CapabilityPacksConfig();
    }

    // Getters and Setters

    public CapabilityPacksConfig getCapabilityPacks() {
        if (capabilityPacks == null) capabilityPacks = new CapabilityPacksConfig();
        return capabilityPacks;
    }

    public void setCapabilityPacks(CapabilityPacksConfig value) {
        capabilityPacks = value == null ? new CapabilityPacksConfig() : value;
    }

    public void setTeam(TeamConfig team) { this.team = team == null ? new TeamConfig() : team; }

    public DreamingConfig getDreaming() {
        if (dreaming == null) dreaming = new DreamingConfig();
        return dreaming;
    }
    public void setDreaming(DreamingConfig dreaming) {
        this.dreaming = dreaming == null ? new DreamingConfig() : dreaming;
    }

    public KnowledgeBaseConfig getKnowledgeBase() {
        if (knowledgeBase == null) knowledgeBase = new KnowledgeBaseConfig();
        return knowledgeBase;
    }
    public void setKnowledgeBase(KnowledgeBaseConfig knowledgeBase) {
        this.knowledgeBase = knowledgeBase == null ? new KnowledgeBaseConfig() : knowledgeBase;
    }

    @JsonIgnore
    public boolean isAuthEnabled() {
        return (team != null && team.isEnabled() && team.getUsers() != null && !team.getUsers().isEmpty())
                || (gateway != null && gateway.isAuthEnabled());
    }

    public SocialNetworkConfig getSocialNetwork() {
        if (socialNetwork == null) socialNetwork = new SocialNetworkConfig();
        return socialNetwork;
    }

    public MCPServersConfig getMcpServers() {
        if (mcpServers == null) {
            mcpServers = new MCPServersConfig();
        }
        return mcpServers;
    }

    public MarketplaceConfig getMarketplace() {
        if (marketplace == null) {
            marketplace = new MarketplaceConfig();
        }
        return marketplace;
    }

    public ExternalServicesConfig getExternalServices() {
        if (externalServices == null) {
            externalServices = new ExternalServicesConfig();
        }
        return externalServices;
    }

    /**
     * 获取工作空间路径。
     * <p>
     * 自动展开 ~ 为用户主目录。
     *
     * @return 展开后的工作空间绝对路径
     */
    @JsonIgnore
    public String getWorkspacePath() {
        return ConfigLoader.expandHome(agent.getWorkspace());
    }

    /**
     * 获取第一个可用的 API Key。
     *
     * @return API Key，如果没有可用的返回空字符串
     */
    @JsonIgnore
    public String getApiKey() {
        if (providers == null) return "";
        return providers.getFirstValidProvider()
                .map(ProvidersConfig.ProviderConfig::getApiKey)
                .orElse("");
    }

    /**
     * 获取第一个可用 Provider 的 API Base。
     * <p>
     * 与 {@link #getApiKey()} 保持一致，均通过 {@code getFirstValidProvider()} 获取第一个有效 Provider。
     *
     * @return API Base URL，如果没有可用的返回空字符串
     */
    @JsonIgnore
    public String getApiBase() {
        if (providers == null) return "";
        return providers.getFirstValidProvider()
                .map(ProvidersConfig.ProviderConfig::getApiBase)
                .orElse("");
    }

    /**
     * 只校验「用户隔离」相关的安全不变量，供启动路径 fail closed 使用。
     *
     * <p>与 {@link #validate()} 分开的原因：{@code validate()} 还要求已配置 Provider /
     * API Key / 工作空间，那是「能不能干活」的检查；首次启动、纯 CLI 子命令读配置时
     * 这些条件本就不满足，不该因此拒绝加载。而身份碰撞是「数据会不会串号」的检查，
     * 一旦成立就必须在写任何日记之前拒绝启动。</p>
     *
     * <p>背景：{@code Config.validate()} 里的碰撞检查此前<b>没有任何生产调用方</b>——
     * 只有 javadoc 示例和测试引用它，所以「启动时拒绝碰撞配置」实际并未生效，
     * 手改 config.json 或走 CLI 建用户都能把 {@code Alice}/{@code alice} 写进去，
     * 两者折叠到同一个日记目录。本方法由 {@code ConfigLoader.load} 调用补上这个缺口。</p>
     *
     * @return 违反隔离不变量时返回错误说明，否则返回空
     */
    @JsonIgnore
    public Optional<String> isolationViolation() {
        // 仅团队模式启用隔离；未启用团队时没有跨账号共享面，不拦。
        if (team == null || !team.isEnabled() || team.getUsers() == null) {
            return Optional.empty();
        }
        String collision = team.userIdentityCollision();
        return collision == null ? Optional.empty() : Optional.of(collision);
    }

    /**
     * 验证配置的完整性。
     *
     * @return 验证结果，如果有问题则返回错误信息，否则返回空
     */
    @JsonIgnore
    public Optional<String> validate() {
        if (gateway == null || gateway.getHost() == null || gateway.getHost().isBlank()) {
            return Optional.of("Gateway host 未配置");
        }
        if (gateway.getPort() < 1 || gateway.getPort() > 65535) {
            return Optional.of("Gateway port 必须在 1-65535 范围内");
        }
        if (agent == null || agent.getMaxTokens() <= 0 || agent.getMaxToolIterations() <= 0) {
            return Optional.of("Agent maxTokens/maxToolIterations 必须大于 0");
        }
        // 模型分流门禁（需求 FR-02）：仅生图模型不得作为对话模型——它们不接受
        // /chat/completions 对话语义，选成主模型只会在每轮请求时报错。
        if (models != null && models.getDefinitions() != null) {
            for (var entry : models.getDefinitions().entrySet()) {
                var definition = entry.getValue();
                if (definition != null && definition.isResponsesStateful()
                        && definition.getChatProtocol() != com.zl.ai.gladosclaw.providers.LLMProtocol.RESPONSES) {
                    return Optional.of("responses_stateful 仅适用于 Responses 模型：" + entry.getKey());
                }
                if (definition != null && definition.getChatProtocol() == com.zl.ai.gladosclaw.providers.LLMProtocol.RESPONSES) {
                    if (!definition.isChatCapable()) return Optional.of("Responses 不能用于仅图片/视频模型：" + entry.getKey());
                    var provider = providers == null ? null : providers.getByName(definition.getProvider());
                    if (provider == null || provider.getApiBaseOrDefault(ProvidersConfig.getDefaultApiBase(definition.getProvider())) == null
                            || provider.getApiBaseOrDefault(ProvidersConfig.getDefaultApiBase(definition.getProvider())).isBlank()) {
                        return Optional.of("Responses 模型缺少 API Base：" + entry.getKey());
                    }
                }
            }
            for (var chatModelRef : new String[][]{
                    {"agent.model", agent.getModel()},
                    {"agent.subagentModel", agent.getSubagentModel()}}) {
                String label = chatModelRef[0];
                String referenced = chatModelRef[1];
                if (referenced == null || referenced.isBlank()) continue;
                ModelsConfig.ModelDefinition definition = models.getDefinitions().get(referenced.trim());
                if (definition != null && !definition.isChatCapable()) {
                    return Optional.of(label + " 引用了仅生图模型 '" + referenced
                            + "'（type=image）：生图模型不能作为对话模型，请选择 text/multimodal 模型");
                }
            }
        }
        if (providers == null || providers.getProviderNames().isEmpty()) {
            return Optional.of("未配置任何 LLM Provider");
        }
        // 检查是否至少配置了一个 Provider
        if (getApiKey().isEmpty()) {
            return Optional.of("未配置任何 LLM Provider 的 API Key");
        }

        // 检查工作空间路径
        if (!isValidWorkspace()) {
            return Optional.of("工作空间路径未配置");
        }

        // 梦境配置校验（FR-DR-R09）：非法 cron 或安全参数直接拒绝启动
        if (getDreaming() == null) return Optional.of("Dreaming 配置未初始化");
        String dreamingError = getDreaming().validate();
        if (dreamingError != null) {
            return Optional.of(dreamingError);
        }

        // 流式恢复配置校验（需求 §9.4）：未知 mode/transport 或越界数值直接拒绝启动，
        // 而不是运行时静默降级成另一种模式。
        if (providers != null) {
            for (String providerName : providers.getProviderNames()) {
                var providerConfig = providers.getByName(providerName);
                if (providerConfig == null) continue;
                Optional<String> streamError = providerConfig.streamRecoveryViolation();
                if (streamError.isPresent()) {
                    return Optional.of("Provider '" + providerName + "' 的流式恢复配置非法："
                            + streamError.get());
                }
            }
        }

        // 用户隔离身份校验（需求 §13.6 / 验收 §1 P0）：用户名在存储层面必须唯一。
        // 两个仅大小写不同的用户名曾经会被折叠成同一个日记目录，造成跨账号读写共享；
        // 现在保留大小写，因此必须在启动时拒绝这类配置，而不是静默合并历史私有数据。
        if (team != null && team.isEnabled() && team.getUsers() != null) {
            String collision = team.userIdentityCollision();
            if (collision != null) {
                return Optional.of(collision);
            }
        }

        // 知识库向量库/embedding 校验：零配置可启动，仅当用户已尝试填写 url 时才校验格式。
        String storeUrl = getKnowledgeBase().getStore().getUrl();
        if (storeUrl != null && !storeUrl.isBlank()
                && !storeUrl.startsWith("http://") && !storeUrl.startsWith("https://")) {
            return Optional.of("知识库向量库 URL 必须以 http:// 或 https:// 开头");
        }
        String embeddingBaseUrl = getKnowledgeBase().getEmbedding().getBaseUrl();
        if (embeddingBaseUrl != null && !embeddingBaseUrl.isBlank()
                && !embeddingBaseUrl.startsWith("http://") && !embeddingBaseUrl.startsWith("https://")) {
            return Optional.of("知识库 embedding Base URL 必须以 http:// 或 https:// 开头");
        }

        return Optional.empty();
    }

    /**
     * 检查工作空间配置是否有效。
     *
     * @return 工作空间配置有效返回 true，否则返回 false
     */
    private boolean isValidWorkspace() {
        return agent != null &&
                agent.getWorkspace() != null &&
                !agent.getWorkspace().isEmpty();
    }

    /**
     * 创建默认配置。
     *
     * @return 默认配置对象
     */
    public static Config defaultConfig() {
        Config config = new Config();

        // 设置 Agent 默认值
        setAgentDefaults(config);

        // 设置 Gateway 默认值
        setGatewayDefaults(config);

        // 设置 Tools 默认值
        setToolsDefaults(config);

        // 全新安装不预置任何 Provider 与模型定义：样例（example-provider/dashscope 及其模型）
        // 会让用户误以为已经配好，也会在删除后从默认值复活。Provider/model 一律由
        // 用户在 Web 控制台或桌面引导中显式创建。
        return config;
    }

    /**
     * 设置 Agent 默认配置。
     *
     * @param config 配置对象
     */
    private static void setAgentDefaults(Config config) {
        config.getAgent().setWorkspace("~/.glados/workspace");
        // 主模型留空：首次启动尚未配置任何 Provider，填一个样例模型名只会在
        // 首次对话时变成"模型未登记"。由模型管理/引导在用户选定后写入。
        config.getAgent().setModel("");
        config.getAgent().setMaxTokens(16384);
        config.getAgent().setTemperature(0.7);
        config.getAgent().setMaxToolIterations(20);
    }

    /**
     * 设置 Gateway 默认配置。
     *
     * @param config 配置对象
     */
    private static void setGatewayDefaults(Config config) {
        config.getGateway().setHost(GatewayConfig.DEFAULT_ALLOW_HOST);
        config.getGateway().setPort(GatewayConfig.DEFAULT_PORT);
    }

    /**
     * 设置 Tools 默认配置。
     *
     * @param config 配置对象
     */
    private static void setToolsDefaults(Config config) {
        config.getTools().getWeb().getSearch().setMaxResults(5);
    }

    /**
     * 创建配置构建器。
     *
     * @return 配置构建器实例
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * 配置构建器，用于流畅地构建配置对象。
     * <p>
     * 提供链式调用方法设置各项配置，最后调用 build() 方法生成配置对象。
     */
    public static class Builder {
        private final Config config;  // 构建中的配置对象

        /**
         * 构造构建器。
         */
        private Builder() {
            this.config = new Config();
        }

        /**
         * 设置工作空间路径。
         *
         * @param workspace 工作空间路径
         * @return 构建器实例
         */
        public Builder workspace(String workspace) {
            config.getAgent().setWorkspace(workspace);
            return this;
        }

        /**
         * 设置模型名称。
         *
         * @param model 模型名称
         * @return 构建器实例
         */
        public Builder model(String model) {
            config.getAgent().setModel(model);
            return this;
        }

        /**
         * 设置最大 Token 数。
         *
         * @param maxTokens 最大 Token 数
         * @return 构建器实例
         */
        public Builder maxTokens(int maxTokens) {
            config.getAgent().setMaxTokens(maxTokens);
            return this;
        }

        /**
         * 设置温度参数。
         *
         * @param temperature 温度参数
         * @return 构建器实例
         */
        public Builder temperature(double temperature) {
            config.getAgent().setTemperature(temperature);
            return this;
        }

        /**
         * 设置最大工具迭代次数。
         *
         * @param maxIterations 最大工具迭代次数
         * @return 构建器实例
         */
        public Builder maxToolIterations(int maxIterations) {
            config.getAgent().setMaxToolIterations(maxIterations);
            return this;
        }

        /**
         * 设置网关主机地址。
         *
         * @param host 主机地址
         * @return 构建器实例
         */
        public Builder gatewayHost(String host) {
            config.getGateway().setHost(host);
            return this;
        }

        /**
         * 设置网关端口。
         *
         * @param port 端口号
         * @return 构建器实例
         */
        public Builder gatewayPort(int port) {
            config.getGateway().setPort(port);
            return this;
        }

        /**
         * 构建配置对象。
         *
         * @return 配置对象
         */
        public Config build() {
            return config;
        }
    }
}
