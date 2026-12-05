package com.zl.ai.gladosclaw.collaboration;

import com.zl.ai.gladosclaw.agent.ReActExecutor;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.agent.ReasoningSelection;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import lombok.Getter;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * 单个Agent执行器
 * 封装Agent的执行能力，用于多Agent协同场景
 */
public class RoleAgent {

    /** Agent唯一标识（格式：collab-<sessionId>-<sequence>） */
    @Getter
    private final String agentId;

    /** Agent角色 */
    @Getter
    private final AgentRole role;

    /** LLM执行器 */
    @Getter
    private final ReActExecutor reActExecutor;

    /** 会话管理器 */
    @Getter
    private final SessionManager sessionManager;

    /** 会话键 */
    @Getter
    private final String sessionKey;

    /** 基础系统提示词（可选，继承自主 Agent 的核心身份信息） */
    private final String baseSystemPrompt;
    private final CancellationToken cancellationToken;

    /** 安全审批服务（由创建方注入，使子代理的越界工具调用可弹出用户审批窗口） */
    private volatile SecurityApprovalService securityApprovalService;

    /**
     * 构造 RoleAgent，使用外部传入的共享 SessionManager。
     *
     * <p>协同场景下所有 RoleAgent 共享同一个 SessionManager 实例（由 ExecutionContext 持有），
     * 避免每个 RoleAgent 独立初始化 SessionManager 带来的重复磁盘 IO 开销。
     *
     * @param role           Agent 角色定义
     * @param provider       LLM 服务提供者
     * @param tools          工具注册表
     * @param sharedSessions 共享会话管理器（由调用方统一创建）
     * @param model          默认模型名称
     * @param maxIterations  最大迭代次数
     * @param sessionId      协同会话 ID（用于日志关联和调试）
     * @param sequence       Agent 序号（在协同会话内唯一）
     * @param baseSystemPrompt 基础系统提示词（可选，继承自主 Agent 的核心身份信息）
     */
    public RoleAgent(AgentRole role, LLMProvider provider, ToolRegistry tools,
                     SessionManager sharedSessions, String model, int maxIterations,
                     String sessionId, int sequence, String baseSystemPrompt, int maxTokens,
                     String providerName) {
        this(role, provider, tools, sharedSessions, model, maxIterations, sessionId,
                sequence, baseSystemPrompt, maxTokens, providerName, null);
    }

    public RoleAgent(AgentRole role, LLMProvider provider, ToolRegistry tools,
                     SessionManager sharedSessions, String model, int maxIterations,
                     String sessionId, int sequence, String baseSystemPrompt, int maxTokens,
                     String providerName, CancellationToken cancellationToken) {
        this(role, provider, tools, sharedSessions, model, maxIterations, sessionId, sequence,
                baseSystemPrompt, maxTokens, providerName, cancellationToken, null);
    }

    public RoleAgent(AgentRole role, LLMProvider provider, ToolRegistry tools,
                     SessionManager sharedSessions, String model, int maxIterations,
                     String sessionId, int sequence, String baseSystemPrompt, int maxTokens,
                     String providerName, CancellationToken cancellationToken,
                     AgentExecutionContext agentExecutionContext) {
        this.agentId = "collab-" + sessionId + "-" + sequence;
        this.role = role;
        this.sessionManager = sharedSessions;
        this.sessionKey = "collab:" + agentId;
        this.baseSystemPrompt = baseSystemPrompt;
        this.cancellationToken = cancellationToken;

        // 使用角色指定的模型，如果没有则使用默认模型（最后兜底避免空字符串）
        String effectiveModel = (role.getModel() != null && !role.getModel().isBlank())
                ? role.getModel() : model;
        if (effectiveModel == null || effectiveModel.isBlank()) {
            effectiveModel = provider.getName() != null ? provider.getName() : "default";
        }

        // 按角色的工具白名单过滤工具集，实现差异化工具权限
        ToolRegistry effectiveTools = role.hasToolRestrictions()
                ? tools.filter(role.getAllowedTools())
                : tools;

        this.reActExecutor = new ReActExecutor(provider, effectiveTools, sessionManager,
                effectiveModel, providerName, maxIterations, maxTokens);
        if (agentExecutionContext != null) {
            reActExecutor.setExecutionContext(agentExecutionContext);
            reActExecutor.setModelContextWindow(agentExecutionContext.modelContextWindow());
            reActExecutor.setThinkingEnabled(agentExecutionContext.thinkingEnabled());
            reActExecutor.setReasoningProtocol(agentExecutionContext.reasoningProtocol());
            reActExecutor.setReasoningLevel(agentExecutionContext.reasoningLevel());
            // 档位能力随上下文继承，角色代理才能按声明集合校验并支持显式关闭。
            reActExecutor.setReasoningLevels(agentExecutionContext.reasoningLevels());
            reActExecutor.setReasoningDisableValue(agentExecutionContext.reasoningDisableValue());
            reActExecutor.setTemperature(agentExecutionContext.temperature());
            reActExecutor.setMaxParallelToolCalls(agentExecutionContext.maxParallelToolCalls());
            reActExecutor.setHookDispatcher(agentExecutionContext.hookDispatcher());
            reActExecutor.setTokenUsageStore(agentExecutionContext.tokenUsageStore());
        }
    }

