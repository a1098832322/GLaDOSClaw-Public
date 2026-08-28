package com.zl.ai.gladosclaw.collaboration;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

import java.nio.file.Paths;
import java.util.UUID;

/**
 * Agent 执行上下文
 * 封装 LLM 调用所需的基础依赖，避免在方法间反复传递多个参数。
 *
 * <p>持有一个共享的 {@link SessionManager}，供所有 {@link RoleAgent} 复用，
 * 避免每个 RoleAgent 独立初始化 SessionManager 带来的重复磁盘 IO 开销。
 */
public class ExecutionContext {

    private final LLMProvider provider;
    private final ToolRegistry tools;
    private final String workspace;
    private final String model;
    private final int maxIterations;
    private final int maxTokens;

    /** 共享会话管理器（协同场景下所有 RoleAgent 复用同一实例） */
    private final SessionManager sharedSessionManager;

    /** 协同会话 ID（使用 UUID 短格式，用于日志关联和调试） */
    private final String sessionId;

    /** 基础系统提示词（可选，用于传递主 Agent 的核心身份信息） */
    private String baseSystemPrompt;

    /** RoleAgent 序号计数器（用于生成唯一的协同会话内序号） */
    private int agentSequence = 0;

    /** 模型配置（用于将展示名解析为实际模型名） */
    private final ModelsConfig modelsConfig;
    private final RoleModelBinding defaultBinding;
    private final RoleModelResolver roleModelResolver;
    /** Immutable caller behavior settings inherited by every default role executor. */
    private final AgentExecutionContext agentExecutionContext;
    private volatile CancellationToken cancellationToken;

    public ExecutionContext(LLMProvider provider, ToolRegistry tools,
                            String workspace, String model, int maxIterations, int maxTokens) {
        this(provider, tools, workspace, model, maxIterations, maxTokens, null);
    }

    public ExecutionContext(LLMProvider provider, ToolRegistry tools,
                            String workspace, String model, int maxIterations, int maxTokens,
                            ModelsConfig modelsConfig) {
        this(provider, tools, workspace, model, maxIterations, maxTokens, modelsConfig,
                new RoleModelBinding(provider, provider != null ? provider.getName() : null, model, "caller_context"),
                null);
    }

    public ExecutionContext(LLMProvider provider, ToolRegistry tools,
                            String workspace, String model, int maxIterations, int maxTokens,
                            ModelsConfig modelsConfig, RoleModelBinding defaultBinding,
                            RoleModelResolver roleModelResolver) {
        this(provider, tools, workspace, model, maxIterations, maxTokens, modelsConfig,
                defaultBinding, roleModelResolver, null);
    }

    public ExecutionContext(AgentExecutionContext agentExecutionContext, ToolRegistry tools,
                            String workspace, ModelsConfig modelsConfig, RoleModelBinding defaultBinding,
                            RoleModelResolver roleModelResolver) {
        this(agentExecutionContext.provider(), tools, workspace, agentExecutionContext.actualModel(),
                agentExecutionContext.maxIterations(), agentExecutionContext.maxTokens(), modelsConfig,
                defaultBinding, roleModelResolver, agentExecutionContext);
    }

    private ExecutionContext(LLMProvider provider, ToolRegistry tools,
                             String workspace, String model, int maxIterations, int maxTokens,
                             ModelsConfig modelsConfig, RoleModelBinding defaultBinding,
                             RoleModelResolver roleModelResolver, AgentExecutionContext agentExecutionContext) {
        this.provider = provider;
        this.tools = tools;
        this.workspace = workspace;
        this.model = model;
        this.maxIterations = maxIterations;
        this.maxTokens = maxTokens > 0 ? maxTokens : 16384;
        this.modelsConfig = modelsConfig;
        this.defaultBinding = defaultBinding;
        this.roleModelResolver = roleModelResolver != null ? roleModelResolver : this::resolveWithCurrentProvider;
        this.agentExecutionContext = agentExecutionContext;
        String sessionPath = Paths.get(workspace, "sessions", "collaboration").toString();
        this.sharedSessionManager = new SessionManager(sessionPath);
        this.sessionId = generateShortUUID();
    }

