package com.zl.ai.gladosclaw.collaboration;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class AgentOrchestratorStatusTest {

    @Test
    void marksAllFailedTaskCollaborationAsFailure() {
        AgentRole role = AgentRole.of("worker", "test worker");
        TeamTask task = new TeamTask("task-1", "test task", role);
        task.markFailed("provider unavailable");
        CollaborationConfig config = CollaborationConfig.tasks("test").addTask(task);

        assertEquals(CollaborationRecord.Status.FAILURE,
                AgentOrchestrator.resolveRecordStatus(new SharedContext("test", "input"), config));
    }

    @Test
    void marksPartiallySuccessfulTaskCollaborationExplicitly() {
        AgentRole role = AgentRole.of("worker", "test worker");
        TeamTask successful = new TeamTask("task-1", "success", role);
        TeamTask failed = new TeamTask("task-2", "failure", role);
        successful.markCompleted("done");
        failed.markFailed("provider unavailable");
        CollaborationConfig config = CollaborationConfig.tasks("test")
                .addTask(successful)
                .addTask(failed);

        assertEquals(CollaborationRecord.Status.PARTIAL_SUCCESS,
                AgentOrchestrator.resolveRecordStatus(new SharedContext("test", "input"), config));
    }

    @Test
    void marksCancelledTaskCollaborationAsCancelled() {
        AgentRole role = AgentRole.of("worker", "test worker");
        TeamTask task = new TeamTask("task-1", "cancelled", role);
        task.markCancelled("operator aborted run");
        CollaborationConfig config = CollaborationConfig.tasks("test").addTask(task);

        assertEquals(CollaborationRecord.Status.CANCELLED,
                AgentOrchestrator.resolveRecordStatus(new SharedContext("test", "input"), config));
    }

    @Test
    void doesNotAllowLateCompletionToOverwriteCancellation() {
        AgentRole role = AgentRole.of("worker", "test worker");
        TeamTask task = new TeamTask("task-1", "slow task", role);
        task.markStarted();
        task.markCancelled("timeout");

        assertFalse(task.markCompleted("late result"));
        assertEquals(TeamTask.TaskStatus.CANCELLED, task.getStatus());
        assertEquals("timeout", task.getResult());
    }
}
