package com.zl.ai.gladosclaw.collaboration;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;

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

    public ExecutionContext(LLMProvider provider, ToolRegistry tools,
                            String workspace, String model, int maxIterations, int maxTokens) {
        this(provider, tools, workspace, model, maxIterations, maxTokens, null);
    }

    public ExecutionContext(LLMProvider provider, ToolRegistry tools,
                            String workspace, String model, int maxIterations, int maxTokens,
                            ModelsConfig modelsConfig) {
        this.provider = provider;
        this.tools = tools;
        this.workspace = workspace;
        this.model = model;
        this.maxIterations = maxIterations;
        this.maxTokens = maxTokens > 0 ? maxTokens : 16384;
        this.modelsConfig = modelsConfig;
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
        // 解析角色的模型名：将展示名转换为 API 实际模型名
        String resolvedModel = model;
        String roleModel = role.getModel();
        if (roleModel != null && !roleModel.isBlank()) {
            resolvedModel = resolveModelName(roleModel);
            // 将解析后的模型名写回 role，确保 RoleAgent 构造函数使用实际模型名
            role.setModel(resolvedModel);
        }
        return new RoleAgent(role,
                provider,
                tools,
                sharedSessionManager,
                resolvedModel,
                maxIterations,
                sessionId,
                ++agentSequence,
                baseSystemPrompt,
                maxTokens,
                provider != null ? provider.getName() : null);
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
}