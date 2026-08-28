package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TeamScoreRoundTest {
    @TempDir Path workspace;

    @Test
    void persistsFrozenParticipantSnapshot() throws Exception {
        TeamScoreRound round = new TeamScoreRound();
        round.roundId = "round-1";
        round.teamId = "team-1";
        round.generation = 3;
        round.participantIds = List.of("a", "b", "a");
        round.openedAtMs = 10;
        round.deadlineAtMs = 20;
        File file = workspace.resolve("team-1-score-round.json").toFile();

        round.save(file);
        TeamScoreRound restored = TeamScoreRound.load(file);

        assertEquals("round-1", restored.roundId);
        assertEquals(3, restored.generation);
        assertEquals(List.of("a", "b"), restored.participantIds);
        assertTrue(restored.isOpen());
    }
}
