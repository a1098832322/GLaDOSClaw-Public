package com.zl.ai.gladosclaw.security;

/** Common approval check for file tools accessing paths outside the workspace. */
public final class WorkspaceAccessApproval {
    public static final String PERMISSION = "WORKSPACE_OUTSIDE_ACCESS";

    private WorkspaceAccessApproval() { }

    public static boolean allowed(SecurityGuard guard, SecurityApprovalService approvals,
                                  String sessionKey, String path, String operation) {
        if (guard == null || !guard.isPathOutsideWorkspace(path)
                || guard.isAllowWorkspaceOutsideAccess()) return true;
        if (approvals == null) return false;
        SecurityApprovalService.ApprovalDecision decision = approvals.requestDecision(
                sessionKey, PERMISSION,
                "Agent 请求" + operation + "工作空间外路径：" + path,
                operation + " " + path, path);
        return decision != SecurityApprovalService.ApprovalDecision.DENIED;
    }
}
