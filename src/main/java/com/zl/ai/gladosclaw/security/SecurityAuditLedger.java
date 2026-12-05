package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Append-only security decision ledger (§9).
 *
 * <p>Wraps {@link ApprovalAuditLedger} with the two guarantees the AI delegation
 * requirement adds on top of the existing approval ledger:</p>
 * <ol>
 *   <li><b>Persist before execute (U-05 / §8.5).</b> An AI-delegated approval is
 *       only usable after its record has been durably written. A failed write
 *       blocks the operation instead of being retried "later".</li>
 *   <li><b>No "allowed" one-liners.</b> An AI delegation record carries the
 *       structured reason codes, risk summary, model route and redacted command
 *       digest — never just a bare decision.</li>
 * </ol>
 *
 * <p>The ledger also implements the retention contract of §9.2: entries that are
 * still pending or disputed are never pruned automatically.</p>
 */
public final class SecurityAuditLedger {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("security.audit.ledger");
    /** §9.2 suggested online retention; overridable by the operator. */
    public static final int DEFAULT_RETENTION_DAYS = 90;

    private final ApprovalAuditLedger ledger;
    private volatile boolean persistenceRequired;

    public SecurityAuditLedger() {
        this(new ApprovalAuditLedger());
    }

    public SecurityAuditLedger(ApprovalAuditLedger ledger) {
        this.ledger = ledger == null ? new ApprovalAuditLedger() : ledger;
        this.ledger.setRetentionDays(DEFAULT_RETENTION_DAYS);
    }

    public ApprovalAuditLedger delegate() { return ledger; }

    public void setPersistencePath(Path path) { ledger.setPersistencePath(path); }

    /** Production mode must fail closed when durable audit storage is absent. */
    public void requirePersistence(boolean required) { persistenceRequired = required; }

    public boolean isDegraded() { return ledger.isDegraded(); }

    /**
     * Durably records one decision.
     *
     * @return true only when the record was written (or the ledger has no
     *         persistence configured, which is the in-memory test mode).
     */
    public synchronized boolean record(ApprovalAuditLedger.ApprovalAuditEvent event) {
        if (event == null) return false;
        if (persistenceRequired && !ledger.isPersistenceConfigured()) {
            logger.error("Security audit record rejected: durable storage is not configured",
                    java.util.Map.of("eventType", event.eventType()));
            return false;
        }
        long failuresBefore = ledger.persistenceFailureCount();
        ledger.record(event);
        if (ledger.persistenceFailureCount() > failuresBefore) {
            logger.error("Security audit record could not be persisted", java.util.Map.of(
                    "eventType", event.eventType(),
                    "operationId", event.operationId()));
            return false;
        }
        return true;
    }

    /**
     * Records an AI-delegated approval. Must succeed before the operation runs
     * (§8.5); callers treat {@code false} as AUDIT_PERSIST_FAILED and block.
     */
    public boolean recordAiDelegation(String approvalId, OperationDescriptor operation,
                                      String actor, String sessionKey, String rootExecutionId,
                                      AiAuditVerdict verdict, String policyVersion) {
        if (verdict == null) return false;
        ApprovalAuditLedger.ApprovalAuditEvent event = new ApprovalAuditLedger.ApprovalAuditEvent(
                System.currentTimeMillis(),
                "ai_approved",
                approvalId,
                operation == null ? "" : operation.fingerprint(),
                operation == null ? "" : operation.toolId(),
                operation == null ? "" : operation.operationKind().name(),
                verdict.decision().name(),
                "AI:" + verdict.model(),
                policyVersion,
                actor,
                sessionKey,
                rootExecutionId,
                "audit:" + String.join(",", verdict.reasonCodes()),
                "AI",
                operation != null && operation.sandboxAvailable(),
                operation == null ? List.of() : operation.requiredActions());
        return record(event);
    }

    /** Records the human fallback that follows an AI DENY / uncertainty / failure. */
    public boolean recordHumanFallback(String approvalId, OperationDescriptor operation,
                                       String reasonCode, String actor, String sessionKey,
                                       String rootExecutionId, String policyVersion) {
        ApprovalAuditLedger.ApprovalAuditEvent event = new ApprovalAuditLedger.ApprovalAuditEvent(
                System.currentTimeMillis(),
                "audit_requires_human",
                approvalId,
                operation == null ? "" : operation.fingerprint(),
                operation == null ? "" : operation.toolId(),
                operation == null ? "" : operation.operationKind().name(),
                "REQUIRE_HUMAN",
                "AI",
                policyVersion,
                actor,
                sessionKey,
                rootExecutionId,
                reasonCode,
                "AI",
                operation != null && operation.sandboxAvailable(),
                operation == null ? List.of() : operation.requiredActions());
        return record(event);
    }

    public List<ApprovalAuditLedger.ApprovalAuditEvent> events() { return ledger.events(); }

    public List<ApprovalAuditLedger.ApprovalAuditEvent> eventsFor(String actor) {
        return ledger.eventsFor(actor);
    }

