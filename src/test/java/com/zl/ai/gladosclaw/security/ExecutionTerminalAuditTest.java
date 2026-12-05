package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.security.ApprovalAuditLedger.ApprovalAuditEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N-03：执行终态结构化（取消/超时/结果未知/后置拒绝不伪装成败）与
 * 台账写盘失败的有界补记。
 */
class ExecutionTerminalAuditTest {
    @TempDir
    Path tempDir;

    private OperationDescriptor operation(String fingerprintSuffix) {
        return OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("cmd " + fingerprintSuffix))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE)
                .build();
    }

    @Test
    void structuredTerminalStatesAreRecordedVerbatimAndStayIdempotent() {
        SecurityApprovalService service = new SecurityApprovalService();
        OperationDescriptor operation = operation("1");
        service.recordExecutionStarted(operation, "call-1", "web:operator", null);
        // 结构化终态先到；迟到的 boolean 回调不得覆盖终态（幂等保持）。
        service.recordExecutionFinished(operation, "call-1", "web:operator", null,
                SecurityApprovalService.ExecutionTerminalState.CANCELLED, null, "错误: 命令已取消", 30L);
        service.recordExecutionFinished(operation, "call-1", "web:operator", null,
                true, 0, "late callback", 99L);

        List<ApprovalAuditEvent> timeline = service.getAuditLedger().events().stream()
                .filter(event -> "execution_finished".equals(event.eventType())
                        && operation.fingerprint().equals(event.operationId()))
                .toList();
        assertEquals(1, timeline.size());
        assertEquals("CANCELLED", timeline.get(0).decision());
        assertEquals(30L, timeline.get(0).durationMs());
    }

    @Test
    void postHookDenialIsDistinctFromPlainFailure() {
        SecurityApprovalService service = new SecurityApprovalService();
        OperationDescriptor operation = operation("2");
        service.recordExecutionFinished(operation, "call-2", "web:operator", null,
                SecurityApprovalService.ExecutionTerminalState.POST_DENIED, null,
                "Error: blocked by hook: 输出含敏感内容", 12L);
        ApprovalAuditEvent finished = service.getAuditLedger().events().stream()
                .filter(event -> "execution_finished".equals(event.eventType()))
                .findFirst().orElseThrow();
        assertEquals("EXECUTED_POST_DENIED", finished.decision());
        // 审计不泄露秘密正文，但保留脱敏后的拒绝原因。
        assertTrue(finished.resultSummary().contains("blocked by hook"), finished.resultSummary());
    }

    @Test
    void unknownStateNeverMasqueradesAsSuccessOrFailure() {
        SecurityApprovalService service = new SecurityApprovalService();
        OperationDescriptor operation = operation("5");
        service.recordExecutionFinished(operation, "call-5", "web:operator", null,
                SecurityApprovalService.ExecutionTerminalState.UNKNOWN, null, null, 1L);
        ApprovalAuditEvent finished = service.getAuditLedger().events().stream()
                .filter(event -> "execution_finished".equals(event.eventType()))
                .findFirst().orElseThrow();
        assertEquals("UNKNOWN", finished.decision());
    }

    @Test
    void appendFailureKeepsEventsForReplayAndFlushesInOrderOnRecovery() throws IOException {
        Path stateDir = tempDir.resolve("state");
        Files.createDirectories(stateDir);
        SecurityApprovalService service = new SecurityApprovalService();
        Path ledgerFile = stateDir.resolve("approval-audit.jsonl");
        service.getAuditLedger().setPersistencePath(ledgerFile);

        // 磁盘"故障"：state 目录改为只读，追加写入必然失败。
        Files.setPosixFilePermissions(stateDir, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            service.recordExecutionFinished(operation("3"), "call-3", "web:operator", null,
                    SecurityApprovalService.ExecutionTerminalState.TIMEOUT, null, "错误: 命令超时，超过 30 秒", 5L);
            assertTrue(service.getAuditLedger().isDegraded(), "写盘失败必须显式 degraded");
            assertEquals(1L, service.getAuditLedger().metrics().get("replayBuffered"));
            // 内存时间线不丢：degraded 期间事件仍可查询，副作用不重执行。
            assertEquals(1, service.getAuditLedger().events().size());
        } finally {
            Files.setPosixFilePermissions(stateDir, PosixFilePermissions.fromString("rwxr-xr-x"));
        }

        // 恢复后下一条事件先按序补记（TIMEOUT），再落本条（SUCCEEDED）。
        service.recordExecutionFinished(operation("4"), "call-4", "web:operator", null,
                SecurityApprovalService.ExecutionTerminalState.SUCCEEDED, 0, "ok", 7L);

        assertEquals(0L, service.getAuditLedger().metrics().get("replayBuffered"));
        List<String> lines = Files.readAllLines(ledgerFile, StandardCharsets.UTF_8);
        assertEquals(2, lines.size(), () -> "补记后磁盘应有 2 条事件：" + lines);
        assertTrue(lines.get(0).contains("\"TIMEOUT\""), lines.get(0));
        assertTrue(lines.get(1).contains("\"SUCCEEDED\""), lines.get(1));
        assertEquals(0L, service.getAuditLedger().metrics().get("degraded"));
    }
}
