package com.zl.ai.gladosclaw.config;

import com.zl.ai.gladosclaw.evolution.EvolutionConfig;
import com.zl.ai.gladosclaw.agent.AgentConstants;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import com.zl.ai.gladosclaw.execution.ExecBackend;
import com.zl.ai.gladosclaw.execution.WslWorkingDirectoryMode;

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

    /** LLM 读取超时默认值（秒）；字段默认值与非法值兜底共用，避免两处字面量漂移（QUAL-P2-12）。 */
    public static final int DEFAULT_READ_TIMEOUT_SECONDS = 300;
    public static final int DEFAULT_EXEC_TIMEOUT_SECONDS = 60;
    public static final int DEFAULT_HOOK_TIMEOUT_SECONDS = 30;
    public static final int DEFAULT_PLUGIN_BRIDGE_TIMEOUT_SECONDS = 30;
    public static final int DEFAULT_MCP_TOOL_TIMEOUT_SECONDS = 30;
    public static final int DEFAULT_SUBAGENT_EXECUTION_TIMEOUT_MINUTES = 20;
    public static final int DEFAULT_HEARTBEAT_INTERVAL_MINUTES = 30;
    public static final int DEFAULT_COMPRESS_RETAIN_COUNT = 40;
    public static final int DEFAULT_VISION_CONTEXT_RETENTION_COUNT = 3;

    /**
     * 工作空间路径
     * <p>Agent 执行文件操作的基础目录，默认为 ~/.glados/workspace</p>
     */
    @Getter
    @Setter
    private String workspace;

    /**
     * LLM 模型标识
     * <p>指定 Agent 使用的语言模型，如 qwen3.5-plus、gpt-4 等</p>
     */
    @Getter
    @Setter
    private String model;

    /**
     * LLM 提供商标识
     * <p>指定模型服务提供商，如 dashscope、openai 等</p>
     */
    @Getter
    @Setter
    private String provider;

    /**
     * 最大 Token 数
     * <p>单次请求的最大 token 数量，默认 16384</p>
     */
    @Getter
    @Setter
    private int maxTokens;

    /**
     * 温度参数
     * <p>控制模型输出的随机性，范围 0.0-1.0，默认 0.7</p>
     */
    @Getter
    @Setter
    private double temperature;

    /**
     * 最大工具迭代次数
     * <p>限制 Agent 调用工具的最大轮次，防止无限循环，默认 20</p>
     */
    @Getter
    @Setter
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
     * AI 主动检查开关（内部配置键保持 heartbeatEnabled 兼容）
     * <p>启用后 Agent 会按周期主动检查工作区和待办事项，默认关闭</p>
     */
    @Getter
    @Setter
    private boolean heartbeatEnabled;

    /**
     * AI 主动检查周期（分钟）
     * <p>主动检查的执行间隔，默认 30 分钟，支持运行时动态调整</p>
     */
    @Getter
    private int heartbeatIntervalMinutes;

    /**
     * 工作空间限制开关
     * <p>启用后 Agent 只能在工作空间内执行文件操作，默认启用</p>
     */
    @Getter
    private boolean restrictToWorkspace;

    /**
     * 上下文压缩开关
     * <p>启用后 Agent 会在对话历史过长时自动压缩上下文摘要，防止超出模型上下文窗口，默认启用</p>
     */
    @Getter
    @Setter
    private boolean compressionEnabled;

    /**
     * 团队省 Token 模式开关
     * <p>启用后团队协作 prompt 采用缓存优化结构（静态前置+动态后置），减少 token 消耗约 30-40%；
     * 关闭后使用完全体 prompt（更详细的上下文和状态信息），agent 协作质量更高但 token 消耗更大。默认启用</p>
     */
    @Getter
    @Setter
    private boolean teamEconomyMode;

    /**
     * 模型思考过程开关
     * <p>启用后支持思考的模型（如 DeepSeek R1、Qwen3-thinking、OpenAI o1）会输出推理过程，默认关闭</p>
     */
    @Getter
    @Setter
    private boolean thinkingEnabled;

    /** Primary conversation reasoning level; the active model route validates it. */
    private String thinkingLevel = ReasoningLevels.DEFAULT;

    /** Optional independent subagent switch. Null preserves the legacy inherit-primary behavior. */
    @Getter
    @Setter
    @com.fasterxml.jackson.annotation.JsonProperty("subagentThinkingEnabled")
    private Boolean subagentThinkingEnabled;

    /** Optional independent subagent reasoning level; blank inherits the primary level. */
    @com.fasterxml.jackson.annotation.JsonProperty("subagentThinkingLevel")
    private String subagentThinkingLevel = "";

    /**
     * 命令黑名单
     * <p>禁止执行的命令列表，为空时使用默认黑名单</p>
     */
    /** 命令黑名单：禁止执行的命令列表 */
    private List<String> commandBlacklist;

    /** 是否启用命令黑名单，默认 true */
    @Getter
    private boolean commandBlacklistEnabled = true;

    /** Unified sandbox and application fallback policy. */
    private AgentSecurityConfig security = new AgentSecurityConfig();

    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean securityExplicit;

    /** LLM 读取超时时间（秒），默认 300（5 分钟） */
    @Setter
    private int readTimeoutSeconds = DEFAULT_READ_TIMEOUT_SECONDS;

    /** Shell 命令执行超时（秒），默认 60 */
    @Setter
    private int execTimeoutSeconds = DEFAULT_EXEC_TIMEOUT_SECONDS;

    /** Hook 脚本执行超时（秒），默认 30 */
    @Setter
    private int hookTimeoutSeconds = DEFAULT_HOOK_TIMEOUT_SECONDS;

    /** Node.js 插件桥接超时（秒），默认 30 */
    @Setter
    private int pluginBridgeTimeoutSeconds = DEFAULT_PLUGIN_BRIDGE_TIMEOUT_SECONDS;

    /** Maximum wall-clock execution time for newly started subagents, excluding queue time. */
    @Setter
    private int subagentMaxExecutionMinutes = DEFAULT_SUBAGENT_EXECUTION_TIMEOUT_MINUTES;

    /** Node.js executable file path; empty uses node from the current process PATH. */
    private String nodeExecutablePath = "";

    /** Python executable path; empty uses python from the current process PATH. */
    private String pythonExecutablePath = "";

    /** Windows command backend policy; non-Windows platforms retain their native shell. */
    private ExecBackend execBackend = ExecBackend.AUTO;

    /** Optional WSL distribution; blank means the detected default distribution. */
    private String wslDistribution = "";

    /** Initial path mapping policy. AUTO is currently the only supported value. */
    private WslWorkingDirectoryMode wslWorkingDirectoryMode = WslWorkingDirectoryMode.AUTO;

    /** MCP 工具调用默认超时（秒），默认 30 */
    @Setter
    private int mcpToolTimeoutSeconds = DEFAULT_MCP_TOOL_TIMEOUT_SECONDS;

    /** 对话压缩后保留的最近消息条数，默认 40 */
    @Setter
    private int compressRetainCount = DEFAULT_COMPRESS_RETAIN_COUNT;

    /** 对话压缩摘要详细程度：CONCISE、BALANCED 或 DETAILED。 */
    @Setter
    private String compressIntensity = AgentConstants.DEFAULT_COMPRESSION_INTENSITY;

    /** 自动压缩触发的历史 Token 占上下文窗口的百分比，默认 60。 */
    @Setter
    private int compressTokenPercentage = AgentConstants.SUMMARIZE_TOKEN_PERCENTAGE;

    /**
     * 自动压缩调度模式：sync（默认，达到阈值即在发起本轮采样前同步压缩）/
     * async（回退旧的轮次后异步压缩）。
     */
    @Setter
    private String compressionMode = "sync";

    /** 同步压缩整体超时（秒），默认 120；超时视为失败并继续本轮原历史。 */
    @Setter
    private int compressionTimeoutSeconds = 120;

    /**
     * 是否启用 MidTurn 压缩：工具循环在单轮内部把上下文撑到窗口上限时，
     * 对旧消息做摘要并就地重建本轮请求上下文（不改写 session 历史）。
     * 默认开启，失败一律降级为纯预算裁剪；配置为 false 时只保留 PreTurn 压缩。
     * 该开关由 MidTurnCompactor 每次判定动态读取，配置保存后无需重建组件即可生效。
     */
    @Getter
    @Setter
    private boolean compressionMidTurnEnabled = true;

    /** MidTurn 触发阈值（上下文窗口占比），默认 85%。 */
    public static final int DEFAULT_MID_TURN_TRIGGER_PERCENTAGE = 85;

    /** 识图模型名称（用于多模态文件预处理），为空则不启用 */
    @Setter
    @com.fasterxml.jackson.annotation.JsonProperty("visionModel")
    private String visionModel = "";

    /**
     * 生图成本自动放行阈值（元/次，D2-b）：单次 generate_image 预估成本 ≤ 该阈值时自动放行不弹窗；
     * 默认 0 = 一律人工确认（安全第一）。用户主动调高后自负成本。
     */
    @Setter
    @com.fasterxml.jackson.annotation.JsonProperty("imageAutoApproveCost")
    private double imageAutoApproveCost = 0.0;

    /**
     * 视频成本自动放行阈值（元/次，VGI-18）：单次 generate_video 预估成本 ≤ 该阈值时
     * 自动放行不弹窗；默认 0 = 一律人工确认（视频按秒计费，成本远高于生图，安全第一）。
     */
    @Setter
    @com.fasterxml.jackson.annotation.JsonProperty("videoAutoApproveCost")
    private double videoAutoApproveCost = 0.0;

    /**
     * vision 上下文保留的最近生成图张数（D9/IGF-06）：只保留最近 N 张生成图进入多模态上下文，
     * 更早的仍剥掉以控制 token/成本；默认 3（对应 1~3 的推荐口径）。
     */
    @Setter
    @com.fasterxml.jackson.annotation.JsonProperty("visionContextRetentionCount")
    private int visionContextRetentionCount = DEFAULT_VISION_CONTEXT_RETENTION_COUNT;

    /** Model used by newly created subagents; blank means inherit the primary model. */
    @com.fasterxml.jackson.annotation.JsonProperty("subagentModel")
    private String subagentModel = "";

    /** Desktop-only primary model failover. Web requests do not send this policy. */
    @com.fasterxml.jackson.annotation.JsonProperty("desktopModelRouting")
    private DesktopModelRoutingConfig desktopModelRouting = new DesktopModelRoutingConfig();

    /** 保留用于旧配置兼容；当前 ask_user Web/CLI 问询固定 5 分钟超时。 */
    @com.fasterxml.jackson.annotation.JsonProperty("questionTimeoutMinutes")
    private int questionTimeoutMinutes = 5;

    /** 是否允许 Agent 通过 ask_user 工具向用户发起阻塞式问询，默认开启。 */
    @Getter
    @Setter
    @com.fasterxml.jackson.annotation.JsonProperty("askUserEnabled")
    private boolean askUserEnabled = true;

    /**
     * 进化能力配置
     * <p>包含反馈收集和 Prompt 优化功能配置</p>
     */
    @Getter
    @Setter
    private EvolutionConfig evolution;

    /**
     * 多 Agent 协同配置
     * <p>配置分布式任务协作相关参数</p>
     */
    @Getter
    @Setter
    private CollaborationSettings collaboration;

    /**
     * 多智能体/多团队配置
     * <p>配置持久化智能体和团队管理相关参数</p>
     */
    @Getter
    @Setter
    private MultiAgentSettings multiAgent;

    /**
     * Harness 框架配置
     * <p>智能选型 + 路由相关参数（自动路由开关、默认架构、选型权重等）</p>
     */
    @Getter
    @Setter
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
        this.heartbeatIntervalMinutes = DEFAULT_HEARTBEAT_INTERVAL_MINUTES;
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
     * 设置 AI 主动检查周期间隔（分钟）
     *
     * @param heartbeatIntervalMinutes 主动检查间隔分钟数（1-1440）
     */
    public void setHeartbeatIntervalMinutes(int heartbeatIntervalMinutes) {
        this.heartbeatIntervalMinutes = Math.max(1, Math.min(1440, heartbeatIntervalMinutes));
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
            this.security.setFileAccess(restrictToWorkspace
                    ? AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY
                    : AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
            this.security.setSandboxMode(restrictToWorkspace
                    ? com.zl.ai.gladosclaw.security.SandboxMode.WORKSPACE_WRITE
                    : com.zl.ai.gladosclaw.security.SandboxMode.DANGER_FULL_ACCESS);
        }
    }

    public String getThinkingLevel() {
        String level = ReasoningLevels.normalize(thinkingLevel);
        return level.isBlank() ? ReasoningLevels.DEFAULT : level;
    }

    public void setThinkingLevel(String thinkingLevel) {
        String normalized = ReasoningLevels.normalize(thinkingLevel);
        this.thinkingLevel = normalized.isBlank() ? ReasoningLevels.DEFAULT : normalized;
    }

    /** Effective setting used for subagent execution; null means inherit the primary switch. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isSubagentThinkingEnabledEffective() {
        return subagentThinkingEnabled == null ? thinkingEnabled : subagentThinkingEnabled;
    }

    public String getSubagentThinkingLevel() {
        return ReasoningLevels.normalize(subagentThinkingLevel);
    }

    public void setSubagentThinkingLevel(String subagentThinkingLevel) {
        this.subagentThinkingLevel = ReasoningLevels.normalize(subagentThinkingLevel);
    }

    /** Effective subagent level used when no explicit subagent level was saved. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String getEffectiveSubagentThinkingLevel() {
        String level = getSubagentThinkingLevel();
        return level.isBlank() ? getThinkingLevel() : level;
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
        return readTimeoutSeconds > 0 ? readTimeoutSeconds : DEFAULT_READ_TIMEOUT_SECONDS;
    }

    public int getExecTimeoutSeconds() {
        return execTimeoutSeconds > 0 ? execTimeoutSeconds : DEFAULT_EXEC_TIMEOUT_SECONDS;
    }

    public int getHookTimeoutSeconds() {
        return hookTimeoutSeconds > 0 ? hookTimeoutSeconds : DEFAULT_HOOK_TIMEOUT_SECONDS;
    }

    public int getPluginBridgeTimeoutSeconds() {
        return pluginBridgeTimeoutSeconds > 0 ? pluginBridgeTimeoutSeconds : DEFAULT_PLUGIN_BRIDGE_TIMEOUT_SECONDS;
    }

    public int getSubagentMaxExecutionMinutes() {
        return subagentMaxExecutionMinutes >= 1 && subagentMaxExecutionMinutes <= 120
                ? subagentMaxExecutionMinutes : DEFAULT_SUBAGENT_EXECUTION_TIMEOUT_MINUTES;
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

    public ExecBackend getExecBackend() { return execBackend == null ? ExecBackend.AUTO : execBackend; }
    public void setExecBackend(ExecBackend execBackend) {
        this.execBackend = execBackend == null ? ExecBackend.AUTO : execBackend;
    }
    public String getWslDistribution() { return wslDistribution == null ? "" : wslDistribution.trim(); }
    public void setWslDistribution(String wslDistribution) {
        this.wslDistribution = wslDistribution == null ? "" : wslDistribution.trim();
    }
    public WslWorkingDirectoryMode getWslWorkingDirectoryMode() {
        return wslWorkingDirectoryMode == null ? WslWorkingDirectoryMode.AUTO : wslWorkingDirectoryMode;
    }
    public void setWslWorkingDirectoryMode(WslWorkingDirectoryMode mode) {
        this.wslWorkingDirectoryMode = mode == null ? WslWorkingDirectoryMode.AUTO : mode;
    }

    public int getMcpToolTimeoutSeconds() {
        return mcpToolTimeoutSeconds > 0 ? mcpToolTimeoutSeconds : DEFAULT_MCP_TOOL_TIMEOUT_SECONDS;
    }

    public int getCompressRetainCount() {
        return compressRetainCount > 0 ? compressRetainCount : DEFAULT_COMPRESS_RETAIN_COUNT;
    }

    public String getCompressIntensity() {
        String value = compressIntensity == null ? "" : compressIntensity.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (value) {
            case "CONCISE", "DETAILED" -> value;
            default -> AgentConstants.DEFAULT_COMPRESSION_INTENSITY;
        };
    }

    public int getCompressTokenPercentage() {
        return compressTokenPercentage > 0 && compressTokenPercentage <= 100
                ? compressTokenPercentage : AgentConstants.SUMMARIZE_TOKEN_PERCENTAGE;
    }

    /** 归一化的压缩调度模式：只认 sync / async，其余一律按 sync 处理。 */
    public String getCompressionMode() {
        return "async".equalsIgnoreCase(compressionMode) ? "async" : "sync";
    }

    /** 是否使用「本轮采样前同步压缩」（默认 true）；派生属性，不写入配置文件。 */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isSyncCompression() {
        return "sync".equals(getCompressionMode());
    }

    public int getCompressionTimeoutSeconds() {
        return compressionTimeoutSeconds > 0 ? compressionTimeoutSeconds : 120;
    }

    public String getVisionModel() { return visionModel != null ? visionModel : ""; }

    /** 生图成本自动放行阈值（元/次）；负数归一为 0（一律确认）。 */
    public double getImageAutoApproveCost() {
        return Math.max(0.0, imageAutoApproveCost);
    }

    /** 视频成本自动放行阈值（元/次，VGI-18）；负数归一为 0（一律确认）。 */
    public double getVideoAutoApproveCost() {
        return Math.max(0.0, videoAutoApproveCost);
    }

    /** vision 上下文保留的最近生成图张数；有界到 [0,20]，默认 3。 */
    public int getVisionContextRetentionCount() {
        return Math.max(0, Math.min(20, visionContextRetentionCount));
    }

    public String getSubagentModel() { return subagentModel != null ? subagentModel.trim() : ""; }
    public void setSubagentModel(String subagentModel) {
        this.subagentModel = subagentModel == null ? "" : subagentModel.trim();
    }

    public DesktopModelRoutingConfig getDesktopModelRouting() {
        if (desktopModelRouting == null) desktopModelRouting = new DesktopModelRoutingConfig();
        return desktopModelRouting;
    }

    public void setDesktopModelRouting(DesktopModelRoutingConfig routing) {
        desktopModelRouting = routing == null ? new DesktopModelRoutingConfig() : routing;
    }

    public int getQuestionTimeoutMinutes() { return Math.max(0, questionTimeoutMinutes); }
    public void setQuestionTimeoutMinutes(int questionTimeoutMinutes) {
        this.questionTimeoutMinutes = Math.max(0, questionTimeoutMinutes);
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
     * Harness 框架配置（智能选型 + 路由）。
     */
    public static class HarnessSettings {

        /** 是否启用 Harness 模块，默认启用 */
        @Getter
        @Setter
        private boolean enabled = true;

        /** 是否启用团队任务自动选型路由（默认关闭，避免干扰日常群聊） */
        @Getter
        @Setter
        private boolean autoRouteEnabled = false;

        /** 自动路由的最低置信度阈值 */
        @Getter
        @Setter
        private double autoRouteConfidenceThreshold = 0.6;

        /** 可选：固定架构（LOOP/GRAPH/MICROKERNEL/MULTI_AGENT）；为空则动态选型 */
        @Getter
        @Setter
        private String defaultArchitecture;

        /** 微内核 Worker 池大小，默认 4 */
        @Getter
        @Setter
        private int workerPoolSize = 4;

        /** 微内核 token 预算，0=不限制 */
        @Getter
        @Setter
        private long budgetTokens = 0;

        /** 团队 Harness token 预算，0=不限制；保留 budgetTokens 作为旧配置别名。 */
        private long teamBudgetTokens = 0;

        /** 团队资源冲突策略：REJECT、QUEUE 或 SERIAL。 */
        @Getter
        private String resourceConflictPolicy = "REJECT";

        /** 独立阶段预算；0 表示该阶段不设独立累计上限，但仍受总预算约束。 */
        @Getter
        private int modelMaxRequests = 0;
        @Getter
        private long modelTokenBudget = 0;
        @Getter
        private int toolMaxCalls = 0;
        @Getter
        private long toolExecutionBudgetMs = 0;
        @Getter
        private int retryMax = 5;
        @Getter
        private long modelRequestTimeoutMs = 0;
        @Getter
        private long approvalTimeoutMs = 0;
        @Getter
        private long approvalTotalBudgetMs = 0;

        /** 选型器权重覆盖（key=权重名, value=权重） */
        @Getter
        private Map<String, Double> selectorWeights = new HashMap<>();

        public long getTeamBudgetTokens() { return teamBudgetTokens > 0 ? teamBudgetTokens : Math.max(0, budgetTokens); }
        public void setTeamBudgetTokens(long teamBudgetTokens) { this.teamBudgetTokens = Math.max(0, teamBudgetTokens); }

        public void setResourceConflictPolicy(String resourceConflictPolicy) {
            this.resourceConflictPolicy = com.zl.ai.gladosclaw.harness.ResourceConflictPolicy.from(resourceConflictPolicy).name();
        }

        public void setModelMaxRequests(int value) { this.modelMaxRequests = Math.max(0, value); }

        public void setModelTokenBudget(long value) { this.modelTokenBudget = Math.max(0, value); }

        public void setToolMaxCalls(int value) { this.toolMaxCalls = Math.max(0, value); }

        public void setToolExecutionBudgetMs(long value) { this.toolExecutionBudgetMs = Math.max(0, value); }

        public void setRetryMax(int value) { this.retryMax = Math.max(0, value); }

        public void setModelRequestTimeoutMs(long value) { this.modelRequestTimeoutMs = Math.max(0, value); }

        public void setApprovalTimeoutMs(long value) { this.approvalTimeoutMs = Math.max(0, value); }

        public void setApprovalTotalBudgetMs(long value) { this.approvalTotalBudgetMs = Math.max(0, value); }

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
        @Getter
        @Setter
        private boolean enabled = true;

        /**
         * 默认最大协作轮次
         * <p>限制单次协作任务的对话轮数，默认 3 轮</p>
         */
        @Getter
        @Setter
        private int defaultMaxRounds = 3;

        /**
         * 默认共识阈值
         * <p>Agent 达成共识所需的最低置信度，范围 0.0-1.0，默认 0.6</p>
         */
        @Getter
        @Setter
        private double defaultConsensusThreshold = 0.6;

        /**
         * 协同超时时间（毫秒）
         * <p>0 表示不限制超时</p>
         */
        @Getter
        @Setter
        private long timeoutMs = 0;

        /**
         * 预定义角色模板映射
         * <p>按场景分类的角色模板，key 为场景名称，value 为角色模板列表</p>
         */
        @Getter
        private Map<String, List<RoleTemplate>> roleTemplates = new HashMap<>();

        /**
         * 设置预定义角色模板映射
         *
         * @param roleTemplates 角色模板映射
         */
        public void setRoleTemplates(Map<String, List<RoleTemplate>> roleTemplates) {
            this.roleTemplates = roleTemplates;
        }
    }

    @Getter
    @Setter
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

    }

    @Getter
    @Setter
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
