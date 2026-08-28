package com.zl.ai.gladosclaw.config;

import com.zl.ai.gladosclaw.evolution.EvolutionConfig;
import com.zl.ai.gladosclaw.agent.AgentConstants;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 全局配置类
 * <p>
 * 定义 GLaDOS 系统中 Agent 的核心行为参数，包括：
 * <ul>
 *   <li>工作空间配置 - Agent 的工作目录路径</li>
 *   <li>模型配置 - LLM 模型选择和参数调优</li>
 *   <li>安全配置 - 命令黑名单和工作空间限制</li>
 *   <li>进化能力 - 反馈收集和 Prompt 优化</li>
 *   <li>多 Agent 协同 - 分布式任务协作</li>
 * </ul>
 * </p>
 *
 * @see EvolutionConfig 进化能力配置
 * @see CollaborationSettings 多 Agent 协同配置
 */
public class AgentConfig {

    /**
     * 工作空间路径
     * <p>Agent 执行文件操作的基础目录，默认为 ~/.glados/workspace</p>
     */
    private String workspace;

    /**
     * LLM 模型标识
     * <p>指定 Agent 使用的语言模型，如 qwen3.5-plus、gpt-4 等</p>
     */
    private String model;

    /**
     * LLM 提供商标识
     * <p>指定模型服务提供商，如 dashscope、openai 等</p>
     */
    private String provider;

    /**
     * 最大 Token 数
     * <p>单次请求的最大 token 数量，默认 16384</p>
     */
    private int maxTokens;

    /**
     * 温度参数
     * <p>控制模型输出的随机性，范围 0.0-1.0，默认 0.7</p>
     */
    private double temperature;

    /**
     * 最大工具迭代次数
     * <p>限制 Agent 调用工具的最大轮次，防止无限循环，默认 20</p>
     */
    private int maxToolIterations;

    /**
     * 最大并行工具调用数
     * <p>单轮内同时执行的工具调用数上限，默认 1 = 串行（等价改造前行为）。
     * 仅显式配置 &gt; 1 才启用工具并行执行。</p>
     */
    private int maxParallelToolCalls = 1;

    /**
     * 同一 Agent 任务中两次 LLM 请求之间的最小间隔（毫秒）。
     * 0 表示不施加客户端固定限速，默认由提供商的实际限流响应决定退避。
     */
    private long llmRequestIntervalMillis = 0;

    /**
     * 心跳检测开关
     * <p>启用后 Agent 会定期发送心跳信号，默认关闭</p>
     */
    private boolean heartbeatEnabled;

    /**
     * 心跳周期（分钟）
     * <p>心跳检测的执行间隔，默认 30 分钟，支持运行时动态调整</p>
     */
    private int heartbeatIntervalMinutes;

    /**
     * 工作空间限制开关
     * <p>启用后 Agent 只能在工作空间内执行文件操作，默认启用</p>
     */
    private boolean restrictToWorkspace;

    /**
     * 上下文压缩开关
     * <p>启用后 Agent 会在对话历史过长时自动压缩上下文摘要，防止超出模型上下文窗口，默认启用</p>
     */
    private boolean compressionEnabled;

    /**
     * 团队省 Token 模式开关
     * <p>启用后团队协作 prompt 采用缓存优化结构（静态前置+动态后置），减少 token 消耗约 30-40%；
     * 关闭后使用完全体 prompt（更详细的上下文和状态信息），agent 协作质量更高但 token 消耗更大。默认启用</p>
     */
    private boolean teamEconomyMode;

    /**
     * 模型思考过程开关
     * <p>启用后支持思考的模型（如 DeepSeek R1、Qwen3-thinking、OpenAI o1）会输出推理过程，默认关闭</p>
     */
    private boolean thinkingEnabled;

    /**
     * 命令黑名单
     * <p>禁止执行的命令列表，为空时使用默认黑名单</p>
     */
    /** 命令黑名单：禁止执行的命令列表 */
    private List<String> commandBlacklist;

    /** 是否启用命令黑名单，默认 true */
    private boolean commandBlacklistEnabled = true;

