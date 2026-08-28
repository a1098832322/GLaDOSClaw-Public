package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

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
        String parentExecutionId) {
    public AgentExecutionContext {
        if (provider == null) throw new IllegalArgumentException("provider must not be null");
        if (providerName == null || providerName.isBlank()) providerName = provider.getName();
        if (actualModel == null || actualModel.isBlank()) throw new IllegalArgumentException("actualModel must not be blank");
        modelContextWindow = modelContextWindow > 0 ? modelContextWindow : AgentConstants.DEFAULT_CONTEXT_WINDOW;
        maxParallelToolCalls = Math.max(1, maxParallelToolCalls);
        hookDispatcher = hookDispatcher == null ? HookDispatcher.noop() : hookDispatcher;
        cancellationToken = cancellationToken == null ? new CancellationToken() : cancellationToken;
        toolInvocationPolicy = toolInvocationPolicy == null
                ? ToolInvocationPolicy.permissive() : toolInvocationPolicy;
        executionId = executionId == null ? "" : executionId;
        parentExecutionId = parentExecutionId == null ? "" : parentExecutionId;
    }

    /** Compatibility constructor for integrations that do not provide executor behavior settings. */
    public AgentExecutionContext(LLMProvider provider, String providerName, String actualModel,
                                 int maxIterations, int maxTokens, long revision) {
        this(provider, providerName, actualModel, maxIterations, maxTokens,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, false, AgentConstants.DEFAULT_TEMPERATURE,
                1, null, HookDispatcher.noop(), revision, new CancellationToken(),
                ToolInvocationPolicy.permissive(), "", "");
    }

    /** Compatibility constructor for callers using the pre-policy snapshot shape. */
    public AgentExecutionContext(LLMProvider provider, String providerName, String actualModel,
                                 int maxIterations, int maxTokens, int modelContextWindow,
                                 boolean thinkingEnabled, double temperature,
                                 int maxParallelToolCalls, TokenUsageStore tokenUsageStore,
                                 HookDispatcher hookDispatcher, long revision) {
        this(provider, providerName, actualModel, maxIterations, maxTokens, modelContextWindow,
                thinkingEnabled, temperature, maxParallelToolCalls, tokenUsageStore, hookDispatcher,
                revision, new CancellationToken(), ToolInvocationPolicy.permissive(), "", "");
    }
}
