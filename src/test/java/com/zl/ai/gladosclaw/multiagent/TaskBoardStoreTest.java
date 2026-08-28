package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskBoardStoreTest {
    @TempDir Path tempDir;

    @Test
    void storesAndReloadsBoardThroughTheTaskBoundary() {
        TaskBoardStore store = new TaskBoardStore(tempDir.toString());
        TaskBoard board = store.load("team1");
        board.addTask("compile", "agent1", "Agent 1", "user");
        store.save("team1", board);

        TaskBoard reloaded = new TaskBoardStore(tempDir.toString()).load("team1");
        assertEquals(1, reloaded.tasks.size());
        assertTrue(store.lastUpdateTime("team1") > 0);
    }

    @Test
    void rejectsUnsafeTeamIdentifiers() {
        TaskBoardStore store = new TaskBoardStore(tempDir.toString());
        assertThrows(IllegalArgumentException.class, () -> store.load("../outside"));
    }

    @Test
    void mutationPersistsStateAndReadReturnsDetachedSnapshot() {
        TaskBoardStore store = new TaskBoardStore(tempDir.toString());
        String taskId = store.mutate("team1", board -> board.addTask("compile", "agent1", "Agent 1", "user").id);
        store.mutate("team1", board -> board.markInProgress(taskId));

        TaskBoard snapshot = store.load("team1");
        assertEquals(TaskBoard.Status.IN_PROGRESS, snapshot.tasks.get(0).status);
        snapshot.tasks.get(0).status = TaskBoard.Status.DONE;
        assertEquals(TaskBoard.Status.IN_PROGRESS, store.load("team1").tasks.get(0).status);
    }

    @Test
    void persistsPendingOutboxWithTheTaskState() {
        TaskBoardStore store = new TaskBoardStore(tempDir.toString());
        store.mutate("team1", board -> {
            TaskBoard.Task task = board.addTask("compile", "agent1", "Agent 1", "user");
            board.addOutboxEvent(task.id, "user", "agent1", "compile", 0,
                    Map.of("taskId", task.id, "eventType", "TASK_DISPATCH"));
            return null;
        });

        TaskBoard restored = new TaskBoardStore(tempDir.toString()).load("team1");
        assertEquals(1, restored.tasks.size());
        assertEquals(1, restored.outboxEvents.size());
        assertTrue(restored.outboxEvents.get(0).isPending());
        assertEquals(restored.tasks.get(0).id, restored.outboxEvents.get(0).taskId);
    }

    @Test
    void persistsBoundedTaskLifecycleAudit() {
        TaskBoardStore store = new TaskBoardStore(tempDir.toString());
        store.mutate("team1", board -> {
            TaskBoard.Task task = board.addTask("compile", "agent1", "Agent 1", "user");
            board.markInProgress(task.id);
            board.markDone(task.id);
            return null;
        });

        TaskBoard restored = store.load("team1");
        assertEquals(3, restored.auditEvents.size());
        assertEquals("TASK_CREATED", restored.auditEvents.get(0).type);
        assertEquals("TASK_DONE", restored.auditEvents.get(2).type);
    }
}