    /** Unified sandbox and application fallback policy. */
    private AgentSecurityConfig security = new AgentSecurityConfig();

    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean securityExplicit;

    /** LLM 读取超时时间（秒），默认 300（5 分钟） */
    private int readTimeoutSeconds = 300;

    /** Shell 命令执行超时（秒），默认 60 */
    private int execTimeoutSeconds = 60;

    /** Hook 脚本执行超时（秒），默认 30 */
    private int hookTimeoutSeconds = 30;

    /** Node.js 插件桥接超时（秒），默认 30 */
    private int pluginBridgeTimeoutSeconds = 30;

    /** Node.js executable file path; empty uses node from the current process PATH. */
    private String nodeExecutablePath = "";

    /** Python executable path; empty uses python from the current process PATH. */
    private String pythonExecutablePath = "";

    /** MCP 工具调用默认超时（秒），默认 30 */
    private int mcpToolTimeoutSeconds = 30;

    /** 对话压缩后保留的最近消息条数，默认 40 */
    private int compressRetainCount = 40;

    /** 自动压缩触发的历史消息数，默认 50。 */
    private int compressMessageThreshold = AgentConstants.SUMMARIZE_MESSAGE_THRESHOLD;

    /** 自动压缩触发的历史 Token 占上下文窗口的百分比，默认 60。 */
    private int compressTokenPercentage = AgentConstants.SUMMARIZE_TOKEN_PERCENTAGE;

    /** 识图模型名称（用于多模态文件预处理），为空则不启用 */
    @com.fasterxml.jackson.annotation.JsonProperty("visionModel")
    private String visionModel = "";

    /**
     * 进化能力配置
     * <p>包含反馈收集和 Prompt 优化功能配置</p>
     */
    private EvolutionConfig evolution;

    /**
     * 多 Agent 协同配置
     * <p>配置分布式任务协作相关参数</p>
     */
    private CollaborationSettings collaboration;

    /**
     * 多智能体/多团队配置
     * <p>配置持久化智能体和团队管理相关参数</p>
     */
    private MultiAgentSettings multiAgent;

    /**
     * Harness 框架配置
     * <p>智能选型 + 路由相关参数（自动路由开关、默认架构、选型权重等）</p>
     */
    private HarnessSettings harness = new HarnessSettings();

    /**
     * 构造函数，初始化默认配置
     * <p>
     * 默认配置包括：
     * <ul>
     *   <li>工作空间: ~/.glados/workspace</li>
     *   <li>模型: qwen3.5-plus</li>
     *   <li>提供商: dashscope</li>
     *   <li>最大 Token: 16384</li>
     *   <li>温度: 0.7</li>
     *   <li>最大工具迭代: 20 次</li>
     *   <li>工作空间限制: 启用</li>
     * </ul>
     * </p>
     */
    public AgentConfig() {
        this.workspace = "~/.glados/workspace";
        this.model = "";
        this.provider = "";
        this.maxTokens = 16384;
        this.temperature = 0.7;
        this.maxToolIterations = 20;
        this.heartbeatEnabled = false;
        this.heartbeatIntervalMinutes = 30;
        this.restrictToWorkspace = true;
        this.compressionEnabled = true;
        this.teamEconomyMode = true;
        this.thinkingEnabled = false;
        this.commandBlacklist = buildDefaultCommandBlacklist();
        this.security.getApplicationGuard().setCommandBlacklist(this.commandBlacklist);
        this.evolution = new EvolutionConfig();
        this.collaboration = new CollaborationSettings();
        this.multiAgent = new MultiAgentSettings();
    }

    /**
     * 获取工作空间路径
     *
     * @return 工作空间路径
     */
    public String getWorkspace() {
        return workspace;
    }

    /**
     * 设置工作空间路径
     *
     * @param workspace 工作空间路径
     */
    public void setWorkspace(String workspace) {
        this.workspace = workspace;
    }

    /**
     * 获取 LLM 模型标识
     *
     * @return 模型标识
     */
    public String getModel() {
        return model;
    }

    /**
     * 设置 LLM 模型标识
     *
     * @param model 模型标识
     */
    public void setModel(String model) {
        this.model = model;
    }

