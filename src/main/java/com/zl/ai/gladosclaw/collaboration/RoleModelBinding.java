package com.zl.ai.gladosclaw.collaboration;

import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import com.zl.ai.gladosclaw.config.ReasoningLevels;
import com.zl.ai.gladosclaw.providers.LLMProvider;

/** Resolved provider/model pair for a collaboration role. */
public record RoleModelBinding(LLMProvider provider, String providerName, String actualModel, String source,
                               ReasoningProtocol reasoningProtocol, String reasoningLevel) {
    public RoleModelBinding(LLMProvider provider, String providerName, String actualModel, String source) {
        this(provider, providerName, actualModel, source, ReasoningProtocol.NONE, ReasoningLevels.DEFAULT);
    }

    public RoleModelBinding(LLMProvider provider, String providerName, String actualModel, String source,
                            ReasoningProtocol reasoningProtocol) {
        this(provider, providerName, actualModel, source, reasoningProtocol, ReasoningLevels.DEFAULT);
    }

    public RoleModelBinding {
        if (provider == null) throw new IllegalArgumentException("provider must not be null");
        if (providerName == null || providerName.isBlank()) providerName = provider.getName();
        if (actualModel == null || actualModel.isBlank()) throw new IllegalArgumentException("actualModel must not be blank");
        if (source == null || source.isBlank()) source = "caller_context";
        reasoningProtocol = reasoningProtocol == null ? ReasoningProtocol.NONE : reasoningProtocol;
        reasoningLevel = ReasoningLevels.normalize(reasoningLevel);
        if (reasoningLevel.isBlank()) reasoningLevel = ReasoningLevels.DEFAULT;
    }
}
