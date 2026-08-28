package com.zl.ai.gladosclaw.security;

/**
 * Approval request for high-risk commands matched by the command blacklist.
 *
 * <p>When the sensitive-operation approval is enabled, a command that would be
 * hard-blocked by the keyword blacklist (e.g. {@code sudo}, {@code shutdown},
 * {@code rm -rf} outside the workspace) is instead routed to the user for a
 * per-invocation decision. A denied or timed-out request falls back to the
 * existing hard block; approval only bypasses the keyword blacklist for the
 * current call and never changes the sandbox mode or the inline-interpreter
 * (P0-03) protections.</p>
 */
public final class SensitiveOperationApproval {
    public static final String PERMISSION = "SENSITIVE_OPERATION";

    private SensitiveOperationApproval() { }

    /** Requests approval to run a high-risk command; returns true unless the user denied. */
    public static boolean allowed(SecurityApprovalService approvals, String sessionKey,
                                  String pattern, String command, String workingDir) {
        if (approvals == null) return false;
        SecurityApprovalService.ApprovalDecision decision = approvals.requestDecision(
                sessionKey, PERMISSION,
                "Agent 请求执行高危命令，命中黑名单规则：" + pattern, command, workingDir);
        return decision != SecurityApprovalService.ApprovalDecision.DENIED;
    }
}
