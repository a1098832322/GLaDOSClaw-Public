package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class TeamConcurrencyManagerTest {
    @TempDir Path workspace;

    @Test
    void teamOverrideUsesAnIsolatedLimiterState() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        teams.create(TeamDefinition.builder("team-a", "A")
                .modelConcurrencyLimits(Map.of("provider:model", 1)).build());
        teams.create(TeamDefinition.builder("team-b", "B")
                .modelConcurrencyLimits(Map.of("provider:model", 1)).build());
        TeamConcurrencyManager manager = new TeamConcurrencyManager(teams, null);

        TeamConcurrencyManager.setCurrentTeamId("team-a");
        TeamConcurrencyManager.Permit first = manager.acquire("provider", "model");
        TeamConcurrencyManager.setCurrentTeamId("team-b");
        TeamConcurrencyManager.Permit second = manager.acquire("provider", "model");
        try {
            assertNotNull(first);
            assertNotNull(second);
            assertEquals("team", manager.effectiveLimits("team-a", "provider", "model").get("source"));
            assertEquals(1, manager.effectiveLimits("team-a", "provider", "model").get("active"));
            assertEquals(1, manager.effectiveLimits("team-b", "provider", "model").get("active"));
        } finally {
            first.close();
            second.close();
            TeamConcurrencyManager.clearCurrentTeamId();
        }
    }
}
