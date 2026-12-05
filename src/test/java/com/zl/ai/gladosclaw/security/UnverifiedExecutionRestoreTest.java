package com.zl.ai.gladosclaw.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N-04：重启时崩溃在已批准/执行中的操作——留下可查询的"待核实"记录，
 * 不静默丢弃、不自动重放、不能当作已执行成功。
 */
class UnverifiedExecutionRestoreTest {
    @TempDir
    Path tempDir;

    private OperationDescriptor operation() {
        return OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE)
                .build();
    }

    @Test
    void crashDuringExecutionBecomesQueryableUnverifiedRecord() throws Exception {
        Path state = tempDir.resolve("state").resolve("pending-approvals.json");
        SecurityApprovalService first = new SecurityApprovalService();
        first.setTimeoutMillis(60_000);
        first.setPendingPersistencePath(state);
        OperationDescriptor operation = operation();

        CompletableFuture<SecurityApprovalService.ApprovalDecision> waiting =
                CompletableFuture.supplyAsync(() -> first.requestOperation(
                        "web:restart", null, operation, "run tests", "mvn test", tempDir.toString()));
        SecurityApprovalService.PendingApproval original = first.getPending().stream().findFirst()
                .orElseGet(() -> {
                    for (int i = 0; i < 100 && first.getPending().isEmpty(); i++) {
                        try { Thread.sleep(10); } catch (InterruptedException ignored) { }
                    }
                    return first.getPending().stream().findFirst().orElseThrow();
                });
        assertTrue(Files.isRegularFile(state));

        // 模拟"批准后、执行中崩溃"：把持久化快照改成 EXECUTING 后重启。
        // 卡片此刻可能停在 EVALUATING 或 WAITING_HUMAN（服务端评估是异步的），两者都改。
        String persisted = Files.readString(state, StandardCharsets.UTF_8);
        String executing = persisted.replace("\"status\":\"EVALUATING\"", "\"status\":\"EXECUTING\"")
                .replace("\"status\":\"WAITING_HUMAN\"", "\"status\":\"EXECUTING\"");
        assertTrue(executing.contains("\"status\":\"EXECUTING\""), () -> "实际快照：" + persisted);
        Files.writeString(state, executing, StandardCharsets.UTF_8);

        SecurityApprovalService restarted = new SecurityApprovalService();
        restarted.setPendingPersistencePath(state);

        // 待核实记录可查询、关联原操作；不进待审批列表（不可再次批准/拒绝）。
        assertEquals(1, restarted.getPendingVerifications().size());
        SecurityApprovalService.PendingApproval verification =
                restarted.getPendingVerifications().get(0);
        assertEquals(SecurityApprovalService.ApprovalStatus.UNVERIFIED_EXECUTION, verification.status());
        assertEquals(original.operationId, verification.operationId);
        assertTrue(restarted.getPending().stream().noneMatch(item -> item.id.equals(original.id)),
                "待核实记录不得作为可决策卡片恢复");
        // 审计留痕
        assertTrue(restarted.getAuditLedger().events().stream()
                        .anyMatch(event -> "execution_unverified".equals(event.eventType())
                                && original.operationId.equals(event.operationId())));

        // 用户知悉：解除展示与持久化 tombstone，但不产生任何授权。
        assertTrue(restarted.acknowledgeVerification(verification.id, "alice"));
        assertTrue(restarted.getPendingVerifications().isEmpty());
        assertFalse(restarted.getGrants().stream().anyMatch(grant -> !grant.isRevoked()),
                "知悉待核实记录不得生成授权");

        // 再次重启：已知悉的记录不再出现。
        SecurityApprovalService third = new SecurityApprovalService();
        third.setPendingPersistencePath(state);
        assertTrue(third.getPendingVerifications().isEmpty());
    }
}
