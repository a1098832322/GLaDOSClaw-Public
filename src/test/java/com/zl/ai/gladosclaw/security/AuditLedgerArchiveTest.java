package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.security.ApprovalAuditLedger.ApprovalAuditEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N-05：受保护记录不再让内存上限被击穿——超限时进入有界归档且可追溯查询。
 */
class AuditLedgerArchiveTest {
    @TempDir
    Path tempDir;

    private static ApprovalAuditEvent event(String type, String approvalId, String operationId, long timestamp) {
        return new ApprovalAuditEvent(timestamp, type, approvalId, operationId, "exec", "PROCESS_EXECUTION",
                "PENDING", "SMART", "3", "alice", "web:alice", "root-1", "", "", true,
                List.of(), 0L, null, "", 0L, "");
    }

    @Test
    void protectedEventsAreArchivedInsteadOfPinningMemoryAboveTheLimit() throws Exception {
        Path ledgerFile = tempDir.resolve("state/approval-audit.jsonl");
        ApprovalAuditLedger ledger = new ApprovalAuditLedger(ledgerFile, 100);

        // 120 条全部受保护（requested → PENDING 生命周期），远超 maxEvents=100。
        for (int i = 0; i < 120; i++) {
            ledger.record(event("requested", "appr-" + i, "op-" + i, System.currentTimeMillis()));
        }

        // 内存上限不再被"全部受保护"击穿。
        assertEquals(100, ledger.events().size());
        assertEquals(20, ledger.archivedCount());
        // 归档可追溯：最近归档事件可读回，且保留 operationId 关联。
        Path archive = ledger.getArchivePath();
        assertTrue(Files.isRegularFile(archive));
        List<ApprovalAuditEvent> archived = ledger.archivedEvents(200);
        assertEquals(20, archived.size());
        assertTrue(archived.stream().anyMatch(item -> "op-0".equals(item.operationId())),
                "最旧的受保护事件应进入归档");
        // 主账本仍保留较新的事件（内存中可见）。
        assertTrue(ledger.events().stream().anyMatch(item -> "op-119".equals(item.operationId())));
        assertEquals(0L, ledger.archiveFailureCount());
    }

    @Test
    void unprotectedEventsStillPrunedWithoutArchiveWhenUnderLimit() {
        ApprovalAuditLedger ledger = new ApprovalAuditLedger();
        long old = System.currentTimeMillis() - 90L * 86_400_000L;
        // 未配置持久化路径：归档路径为 null，超龄未保护事件在写入时即被清理（沿用旧语义）。
        ledger.record(new ApprovalAuditEvent(old, "execution_finished", "appr-x", "op-x", "exec",
                "PROCESS_EXECUTION", "SUCCEEDED", "SMART", "3", "alice", "web:alice", "root-1",
                "", "", true, List.of(), 0L, 0, "", 5L, ""));
        assertTrue(ledger.events().isEmpty(), "超龄未保护事件不应留在内存");
        assertEquals(1L, ledger.archivedCount(), "清理动作应留痕计数");
        // 受保护的同龄事件必须保留（保护优先于保留期）。
        ledger.record(new ApprovalAuditEvent(old, "requested", "appr-y", "op-y", "exec",
                "PROCESS_EXECUTION", "PENDING", "SMART", "3", "alice", "web:alice", "root-1",
                "", "", true, List.of(), 0L, null, "", 0L, ""));
        assertEquals(1, ledger.events().size());
    }

    @Test
    void archiveSurvivesLedgerRecreationForLaterQuery() throws Exception {
        Path ledgerFile = tempDir.resolve("state/approval-audit.jsonl");
        ApprovalAuditLedger first = new ApprovalAuditLedger(ledgerFile, 100);
        for (int i = 0; i < 110; i++) {
            first.record(event("requested", "appr-" + i, "op-" + i, System.currentTimeMillis()));
        }
        assertEquals(10, first.archivedCount());

        // 重建（模拟重启）：归档文件仍在，历史可查；内存只载入主文件。
        ApprovalAuditLedger restarted = new ApprovalAuditLedger(ledgerFile, 100);
        assertEquals(100, restarted.events().size());
        List<ApprovalAuditEvent> archived = restarted.archivedEvents(50);
        assertEquals(10, archived.size());
        assertTrue(archived.stream().anyMatch(item -> "op-0".equals(item.operationId())));
        // 归档内容不含秘密正文（本用例事件本身无正文，验证归档读取链路不注入字段）。
        assertFalse(Files.readString(restarted.getArchivePath(), StandardCharsets.UTF_8).contains("secret"));
    }
}
