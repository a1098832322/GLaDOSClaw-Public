package com.zl.ai.gladosclaw.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;

/** Request-scoped security preferences for one top-level chat turn. */
public record SecuritySelection(AgentSecurityConfig.ApprovalMode approvalMode,
                                AgentSecurityConfig.FileAccessScope fileAccess) {

    /**
     * Parses the optional web request object. A missing object or empty object
     * preserves the environment security configuration for the turn. A present
     * but malformed {@code securitySelection} (non-object, or object without any
     * recognized field) is rejected so a bad payload cannot silently degrade to
     * the environment default.
     */
    public static SecuritySelection fromJson(JsonNode body) {
        if (body == null) return null;
        JsonNode selection = body.get("securitySelection");
        if (selection == null || selection.isNull()) {
            if (!body.has("approvalMode") && !body.has("fileAccess")) return null;
            selection = body;
        }
        if (!selection.isObject()) {
            throw new IllegalArgumentException("securitySelection 必须是对象");
        }
        if (!selection.has("approvalMode") && !selection.has("fileAccess")) {
            throw new IllegalArgumentException("securitySelection 需至少包含 approvalMode 或 fileAccess");
        }
        AgentSecurityConfig.ApprovalMode approvalMode = parseEnum(selection.get("approvalMode"),
                AgentSecurityConfig.ApprovalMode.class, "approvalMode");
        AgentSecurityConfig.FileAccessScope fileAccess = parseEnum(selection.get("fileAccess"),
                AgentSecurityConfig.FileAccessScope.class, "fileAccess");
        return new SecuritySelection(approvalMode, fileAccess);
    }

    private static <T extends Enum<T>> T parseEnum(JsonNode value, Class<T> type, String field) {
        if (value == null || value.isNull()) return null;
        if (!value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(field + " 必须是有效字符串");
        }
        try {
            return Enum.valueOf(type, value.asText().trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(field + " 取值无效");
        }
    }
}
