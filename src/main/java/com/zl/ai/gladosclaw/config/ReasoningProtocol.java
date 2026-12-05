package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/**
 * Request-side protocol used to enable a model's reasoning output.
 *
 * <p>The protocol belongs to a configured model route, not to a provider name:
 * one provider may expose several gateways or models with different request
 * schemas.</p>
 */
public enum ReasoningProtocol {
    NONE("none"),
    REASONING_EFFORT("reasoning_effort"),
    ENABLE_THINKING("enable_thinking"),
    THINKING_OBJECT("thinking_object");

    private final String wireValue;

    ReasoningProtocol(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    @JsonCreator
    public static ReasoningProtocol fromJson(String value) {
        if (value == null || value.isBlank()) return NONE;
        String normalized = value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        for (ReasoningProtocol protocol : values()) {
            if (protocol.wireValue.equals(normalized) || protocol.name().equals(normalized.toUpperCase(Locale.ROOT))) {
                return protocol;
            }
        }
        throw new IllegalArgumentException("Unknown reasoning protocol: " + value);
    }

    /**
     * Wire value that explicitly turns reasoning off for this protocol.
     *
     * <p>These are protocol-level defaults, not vendor-confirmed values: a model
     * route may override them (or declare itself non-disableable) through
     * {@code thinking_disable_value}. {@link #NONE} has no disable semantics at
     * all and returns {@code null} so callers keep omitting the parameter instead
     * of guessing one.</p>
     *
     * @return the disable value, or {@code null} when the protocol cannot express one
     */
    public String defaultDisableValue() {
        return switch (this) {
            case REASONING_EFFORT -> "none";
            case ENABLE_THINKING -> "false";
            case THINKING_OBJECT -> "disabled";
            case NONE -> null;
        };
    }
}
