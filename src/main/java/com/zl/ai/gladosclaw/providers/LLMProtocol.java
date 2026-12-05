package com.zl.ai.gladosclaw.providers;

/** Chat wire protocol belongs to a model route, never to a provider. */
public enum LLMProtocol {
    CHAT_COMPLETIONS, RESPONSES;

    @com.fasterxml.jackson.annotation.JsonCreator
    public static LLMProtocol fromWire(String value) {
        if (value == null || value.isBlank()) return CHAT_COMPLETIONS;
        try { return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("chat_protocol 只允许 CHAT_COMPLETIONS 或 RESPONSES");
        }
    }
}
