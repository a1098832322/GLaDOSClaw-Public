package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Approval broker for sandbox permission upgrades requested by tools. */
public final class SecurityApprovalService {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("security.approval");
    private static final long TIMEOUT_MINUTES = 10;
    private final ConcurrentHashMap<String, PendingApproval> pending = new ConcurrentHashMap<>();
    /** In-memory grants. They deliberately do not survive a process restart. */
    private final ConcurrentHashMap<String, SandboxMode> sessionGrants = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> externalAccessGrants = new ConcurrentHashMap<>();

    public enum ApprovalScope {
        ONCE,
        SESSION
    }

    public enum ApprovalDecision {
        DENIED,
        APPROVED_ONCE,
        APPROVED_SESSION
    }

    public static final class PendingApproval {
        public final String id;
        public final String sessionKey;
        public final String permission;
        public final String justification;
        public final String command;
        public final String workingDirectory;
        public final long createdAt;
        private final CompletableFuture<ApprovalScope> decision = new CompletableFuture<>();

        PendingApproval(String sessionKey, String permission, String justification,
                        String command, String workingDirectory) {
            this.id = UUID.randomUUID().toString();
            this.sessionKey = sessionKey == null ? "" : sessionKey;
            this.permission = permission;
            this.justification = justification == null ? "" : justification;
            this.command = command;
            this.workingDirectory = workingDirectory;
            this.createdAt = System.currentTimeMillis();
        }
    }

    public boolean request(String sessionKey, String permission, String justification,
                           String command, String workingDirectory) {
        ApprovalDecision result = requestDecision(sessionKey, permission, justification, command, workingDirectory);
        return result == ApprovalDecision.APPROVED_ONCE || result == ApprovalDecision.APPROVED_SESSION;
    }

    /**
     * Requests permission and returns the scope selected by the user. A session grant
     * is reused for the same session and the same or a lower sandbox level.
     */
    public ApprovalDecision requestDecision(String sessionKey, String permission, String justification,
                                            String command, String workingDirectory) {
        SandboxMode requestedMode = parseMode(permission);
        if (WorkspaceAccessApproval.PERMISSION.equals(permission)
                && externalAccessGrants.containsKey(normalizeSessionKey(sessionKey))) {
            return ApprovalDecision.APPROVED_SESSION;
        }
        SandboxMode grantedMode = sessionGrants.get(normalizeSessionKey(sessionKey));
        if (requestedMode != null && grantedMode != null && grantedMode.ordinal() >= requestedMode.ordinal()) {
            logger.debug("Reusing session security approval", Map.of(
                    "permission", permission, "sessionKey", normalizeSessionKey(sessionKey)));
            return ApprovalDecision.APPROVED_SESSION;
        }
        PendingApproval approval = new PendingApproval(sessionKey, permission, justification,
                command, workingDirectory);
        pending.put(approval.id, approval);
        logger.info("Security approval requested", Map.of(
                "approvalId", approval.id, "permission", permission,
                "sessionKey", approval.sessionKey));
        try {
            ApprovalScope scope = approval.decision.get(TIMEOUT_MINUTES, TimeUnit.MINUTES);
            if (scope == ApprovalScope.SESSION && requestedMode != null && !approval.sessionKey.isBlank()) {
                sessionGrants.merge(approval.sessionKey, requestedMode,
                        (current, requested) -> current.ordinal() >= requested.ordinal() ? current : requested);
                return ApprovalDecision.APPROVED_SESSION;
            }
            if (scope == ApprovalScope.SESSION && WorkspaceAccessApproval.PERMISSION.equals(permission)
                    && !approval.sessionKey.isBlank()) {
                externalAccessGrants.put(approval.sessionKey, Boolean.TRUE);
                return ApprovalDecision.APPROVED_SESSION;
            }
            return ApprovalDecision.APPROVED_ONCE;
        } catch (Exception e) {
            return ApprovalDecision.DENIED;
        } finally {
            pending.remove(approval.id, approval);
        }
    }

    public Collection<PendingApproval> getPending() {
        return pending.values();
    }

    public boolean resolve(String approvalId, boolean approved) {
        return resolve(approvalId, approved, ApprovalScope.ONCE);
    }

    public boolean resolve(String approvalId, boolean approved, ApprovalScope scope) {
        PendingApproval approval = pending.get(approvalId);
        if (approval == null) return false;
        if (scope == null) scope = ApprovalScope.ONCE;
        boolean resolved = approval.decision.complete(approved ? scope : ApprovalScope.ONCE);
        if (resolved) {
            logger.info("Security approval resolved", Map.of(
                    "approvalId", approvalId, "approved", approved, "scope", approved ? scope.name() : "DENIED"));
        }
        return resolved;
    }

    /** Removes all in-memory grants for a conversation. */
    public void revokeSession(String sessionKey) {
        if (sessionKey != null) {
            sessionGrants.remove(sessionKey);
            externalAccessGrants.remove(sessionKey);
        }
    }

    private static String normalizeSessionKey(String sessionKey) {
        return sessionKey == null ? "" : sessionKey;
    }

    private static SandboxMode parseMode(String permission) {
        if (permission == null) return null;
        try {
            return SandboxMode.valueOf(permission);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
