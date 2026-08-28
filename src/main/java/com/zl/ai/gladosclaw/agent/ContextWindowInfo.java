package com.zl.ai.gladosclaw.agent;

/** Context window value plus the evidence supporting it. */
public record ContextWindowInfo(int tokens, Source source) {
    public enum Source {
        CONFIGURED("configured"),
        PROVIDER_CONFIRMED("provider_confirmed"),
        FALLBACK("fallback");

        private final String wireValue;

        Source(String wireValue) { this.wireValue = wireValue; }
        public String wireValue() { return wireValue; }
    }

    public ContextWindowInfo {
        tokens = tokens > 0 ? tokens : AgentConstants.DEFAULT_CONTEXT_WINDOW;
        source = source == null ? Source.FALLBACK : source;
    }
}
