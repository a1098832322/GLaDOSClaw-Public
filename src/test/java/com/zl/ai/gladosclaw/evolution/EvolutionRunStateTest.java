package com.zl.ai.gladosclaw.evolution;

import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.memory.MemoryOrigin;
import com.zl.ai.gladosclaw.memory.MemorySessionKind;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** DR-04：持久化进化状态（冷却/水位/退避）与跨实例恢复。 */
class EvolutionRunStateTest {

    @TempDir Path tempDir;

    @Test
    void loadMissingFileReturnsDefault() {
        EvolutionRunState state = EvolutionRunState.load(tempDir.toString());
        assertEquals("never_run", state.lastStatus());
        assertEquals(0L, state.lastSuccessAtMs());
        assertTrue(state.canRunNow(), "empty state must allow a run");
    }

    @Test
    void saveAndLoadRoundTripPreservesFields() {
        long now = System.currentTimeMillis();
        EvolutionRunState state = EvolutionRunState.empty()
                .withAttempt(now)
                .withSuccess(now, "completed", "ok");
        state.save(tempDir.toString());

        EvolutionRunState loaded = EvolutionRunState.load(tempDir.toString());
        assertEquals(now, loaded.lastAttemptAtMs());
        assertEquals(now, loaded.lastSuccessAtMs());
        assertEquals(now, loaded.processedWatermarkMs());
        assertEquals(now + EvolutionRunState.SUCCESS_BACKOFF_MS, loaded.nextAllowedAtMs());
        assertEquals("completed", loaded.lastStatus());
        assertFalse(loaded.canRunNow(), "24h cooldown must block an immediate re-run");
    }

    @Test
    void shortBackoffKeepsWatermarkAndDoesNotEscalateFailures() {
        long now = 1_700_000_000_000L;
        EvolutionRunState success = EvolutionRunState.empty().withSuccess(now, "completed", "ok");
        EvolutionRunState shortBackoff = success.withShortBackoff(now + 1000, "no_candidates", "none");

        assertEquals(success.processedWatermarkMs(), shortBackoff.processedWatermarkMs());
        assertEquals(0, shortBackoff.consecutiveFailures());
        assertEquals(now + 1000 + EvolutionRunState.SHORT_BACKOFF_MS, shortBackoff.nextAllowedAtMs());
    }

    @Test
    void failureUsesBoundedExponentialBackoffCappedAtEightHours() {
        long now = 1_700_000_000_000L;
        EvolutionRunState state = EvolutionRunState.empty();
        long previous = 0;
        for (int i = 1; i <= 5; i++) {
            state = state.withFailure(now, "failed", "boom");
            assertEquals(i, state.consecutiveFailures());
            long backoff = state.nextAllowedAtMs() - now;
            assertTrue(backoff >= previous, "backoff must not decrease");
            assertTrue(backoff <= EvolutionRunState.MAX_FAILURE_BACKOFF_MS,
                    "backoff capped at 8h, was " + backoff);
            previous = backoff;
        }
        assertEquals(EvolutionRunState.MAX_FAILURE_BACKOFF_MS, state.nextAllowedAtMs() - now);
    }

    @Test
    void successResetsFailureCounterAndKeepsWatermarkOnlyOnSuccess() {
        long now = 1_700_000_000_000L;
        EvolutionRunState failed = EvolutionRunState.empty()
                .withSuccess(now, "completed", "ok")
                .withFailure(now + 1, "failed", "boom");
        assertEquals(now, failed.processedWatermarkMs(), "failure must not advance watermark");
        assertEquals(1, failed.consecutiveFailures());

        EvolutionRunState recovered = failed.withSuccess(now + 2, "completed", "ok");
        assertEquals(0, recovered.consecutiveFailures());
        assertEquals(now + 2, recovered.processedWatermarkMs());
    }

    @Test
    void soulAndProfileSlicesPreserveMemoryFields() {
        long now = 1_700_000_000_000L;
        EvolutionRunState state = EvolutionRunState.empty().withSuccess(now, "completed", "ok");
        state.save(tempDir.toString());

        EvolutionRunState.updateSoulRun(tempDir.toString());
        EvolutionRunState.updateProfileRun(tempDir.toString());

        EvolutionRunState loaded = EvolutionRunState.load(tempDir.toString());
        assertEquals(now, loaded.processedWatermarkMs(), "watermark must survive slice updates");
        assertEquals("completed", loaded.lastStatus());
        assertTrue(loaded.lastSoulRunAtMs() > 0);
        assertTrue(loaded.lastProfileRunAtMs() > 0);
    }

    @Test
    void countEntriesSinceWatermarkCountsOnlyNewerEvidence() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry old = entry("old", Instant.ofEpochMilli(1_000L));
        MemoryEntry recent = entry("recent", Instant.ofEpochMilli(5_000L));
        store.appendEntries(List.of(old, recent));

        EvolutionRunState state = new EvolutionRunState(0, 0, 0, 3_000L, "never_run", "", 0, 0, 0);
        assertEquals(1L, state.countEntriesSinceWatermark(store));

        EvolutionRunState watermarkAtNow = new EvolutionRunState(0, 0, 0, 10_000L, "never_run", "", 0, 0, 0);
        assertEquals(0L, watermarkAtNow.countEntriesSinceWatermark(store));
    }

    @Test
    void recallOfAnOldEntryCountsAsNewEvidence() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry old = entry("old-recalled", Instant.ofEpochMilli(1_000L));
        store.appendEntries(List.of(old));
        EvolutionRunState state = new EvolutionRunState(0, 0, 0,
                System.currentTimeMillis() - 1, "completed", "", 0, 0, 0);
        old.recordRecall("query-a", 4);
        assertEquals(1L, state.countEntriesSinceWatermark(store));
    }

    private MemoryEntry entry(String id, Instant createdAt) {
        MemoryEntry entry = new MemoryEntry("content-" + id, 0.6, List.of("t"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.setId(id);
        entry.setCreatedAt(createdAt);
        return entry;
    }
}
