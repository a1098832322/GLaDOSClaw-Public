package com.zl.ai.gladosclaw.tools;

public record ToolAuthorizationDecision(Decision decision, String reason) {
    public enum Decision { ALLOW, DENY, REQUIRE_APPROVAL }

    public static ToolAuthorizationDecision allow() { return new ToolAuthorizationDecision(Decision.ALLOW, null); }
    public static ToolAuthorizationDecision deny(String reason) { return new ToolAuthorizationDecision(Decision.DENY, reason); }
}
