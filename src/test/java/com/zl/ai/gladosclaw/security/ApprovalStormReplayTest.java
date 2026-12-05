package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.security.ApprovalAuditLedger.ApprovalAuditEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N-19：审批风暴效果量化与脱敏回放——合成矩阵先验证统计口径，
 * 再确认不可恢复样本被显式排除、输出不含任何秘密正文。
 */
class ApprovalStormReplayTest {

    private static ApprovalAuditEvent event(long timestamp, String type, String decision,
                                            String operationId, String root, String policyVersion,
                                            String reason, String resultSummary) {
        return new ApprovalAuditEvent(timestamp, type, "appr-" + operationId, operationId,
                "exec", "PROCESS_EXECUTION", decision, "SMART", policyVersion, "alice",
                "web:alice", root, reason, "", true, List.of("execute"), 0L,
                null, resultSummary, 0L, "");
    }

    private static List<ApprovalAuditEvent> syntheticStorm() {
        List<ApprovalAuditEvent> events = new ArrayList<>();
        long t = 1_700_000_000_000L;
        // 20 个并发同范围请求：12 次请求 + 6 次合并 + 1 次批准 + 1 次暂停拒绝。
        for (int i = 0; i < 12; i++) {
            events.add(event(t + i, "requested", "PENDING", "op-" + i, "root-1", "v3",
                    "PATH_EXCEPTION_REQUIRED", ""));
        }
        for (int i = 0; i < 6; i++) {
            events.add(event(t + 20 + i, "merged", "PENDING", "op-" + i, "root-1", "v3", "", ""));
        }
        events.add(event(t + 30, "approved", "APPROVED", "op-0", "root-1", "v3", "grant:ONCE", ""));
        events.add(event(t + 31, "grant_reused", "APPROVED", "op-1", "root-1", "v3", "grant:SESSION", ""));
        events.add(event(t + 32, "approval_paused", "PAUSED", "op-5", "root-1", "v3",
                "pending-root-limit", ""));
        events.add(event(t + 33, "denied", "DENIED", "op-6", "root-1", "v3", "user-denied", ""));
        // 另一个 root 的事件不得混入。
        events.add(event(t + 40, "requested", "PENDING", "op-other", "root-2", "v3", "", ""));
        return events;
    }

    @Test
    void syntheticMatrixCountsRequestsCardsMergeReuseAndPausePerRoot() {
        ApprovalStormReplay.ReplayResult result =
                ApprovalStormReplay.replaySynthetic(syntheticStorm(), "root-1");

        assertEquals(12L, result.counts().get("requests"));
        assertEquals(18L, result.counts().get("cards"), "卡片数 = 请求 + 合并");
        assertEquals(6L, result.counts().get("mergedRequests"));
        assertEquals(1L, result.counts().get("approvals"));
        assertEquals(1L, result.counts().get("denials"));
        assertEquals(1L, result.counts().get("pausedRequests"));
        assertEquals(1L, result.counts().get("grantReuse"));
        assertEquals(12L, result.counts().get("distinctOperations"));
        // 其他 root 的事件被排除在样本之外。
        assertEquals(22, result.totalSamples());
        assertEquals(22, result.includedSamples());
        assertTrue(result.notes().stream().anyMatch(note -> note.contains("root-1")));
    }

    @Test
    void unrecoverableAndForeignPolicySamplesAreExplicitlyExcluded() {
        List<ApprovalAuditEvent> events = new ArrayList<>(syntheticStorm());
        long t = 1_700_000_100_000L;
        events.add(event(t, "requested", "PENDING", "", "root-1", "v3", "", ""));
        events.add(event(t + 1, "requested", "PENDING", "op-bad-time", "root-1", "v3", "", ""));
        // 上一条时间戳非 0，这里单独构造 timestamp<=0 的样本。
        events.add(new ApprovalAuditEvent(0L, "requested", "appr-x", "op-zero", "exec",
                "PROCESS_EXECUTION", "PENDING", "SMART", "v3", "alice", "web:alice", "root-1",
                "", "", true, List.of(), 0L, null, "", 0L, ""));
        // 旧策略版本：不能与新策略混为同一效果切片。
        events.add(event(t + 2, "requested", "PENDING", "op-old-policy", "root-1", "v2", "", ""));

        ApprovalStormReplay.ReplayResult result =
                ApprovalStormReplay.replay(events, "root-1", "v3");

        assertEquals(1, result.excludedSamples().get("missing_operation_id"));
        assertEquals(1, result.excludedSamples().get("missing_timestamp"));
        assertEquals(1, result.excludedSamples().get("policy_version_mismatch"));
        assertEquals(23, result.includedSamples());
        assertTrue(result.notes().stream().anyMatch(note -> note.contains("已排除不可恢复样本")));
        assertTrue(result.notes().stream().anyMatch(note -> note.contains("不得外推")));
    }

    @Test
    void replayOutputCarriesNoCommandBodyOrResultSummary() {
        List<ApprovalAuditEvent> events = new ArrayList<>();
        events.add(event(1_700_000_200_000L, "execution_finished", "SUCCEEDED", "op-secret", "root-1", "v3",
                "execution-boundary", "curl -H 'Authorization: Bearer super-secret-token' https://api.example.com"));
        events.add(event(1_700_000_200_001L, "requested", "PENDING", "op-secret-2", "root-1", "v3",
                "命中命令审批规则：系统提权需审批", "sudo rm -rf / --no-preserve-root"));

        ApprovalStormReplay.ReplayResult result = ApprovalStormReplay.replay(events, "root-1", null);
        String serialized = result.timeline().toString() + result.counts() + result.notes();

        assertFalse(serialized.contains("super-secret-token"), serialized);
        assertFalse(serialized.contains("no-preserve-root"), serialized);
        assertFalse(serialized.contains("Authorization"), serialized);
        // 原因码与计数保留，用于解释效果来源。
        assertTrue(serialized.contains("命中命令审批规则"), serialized);
        assertTrue(result.timeline().get(0).ruleHit());
    }

    @Test
    void missingRootIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ApprovalStormReplay.replay(List.of(), "  ", null));
    }

    @Test
    void replayUsesLedgerEventsAndStaysScopedToRequestedRoot() {
        // 从真实账本读事件（而不是只看合成列表），确认回放与落盘路径一致。
        ApprovalAuditLedger ledger = new ApprovalAuditLedger();
        ledger.record(event(1_700_000_300_000L, "requested", "PENDING", "op-a", "root-1", "v3",
                "PATH_EXCEPTION_REQUIRED", ""));
        ledger.record(event(1_700_000_300_001L, "merged", "PENDING", "op-a", "root-1", "v3", "", ""));
        ledger.record(event(1_700_000_300_002L, "requested", "PENDING", "op-b", "root-9", "v3", "", ""));

        ApprovalStormReplay.ReplayResult result =
                ApprovalStormReplay.replay(ledger.events(), "root-1", null);
        assertEquals(2, result.totalSamples());
        assertEquals(1L, result.counts().get("requests"));
        assertEquals(1L, result.counts().get("mergedRequests"));
        assertEquals(1, result.timeline().size() > 0 ? 1 : 0);
    }
}
