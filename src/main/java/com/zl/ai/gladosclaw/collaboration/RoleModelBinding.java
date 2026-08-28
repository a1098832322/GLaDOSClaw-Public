package com.zl.ai.gladosclaw.collaboration;

import com.zl.ai.gladosclaw.providers.LLMProvider;

/** Resolved provider/model pair for a collaboration role. */
public record RoleModelBinding(LLMProvider provider, String providerName, String actualModel, String source) {
    public RoleModelBinding {
        if (provider == null) throw new IllegalArgumentException("provider must not be null");
        if (providerName == null || providerName.isBlank()) providerName = provider.getName();
        if (actualModel == null || actualModel.isBlank()) throw new IllegalArgumentException("actualModel must not be blank");
        if (source == null || source.isBlank()) source = "caller_context";
    }
}