    /**
     * 获取 LLM 提供商标识
     *
     * @return 提供商标识
     */
    public String getProvider() {
        return provider;
    }

    /**
     * 设置 LLM 提供商标识
     *
     * @param provider 提供商标识
     */
    public void setProvider(String provider) {
        this.provider = provider;
    }

    /**
     * 获取最大 Token 数
     *
     * @return 最大 Token 数
     */
    public int getMaxTokens() {
        return maxTokens;
    }

    /**
     * 设置最大 Token 数
     *
     * @param maxTokens 最大 Token 数
     */
    public void setMaxTokens(int maxTokens) {
        this.maxTokens = maxTokens;
    }

    /**
     * 获取温度参数
     *
     * @return 温度参数值
     */
    public double getTemperature() {
        return temperature;
    }

    /**
     * 设置温度参数
     *
     * @param temperature 温度参数值，范围 0.0-1.0
     */
    public void setTemperature(double temperature) {
        this.temperature = temperature;
    }

    /**
     * 获取最大工具迭代次数
     *
     * @return 最大迭代次数
     */
    public int getMaxToolIterations() {
        return maxToolIterations;
    }

    /**
     * 设置最大工具迭代次数
     *
     * @param maxToolIterations 最大迭代次数
     */
    public void setMaxToolIterations(int maxToolIterations) {
        this.maxToolIterations = maxToolIterations;
    }

    /**
     * 获取最大并行工具调用数。
     *
     * @return 最大并行度（>=1）
     */
    public int getMaxParallelToolCalls() {
        return maxParallelToolCalls > 0 ? maxParallelToolCalls : 1;
    }

    /**
     * 设置最大并行工具调用数。
     *
     * @param maxParallelToolCalls 最大并行度，非法值（<=0）自动归一为 1
     */
    public void setMaxParallelToolCalls(int maxParallelToolCalls) {
        this.maxParallelToolCalls = Math.max(1, maxParallelToolCalls);
    }

    public long getLlmRequestIntervalMillis() {
        return Math.max(0, llmRequestIntervalMillis);
    }

    public void setLlmRequestIntervalMillis(long llmRequestIntervalMillis) {
        this.llmRequestIntervalMillis = Math.max(0, llmRequestIntervalMillis);
    }

    /**
     * 检查心跳检测是否启用
     *
     * @return 启用时返回 true
     */
    public boolean isHeartbeatEnabled() {
        return heartbeatEnabled;
    }

    /**
     * 设置心跳检测开关
     *
     * @param heartbeatEnabled 是否启用心跳检测
     */
    public void setHeartbeatEnabled(boolean heartbeatEnabled) {
        this.heartbeatEnabled = heartbeatEnabled;
    }

    /**
     * 获取心跳周期间隔（分钟）
     *
     * @return 心跳间隔分钟数
     */
    public int getHeartbeatIntervalMinutes() {
        return heartbeatIntervalMinutes;
    }

    /**
     * 设置心跳周期间隔（分钟）
     *
     * @param heartbeatIntervalMinutes 心跳间隔分钟数（1-1440）
     */
    public void setHeartbeatIntervalMinutes(int heartbeatIntervalMinutes) {
        this.heartbeatIntervalMinutes = Math.max(1, Math.min(1440, heartbeatIntervalMinutes));
    }

    /**
     * 检查工作空间限制是否启用
     *
     * @return 启用时返回 true
     */
    public boolean isRestrictToWorkspace() {
        return restrictToWorkspace;
    }

    /**
     * 设置工作空间限制开关
     *
     * @param restrictToWorkspace 是否启用工作空间限制
     */
    public void setRestrictToWorkspace(boolean restrictToWorkspace) {
        this.restrictToWorkspace = restrictToWorkspace;
        if (!securityExplicit) {
            this.security.setAllowWorkspaceOutsideAccess(!restrictToWorkspace);
            this.security.setSandboxMode(restrictToWorkspace
                    ? com.zl.ai.gladosclaw.security.SandboxMode.WORKSPACE_WRITE
                    : com.zl.ai.gladosclaw.security.SandboxMode.DANGER_FULL_ACCESS);
        }
    }

