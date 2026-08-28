package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertTrue;

class TeamPersistenceCoordinatorTest {

    @TempDir
    Path tempDir;

    @Test
    void flushesHistoryAndPrivateStateThroughOneCoordinatorBoundary() throws Exception {
        var histories = new ConcurrentHashMap<String, List<MultiAgentService.TeamMessage>>();
        var privateMessages = new ConcurrentHashMap<String,
                ConcurrentHashMap<String, List<MultiAgentService.TeamMessage>>>();
        var ratings = new ConcurrentHashMap<String, AgentRating>();
        var memories = new ConcurrentHashMap<String, TeamMemory>();
        histories.put("team1", Collections.synchronizedList(new ArrayList<>(List.of(
                new MultiAgentService.TeamMessage("a", "Agent A", "hello", 1L, "agent")))));
        var coordinator = new TeamPersistenceCoordinator(tempDir.toString(), histories,
                privateMessages, ratings, memories);

        coordinator.start();
        coordinator.schedule("team1");
        coordinator.stopAndFlush();

        assertTrue(Files.readString(tempDir.resolve("team1-history.json")).contains("hello"));
    }
}
