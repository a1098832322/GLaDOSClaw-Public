package com.zl.ai.gladosclaw.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.zl.ai.gladosclaw.config.ReasoningLevels;

/** A request-scoped reasoning preference; model routes still own the protocol. */
public record ReasoningSelection(boolean enabled, String level) {
    public ReasoningSelection {
        level = ReasoningLevels.normalize(level);
    }

    /**
     * Parses the optional web request fields. A missing pair returns {@code null}
     * so callers can preserve the configured global behavior.
     */
    public static ReasoningSelection fromJson(JsonNode body) {
        if (body == null || (!body.has("thinkingEnabled") && !body.has("thinkingLevel"))) {
            return null;
        }
        JsonNode enabledNode = body.get("thinkingEnabled");
        if (enabledNode != null && !enabledNode.isBoolean()) {
            throw new IllegalArgumentException("thinkingEnabled 必须是布尔值");
        }
        JsonNode levelNode = body.get("thinkingLevel");
        if (levelNode != null && !levelNode.isNull() && !levelNode.isTextual()) {
            throw new IllegalArgumentException("thinkingLevel 必须是字符串");
        }
        String requestedLevel = levelNode == null || levelNode.isNull() ? "" : levelNode.asText();
        if (!requestedLevel.isBlank() && ReasoningLevels.normalize(requestedLevel).isBlank()) {
            throw new IllegalArgumentException("thinkingLevel 格式无效");
        }
        // Sending only a level is treated as enabling thinking. The console sends
        // both fields, while this keeps older/custom clients unsurprising.
        boolean enabled = enabledNode == null || enabledNode.asBoolean();
        return new ReasoningSelection(enabled, requestedLevel);
    }
}