    /**
     * 检查上下文压缩是否启用
     *
     * @return 启用时返回 true
     */
    public boolean isCompressionEnabled() {
        return compressionEnabled;
    }

    /**
     * 设置上下文压缩开关
     *
     * @param compressionEnabled 是否启用上下文压缩
     */
    public void setCompressionEnabled(boolean compressionEnabled) {
        this.compressionEnabled = compressionEnabled;
    }

    /**
     * 检查团队省 Token 模式是否启用
     *
     * @return 启用时返回 true（默认）
     */
    public boolean isTeamEconomyMode() {
        return teamEconomyMode;
    }

    /**
     * 设置团队省 Token 模式开关
     *
     * @param teamEconomyMode true=省Token模式，false=完全体模式
     */
    public void setTeamEconomyMode(boolean teamEconomyMode) {
        this.teamEconomyMode = teamEconomyMode;
    }

    /**
     * 检查模型思考过程是否启用
     *
     * @return 启用时返回 true
     */
    public boolean isThinkingEnabled() {
        return thinkingEnabled;
    }

    /**
     * 设置模型思考过程开关
     *
     * @param thinkingEnabled 是否启用模型思考过程
     */
    public void setThinkingEnabled(boolean thinkingEnabled) {
        this.thinkingEnabled = thinkingEnabled;
    }

    /**
     * 获取命令黑名单
     *
     * @return 命令黑名单列表
     */
    public List<String> getCommandBlacklist() {
        // 若列表为空则回退到默认黑名单，确保旧配置升级后不会丢失保护
        if (commandBlacklist == null || commandBlacklist.isEmpty()) {
            return buildDefaultCommandBlacklist();
        }
        return commandBlacklist;
    }

    /**
     * 设置命令黑名单
     *
     * @param commandBlacklist 命令黑名单列表
     */
    public void setCommandBlacklist(List<String> commandBlacklist) {
        this.commandBlacklist = commandBlacklist;
        this.security.getApplicationGuard().setCommandBlacklist(getCommandBlacklist());
    }

    public boolean isCommandBlacklistEnabled() {
        return commandBlacklistEnabled;
    }

    public void setCommandBlacklistEnabled(boolean commandBlacklistEnabled) {
        this.commandBlacklistEnabled = commandBlacklistEnabled;
        this.security.getApplicationGuard().setCommandBlacklistEnabled(commandBlacklistEnabled);
    }

    /** Returns the unified security policy used by runtime components. */
    public AgentSecurityConfig getSecurity() {
        if (security == null) security = new AgentSecurityConfig();
        return security;
    }

    /**
     * New security settings take precedence over legacy flat fields.  Legacy
     * fields remain serialized/readable so existing config files and clients
     * continue to work during migration.
     */
    public void setSecurity(AgentSecurityConfig security) {
        this.securityExplicit = true;
        this.security = security == null ? new AgentSecurityConfig() : security;
        this.restrictToWorkspace = this.security.isRestricted();
        this.commandBlacklistEnabled = this.security.getApplicationGuard().isCommandBlacklistEnabled();
        this.commandBlacklist = this.security.getApplicationGuard().getCommandBlacklist();
    }

    public int getReadTimeoutSeconds() {
        return readTimeoutSeconds > 0 ? readTimeoutSeconds : 300;
    }

    public void setReadTimeoutSeconds(int readTimeoutSeconds) {
        this.readTimeoutSeconds = readTimeoutSeconds;
    }

    public int getExecTimeoutSeconds() {
        return execTimeoutSeconds > 0 ? execTimeoutSeconds : 60;
    }
    public void setExecTimeoutSeconds(int execTimeoutSeconds) {
        this.execTimeoutSeconds = execTimeoutSeconds;
    }

    public int getHookTimeoutSeconds() {
        return hookTimeoutSeconds > 0 ? hookTimeoutSeconds : 30;
    }
    public void setHookTimeoutSeconds(int hookTimeoutSeconds) {
        this.hookTimeoutSeconds = hookTimeoutSeconds;
    }

