package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** DR-10：Reset 清除游标后可重新回填；预览真实；证据保真。 */
class GroundedBackfillResetTest {

    @TempDir Path tempDir;

    private MemoryStore archiveFixture() throws Exception {
        MemoryStore store = new MemoryStore(tempDir.toString());
        Path archive = tempDir.resolve("memory/MEMORIES_ARCHIVE.json");
        Files.createDirectories(archive.getParent());
        MemoryEntry first = new MemoryEntry("归档记忆 A", 0.6, List.of("t"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        MemoryEntry second = new MemoryEntry("归档记忆 B", 0.6, List.of("t"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper()
                .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        Files.writeString(archive, mapper.writeValueAsString(List.of(first, second)));
        return store;
    }

    @Test
    void resetClearsCursorSoArchivedEntriesCanBeBackfilledAgain() throws Exception {
        MemoryStore store = archiveFixture();
        DreamDiaryStore diary = new DreamDiaryStore(tempDir.toString());
        GroundedBackfillService service = new GroundedBackfillService(store, diary, tempDir.toString());

        assertEquals(2, ((Number) service.backfill(false).get("affected")).intValue());
        // 幂等：游标保留时第二次不写
        assertEquals(0, ((Number) service.backfill(false).get("affected")).intValue());

        service.reset();
        assertFalse(diary.read().contains(GroundedBackfillService.BACKFILL_MARKER));

        // DR-10：Reset 清除游标 → 相同归档条目可以重新回填
        assertEquals(2, ((Number) service.backfill(false).get("affected")).intValue(),
                "reset must clear the backfill cursor so entries can be re-backfilled");
    }

    @Test
    void resetPreservesNormalDiaryEntries() throws Exception {
        MemoryStore store = archiveFixture();
        DreamDiaryStore diary = new DreamDiaryStore(tempDir.toString());
        GroundedBackfillService service = new GroundedBackfillService(store, diary, tempDir.toString());
        service.backfill(false);
        diary.append("Normal Session", "- 正常日记内容");

        service.reset();
        assertTrue(diary.read().contains("正常日记内容"), "normal diary entries must survive reset");
    }

    @Test
    void previewReportsScanSkippedAndArchiveCounts() throws Exception {
        MemoryStore store = archiveFixture();
        DreamDiaryStore diary = new DreamDiaryStore(tempDir.toString());
        GroundedBackfillService service = new GroundedBackfillService(store, diary, tempDir.toString());

        Map<String, Object> preview = service.preview("backfill");
        assertEquals(2, ((Number) preview.get("archivedTotal")).intValue());
        assertEquals(2, ((Number) preview.get("wouldWrite")).intValue());
        assertEquals(0, ((Number) preview.get("skipped")).intValue());

        service.backfill(false);
        Map<String, Object> after = service.preview("backfill");
        assertEquals(0, ((Number) after.get("wouldWrite")).intValue());
        assertEquals(2, ((Number) after.get("skipped")).intValue());
        assertNotNull(after.get("reason"), "no-change preview must explain why");
    }

    @Test
    void previewEmptyArchiveReportsReasonInsteadOfPretendingSuccess() throws Exception {
        MemoryStore store = new MemoryStore(tempDir.toString());
        GroundedBackfillService service = new GroundedBackfillService(store,
                new DreamDiaryStore(tempDir.toString()), tempDir.toString());
        Map<String, Object> preview = service.preview("backfill");
        assertEquals(0, ((Number) preview.get("archivedTotal")).intValue());
        assertNotNull(preview.get("reason"));
    }

    @Test
    void clearGroundedReturnsRealCount() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry staged = new MemoryEntry("暂存回填", 0.5, List.of("t"),
                "grounded_backfill", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        MemoryEntry recalled = new MemoryEntry("已召回暂存", 0.5, List.of("t"),
                "grounded_backfill", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        recalled.setRecallCount(3);
        store.appendEntries(List.of(staged, recalled));

        GroundedBackfillService service = new GroundedBackfillService(store,
                new DreamDiaryStore(tempDir.toString()), tempDir.toString());
        Map<String, Object> result = service.clearGrounded();
        assertEquals(1, ((Number) result.get("affected")).intValue(),
                "only unrecalled grounded entries may be archived");
        assertEquals(1, store.getEntries().size());
    }

    @Test
    void stageForDeepCopiesFullRecallEvidenceWithoutFakingIt() {
        MemoryEntry archived = new MemoryEntry("归档候选", 0.7, List.of("tag"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        archived.setRecallCount(4);
        archived.setRecallQueryKeys(new java.util.LinkedHashSet<>(List.of("q1", "q2")));
        archived.setRelevanceScore(0.66);
        archived.setConsolidationCount(2);
        archived.setRecalled(true);

        MemoryEntry staged = GroundedBackfillService.stageForDeep(archived);

        assertEquals(4, staged.getRecallCount());
        assertEquals(2, staged.getUniqueQueryCount());
        assertEquals(0.66, staged.getRelevanceScore(), 1e-9);
        assertEquals(2, staged.getConsolidationCount());
        assertTrue(staged.isRecalled());
        assertEquals(MemoryOrigin.AGENT, staged.getOrigin(), "provenance must be preserved");
    }
}
