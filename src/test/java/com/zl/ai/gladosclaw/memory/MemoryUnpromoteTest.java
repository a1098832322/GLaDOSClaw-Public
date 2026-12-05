package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 需求 §5.7 / §8.2.5 / §8.2.8：撤销晋升只影响目标条目、索引一致、失败不谎报成功。
 */
class MemoryUnpromoteTest {

    @TempDir
    Path tempDir;

    private MemoryStore store;

    @AfterEach
    void releaseCoordinator() {
        MemoryEvolutionCoordinator.end(tempDir.toString());
    }

    private MemoryEvolver newEvolver() {
        store = new MemoryStore(tempDir.toString());
        DreamingConfig.Deep deep = new DreamingConfig.Deep();
        return new MemoryEvolver(store, null, "test-model", null, deep);
    }

    /** 满足晋升门槛的候选：AGENT/INTERACTIVE、召回次数与独立查询数达标。 */
    private MemoryEntry addCandidate(String content) {
        MemoryEntry entry = new MemoryEntry(content, 0.8, List.of("t1", "t2", "t3", "t4", "t5"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.setRecallCount(10);
        entry.setRecallQueryKeys(java.util.Set.of("q1", "q2", "q3", "q4", "q5"));
        store.appendEntries(List.of(entry));
        return entry;
    }

    private void promote(MemoryEntry entry) {
        store.promoteEntries(List.of(entry));
        store.rebuildIndexNow();
    }

    @Test
    void unpromoteReturnsEntryToShortTermObservation() {
        MemoryEvolver evolver = newEvolver();
        MemoryEntry entry = addCandidate("需要被撤销的记忆");
        promote(entry);
        assertTrue(entry.isPromoted());
        assertTrue(store.getShortTermEntries().isEmpty());

        MemoryEvolver.PromotionResult result = evolver.unpromoteIds(List.of(entry.getId()));

        assertEquals(MemoryEvolver.PromotionStatus.APPLIED, result.status());
        assertFalse(entry.isPromoted(), "撤销后不应再是长期记忆");
        assertTrue(store.getLongTermEntries().isEmpty());
        assertTrue(store.getShortTermEntries().stream().anyMatch(e -> e.getId().equals(entry.getId())),
                "撤销后回到短期观察区");
        // 内容不得被删除：撤销只改状态
        assertEquals("需要被撤销的记忆", entry.getContent());
    }

    @Test
    void unpromoteRemovesEntryFromPromotedSectionOfIndex() throws Exception {
        MemoryEvolver evolver = newEvolver();
        MemoryEntry entry = addCandidate("索引里不应残留");
        promote(entry);
        Path index = Path.of(tempDir.toString(), "memory", "MEMORY.md");
        assertTrue(promotedSection(index).contains("索引里不应残留"),
                "晋升后索引的 Promoted Memories 段应含该条目");

        evolver.unpromoteIds(List.of(entry.getId()));

        // rebuildIndexNow 是必须的：rebuildIndex 会因 CAS 失败提前返回，该段会残留
        assertFalse(promotedSection(index).contains("索引里不应残留"),
                "撤销后 Promoted Memories 段不得残留该条目");
        // 条目本身仍在库里（短期观察），Top Memories 段保留它是正确的
        assertTrue(Files.readString(index).contains("索引里不应残留"),
                "撤销不是删除：条目仍应作为短期记忆出现在索引中");
    }

    /** 取出 MEMORY.md 里 `### Promoted Memories` 那一段，避免与 Top Memories 段混淆。 */
    private static String promotedSection(Path indexFile) throws Exception {
        String content = Files.readString(indexFile);
        int start = content.indexOf("### Promoted Memories");
        if (start < 0) return "";
        int next = content.indexOf("\n### ", start + 1);
        return next < 0 ? content.substring(start) : content.substring(start, next);
    }

    @Test
    void unpromoteOnlyTouchesTheTargetedEntry() {
        MemoryEvolver evolver = newEvolver();
        MemoryEntry first = addCandidate("第一条");
        MemoryEntry second = addCandidate("第二条");
        promote(first);
        promote(second);

        evolver.unpromoteIds(List.of(first.getId()));

        assertFalse(first.isPromoted());
        assertTrue(second.isPromoted(), "撤销一条不得波及同来源的其他条目");
        assertEquals(1, store.getLongTermEntries().size());
    }

    @Test
    void unpromoteIgnoresIdsThatAreNotCurrentlyPromoted() {
        MemoryEvolver evolver = newEvolver();
        MemoryEntry entry = addCandidate("从未晋升");

        MemoryEvolver.PromotionResult result = evolver.unpromoteIds(List.of(entry.getId()));

        assertEquals(MemoryEvolver.PromotionStatus.NO_CANDIDATES, result.status(),
                "未晋升的条目不在长期记忆里，不应被当作可撤销目标");
        assertFalse(entry.isPromoted());
    }

    @Test
    void unpromoteIsIdempotent() {
        MemoryEvolver evolver = newEvolver();
        MemoryEntry entry = addCandidate("重复撤销");
        promote(entry);

        assertEquals(MemoryEvolver.PromotionStatus.APPLIED,
                evolver.unpromoteIds(List.of(entry.getId())).status());
        assertEquals(MemoryEvolver.PromotionStatus.NO_CANDIDATES,
                evolver.unpromoteIds(List.of(entry.getId())).status(), "第二次撤销应为空操作");
        assertFalse(entry.isPromoted());
    }

    @Test
    void busyCoordinatorReturnsSkippedBusyWithoutWrites() {
        MemoryEvolver evolver = newEvolver();
        MemoryEntry entry = addCandidate("忙碌时不写入");
        promote(entry);

        assertTrue(MemoryEvolutionCoordinator.tryBegin(tempDir.toString()), "测试自身持有协调器");
        try {
            MemoryEvolver.PromotionResult result = evolver.unpromoteIds(List.of(entry.getId()));
            assertEquals(MemoryEvolver.PromotionStatus.SKIPPED_BUSY, result.status());
            assertTrue(entry.isPromoted(), "忙碌时零写入");
        } finally {
            MemoryEvolutionCoordinator.end(tempDir.toString());
        }
    }

    @Test
    void writeFailureRecordsFailedHistoryInsteadOfSuccess() throws Exception {
        MemoryEvolver evolver = newEvolver();
        MemoryEntry entry = addCandidate("撤销写盘失败");
        promote(entry);
        String fingerprint = evolver.candidateFingerprint(List.of());
        assertTrue(fingerprint != null);

        MemoryStore spyStore = org.mockito.Mockito.spy(store);
        org.mockito.Mockito.doThrow(new IllegalStateException("disk exploded"))
                .when(spyStore).unpromoteEntries(org.mockito.ArgumentMatchers.anyCollection());
        MemoryEvolver failingEvolver = new MemoryEvolver(spyStore, null, "test-model", null, null);

        assertThrows(IllegalStateException.class,
                () -> failingEvolver.unpromoteIds(List.of(entry.getId())),
                "写入失败必须抛出，而不是返回成功状态");

        assertTrue(entry.isPromoted(), "写入失败不得留下半撤销状态");
        // §8.2.8：runHistory 必须记 failed 而非 success
        String history = Files.readString(Path.of(tempDir.toString(), "memory", "dreaming", "run-history.jsonl"));
        assertTrue(history.contains("\"status\":\"failed\""), history);
        assertFalse(history.contains("\"status\":\"success\""), history);
    }

    @Test
    void unpromotedEntryBecomesDecidableAgain() {
        MemoryEvolver evolver = newEvolver();
        MemoryEntry entry = addCandidate("撤销后重新待决策");
        promote(entry);
        assertTrue(store.getPromotionCandidates().isEmpty(), "晋升后不再是待决策项");

        evolver.unpromoteIds(List.of(entry.getId()));

        // 仍满足门槛：撤销后重新进入候选集，用户可再次决定（§5.7 可撤销且可解释）
        assertTrue(store.getPromotionCandidates().stream().anyMatch(e -> e.getId().equals(entry.getId())),
                "撤销后应重新成为待决策候选");
    }
}