    public int getPluginBridgeTimeoutSeconds() {
        return pluginBridgeTimeoutSeconds > 0 ? pluginBridgeTimeoutSeconds : 30;
    }
    public void setPluginBridgeTimeoutSeconds(int pluginBridgeTimeoutSeconds) {
        this.pluginBridgeTimeoutSeconds = pluginBridgeTimeoutSeconds;
    }

    public String getNodeExecutablePath() {
        return nodeExecutablePath == null ? "" : nodeExecutablePath.trim();
    }

    public void setNodeExecutablePath(String nodeExecutablePath) {
        this.nodeExecutablePath = nodeExecutablePath == null ? "" : nodeExecutablePath.trim();
    }

    public String getPythonExecutablePath() {
        return pythonExecutablePath == null ? "" : pythonExecutablePath.trim();
    }

    public void setPythonExecutablePath(String pythonExecutablePath) {
        this.pythonExecutablePath = pythonExecutablePath == null ? "" : pythonExecutablePath.trim();
    }

    public int getMcpToolTimeoutSeconds() {
        return mcpToolTimeoutSeconds > 0 ? mcpToolTimeoutSeconds : 30;
    }
    public void setMcpToolTimeoutSeconds(int mcpToolTimeoutSeconds) {
        this.mcpToolTimeoutSeconds = mcpToolTimeoutSeconds;
    }

    public int getCompressRetainCount() {
        return compressRetainCount > 0 ? compressRetainCount : 40;
    }
    public void setCompressRetainCount(int compressRetainCount) {
        this.compressRetainCount = compressRetainCount;
    }

    public int getCompressMessageThreshold() {
        return compressMessageThreshold > 0
                ? compressMessageThreshold : AgentConstants.SUMMARIZE_MESSAGE_THRESHOLD;
    }

    public void setCompressMessageThreshold(int compressMessageThreshold) {
        this.compressMessageThreshold = compressMessageThreshold;
    }

    public int getCompressTokenPercentage() {
        return compressTokenPercentage > 0 && compressTokenPercentage <= 100
                ? compressTokenPercentage : AgentConstants.SUMMARIZE_TOKEN_PERCENTAGE;
    }

    public void setCompressTokenPercentage(int compressTokenPercentage) {
        this.compressTokenPercentage = compressTokenPercentage;
    }

    public String getVisionModel() { return visionModel != null ? visionModel : ""; }
    public void setVisionModel(String visionModel) { this.visionModel = visionModel; }

    /**
     * 获取进化能力配置
     *
     * @return 进化能力配置对象
     */
    public EvolutionConfig getEvolution() {
        return evolution;
    }

    /**
     * 设置进化能力配置
     *
     * @param evolution 进化能力配置对象
     */
    public void setEvolution(EvolutionConfig evolution) {
        this.evolution = evolution;
    }

    /**
     * 检查是否启用反馈收集。
     *
     * @return 启用时返回 true
     */
    public boolean isFeedbackEnabled() {
        return evolution != null && evolution.isFeedbackEnabled();
    }

    /**
     * 检查是否启用 Prompt 优化。
     *
     * @return 启用时返回 true
     */
    public boolean isPromptOptimizationEnabled() {
        return evolution != null && evolution.isPromptOptimizationEnabled();
    }
    
    /**
     * 获取多 Agent 协同配置
     *
     * @return 协同配置对象
     */
    public CollaborationSettings getCollaboration() {
        return collaboration;
    }

    /**
     * 设置多 Agent 协同配置
     *
     * @param collaboration 协同配置对象
     */
    public void setCollaboration(CollaborationSettings collaboration) {
        this.collaboration = collaboration;
    }

    /**
     * 获取多智能体/多团队配置
     *
     * @return 多智能体配置对象
     */
    public MultiAgentSettings getMultiAgent() {
        return multiAgent;
    }

    /**
     * 设置多智能体/多团队配置
     *
     * @param multiAgent 多智能体配置对象
     */
    public void setMultiAgent(MultiAgentSettings multiAgent) {
        this.multiAgent = multiAgent;
    }