    /**
     * One operation's timeline from request to execution (§9.2). Entries are
     * correlated by operation fingerprint so a human can expand a single
     * operation instead of reading the whole ledger.
     */
    public List<ApprovalAuditLedger.ApprovalAuditEvent> timeline(String operationId) {
        if (operationId == null || operationId.isBlank()) return List.of();
        List<ApprovalAuditLedger.ApprovalAuditEvent> result = new ArrayList<>();
        for (ApprovalAuditLedger.ApprovalAuditEvent event : ledger.events()) {
            if (operationId.equals(event.operationId()) || operationId.equals(event.approvalId())) {
                result.add(event);
            }
        }
        return List.copyOf(result);
    }

    /** Filtered view for the audit query UI (§9.2). */
    public List<ApprovalAuditLedger.ApprovalAuditEvent> query(AuditQuery query, String actor, boolean global) {
        List<ApprovalAuditLedger.ApprovalAuditEvent> visible = global
                ? ledger.events() : ledger.eventsFor(actor);
        if (query == null) return visible;
        List<ApprovalAuditLedger.ApprovalAuditEvent> result = new ArrayList<>();
        for (ApprovalAuditLedger.ApprovalAuditEvent event : visible) {
            if (query.matches(event)) result.add(event);
        }
        return List.copyOf(result);
    }

    /** Retention must not prune records that are still pending or disputed (§9.2). */
    public void setRetentionDays(int days) {
        ledger.setRetentionDays(Math.max(1, days));
    }

    /** Audit storage health for the operator dashboard. */
    public java.util.Map<String, Object> health() { return ledger.health(); }

    /** Bounded filter for the audit query UI. */
    public record AuditQuery(Long from, Long to, String actor, String sessionKey, String rule,
                             String decision, String model, String toolId, String approvalType,
                             String teamId) {
        public AuditQuery(Long from, Long to, String actor, String sessionKey, String rule,
                          String decision, String model, String toolId, String approvalType) {
            this(from, to, actor, sessionKey, rule, decision, model, toolId, approvalType, "");
        }

        public AuditQuery(Long from, Long to, String actor, String sessionKey, String rule,
                          String decision, String model, String toolId) {
            this(from, to, actor, sessionKey, rule, decision, model, toolId, "", "");
        }

        public AuditQuery {
            actor = actor == null ? "" : actor.trim();
            sessionKey = sessionKey == null ? "" : sessionKey.trim();
            rule = rule == null ? "" : rule.trim();
            decision = decision == null ? "" : decision.trim().toUpperCase(java.util.Locale.ROOT);
            model = model == null ? "" : model.trim();
            toolId = toolId == null ? "" : toolId.trim();
            approvalType = approvalType == null ? "" : approvalType.trim().toUpperCase(java.util.Locale.ROOT);
            teamId = teamId == null ? "" : teamId.trim();
        }

        static AuditQuery empty() {
            return new AuditQuery(null, null, "", "", "", "", "", "", "");
        }

        boolean matches(ApprovalAuditLedger.ApprovalAuditEvent event) {
            if (from != null && event.timestamp() < from) return false;
            if (to != null && event.timestamp() > to) return false;
            if (!actor.isEmpty() && !event.actor().contains(actor)) return false;
            if (!sessionKey.isEmpty() && !event.sessionKey().contains(sessionKey)) return false;
            if (!rule.isEmpty() && !event.matchedRule().contains(rule)) return false;
            if (!decision.isEmpty() && !event.decision().toUpperCase(java.util.Locale.ROOT).equals(decision)) return false;
            if (!model.isEmpty() && !event.preset().contains(model)) return false;
            if (!toolId.isEmpty() && !event.toolId().equals(toolId)) return false;
            if (!matchesApprovalType(event, approvalType)) return false;
            if (!teamId.isEmpty() && !teamId.equals(event.teamId())) return false;
            return true;
        }
    }

    /** Classifies only explicit approval decisions; request/execution events stay unclassified. */
    public static boolean matchesApprovalType(ApprovalAuditLedger.ApprovalAuditEvent event,
                                              String approvalType) {
        if (event == null || approvalType == null || approvalType.isBlank()) return true;
        String normalized = approvalType.trim().toUpperCase(java.util.Locale.ROOT);
        String eventType = event.eventType().toLowerCase(java.util.Locale.ROOT);
        if ("AI".equals(normalized)) {
            return "ai_approved".equals(eventType) || "audit_requires_human".equals(eventType);
        }
        if ("HUMAN".equals(normalized)) {
            return "approved".equals(eventType) || "denied".equals(eventType);
        }
        return false;
    }

    /** Convenience for tests: verify the ledger file exists and is readable. */
    static boolean persisted(Path path) {
        return path != null && Files.isRegularFile(path);
    }

    /** The audit model has no tool-execution rights and must never be re-audited (§8.4). */
    public static boolean isAuditModelTool(String toolId) {
        return AgentSecurityConfig.AuditAiConfig.class.getSimpleName().equalsIgnoreCase(toolId)
                || "security_audit_ai".equals(toolId);
    }
}
