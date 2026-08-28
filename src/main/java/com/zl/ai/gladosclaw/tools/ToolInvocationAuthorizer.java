package com.zl.ai.gladosclaw.tools;

import java.util.Map;

/** Single authorization seam used before every registered tool invocation. */
public final class ToolInvocationAuthorizer {
    public ToolAuthorizationDecision authorize(String toolName, Map<String, Object> arguments,
                                                ToolInvocationPolicy policy) {
        if (policy == null) return ToolAuthorizationDecision.allow();
        if (policy.deniedTools().contains(toolName)) {
            return ToolAuthorizationDecision.deny("tool explicitly denied: " + toolName);
        }
        if (!policy.allowedTools().isEmpty() && !policy.allowedTools().contains(toolName)) {
            return ToolAuthorizationDecision.deny("tool is not in the execution allow-list: " + toolName);
        }
        if ("exec".equals(toolName) && !policy.processAllowed()) {
            return ToolAuthorizationDecision.deny("external process execution is disabled");
        }
        if (("web_fetch".equals(toolName) || "web_search".equals(toolName))
                && !policy.networkAllowed()) {
            return ToolAuthorizationDecision.deny("network access is disabled");
        }
        return ToolAuthorizationDecision.allow();
    }
}