    /**
     * 生成短格式 UUID（取前8位）
     */
    private String generateShortUUID() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * 工厂方法：统一创建 RoleAgent
     * 确保所有 RoleAgent 都通过此方法创建，便于统一管理和追踪
     *
     * <p>会解析角色指定的模型名：若 role.getModel() 是 ModelsConfig 中的展示名，
     * 则替换为对应的实际模型名（ModelDefinition.model）。</p>
     *
     * @param role Agent 角色
     * @return 新创建的 RoleAgent
     */
    public RoleAgent createAgentExecutor(AgentRole role) {
        RoleModelBinding binding = roleModelResolver.resolve(role, defaultBinding);
        role.setModel(binding.actualModel());
        role.setModelOverrideSource(binding.source());
        AgentExecutionContext roleExecutionContext = deriveRoleExecutionContext(binding);
        return new RoleAgent(role,
                binding.provider(),
                tools,
                sharedSessionManager,
                binding.actualModel(),
                maxIterations,
                sessionId,
                ++agentSequence,
                baseSystemPrompt,
                maxTokens,
                binding.providerName(), cancellationToken, roleExecutionContext);
    }

    /**
     * A nested tool call belongs to the role that issued it.  When a role has a
     * model override, preserve the caller's behavior settings but replace the
     * provider/model identity before injecting the context into its executor.
     */
    private AgentExecutionContext deriveRoleExecutionContext(RoleModelBinding binding) {
        if (agentExecutionContext == null) return null;
        if (agentExecutionContext.provider() == binding.provider()
                && agentExecutionContext.providerName().equals(binding.providerName())
                && agentExecutionContext.actualModel().equals(binding.actualModel())) {
            return agentExecutionContext;
        }
        return new AgentExecutionContext(binding.provider(), binding.providerName(), binding.actualModel(),
                agentExecutionContext.maxIterations(), agentExecutionContext.maxTokens(),
                agentExecutionContext.modelContextWindow(), agentExecutionContext.thinkingEnabled(),
                agentExecutionContext.temperature(), agentExecutionContext.maxParallelToolCalls(),
                agentExecutionContext.tokenUsageStore(), agentExecutionContext.hookDispatcher(),
                agentExecutionContext.revision(), agentExecutionContext.cancellationToken(),
                agentExecutionContext.toolInvocationPolicy(), agentExecutionContext.executionId(),
                agentExecutionContext.parentExecutionId());
    }

    private RoleModelBinding resolveWithCurrentProvider(AgentRole role, RoleModelBinding fallback) {
        String roleModel = role.getModel();
        if (roleModel == null || roleModel.isBlank()) return fallback;
        return new RoleModelBinding(fallback.provider(), fallback.providerName(), resolveModelName(roleModel),
                "role_model_definition:" + roleModel);
    }

    /**
     * 将模型展示名解析为实际模型名。
     * 若展示名在 ModelsConfig 中有定义，返回其对应的 model 字段值；
     * 否则原样返回（可能已经是实际模型名）。
     */
    private String resolveModelName(String displayName) {
        if (modelsConfig == null || displayName == null || displayName.isBlank()) {
            return displayName;
        }
        var def = modelsConfig.getDefinitions().get(displayName);
        if (def == null) def = modelsConfig.getDefinitions().get(displayName.replace('-', '_'));
        if (def == null) def = modelsConfig.getDefinitions().get(displayName.replace('_', '-'));
        if (def != null && def.getModel() != null && !def.getModel().isBlank()) {
            return def.getModel();
        }
        return displayName;
    }

    public LLMProvider getProvider() {
        return provider;
    }

    public ToolRegistry getTools() {
        return tools;
    }

    public String getWorkspace() {
        return workspace;
    }

    public String getModel() {
        return model;
    }

    public int getMaxIterations() {
        return maxIterations;
    }

    public SessionManager getSharedSessionManager() {
        return sharedSessionManager;
    }

    public String getSessionId() {
        return sessionId;
    }

    public String getBaseSystemPrompt() {
        return baseSystemPrompt;
    }

    /**
     * 设置基础系统提示词（可选）
     * 子 Agent 将在构建消息时将其作为系统提示的前缀，继承主 Agent 的核心身份信息
     *
     * @param baseSystemPrompt 基础系统提示词
     */
    public void setBaseSystemPrompt(String baseSystemPrompt) {
        this.baseSystemPrompt = baseSystemPrompt;
    }

    public void setCancellationToken(CancellationToken cancellationToken) {
        this.cancellationToken = cancellationToken;
    }
}