    /**
     * Agent发言（基于共享上下文）
     * 
     * @param context 共享上下文
     * @return Agent的回复内容
     */
    public String speak(SharedContext context) {
        List<Message> messages = buildMessages(context);
        try {
            return executeBudgeted(context, messages, () -> reActExecutor.execute(messages, sessionKey, cancellationToken));
        } catch (Exception e) {
            throw new IllegalStateException("Role agent execution failed", e);
        }
    }

    /**
     * Agent发言（带自定义提示）
     * 
     * @param context 共享上下文
     * @param customPrompt 自定义提示（追加到系统提示后）
     * @return Agent的回复内容
     */
    public String speak(SharedContext context, String customPrompt) {
        List<Message> messages = buildMessages(context, customPrompt);
        try {
            return executeBudgeted(context, messages, () -> reActExecutor.execute(messages, sessionKey, cancellationToken));
        } catch (Exception e) {
            throw new IllegalStateException("Role agent execution failed", e);
        }
    }

    /**
     * Agent 流式发言（基于共享上下文）
     * <p>LLM 生成回复时逐 chunk 通过 {@link StreamEvent#collaborateAgentChunk} 事件输出，
     * 用户无需等待完整回复即可看到 Agent 的发言过程。
     *
     * @param context  共享上下文
     * @param callback 流式回调，接收 COLLABORATE_AGENT_CHUNK 事件
     * @return Agent 的完整回复内容
     */
    public String speakStream(SharedContext context, LLMProvider.EnhancedStreamCallback callback) {
        return speakStream(context, null, callback);
    }

    /**
     * Agent 流式发言（带自定义提示）
     * <p>LLM 生成回复时逐 chunk 通过 {@link StreamEvent#collaborateAgentChunk} 事件输出。
     *
     * @param context      共享上下文
     * @param customPrompt 自定义提示（追加到系统提示后）
     * @param callback     流式回调，接收 COLLABORATE_AGENT_CHUNK 事件
     * @return Agent 的完整回复内容
     */
    public String speakStream(SharedContext context, String customPrompt,
                              LLMProvider.EnhancedStreamCallback callback) {
        List<Message> messages = buildMessages(context, customPrompt);
        try {
            // 将 LLM 的流式 CONTENT chunk 转换为 COLLABORATE_AGENT_CHUNK 事件
            LLMProvider.StreamCallback chunkRelay = chunk ->
                    callback.onEvent(StreamEvent.collaborateAgentChunk(role.getRoleName(), chunk));
            return executeBudgeted(context, messages, () -> reActExecutor.executeStream(messages, sessionKey, chunkRelay, cancellationToken));
        } catch (Exception e) {
            throw new IllegalStateException("Role agent execution failed", e);
        }
    }

    /**
     * Agent直接回答（不使用共享上下文历史）
     *
     * @param userMessage 用户消息
     * @return Agent的回复内容
     */
    public String answer(String userMessage) {
        List<Message> messages = new ArrayList<>();
        messages.add(new Message("system", buildSystemPrompt(null)));
        messages.add(new Message("user", userMessage));
        try {
            return reActExecutor.execute(messages, sessionKey, cancellationToken);
        } catch (Exception e) {
            throw new IllegalStateException("Role agent execution failed", e);
        }
    }

    /** Agent answer with a preference scoped to this one queued message. */
    public String answer(String userMessage, ReasoningSelection reasoningSelection) {
        if (reasoningSelection == null) return answer(userMessage);
        List<Message> messages = new ArrayList<>();
        messages.add(new Message("system", buildSystemPrompt(null)));
        messages.add(new Message("user", userMessage));
        try {
            return reActExecutor.withReasoningSelection(reasoningSelection,
                    () -> reActExecutor.execute(messages, sessionKey, cancellationToken));
        } catch (Exception e) {
            throw new IllegalStateException("Role agent execution failed", e);
        }
    }

    /**
     * Agent answer with a request-scoped authoritative context (tool invocation
     * policy + actor + root execution id), scoped to this one queued message.
     */
    public String answer(String userMessage, ReasoningSelection reasoningSelection,
                         AgentExecutionContext turnContext) {
        List<Message> messages = new ArrayList<>();
        messages.add(new Message("system", buildSystemPrompt(null)));
        messages.add(new Message("user", userMessage));
        java.util.concurrent.Callable<String> action =
                () -> reActExecutor.execute(messages, sessionKey, cancellationToken);
        try {
            if (reasoningSelection != null) {
                return reActExecutor.withReasoningSelection(reasoningSelection,
                        () -> reActExecutor.withExecutionContext(turnContext, action));
            }
            return reActExecutor.withExecutionContext(turnContext, action);
        } catch (Exception e) {
            throw new IllegalStateException("Role agent execution failed", e);
        }
    }

    /** Agent answer with a request-scoped authoritative context, no reasoning override. */
    public String answer(String userMessage, AgentExecutionContext turnContext) {
        return answer(userMessage, null, turnContext);
    }

