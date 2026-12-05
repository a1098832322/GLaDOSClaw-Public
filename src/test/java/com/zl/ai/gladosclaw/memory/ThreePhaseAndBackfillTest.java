package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** FR-DR-R06 三相位 + FR-DR-R08 Grounded 回填。 */
class ThreePhaseAndBackfillTest {

    @TempDir Path tempDir;

    private MemoryEvolver newEvolver(MemoryStore store) {
        return new MemoryEvolver(store, null, "test-model");
    }

    // ==================== FR-DR-R06：Light / REM ====================

    @Test
    void lightPhaseDeduplicatesIdenticalShortTermCandidates() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        store.addEntry("重复的候选内容 A", 0.6, List.of("t"), "session_summary",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        store.addEntry("重复的候选内容 A", 0.6, List.of("t"), "session_summary",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        store.addEntry("不同的候选内容 B", 0.6, List.of("t"), "session_summary",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        assertEquals(3, store.getEntries().size());

        int deduped = newEvolver(store).phaseLight();
        assertEquals(1, deduped);
        assertEquals(2, store.getEntries().size());
    }

    @Test
    void remPhaseProducesReflectionWithoutModelCalls() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry promoted = new MemoryEntry("关键部署决策。", 0.9, List.of("deploy"),
                "user_explicit", MemoryOrigin.OWNER, MemorySessionKind.INTERACTIVE);
        promoted.setPromoted(true);
        store.appendEntries(List.of(promoted));

        String reflection = newEvolver(store).phaseRem();
        assertTrue(reflection.contains("recall signals"));
        assertTrue(reflection.contains("关键部署决策。"));
        assertTrue(reflection.contains("MEMORY.md untouched"));
    }

    @Test
    void lightAndRemDoNotTouchMemoryIndex() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        store.addEntry("候选内容", 0.6, List.of("t"), "session_summary",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        String indexBefore = store.readIndex();
        MemoryEvolver evolver = newEvolver(store);
        evolver.phaseLight();
        evolver.phaseRem();
        // Light/REM 不重建索引（indexDirty 未触发重建路径，索引内容不变）
        assertEquals(indexBefore, store.readIndex());
    }

    // ==================== FR-DR-R08：Grounded Backfill ====================

    @Test
    void backfillWritesMarkedDiaryAndIsIdempotent() throws Exception {
        MemoryStore store = archiveFixture();
        var service = new GroundedBackfillService(store,
                new DreamDiaryStore(tempDir.toString()), tempDir.toString());

        var first = service.backfill(false);
        assertEquals(2, ((Number) first.get("affected")).intValue());
        String diary = new DreamDiaryStore(tempDir.toString()).read();
        assertTrue(diary.contains(GroundedBackfillService.BACKFILL_MARKER));

        // 幂等：第二次运行不再写
        var second = service.backfill(false);
        assertEquals(0, ((Number) second.get("affected")).intValue());
    }

    @Test
    void resetRemovesOnlyMarkedEntries() throws Exception {
        MemoryStore store = archiveFixture();
        DreamDiaryStore diary = new DreamDiaryStore(tempDir.toString());
        var service = new GroundedBackfillService(store, diary, tempDir.toString());
        service.backfill(false);
        // 正常日记条目（无标记）不应被 Reset 删除
        diary.append("Normal Session", "- 正常日记内容");

        service.reset();
        String after = diary.read();
        assertFalse(after.contains(GroundedBackfillService.BACKFILL_MARKER));
        assertTrue(after.contains("正常日记内容"), "正常日记条目必须保留");
    }

    @Test
    void stagedEntriesKeepProvenanceAndUntrustedStaysBlocked() throws Exception {
        MemoryStore store = archiveFixture();
        var service = new GroundedBackfillService(store,
                new DreamDiaryStore(tempDir.toString()), tempDir.toString());
        service.backfill(true);

        // 暂存条目保留原 origin：UNTRUSTED 归档候选仍不得晋升
        var staged = store.getEntries().stream()
                .filter(entry -> "grounded_backfill".equals(entry.getSource()))
                .toList();
        assertEquals(2, staged.size());
        assertTrue(staged.stream().anyMatch(entry -> entry.getOrigin() == MemoryOrigin.UNTRUSTED));
        assertTrue(staged.stream().filter(entry -> entry.getOrigin() == MemoryOrigin.UNTRUSTED)
                .allMatch(entry -> !store.evaluatePromotion(entry).accepted()));
    }

    @Test
    void clearGroundedRemovesOnlyUnbackedStagedEntries() throws Exception {
        MemoryStore store = archiveFixture();
        var service = new GroundedBackfillService(store,
                new DreamDiaryStore(tempDir.toString()), tempDir.toString());
        service.backfill(true);

        // 模拟其中一个暂存条目已被实时召回（有支撑）
        MemoryEntry backed = store.getEntries().stream()
                .filter(entry -> "grounded_backfill".equals(entry.getSource()))
                .findFirst().orElseThrow();
        backed.recordRecall("query", 5);

        service.clearGrounded();
        var remaining = store.getEntries().stream()
                .filter(entry -> "grounded_backfill".equals(entry.getSource()))
                .toList();
        assertEquals(1, remaining.size());
        assertEquals(backed.getId(), remaining.get(0).getId(), "有召回支撑的条目必须保留");
    }

    @Test
    void rollbackClearsArtifactsAndCursor() throws Exception {
        MemoryStore store = archiveFixture();
        DreamDiaryStore diary = new DreamDiaryStore(tempDir.toString());
        var service = new GroundedBackfillService(store, diary, tempDir.toString());
        service.backfill(false);

        service.rollback();
        assertFalse(diary.read().contains(GroundedBackfillService.BACKFILL_MARKER));
        // 游标清除后可重新回填
        var rerun = service.backfill(false);
        assertEquals(2, ((Number) rerun.get("affected")).intValue());
    }

    private MemoryStore archiveFixture() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        // 通过 addEntry + archiveEntries 产生归档历史
        MemoryEntry keeper = new MemoryEntry("保留的活跃记忆", 0.8, List.of("k"),
                "user_explicit", MemoryOrigin.OWNER, MemorySessionKind.INTERACTIVE);
        MemoryEntry archived1 = new MemoryEntry("归档历史条目一", 0.3, List.of("a"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        MemoryEntry archived2 = new MemoryEntry("外部归档条目二", 0.3, List.of("a"),
                "web_fetch", MemoryOrigin.UNTRUSTED, MemorySessionKind.INTERACTIVE);
        store.appendEntries(List.of(keeper, archived1, archived2));
        store.archiveEntries(List.of(archived1, archived2));
        return store;
    }
}
