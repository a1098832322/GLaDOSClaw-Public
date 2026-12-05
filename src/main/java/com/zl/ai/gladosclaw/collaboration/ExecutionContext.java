package com.zl.ai.gladosclaw.collaboration;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.runtime.ExecutionStageBudget;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import lombok.Getter;
import lombok.Setter;

import java.nio.file.Paths;
import java.util.Map;
import java.util.UUID;

/**
 * Agent 执行上下文
 * 封装 LLM 调用所需的基础依赖，避免在方法间反复传递多个参数。
 *
 * <p>持有一个共享的 {@link SessionManager}，供所有 {@link RoleAgent} 复用，
 * 避免每个 RoleAgent 独立初始化 SessionManager 带来的重复磁盘 IO 开销。
 */
public class ExecutionContext {

    @Getter
    private final LLMProvider provider;
    @Getter
    private final ToolRegistry tools;
    @Getter
    private final String workspace;
    @Getter
    private final String model;
    @Getter
    private final int maxIterations;
    private final int maxTokens;

    /** 共享会话管理器（协同场景下所有 RoleAgent 复用同一实例） */
    @Getter
    private final SessionManager sharedSessionManager;

    /** 协同会话 ID（使用 UUID 短格式，用于日志关联和调试） */
    @Getter
    private final String sessionId;

    /** 基础系统提示词（可选，用于传递主 Agent 的核心身份信息） */
    @Getter
    @Setter
    private String baseSystemPrompt;

    /** RoleAgent 序号计数器（用于生成唯一的协同会话内序号） */
    private int agentSequence = 0;

    /** 模型配置（用于将展示名解析为实际模型名） */
    private final ModelsConfig modelsConfig;
    private final RoleModelBinding defaultBinding;
    private final RoleModelResolver roleModelResolver;
    /** Immutable caller behavior settings inherited by every default role executor. */
    @Setter
    private volatile AgentExecutionContext agentExecutionContext;
    @Getter
    @Setter
    private volatile CancellationToken cancellationToken;

    /** 安全审批服务（由 AgentOrchestrator 注入），使协同子代理的越界工具调用可弹出用户审批窗口 */
    @Setter
    private volatile SecurityApprovalService securityApprovalService;
    @Getter
    @Setter
    private volatile ExecutionStageBudget stageBudget;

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
        RoleAgent agent = new RoleAgent(role,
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
        agent.getReActExecutor().setStageBudget(stageBudget);
        agent.setSecurityApprovalService(securityApprovalService);
        return agent;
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
                && agentExecutionContext.actualModel().equals(binding.actualModel())
                && agentExecutionContext.reasoningProtocol() == binding.reasoningProtocol()
                && agentExecutionContext.reasoningLevel().equals(binding.reasoningLevel())) {
            return agentExecutionContext;
        }
        return new AgentExecutionContext(binding.provider(), binding.providerName(), binding.actualModel(),
                agentExecutionContext.maxIterations(), agentExecutionContext.maxTokens(),
                agentExecutionContext.modelContextWindow(), agentExecutionContext.thinkingEnabled(),
                agentExecutionContext.temperature(), agentExecutionContext.maxParallelToolCalls(),
                agentExecutionContext.tokenUsageStore(), agentExecutionContext.hookDispatcher(),
                agentExecutionContext.revision(), agentExecutionContext.cancellationToken(),
                agentExecutionContext.toolInvocationPolicy(), agentExecutionContext.executionId(),
                agentExecutionContext.parentExecutionId(), agentExecutionContext.rootExecutionId(),
                agentExecutionContext.actorId(), agentExecutionContext.tenantId(),
                agentExecutionContext.projectId(), agentExecutionContext.sessionId(),
                binding.reasoningProtocol(), binding.reasoningLevel(),
                agentExecutionContext.reasoningLevels(), agentExecutionContext.reasoningDisableValue(),
                agentExecutionContext.teamId(),
                // VRT-02：角色模型绑定换了模型，快照必须随绑定重解，不得沿用父上下文的
                roleModelSnapshotName(binding.actualModel()),
                roleModelSnapshotVision(binding.actualModel()),
                agentExecutionContext.sessionWorkspace());
    }

    /** 角色模型绑定的登记名快照：definitions 键命中即登记名；按实际 ID 反查时取键。 */
    private String roleModelSnapshotName(String actualModel) {
        var matched = findDefinitionEntry(actualModel);
        return matched == null ? "" : matched.getKey();
    }

    private boolean roleModelSnapshotVision(String actualModel) {
        var matched = findDefinitionEntry(actualModel);
        return matched != null && matched.getValue().isSupportsVision();
    }

    /** 与 findModelDefinition 同一匹配口径，但保留 definitions 的键（登记名）。 */
    private java.util.Map.Entry<String, ModelsConfig.ModelDefinition> findDefinitionEntry(String displayName) {
        if (modelsConfig == null || displayName == null || displayName.isBlank()) return null;
        var definitions = modelsConfig.getDefinitions();
        var entry = definitions.containsKey(displayName) ? Map.entry(displayName, definitions.get(displayName)) : null;
        if (entry == null && definitions.containsKey(displayName.replace('-', '_'))) {
            String key = displayName.replace('-', '_');
            entry = Map.entry(key, definitions.get(key));
        }
        if (entry == null && definitions.containsKey(displayName.replace('_', '-'))) {
            String key = displayName.replace('_', '-');
            entry = Map.entry(key, definitions.get(key));
        }
        if (entry == null) {
            entry = definitions.entrySet().stream()
                    .filter(e -> displayName.equals(e.getValue().getModel()))
                    .findFirst()
                    .orElse(null);
        }
        return entry;
    }

    private RoleModelBinding resolveWithCurrentProvider(AgentRole role, RoleModelBinding fallback) {
        String roleModel = role.getModel();
        if (roleModel == null || roleModel.isBlank()) return fallback;
        ModelsConfig.ModelDefinition definition = findModelDefinition(roleModel);
        return new RoleModelBinding(fallback.provider(), fallback.providerName(), resolveModelName(roleModel),
                "role_model_definition:" + roleModel,
                definition == null ? fallback.reasoningProtocol() : definition.getThinkingProtocol(),
                definition == null ? fallback.reasoningLevel()
                        : definition.resolveThinkingLevel(fallback.reasoningLevel()));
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
        var def = findModelDefinition(displayName);
        if (def != null && def.getModel() != null && !def.getModel().isBlank()) {
            return def.getModel();
        }
        return displayName;
    }

    private ModelsConfig.ModelDefinition findModelDefinition(String displayName) {
        if (modelsConfig == null || displayName == null || displayName.isBlank()) return null;
        var definitions = modelsConfig.getDefinitions();
        var def = definitions.get(displayName);
        if (def == null) def = definitions.get(displayName.replace('-', '_'));
        if (def == null) def = definitions.get(displayName.replace('_', '-'));
        if (def == null) {
            def = definitions.entrySet().stream()
                    .filter(entry -> displayName.equals(entry.getValue().getModel()))
                    .map(java.util.Map.Entry::getValue)
                    .findFirst()
                    .orElse(null);
        }
        return def;
    }

}
