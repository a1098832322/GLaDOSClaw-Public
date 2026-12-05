package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** DR-05：三个入口汇入同一 runId 历史。 */
class RunHistoryStoreTest {

    @TempDir Path tempDir;

    @Test
    void recordsRunsFromAllEntrypointsWithStableRunIds() throws Exception {
        RunHistoryStore store = new RunHistoryStore(tempDir.toString());

        String first = store.record("dreaming-scheduler", "no_candidates", 1_000, 1_500,
                "no candidates passed promotion gates", Map.of("candidates", 0L));
        String second = store.record("evolution-cycle", "success", 2_000, 2_100,
                "ok", Map.of("candidates", 3L));
        String third = store.record("manual-promote", "success", 3_000, 3_050,
                "manual promotion applied", Map.of("promoted", 2L));

        assertNotEquals(first, second);
        assertNotEquals(second, third);

        List<String> lines = Files.readAllLines(store.getFile());
        assertEquals(3, lines.size());
        assertTrue(lines.get(0).contains("dreaming-scheduler"));
        assertTrue(lines.get(1).contains("evolution-cycle"));
        assertTrue(lines.get(2).contains("manual-promote"));
        for (String line : lines) {
            assertTrue(line.contains("runId"), "every run must carry a runId");
        }
    }

    @Test
    void missingWorkspaceParentIsCreatedOnDemand() {
        RunHistoryStore store = new RunHistoryStore(tempDir.resolve("fresh").toString());
        String runId = store.record("evolution-cycle", "success", 1, 2, "", Map.of());
        assertNotNull(runId);
        assertTrue(Files.exists(store.getFile()));
    }
}
