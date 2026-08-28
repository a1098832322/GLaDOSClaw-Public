package com.zl.ai.gladosclaw.collaboration.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Optional;

/** Strict server-side verdict used by workflow self-review. */
public record ReviewVerdict(boolean approved, String reason) {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static Optional<ReviewVerdict> parse(String response) {
        try {
            JsonNode node = MAPPER.readTree(response);
            if (node == null || !node.isObject() || !node.has("approved")
                    || !node.get("approved").isBoolean()) {
                return Optional.empty();
            }
            String reason = node.path("reason").asText("");
            return Optional.of(new ReviewVerdict(node.get("approved").asBoolean(), reason));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }
}
