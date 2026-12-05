package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TeamRegistryTest {
    @TempDir
    Path tempDir;

    @Test
    void invalidPersistedTeamIdIsQuarantinedInsteadOfBreakingListEndpoint() throws Exception {
        Path teams = Files.createDirectories(tempDir.resolve("teams"));
        Files.writeString(teams.resolve("legacy.json"), "{\"id\":\"../legacy\",\"name\":\"Legacy\"}");
        Files.writeString(teams.resolve("valid.json"), "{\"id\":\"team-good\",\"name\":\"Good\",\"memberIds\":[]}");

        TeamRegistry registry = new TeamRegistry(tempDir.toString(), new AgentRegistry(tempDir.toString()));

        assertEquals(1, registry.initialize());
        assertEquals(1, registry.listAll().size());
        assertTrue(registry.exists("team-good"));
    }
}