    /**
     * 获取 Harness 框架配置。
     */
    public HarnessSettings getHarness() {
        return harness;
    }

    /**
     * 设置 Harness 框架配置。
     */
    public void setHarness(HarnessSettings harness) {
        this.harness = harness;
    }

    /**
     * Harness 框架配置（智能选型 + 路由）。
     */
    public static class HarnessSettings {

        /** 是否启用 Harness 模块，默认启用 */
        private boolean enabled = true;

        /** 是否启用团队任务自动选型路由（默认关闭，避免干扰日常群聊） */
        private boolean autoRouteEnabled = false;

        /** 自动路由的最低置信度阈值 */
        private double autoRouteConfidenceThreshold = 0.6;

        /** 可选：固定架构（LOOP/GRAPH/MICROKERNEL/MULTI_AGENT）；为空则动态选型 */
        private String defaultArchitecture;

        /** 微内核 Worker 池大小，默认 4 */
        private int workerPoolSize = 4;

        /** 微内核 token 预算，0=不限制 */
        private long budgetTokens = 0;

        /** 选型器权重覆盖（key=权重名, value=权重） */
        private Map<String, Double> selectorWeights = new HashMap<>();

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAutoRouteEnabled() { return autoRouteEnabled; }
        public void setAutoRouteEnabled(boolean autoRouteEnabled) { this.autoRouteEnabled = autoRouteEnabled; }
        public double getAutoRouteConfidenceThreshold() { return autoRouteConfidenceThreshold; }
        public void setAutoRouteConfidenceThreshold(double autoRouteConfidenceThreshold) { this.autoRouteConfidenceThreshold = autoRouteConfidenceThreshold; }
        public String getDefaultArchitecture() { return defaultArchitecture; }
        public void setDefaultArchitecture(String defaultArchitecture) { this.defaultArchitecture = defaultArchitecture; }
        public int getWorkerPoolSize() { return workerPoolSize; }
        public void setWorkerPoolSize(int workerPoolSize) { this.workerPoolSize = workerPoolSize; }
        public long getBudgetTokens() { return budgetTokens; }
        public void setBudgetTokens(long budgetTokens) { this.budgetTokens = budgetTokens; }
        public Map<String, Double> getSelectorWeights() { return selectorWeights; }
        public void setSelectorWeights(Map<String, Double> selectorWeights) { this.selectorWeights = selectorWeights; }
    }
    
    /**
     * 检查是否启用多Agent协同。
     *
     * @return 启用时返回 true
     */
    public boolean isCollaborationEnabled() {
        return collaboration != null && collaboration.isEnabled();
    }
    
    /**
     * 多 Agent 协同配置类
     * <p>
     * 定义多 Agent 协作时的行为参数，包括：
     * <ul>
     *   <li>协同开关 - 控制是否启用多 Agent 协作</li>
     *   <li>轮次限制 - 控制协作对话的最大轮次</li>
     *   <li>共识阈值 - 控制达成共识的最低置信度</li>
     *   <li>超时设置 - 控制协作任务的最大执行时间</li>
     *   <li>角色模板 - 预定义的 Agent 角色配置</li>
     * </ul>
     * </p>
     */
    public static class CollaborationSettings {

        /**
         * 协同能力开关
         * <p>默认启用</p>
         */
        private boolean enabled = true;

        /**
         * 默认最大协作轮次
         * <p>限制单次协作任务的对话轮数，默认 3 轮</p>
         */
        private int defaultMaxRounds = 3;

        /**
         * 默认共识阈值
         * <p>Agent 达成共识所需的最低置信度，范围 0.0-1.0，默认 0.6</p>
         */
        private double defaultConsensusThreshold = 0.6;

        /**
         * 协同超时时间（毫秒）
         * <p>0 表示不限制超时</p>
         */
        private long timeoutMs = 0;

        /**
         * 预定义角色模板映射
         * <p>按场景分类的角色模板，key 为场景名称，value 为角色模板列表</p>
         */
        private Map<String, List<RoleTemplate>> roleTemplates = new HashMap<>();
        
        /**
         * 检查协同能力是否启用
         *
         * @return 启用时返回 true
         */
        public boolean isEnabled() {
            return enabled;
        }

