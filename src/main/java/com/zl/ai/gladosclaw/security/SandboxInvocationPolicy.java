package com.zl.ai.gladosclaw.security;

import java.nio.file.Path;

/** Immutable policy captured for one process/tool invocation. */
public record SandboxInvocationPolicy(
        SandboxMode mode,
        Path workspaceRoot,
        boolean networkAllowed,
        String sessionId,
        boolean approvedOverride) {

    public SandboxInvocationPolicy {
        mode = mode == null ? SandboxMode.READ_ONLY : mode;
        if (workspaceRoot == null) {
            throw new IllegalArgumentException("workspaceRoot must not be null");
        }
        workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        sessionId = sessionId == null ? "" : sessionId;
    }

    public static SandboxInvocationPolicy from(SecurityGuard guard, String sessionId) {
        if (guard == null) {
            return new SandboxInvocationPolicy(SandboxMode.DANGER_FULL_ACCESS,
                    Path.of(System.getProperty("user.dir")), true, sessionId, false);
        }
        SandboxMode mode = guard.isRestrictToWorkspace()
                ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
        return new SandboxInvocationPolicy(mode, Path.of(guard.getWorkspace()), true, sessionId, false);
    }
}
