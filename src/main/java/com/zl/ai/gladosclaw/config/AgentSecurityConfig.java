package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.zl.ai.gladosclaw.security.SandboxMode;

import java.util.ArrayList;
import java.util.List;

/** Unified security policy for agent file/process capabilities. */
public class AgentSecurityConfig {
    public enum SandboxBackend { AUTO, SYSTEM, APPLICATION }
    public enum ApplicationFallback { BLOCK_EXEC, APPLICATION_INTERCEPT }
    public enum NetworkPolicy { SSRF_GUARDED, DISABLED, ALLOW }

    /** Legacy field retained for config compatibility; workspace access is read/write by default. */
    private SandboxMode sandboxMode = SandboxMode.WORKSPACE_WRITE;
    private SandboxBackend sandboxBackend = SandboxBackend.AUTO;
    private ApplicationFallback applicationFallback = ApplicationFallback.BLOCK_EXEC;
    private NetworkPolicy networkPolicy = NetworkPolicy.SSRF_GUARDED;
    private boolean requireApprovalForDangerFullAccess = true;
    /** Whether blacklist-matched high-risk commands require per-invocation approval. */
    private boolean requireApprovalForSensitiveOperations = true;
    /** Whether the agent may access paths outside the configured workspace without approval. */
    private boolean allowWorkspaceOutsideAccess = false;
    private ApplicationGuard applicationGuard = new ApplicationGuard();

    public SandboxMode getSandboxMode() { return sandboxMode; }
    public void setSandboxMode(SandboxMode sandboxMode) {
        // READ_ONLY was the old name for the restricted mode. Restricted mode now
        // means read/write inside workspace, so normalize it for compatibility.
        this.sandboxMode = sandboxMode == SandboxMode.READ_ONLY
                ? SandboxMode.WORKSPACE_WRITE
                : (sandboxMode == null ? SandboxMode.WORKSPACE_WRITE : sandboxMode);
    }

    public SandboxBackend getSandboxBackend() { return sandboxBackend; }
    public void setSandboxBackend(SandboxBackend sandboxBackend) {
        this.sandboxBackend = sandboxBackend == null ? SandboxBackend.AUTO : sandboxBackend;
    }

    public ApplicationFallback getApplicationFallback() { return applicationFallback; }
    public void setApplicationFallback(ApplicationFallback applicationFallback) {
        this.applicationFallback = applicationFallback == null ? ApplicationFallback.BLOCK_EXEC : applicationFallback;
    }

    public NetworkPolicy getNetworkPolicy() { return networkPolicy; }
    public void setNetworkPolicy(NetworkPolicy networkPolicy) {
        this.networkPolicy = networkPolicy == null ? NetworkPolicy.SSRF_GUARDED : networkPolicy;
    }

    public boolean isRequireApprovalForDangerFullAccess() { return requireApprovalForDangerFullAccess; }
    public void setRequireApprovalForDangerFullAccess(boolean value) { this.requireApprovalForDangerFullAccess = value; }

    public boolean isRequireApprovalForSensitiveOperations() { return requireApprovalForSensitiveOperations; }
    public void setRequireApprovalForSensitiveOperations(boolean value) { this.requireApprovalForSensitiveOperations = value; }

    public boolean isAllowWorkspaceOutsideAccess() { return allowWorkspaceOutsideAccess; }
    public void setAllowWorkspaceOutsideAccess(boolean value) { this.allowWorkspaceOutsideAccess = value; }

    @JsonIgnore
    public SandboxMode getEffectiveSandboxMode() {
        return allowWorkspaceOutsideAccess ? SandboxMode.DANGER_FULL_ACCESS : SandboxMode.WORKSPACE_WRITE;
    }

    public ApplicationGuard getApplicationGuard() {
        if (applicationGuard == null) applicationGuard = new ApplicationGuard();
        return applicationGuard;
    }

    public void setApplicationGuard(ApplicationGuard applicationGuard) {
        this.applicationGuard = applicationGuard == null ? new ApplicationGuard() : applicationGuard;
    }

    @JsonIgnore
    public boolean isRestricted() { return !allowWorkspaceOutsideAccess; }

    public static class ApplicationGuard {
        private boolean commandBlacklistEnabled = true;
        private List<String> commandBlacklist = new ArrayList<>();

        public boolean isCommandBlacklistEnabled() { return commandBlacklistEnabled; }
        public void setCommandBlacklistEnabled(boolean value) { this.commandBlacklistEnabled = value; }

        public List<String> getCommandBlacklist() {
            return commandBlacklist == null ? new ArrayList<>() : commandBlacklist;
        }

        public void setCommandBlacklist(List<String> commandBlacklist) {
            this.commandBlacklist = commandBlacklist == null ? new ArrayList<>() : new ArrayList<>(commandBlacklist);
        }
    }
}