        /**
         * 设置协同能力开关
         *
         * @param enabled 是否启用协同能力
         */
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /**
         * 获取默认最大协作轮次
         *
         * @return 最大轮次数
         */
        public int getDefaultMaxRounds() {
            return defaultMaxRounds;
        }

        /**
         * 设置默认最大协作轮次
         *
         * @param defaultMaxRounds 最大轮次数
         */
        public void setDefaultMaxRounds(int defaultMaxRounds) {
            this.defaultMaxRounds = defaultMaxRounds;
        }

        /**
         * 获取默认共识阈值
         *
         * @return 共识阈值
         */
        public double getDefaultConsensusThreshold() {
            return defaultConsensusThreshold;
        }

        /**
         * 设置默认共识阈值
         *
         * @param defaultConsensusThreshold 共识阈值，范围 0.0-1.0
         */
        public void setDefaultConsensusThreshold(double defaultConsensusThreshold) {
            this.defaultConsensusThreshold = defaultConsensusThreshold;
        }

        /**
         * 获取协同超时时间
         *
         * @return 超时时间（毫秒），0 表示不限制
         */
        public long getTimeoutMs() {
            return timeoutMs;
        }

        /**
         * 设置协同超时时间
         *
         * @param timeoutMs 超时时间（毫秒），0 表示不限制
         */
        public void setTimeoutMs(long timeoutMs) {
            this.timeoutMs = timeoutMs;
        }

        /**
         * 获取预定义角色模板映射
         *
         * @return 角色模板映射
         */
        public Map<String, List<RoleTemplate>> getRoleTemplates() {
            return roleTemplates;
        }

        /**
         * 设置预定义角色模板映射
         *
         * @param roleTemplates 角色模板映射
         */
        public void setRoleTemplates(Map<String, List<RoleTemplate>> roleTemplates) {
            this.roleTemplates = roleTemplates;
        }
    }
    
    /**
     * 角色模板定义类
     * <p>
     * 定义 Agent 在协作中扮演的角色，包括：
     * <ul>
     *   <li>角色名称 - 标识角色的唯一名称</li>
     *   <li>角色提示词 - 定义角色行为的系统提示</li>
     *   <li>模型配置 - 角色使用的特定模型（可选）</li>
     * </ul>
     * </p>
     */
    public static class RoleTemplate {

        /**
         * 角色名称
         */
        private String name;

        /**
         * 角色系统提示词
         * <p>定义角色的行为模式和响应风格</p>
         */
        private String prompt;

        /**
         * 角色使用的模型标识（可选）
         * <p>为空时使用全局默认模型</p>
         */
        private String model;

        /**
         * 默认构造函数
         */
        public RoleTemplate() {}

        /**
         * 构造函数
         *
         * @param name  角色名称
         * @param prompt 角色系统提示词
         */
        public RoleTemplate(String name, String prompt) {
            this.name = name;
            this.prompt = prompt;
        }

        /**
         * 获取角色名称
         *
         * @return 角色名称
         */
        public String getName() {
            return name;
        }

        /**
         * 设置角色名称
         *
         * @param name 角色名称
         */
        public void setName(String name) {
            this.name = name;
        }

        /**
         * 获取角色系统提示词
         *
         * @return 系统提示词
         */
        public String getPrompt() {
            return prompt;
        }

        /**
         * 设置角色系统提示词
         *
         * @param prompt 系统提示词
         */
        public void setPrompt(String prompt) {
            this.prompt = prompt;
        }

        /**
         * 获取角色使用的模型标识
         *
         * @return 模型标识，可能为 null
         */
        public String getModel() {
            return model;
        }

        /**
         * 设置角色使用的模型标识
         *
         * @param model 模型标识
         */
        public void setModel(String model) {
            this.model = model;
        }
    }

    /**
     * 多智能体/多团队配置类
     * <p>
     * 定义持久化智能体和团队的存储与行为参数，包括：
     * <ul>
     *   <li>存储目录 - 智能体和团队 JSON 文件的相对路径</li>
     *   <li>消息队列 - 智能体间消息队列配置</li>
     * </ul>
     * </p>
     */
    public static class MultiAgentSettings {

