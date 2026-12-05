package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TeamRunCoordinatorTest {
    @TempDir Path tempDir;

    @Test
    void persistedWorkRequiresExplicitRecoveryAndUserStartsNewGeneration() {
        TeamRunCoordinator coordinator = new TeamRunCoordinator(tempDir.toString());
        TeamRunCoordinator.Snapshot initial = coordinator.initialize("team-1", true);

        assertEquals(TeamRunCoordinator.Status.RECOVERY_REQUIRED, initial.status);
        Map<String, String> stale = new HashMap<>();
        assertFalse(coordinator.admit("team-1", "AGENT_PRIVATE", stale));

        Map<String, String> user = new HashMap<>();
        assertTrue(coordinator.admit("team-1", "USER_TASK", user));
        assertEquals(TeamRunCoordinator.Status.RUNNING, coordinator.get("team-1").status);
        assertTrue(coordinator.isProcessable("team-1", user));
    }

    @Test
    void cancelInvalidatesOldGenerationAndLimitsPrivateTraffic() {
        TeamRunCoordinator coordinator = new TeamRunCoordinator(tempDir.toString());
        coordinator.initialize("team-2", false);
        Map<String, String> first = new HashMap<>();
        first.put("routingFingerprint", "one");
        assertTrue(coordinator.admit("team-2", "AGENT_PRIVATE", first));

        coordinator.cancel("team-2");
        assertFalse(coordinator.isProcessable("team-2", first));
        assertFalse(coordinator.admit("team-2", "AGENT_PRIVATE", new HashMap<>()));

        coordinator.resume("team-2");
        int accepted = 0;
        for (int i = 0; i < 40; i++) {
            Map<String, String> metadata = new HashMap<>();
            metadata.put("routingFingerprint", "unique-" + i);
            if (coordinator.admit("team-2", "AGENT_PRIVATE", metadata)) accepted++;
        }
        assertEquals(30, accepted);
    }

    @Test
    void limitsAllMessagesForOneRootRequest() {
        TeamRunCoordinator coordinator = new TeamRunCoordinator(tempDir.toString());
        coordinator.initialize("team-3", false);
        int accepted = 0;
        for (int i = 0; i < 61; i++) {
            Map<String, String> metadata = new HashMap<>();
            metadata.put("rootRequestId", "root-1");
            metadata.put("eventType", "TASK_RESULT");
            if (coordinator.admit("team-3", "SYSTEM_REMINDER", metadata)) accepted++;
        }
        assertEquals(60, accepted);
    }

    @Test
    void limitsMessagesForOneTaskAndClearsGenerationWindowsOnResume() {
        TeamRunCoordinator coordinator = new TeamRunCoordinator(tempDir.toString());
        coordinator.initialize("team-4", false);
        int accepted = 0;
        for (int i = 0; i < 21; i++) {
            Map<String, String> metadata = new HashMap<>();
            metadata.put("taskId", "task-1");
            if (coordinator.admit("team-4", "TASK_EVENT", metadata)) accepted++;
        }
        assertEquals(20, accepted);

        coordinator.cancel("team-4");
        coordinator.resume("team-4");
        Map<String, String> nextGeneration = new HashMap<>();
        nextGeneration.put("taskId", "task-1");
        assertTrue(coordinator.admit("team-4", "TASK_EVENT", nextGeneration));
    }

    @Test
    void tripsNoProgressCircuitBreakerBeforeRootBudgetIsExhausted() {
        TeamRunCoordinator coordinator = new TeamRunCoordinator(tempDir.toString());
        coordinator.initialize("team-5", false);
        int accepted = 0;
        for (int i = 0; i < 13; i++) {
            Map<String, String> metadata = new HashMap<>();
            metadata.put("rootRequestId", "root-1");
            metadata.put("eventType", "STATUS_UPDATE");
            if (coordinator.admit("team-5", "AGENT_PRIVATE", metadata)) accepted++;
        }
        assertEquals(12, accepted);
    }
}
