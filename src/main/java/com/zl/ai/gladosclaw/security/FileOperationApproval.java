package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;

/**
 * Single decision entry point for the file tools (§5 / A14).
 *
 * <p>Before v3 a file tool could open two cards for one operation: one for
 * "outside the workspace" and one for the operation policy. Directory scope now
 * only decides <em>where</em> (§6.1), so the scope reason is folded into the same
 * {@link OperationDescriptor} and the same {@link OperationApproval} decision —
 * one operation, one card, with the path exception and the operation reason
 * shown together.</p>
 */
public final class FileOperationApproval {
    private FileOperationApproval() { }

    /**
     * The main agent uses the configured workspace for relative-path resolution,
     * but that is not an isolated child workspace. A child task workspace is a
     * real boundary and must stay fail-closed even when the parent turn allows
     * host access.
     *
     * <p>A subagent task binds its worktree via {@link com.zl.ai.gladosclaw.runtime.WorkspaceContext}
     * (thread-bound) <em>and</em> {@code WorkspaceAware#setExecutionWorkspace} (the same field
     * the main agent uses for its session workspace selection). Comparing the resolved
     * path against the guard's default workspace cannot tell those two cases apart —
     * a desktop user switching the main agent's session workspace looks identical to a
     * subagent's isolated worktree. The thread-bound context is the only reliable signal
     * that this call is running inside an isolated attempt.</p>
     */
    public static boolean isIsolatedWorkspace(SecurityGuard guard, String candidate) {
        if (candidate == null || candidate.isBlank()) return false;
        if (guard == null || guard.getWorkspace() == null || guard.getWorkspace().isBlank()) return true;
        return com.zl.ai.gladosclaw.runtime.WorkspaceContext.current() != null;
    }

    private static java.nio.file.Path normalize(String path) {
        return java.nio.file.Path.of(path).toAbsolutePath().normalize();
    }

    /**
     * Resolves to a real path the same way {@code SecurityGuard}'s own checks do, so a
     * macOS-style symlinked root ({@code /var} -&gt; {@code /private/var}) compares equal
     * to a candidate under it. Falls back to plain normalization when resolution fails
     * (e.g. the path does not exist and has no existing ancestor) — the scope check then
     * degrades to stricter, never more permissive.
     */
    private static java.nio.file.Path resolveForScopeCheck(String path) {
        try {
            return SecurityGuard.resolveRealPath(java.nio.file.Path.of(path));
        } catch (java.io.IOException | RuntimeException e) {
            return normalize(path);
        }
    }

    /**
     * @param isolatedWorkspace when set, the path must stay inside this isolated
     *                          task workspace; a violation is a hard boundary and
     *                          never becomes an approval card.
     * @param sessionWorkspace  the session/execution's current workspace selection
     *                          (desktop users may switch it mid-conversation). When
     *                          the operation is not an isolated child-task boundary,
     *                          a path is considered within scope if it falls under
     *                          either the guard's default workspace or this one —
     *                          see {@link WorkspaceScope#withinAnyRoot}.
     * @return an error message when the operation is refused, otherwise null.
     */
    public static String check(SecurityGuard guard, SecurityApprovalService approvals,
                               String sessionKey, AgentExecutionContext context,
                               String toolId, OperationDescriptor.OperationKind kind,
                               String path, boolean read, boolean write,
                               String justification, String command, String isolatedWorkspace,
                               String sessionWorkspace) {
        if (guard == null) return null;
        boolean isolated = isIsolatedWorkspace(guard, isolatedWorkspace);
        if (isolated) {
            String isolatedError = write
                    ? guard.checkWritePathWithinWorkspace(path, isolatedWorkspace)
                    : guard.checkFilePathWithinWorkspace(path, isolatedWorkspace);
            if (isolatedError != null) return isolatedError;
        }
        boolean outsideWorkspace = !isolated && !withinAnyRootSafe(guard, sessionWorkspace, path);
        OperationDescriptor operation = OperationDescriptor.builder(toolId, kind)
                .path(path).read(read).write(write)
                .risk(OperationDescriptor.Risk.NORMAL)
                .withinWorkspace(!outsideWorkspace)
                .authority(context, sessionKey)
                .build();
        return OperationApproval.check(guard, approvals, sessionKey, context, operation,
                justification, command, path);
    }

    /** Mirrors {@code SecurityGuard.isPathOutsideWorkspace}'s fail-safe: any resolution error counts as outside. */
    private static boolean withinAnyRootSafe(SecurityGuard guard, String sessionWorkspace, String path) {
        try {
            return WorkspaceScope.withinAnyRoot(guard.getWorkspace(), sessionWorkspace, resolveForScopeCheck(path));
        } catch (Exception e) {
            return false;
        }
    }
}
