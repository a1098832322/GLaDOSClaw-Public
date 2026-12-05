package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** DR-03：候选分原因统计与预览/应用同一门槛。 */
class CandidateStatsTest {

    @TempDir Path tempDir;

    @Test
    @SuppressWarnings("unchecked")
    void reproducesEmptyCandidateFieldWithPerReasonCounts() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        // 34 条 UNTRUSTED / UNKNOWN（主动检查摘要与旧入口默认值）
        for (int i = 0; i < 34; i++) {
            store.addEntry("heartbeat-" + i, 0.4, List.of("session", "heartbeat"),
                    "session_summary", MemoryOrigin.UNTRUSTED, MemorySessionKind.UNKNOWN);
        }
        // 8 条 AGENT / INTERACTIVE 但从未被召回
        for (int i = 0; i < 8; i++) {
            store.addEntry("interactive-" + i, 0.5, List.of("t"),
                    "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        }

        Map<String, Object> stats = store.candidateStats();
        assertEquals(42, stats.get("total"));
        assertEquals(0, stats.get("candidates"), "no candidate may pass the gate");

        Map<String, Integer> reasons = (Map<String, Integer>) stats.get("reasons");
        assertEquals(34, reasons.get("untrusted_or_system_origin"));
        assertEquals(8, reasons.get("recall_count_below_threshold"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void promotedEntriesAreCountedAsProcessedNotRejected() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry promoted = new MemoryEntry("promoted fact", 0.8, List.of("t"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        promoted.setPromoted(true);
        store.appendEntries(List.of(promoted));

        Map<String, Object> stats = store.candidateStats();
        assertEquals(1, stats.get("promoted"));
        Map<String, Integer> reasons = (Map<String, Integer>) stats.get("reasons");
        assertFalse(reasons.containsKey("untrusted_or_system_origin"));
    }

    @Test
    void candidateCountPreviewAndApplyShareTheSameGate() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry eligible = new MemoryEntry("deployment decision", 0.8, List.of("deploy", "gateway"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        eligible.setRecallCount(5);
        eligible.setRecallQueryKeys(Set.of("q1", "q2"));
        eligible.setRelevanceScore(0.8);
        eligible.setLastRecalledAt(Instant.now());
        store.appendEntries(List.of(eligible));

        long counted = (long) (int) store.candidateStats().get("candidates");
        List<MemoryEntry> listed = store.getPromotionCandidates();
        assertEquals(1, counted);
        assertEquals(1, listed.size());
        assertSame(listed.get(0), store.getPromotionCandidates().get(0),
                "candidate list must come from the shared gate");
    }
}