    /** Executes a task answer against the shared collaboration budget. */
    public String answer(SharedContext context, String userMessage) {
        List<Message> messages = new ArrayList<>();
        messages.add(new Message("system", buildSystemPrompt(null)));
        messages.add(new Message("user", userMessage));
        try {
            return executeBudgeted(context, messages,
                    () -> reActExecutor.execute(messages, sessionKey, cancellationToken));
        } catch (Exception e) {
            throw new IllegalStateException("Role agent execution failed", e);
        }
    }

    /**
     * Agent 流式直接回答，逐 chunk 通过回调输出。
     *
     * @param userMessage 用户消息
     * @param callback    流式回调，接收 LLM 生成的内容 chunk
     * @return Agent 的完整回复内容
     */
    public String answerStream(String userMessage, LLMProvider.StreamCallback callback) {
        List<Message> messages = new ArrayList<>();
        messages.add(new Message("system", buildSystemPrompt(null)));
        messages.add(new Message("user", userMessage));
        try {
            return reActExecutor.executeStream(messages, sessionKey, callback, cancellationToken);
        } catch (Exception e) {
            throw new IllegalStateException("Role agent execution failed", e);
        }
    }

    /**
     * 构建消息列表（包含系统提示和共享上下文历史）
     */
    private List<Message> buildMessages(SharedContext context) {
        return buildMessages(context, null);
    }

    /**
     * 构建消息列表（包含系统提示、共享上下文历史和可选的自定义提示）
     */
    private List<Message> buildMessages(SharedContext context, String customPrompt) {
        List<Message> messages = new ArrayList<>();

        String systemPromptText = buildSystemPrompt(customPrompt);
        messages.add(new Message("system", systemPromptText));

        String userContent = buildUserContent(context);
        messages.add(new Message("user", userContent));

        return messages;
    }

    /**
     * 构建系统提示词
     * 优先使用 baseSystemPrompt 作为前缀，然后追加角色提示和自定义提示
     */
    private String buildSystemPrompt(String customPrompt) {
        StringBuilder promptBuilder = new StringBuilder();

        // 添加基础系统提示词（如果存在）
        if (baseSystemPrompt != null && !baseSystemPrompt.isEmpty()) {
            promptBuilder.append(baseSystemPrompt);
            promptBuilder.append("\n\n");
        }

        // 添加角色系统提示词
        promptBuilder.append(role.getSystemPrompt());

        // 追加自定义提示（如果存在）
        if (customPrompt != null && !customPrompt.isEmpty()) {
            promptBuilder.append("\n\n").append(customPrompt);
        }

        return promptBuilder.toString();
    }

    /**
     * 构建用户侧消息内容：协同主题 + 用户需求 + 对话历史 + 发言引导
     */
    private String buildUserContent(SharedContext context) {
        StringBuilder content = new StringBuilder();
        content.append("【协同主题】").append(context.getTopic()).append("\n\n");

        String userInput = context.getUserInput();
        if (userInput != null && !userInput.isEmpty()) {
            content.append("【用户需求】").append(userInput).append("\n\n");
        }

        String historyText = context.buildHistoryText();
        if (!historyText.isEmpty()) {
            content.append(historyText).append("\n");
        }

        content.append("请基于以上信息，以【").append(role.getRoleName()).append("】的角色给出你的观点或回复。");
        return content.toString();
    }

    // Getters

    public String getRoleName() {
        return role.getRoleName();
    }

    /**
     * 注入安全审批服务，使本 Agent 的工具调用在遇到工作空间外访问等场景时
     * 能创建待审批请求并弹出用户审批窗口（与主 Agent 行为一致）。
     */
    public void setSecurityApprovalService(SecurityApprovalService service) {
        this.securityApprovalService = service;
        if (reActExecutor != null) {
            reActExecutor.setSecurityApprovalService(service);
        }
    }

    /** 中止当前正在执行的 LLM 调用 */
    public void abort() {
        if (reActExecutor != null) {
            reActExecutor.abort();
        }
    }

    /** Budget every role model call at the boundary where SharedContext is available. */
    private String executeBudgeted(SharedContext context, List<Message> messages,
                                   Callable<String> call) throws Exception {
        long estimated = Math.max(256, Math.min(4096,
                messages.stream().mapToLong(m -> m.getContent() == null ? 0 : m.getContent().length()).sum() / 4 + 1024));
        if (!context.tryReserveTokens(estimated)) {
            throw new IllegalStateException("协作 Token 预算已耗尽 (BUDGET_EXCEEDED)");
        }
        try {
            String result = call.call();
            LLMResponse.UsageInfo usage = reActExecutor.getLastUsage();
            long actual = usage == null ? estimated : usage.getTotalTokens();
            context.settleTokenReservation(estimated, actual);
            return result;
        } catch (Exception e) {
            context.settleTokenReservation(estimated, 0);
            throw e;
        }
    }

    @Override
    public String toString() {
        return "RoleAgent{" +
                "agentId='" + agentId + '\'' +
                ", role=" + role.getRoleName() +
                '}';
    }
}
