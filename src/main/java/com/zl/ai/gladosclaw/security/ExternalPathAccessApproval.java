package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;

/**
 * Applies the workspace-outside access policy to file tools.
 * Workspace paths are allowed directly; an outside path is allowed only when
 * configured or after an approval for the current conversation.
 */
public final class ExternalPathAccessApproval {
    private ExternalPathAccessApproval() { }

    public static String check(SecurityGuard guard, SecurityApprovalService approvals,
                               String sessionKey, String path, boolean write) {
        return check(guard, approvals, sessionKey, null, path, write);
    }

    public static String check(SecurityGuard guard, SecurityApprovalService approvals,
                               String sessionKey, AgentExecutionContext executionContext,
                               String path, boolean write) {
        if (guard == null) return null;
        String error = write ? guard.checkWritePath(path) : guard.checkFilePath(path);
        if (error == null) return null;
        if (!guard.isPathOutsideWorkspace(path)) return error;
        if (approvals == null) {
            return error + "；工作空间外访问需要用户审批";
        }
        SecurityApprovalService.ApprovalDecision decision = approvals.requestExternalPath(
                sessionKey, executionContext, path, write,
                "Agent 请求访问工作空间外路径", write ? "写入 " + path : "读取 " + path);
        if (decision == SecurityApprovalService.ApprovalDecision.DENIED) {
            return error + "；工作空间外访问未获批准";
        }
        return write ? guard.checkWritePath(path, true) : guard.checkFilePath(path, true);
    }
}
