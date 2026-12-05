package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import com.zl.ai.gladosclaw.config.ReasoningLevels;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.security.WorkspaceScope;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

import java.util.List;

/** Immutable provider/model binding captured when an execution begins. */
public record AgentExecutionContext(
        LLMProvider provider,
        String providerName,
        String actualModel,
        int maxIterations,
        int maxTokens,
        int modelContextWindow,
        boolean thinkingEnabled,
        double temperature,
        int maxParallelToolCalls,
        TokenUsageStore tokenUsageStore,
        HookDispatcher hookDispatcher,
        long revision,
        CancellationToken cancellationToken,
        ToolInvocationPolicy toolInvocationPolicy,
        String executionId,
        String parentExecutionId,
        String rootExecutionId,
        String actorId,
        String tenantId,
        String projectId,
        String sessionId,
        ReasoningProtocol reasoningProtocol,
        String reasoningLevel,
        /**
         * 该模型路由声明的支持档位；随配置代一起捕获，使请求覆盖解析不再回读全局模型定义。
         * 空列表表示能力未知，调用方回退到协议默认。
         */
        List<String> reasoningLevels,
        /**
         * 该模型路由的显式关闭值；{@code null} 表示不可关闭或协议无法表达关闭。
         */
        String reasoningDisableValue,
        /**
         * 权威团队归属（团队对话执行树）；主对话/非团队路径为空。用于审批与
         * in-flight 审计的团队过滤，不参与授权提升。
         */
        String teamId,
        /**
         * 本轮所选模型的登记名快照（模型管理 definitions 的 key，VRT-01）。
         * 与 {@code actualModel} 来自同一条模型定义；空串表示快照缺失
         * （旧构造器路径），读取方必须回退全局配置查询，不得猜。
         */
        String definitionName,
        /**
         * 该模型定义是否声明 supportsVision 的快照（VRT-01）。仅当
         * {@code definitionName} 非空时可信——快照随上下文不可变，
         * 工具据此判定多模态，不再用实际模型 ID 反查登记名键。
         */
        boolean supportsVision,
        /**
         * 会话当前选择的工作空间路径快照（desktop 可在会话中切换工作区）；
         * 空串表示本轮未绑定会话工作区，审批判定回退到仅默认工作空间。
         */
        String sessionWorkspace) {
    public AgentExecutionContext {
        if (provider == null) throw new IllegalArgumentException("provider must not be null");
        if (providerName == null || providerName.isBlank()) providerName = provider.getName();
        if (actualModel == null || actualModel.isBlank()) throw new IllegalArgumentException("actualModel must not be blank");
        definitionName = definitionName == null ? "" : definitionName.trim();
        modelContextWindow = modelContextWindow > 0 ? modelContextWindow : AgentConstants.DEFAULT_CONTEXT_WINDOW;
        maxParallelToolCalls = Math.max(1, maxParallelToolCalls);
        hookDispatcher = hookDispatcher == null ? HookDispatcher.noop() : hookDispatcher;
        cancellationToken = cancellationToken == null ? new CancellationToken() : cancellationToken;
        toolInvocationPolicy = toolInvocationPolicy == null
                ? ToolInvocationPolicy.permissive() : toolInvocationPolicy;
        executionId = executionId == null ? "" : executionId;
        parentExecutionId = parentExecutionId == null ? "" : parentExecutionId;
        rootExecutionId = rootExecutionId == null || rootExecutionId.isBlank()
                ? (parentExecutionId.isBlank() ? executionId : parentExecutionId)
                : rootExecutionId;
        actorId = actorId == null || actorId.isBlank() ? "local:default" : actorId;
        tenantId = tenantId == null || tenantId.isBlank() ? "instance:default" : tenantId;
        projectId = projectId == null ? "" : projectId;
        sessionId = sessionId == null ? "" : sessionId;
        reasoningProtocol = reasoningProtocol == null ? ReasoningProtocol.NONE : reasoningProtocol;
        reasoningLevel = ReasoningLevels.normalize(reasoningLevel);
        if (reasoningLevel.isBlank()) reasoningLevel = ReasoningLevels.DEFAULT;
        reasoningLevels = reasoningLevels == null ? List.of() : List.copyOf(reasoningLevels);
        reasoningDisableValue = reasoningDisableValue == null || reasoningDisableValue.isBlank()
                ? null : reasoningDisableValue;
        teamId = teamId == null ? "" : teamId;
        sessionWorkspace = sessionWorkspace == null ? "" : sessionWorkspace;
    }

    /** 该模型路由是否声明了可用的显式关闭值。 */
    public boolean canDisableReasoning() {
        return reasoningDisableValue != null;
    }

    /** Compatibility constructor for callers using the pre-protocol context shape. */
    public AgentExecutionContext(LLMProvider provider, String providerName, String actualModel,
                                 int maxIterations, int maxTokens, int modelContextWindow,
                                 boolean thinkingEnabled, double temperature, int maxParallelToolCalls,
                                 TokenUsageStore tokenUsageStore, HookDispatcher hookDispatcher, long revision,
                                 CancellationToken cancellationToken, ToolInvocationPolicy toolInvocationPolicy,
                                 String executionId, String parentExecutionId, String rootExecutionId,
                                 String actorId, String tenantId, String projectId, String sessionId) {
        this(provider, providerName, actualModel, maxIterations, maxTokens, modelContextWindow,
                thinkingEnabled, temperature, maxParallelToolCalls, tokenUsageStore, hookDispatcher, revision,
                cancellationToken, toolInvocationPolicy, executionId, parentExecutionId, rootExecutionId,
                actorId, tenantId, projectId, sessionId, ReasoningProtocol.NONE, ReasoningLevels.DEFAULT, List.of(), null, "", "", false, "");
    }

    /** Compatibility constructor retained for callers that do not yet carry a root execution id. */
    public AgentExecutionContext(LLMProvider provider, String providerName, String actualModel,
                                 int maxIterations, int maxTokens, int modelContextWindow,
                                 boolean thinkingEnabled, double temperature, int maxParallelToolCalls,
                                 TokenUsageStore tokenUsageStore, HookDispatcher hookDispatcher, long revision,
                                 CancellationToken cancellationToken, ToolInvocationPolicy toolInvocationPolicy,
                                 String executionId, String parentExecutionId) {
        this(provider, providerName, actualModel, maxIterations, maxTokens, modelContextWindow,
                thinkingEnabled, temperature, maxParallelToolCalls, tokenUsageStore, hookDispatcher, revision,
                cancellationToken, toolInvocationPolicy, executionId, parentExecutionId, "",
                "local:default", "instance:default", "", executionId,
                ReasoningProtocol.NONE, ReasoningLevels.DEFAULT, List.of(), null, "", "", false, "");
    }

    /** Compatibility constructor for callers using the pre-authority context shape. */
    public AgentExecutionContext(LLMProvider provider, String providerName, String actualModel,
                                 int maxIterations, int maxTokens, int modelContextWindow,
                                 boolean thinkingEnabled, double temperature, int maxParallelToolCalls,
                                 TokenUsageStore tokenUsageStore, HookDispatcher hookDispatcher, long revision,
                                 CancellationToken cancellationToken, ToolInvocationPolicy toolInvocationPolicy,
                                 String executionId, String parentExecutionId, String rootExecutionId) {
        this(provider, providerName, actualModel, maxIterations, maxTokens, modelContextWindow,
                thinkingEnabled, temperature, maxParallelToolCalls, tokenUsageStore, hookDispatcher, revision,
                cancellationToken, toolInvocationPolicy, executionId, parentExecutionId, rootExecutionId,
                "local:default", "instance:default", "", executionId,
                ReasoningProtocol.NONE, ReasoningLevels.DEFAULT, List.of(), null, "", "", false, "");
    }

    /** Compatibility constructor for integrations that do not provide executor behavior settings. */
    public AgentExecutionContext(LLMProvider provider, String providerName, String actualModel,
                                 int maxIterations, int maxTokens, long revision) {
        this(provider, providerName, actualModel, maxIterations, maxTokens,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, false, AgentConstants.DEFAULT_TEMPERATURE,
                1, null, HookDispatcher.noop(), revision, new CancellationToken(),
                ToolInvocationPolicy.permissive(), "", "", "",
                "local:default", "instance:default", "", "", ReasoningProtocol.NONE,
                ReasoningLevels.DEFAULT, List.of(), null, "", "", false, "");
    }

    /** Compatibility constructor for callers using the pre-policy snapshot shape. */
    public AgentExecutionContext(LLMProvider provider, String providerName, String actualModel,
                                 int maxIterations, int maxTokens, int modelContextWindow,
                                 boolean thinkingEnabled, double temperature,
                                 int maxParallelToolCalls, TokenUsageStore tokenUsageStore,
                                 HookDispatcher hookDispatcher, long revision) {
        this(provider, providerName, actualModel, maxIterations, maxTokens, modelContextWindow,
                thinkingEnabled, temperature, maxParallelToolCalls, tokenUsageStore, hookDispatcher,
                revision, new CancellationToken(), ToolInvocationPolicy.permissive(), "", "", "",
                "local:default", "instance:default", "", "", ReasoningProtocol.NONE,
                ReasoningLevels.DEFAULT, List.of(), null, "", "", false, "");
    }

    /** Compatibility constructor with an explicit model reasoning protocol. */
    public AgentExecutionContext(LLMProvider provider, String providerName, String actualModel,
                                 int maxIterations, int maxTokens, int modelContextWindow,
                                 boolean thinkingEnabled, double temperature, int maxParallelToolCalls,
                                 TokenUsageStore tokenUsageStore, HookDispatcher hookDispatcher, long revision,
                                 ReasoningProtocol reasoningProtocol) {
        this(provider, providerName, actualModel, maxIterations, maxTokens, modelContextWindow,
                thinkingEnabled, temperature, maxParallelToolCalls, tokenUsageStore, hookDispatcher, revision,
                new CancellationToken(), ToolInvocationPolicy.permissive(), "", "", "",
                "local:default", "instance:default", "", "", reasoningProtocol,
                ReasoningLevels.DEFAULT, List.of(), null, "", "", false, "");
    }

    /** Compatibility constructor with an explicit model protocol and selected level. */
    public AgentExecutionContext(LLMProvider provider, String providerName, String actualModel,
                                 int maxIterations, int maxTokens, int modelContextWindow,
                                 boolean thinkingEnabled, double temperature, int maxParallelToolCalls,
                                 TokenUsageStore tokenUsageStore, HookDispatcher hookDispatcher, long revision,
                                 ReasoningProtocol reasoningProtocol, String reasoningLevel) {
        this(provider, providerName, actualModel, maxIterations, maxTokens, modelContextWindow,
                thinkingEnabled, temperature, maxParallelToolCalls, tokenUsageStore, hookDispatcher, revision,
                new CancellationToken(), ToolInvocationPolicy.permissive(), "", "", "",
                "local:default", "instance:default", "", "", reasoningProtocol, reasoningLevel,
                List.of(), null, "", "", false, "");
    }

    /** Derives a child execution without widening policy; cancellation remains rooted at the parent turn. */
    public AgentExecutionContext child(String childExecutionId) {
        return new AgentExecutionContext(provider, providerName, actualModel, maxIterations, maxTokens,
                modelContextWindow, thinkingEnabled, temperature, maxParallelToolCalls, tokenUsageStore,
                hookDispatcher, revision, cancellationToken, toolInvocationPolicy, childExecutionId,
                executionId, rootExecutionId, actorId, tenantId, projectId, sessionId,
                reasoningProtocol, reasoningLevel, reasoningLevels, reasoningDisableValue, teamId,
                definitionName, supportsVision, sessionWorkspace);
    }

    /** Rebinds only the server-owned authority fields for one top-level request. */
    public AgentExecutionContext withAuthority(String actor, String tenant, String project, String session) {
        return withAuthority(actor, tenant, project, session, sessionWorkspace);
    }

    /**
     * Rebinds the server-owned authority fields plus the session's current workspace
     * selection (desktop 允许会话中途切换工作区；这里让审批判定同时认默认工作空间
     * 与会话工作空间两个根，见 {@link WorkspaceScope}）。
     */
    public AgentExecutionContext withAuthority(String actor, String tenant, String project, String session,
                                               String sessionWorkspace) {
        return new AgentExecutionContext(provider, providerName, actualModel, maxIterations, maxTokens,
                modelContextWindow, thinkingEnabled, temperature, maxParallelToolCalls, tokenUsageStore,
                hookDispatcher, revision, cancellationToken, toolInvocationPolicy, executionId,
                parentExecutionId, rootExecutionId, actor, tenant, project, session,
                reasoningProtocol, reasoningLevel, reasoningLevels, reasoningDisableValue, teamId,
                definitionName, supportsVision, sessionWorkspace);
    }

    /** Rebinds only the authoritative team attribution for a team-originated turn. */
    public AgentExecutionContext withTeam(String team) {
        return new AgentExecutionContext(provider, providerName, actualModel, maxIterations, maxTokens,
                modelContextWindow, thinkingEnabled, temperature, maxParallelToolCalls, tokenUsageStore,
                hookDispatcher, revision, cancellationToken, toolInvocationPolicy, executionId,
                parentExecutionId, rootExecutionId, actorId, tenantId, projectId, sessionId,
                reasoningProtocol, reasoningLevel, reasoningLevels, reasoningDisableValue,
                team == null ? "" : team, definitionName, supportsVision, sessionWorkspace);
    }

    /**
     * 携带本轮所选模型的快照（VRT-01/02）：登记名与视觉能力来自同一条模型定义，
     * 与 {@code actualModel} 绑定不可拆。测试与旧调用方也可借此补齐快照。
     */
    public AgentExecutionContext withModelSnapshot(String definitionName, boolean supportsVision) {
        return new AgentExecutionContext(provider, providerName, actualModel, maxIterations, maxTokens,
                modelContextWindow, thinkingEnabled, temperature, maxParallelToolCalls, tokenUsageStore,
                hookDispatcher, revision, cancellationToken, toolInvocationPolicy, executionId,
                parentExecutionId, rootExecutionId, actorId, tenantId, projectId, sessionId,
                reasoningProtocol, reasoningLevel, reasoningLevels, reasoningDisableValue, teamId,
                definitionName, supportsVision, sessionWorkspace);
    }
}