        /** 智能体定义存储目录（相对于工作空间），默认 "agents" */
        private String agentsDir = "agents";

        /** 团队定义存储目录（相对于工作空间），默认 "teams" */
        private String teamsDir = "teams";

        /** 智能体消息轮询间隔（毫秒），默认 1000 */
        private long pollIntervalMs = 1000;

        /** 最大并发智能体数，默认 10 */
        private int maxConcurrentAgents = 10;

        /** 消息队列最大深度，默认 500 */
        private int maxQueueSize = 500;

        public String getAgentsDir() { return agentsDir; }
        public void setAgentsDir(String agentsDir) { this.agentsDir = agentsDir; }

        public String getTeamsDir() { return teamsDir; }
        public void setTeamsDir(String teamsDir) { this.teamsDir = teamsDir; }

        public long getPollIntervalMs() { return pollIntervalMs; }
        public void setPollIntervalMs(long pollIntervalMs) { this.pollIntervalMs = pollIntervalMs; }

        public int getMaxConcurrentAgents() { return maxConcurrentAgents; }
        public void setMaxConcurrentAgents(int maxConcurrentAgents) { this.maxConcurrentAgents = maxConcurrentAgents; }

        public int getMaxQueueSize() { return maxQueueSize; }
        public void setMaxQueueSize(int maxQueueSize) { this.maxQueueSize = maxQueueSize; }
    }

    // ==================== 默认命令黑名单 ====================

    /**
     * 构建默认的高危命令黑名单（系统保留）。
     * 使用纯文本关键词，用户无需编写正则表达式。
     *
     * 匹配规则：每个关键词会在词边界处自动匹配。
     * 例如输入 "rm" 会阻止所有以 rm 开头的命令（rm -rf、rm file.txt 等），
     * 但不会误匹配 "xterm" 或 "format"。
     */
    private static List<String> buildDefaultCommandBlacklist() {
        List<String> list = new ArrayList<>();

        // --- 文件/目录删除（系统保留，workspace 内可豁免）---
        list.add("rm");          // 兜底：匹配所有 rm 开头的命令
        list.add("rm -rf");
        list.add("rm -r");
        list.add("rmdir");       // 兜底：匹配所有 rmdir 开头的命令
        list.add("rmdir /s");
        list.add("rmdir /q");
        list.add("del");         // 兜底：匹配所有 del 开头的命令
        list.add("del /f");
        list.add("del /q");
        list.add("del /s");

        // --- 磁盘操作（系统保留，不可豁免）---
        list.add("format");
        list.add("mkfs");
        list.add("diskpart");
        list.add("fdisk");
        list.add("dd if=");

        // --- 系统操作（系统保留，不可豁免）---
        list.add("shutdown");
        list.add("reboot");
        list.add("poweroff");
        list.add("halt");
        list.add("init 0");
        list.add("init 6");

        // --- Fork 炸弹（系统保留，不可豁免）---
        list.add(":(){ :|:& };:");

        // --- 权限提升（系统保留，不可豁免）---
        list.add("sudo");
        list.add("su ");
        // 注意："su " 后面带空格，避免误匹配 "sudo"

        // --- 进程终止（系统保留，不可豁免）---
        list.add("killall -9");
        list.add("pkill -9");
        list.add("taskkill /f");

        // --- 定时任务（系统保留，不可豁免）---
        list.add("crontab -r");

        // --- 环境变量篡改（系统保留，不可豁免）---
        list.add("LD_PRELOAD");
        list.add("chattr");

        // --- 内核模块（系统保留，不可豁免）---
        list.add("insmod");
        list.add("rmmod");
        list.add("modprobe");

        // --- 网络管道攻击（系统保留，不可豁免）---
        list.add("curl | sh");
        list.add("curl | bash");
        list.add("wget | sh");
        list.add("wget | bash");

        // --- 配置文件保护（系统保留，不可豁免）---
        list.add(".glados/config.json");
        list.add(".glados/.env");

        return list;
    }
}
