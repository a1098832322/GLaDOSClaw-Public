package com.zl.ai.gladosclaw.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApprovalAuditLedgerTest {
    @TempDir
    Path tempDir;

    @Test
    void persistsEventsAndMetricsWithoutCommandBody() {
        Path ledgerFile = tempDir.resolve("state").resolve("approval-audit.jsonl");
        ApprovalAuditLedger ledger = new ApprovalAuditLedger(ledgerFile);
        OperationDescriptor operation = OperationDescriptor.builder(
                        "exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).argv(List.of("mvn test"))
                .risk(OperationDescriptor.Risk.SAFE).sandboxAvailable(true).build();

        ledger.record(new ApprovalAuditLedger.ApprovalAuditEvent(
                System.currentTimeMillis(), "requested", "approval-1", operation.fingerprint(),
                operation.toolId(), operation.operationKind().name(), "PENDING", "",
                "approval-policy-v2", "web:user", "web:user", "turn-1", "operation",
                "", true, operation.requiredActions()));

        ApprovalAuditLedger restored = new ApprovalAuditLedger(ledgerFile);
        assertEquals(1L, restored.metrics().get("requested"));
        assertEquals(1, restored.events().size());
        assertEquals("PENDING", restored.events().get(0).decision());
    }

    @Test
    void aggregatesRecordedApprovalWaitTime() {
        ApprovalAuditLedger ledger = new ApprovalAuditLedger();
        ledger.record(new ApprovalAuditLedger.ApprovalAuditEvent(
                System.currentTimeMillis(), "approved", "approval-2", "operation-2",
                "exec", "PROCESS_EXECUTION", "APPROVED", "DEFAULT_APPROVAL",
                "approval-policy-v2", "web:user", "web:user", "turn-2", "user",
                "ONCE", true, List.of("execute"), 37L));

        assertEquals(37L, ledger.metrics().get("approvalWaitMs"));
    }

    @Test
    void actorProjectionDoesNotExposeAnotherUsersEventsOrMetrics() {
        ApprovalAuditLedger ledger = new ApprovalAuditLedger();
        for (String actor : List.of("alice", "bob")) {
            ledger.record(new ApprovalAuditLedger.ApprovalAuditEvent(
                    System.currentTimeMillis(), "requested", actor, actor,
                    "write_file", "FILE_WRITE", "PENDING", "DEFAULT_APPROVAL",
                    "approval-policy-v2", actor, actor, "", "operation", "ONCE", true,
                    List.of("write")));
        }
        assertEquals(1, ledger.eventsFor("alice").size());
        assertEquals(1L, ledger.metricsFor("alice").get("requested"));
        assertEquals(2L, ledger.metrics().get("requested"));
    }

    @Test
    void healthyLedgerExposesOperatorHealthWithoutCommandContent() {
        ApprovalAuditLedger ledger = new ApprovalAuditLedger();
        assertEquals("HEALTHY", ledger.health().get("status"));
        assertEquals(0L, ledger.health().get("persistenceFailureCount"));
        assertEquals(List.of(), ledger.alerts());
    }

    @Test
    void retentionProtectsPendingAndDisputedTimelines() {
        ApprovalAuditLedger ledger = new ApprovalAuditLedger();
        long old = System.currentTimeMillis() - 10L * 86_400_000L;
        ledger.record(event(old, "requested", "pending-1", "operation-pending", "PENDING"));
        ledger.record(event(old, "dispute_marked", "disputed-1", "operation-disputed", "DISPUTED"));
        for (int i = 0; i < 120; i++) {
            ledger.record(event(old, "auto_allowed", "ordinary-" + i, "ordinary-" + i, "ALLOWED"));
        }
        ledger.setRetentionDays(7);

        assertTrue(ledger.events().stream().anyMatch(item -> "pending-1".equals(item.approvalId())));
        assertTrue(ledger.events().stream().anyMatch(item -> "disputed-1".equals(item.approvalId())));
        assertTrue(ledger.events().stream().noneMatch(item -> "ordinary-0".equals(item.approvalId())));
    }

    private static ApprovalAuditLedger.ApprovalAuditEvent event(long timestamp, String type,
                                                                  String approvalId, String operationId,
                                                                  String decision) {
        return new ApprovalAuditLedger.ApprovalAuditEvent(timestamp, type, approvalId, operationId,
                "exec", "PROCESS_EXECUTION", decision, "SMART", "approval-policy-v3",
                "operator", "web:operator", "", type, "", true, List.of("execute"));
    }
}
