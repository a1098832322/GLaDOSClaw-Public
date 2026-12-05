package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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

    // ---------- 状态投影（ARCH-P1-02） ----------

    @Test
    void statusProjectionMatchesBoardWithoutCopyingIt() {
        TaskBoardStore store = new TaskBoardStore(tempDir.toString());
        String first = store.mutate("team1", b -> b.addTask("compile", "agent1", "Agent 1", "user").id);
        String second = store.mutate("team1", b -> b.addTask("verify", "agent2", "Agent 2", "user").id);
        store.mutate("team1", b -> { b.markInProgress(first); return null; });

        var statuses = store.loadTaskStatuses("team1");

        assertEquals(2, statuses.size());
        // 顺序与看板一致，状态与看板一致
        assertEquals(TaskBoard.Status.IN_PROGRESS, statuses.get(0).status());
        assertEquals(TaskBoard.Status.PENDING, statuses.get(1).status());
        // createdAt 与看板一致
        TaskBoard board = store.load("team1");
        for (int i = 0; i < board.tasks.size(); i++) {
            assertEquals(board.tasks.get(i).createdAt, statuses.get(i).createdAt());
        }
        // 后续变更反映到新的投影请求
        store.mutate("team1", b -> { b.markDone(second); return null; });
        assertEquals(TaskBoard.Status.DONE,
                store.loadTaskStatuses("team1").get(1).status());
    }

    @Test
    void statusProjectionRejectsUnsafeIdentifiersLikeLoad() {
        TaskBoardStore store = new TaskBoardStore(tempDir.toString());
        assertThrows(IllegalArgumentException.class, () -> store.loadTaskStatuses("../outside"));
    }

    @Test
    void statusProjectionOfEmptyBoardIsEmptyAndUnknownTeamIsSafe() {
        TaskBoardStore store = new TaskBoardStore(tempDir.toString());

        assertTrue(store.loadTaskStatuses("team1").isEmpty(),
                "尚无看板的团队应返回空投影而不是异常");
    }

    @Test
    void aggregateTaskWaitsForEveryParticipantDependency() {
        TaskBoard board = new TaskBoard();
        TaskBoard.Task first = board.addTask("first", "alice", "Alice", "leader");
        TaskBoard.Task second = board.addTask("second", "bob", "Bob", "leader");
        TaskBoard.Task aggregate = board.addTask("summarize", "leader", "Leader", "leader");
        aggregate.dependsOn.add(first.id);
        aggregate.dependsOn.add(second.id);

        assertNotEquals(aggregate.id, board.nextReadyTask().id,
                "aggregate must not start while children are pending");
        board.markInProgress(first.id);
        board.markDone(first.id);
        assertNotEquals(aggregate.id, board.nextReadyTask().id,
                "one completed child is insufficient");
        board.markInProgress(second.id);
        board.markDone(second.id);
        assertEquals(aggregate.id, board.nextReadyTask().id);
    }

    @Test
    void collaborationAggregateNeverReportsSuccessForFailedOrVerifyingChild() {
        TaskBoard board = new TaskBoard();
        TaskBoard.Task child = board.addTask("child", "worker", "Worker", "leader");
        TaskBoard.Task aggregate = board.addTask("summary", "leader", "Leader", "leader");
        aggregate.collaborationRole = "aggregate";
        aggregate.subtaskIds.add(child.id);
        aggregate.dependsOn.add(child.id);

        child.status = TaskBoard.Status.VERIFYING;
        board.refreshCollaborationAggregates();
        assertEquals(TaskBoard.Status.VERIFYING, aggregate.status);
        assertFalse(board.markDone(aggregate.id));

        child.status = TaskBoard.Status.BLOCKED;
        board.refreshCollaborationAggregates();
        assertEquals(TaskBoard.Status.BLOCKED, aggregate.status);
        assertFalse(board.markDone(aggregate.id));
        assertTrue(aggregate.blockedReason.startsWith("CHILD_NOT_SUCCESSFUL"));
    }
}
