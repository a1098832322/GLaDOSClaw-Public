package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EngineeringPlanTest {
    @TempDir Path tempDir;

    @Test
    void rejectsMissingDependencyAndCycles() {
        EngineeringPlan plan = validPlan();
        plan.tasks.get(0).dependsOn = List.of("missing");
        assertTrue(plan.validate().stream().anyMatch(error -> error.contains("依赖不存在")));
        plan.tasks.get(0).dependsOn = List.of("task-2");
        plan.tasks.get(1).dependsOn = List.of("task-1");
        assertTrue(plan.validate().stream().anyMatch(error -> error.contains("循环")));
    }

    @Test
    void persistsPlanAndKeepsVersionedContract() throws Exception {
        EngineeringPlanStore store = new EngineeringPlanStore(tempDir.toString());
        EngineeringPlan plan = validPlan();
        store.save("team-1", plan);
        EngineeringPlan loaded = store.load("team-1");
        assertEquals(1, loaded.version);
        assertEquals("Deliverable", loaded.tasks.get(1).acceptanceCriteria.get(0));
    }

    @Test
    void supportsChineseTeamIdAndRejectsTraversal() {
        EngineeringPlanStore store = new EngineeringPlanStore(tempDir.toString());
        // 中文团队 ID 与 WebUtils.SAFE_ID_PATTERN 对齐：可保存、可读取（回归：团队列表 400）
        assertDoesNotThrow(() -> store.save("项目审查团队", validPlan()));
        assertNotNull(store.load("项目审查团队"));
        // 路径遍历与非法字符仍被拒绝
        assertThrows(IllegalArgumentException.class, () -> store.load("../escape"));
        assertThrows(IllegalArgumentException.class, () -> store.load("bad id!"));
        assertThrows(IllegalArgumentException.class, () -> store.load(null));
    }

    @Test
    void engineeringTaskCannotSkipVerificationEvidence() {
        TaskBoard board = new TaskBoard();
        TaskBoard.Task task = board.addTask("implementation", "worker", "Worker", "leader");
        task.planVersion = 2;
        task.status = TaskBoard.Status.IN_PROGRESS;

        assertFalse(board.markDone(task.id));
        task.status = TaskBoard.Status.VERIFYING;
        assertFalse(board.recordVerification(task.id, java.util.Map.of(
                "verificationCommand", "mvn test -q",
                "verificationExitCode", "1",
                "verificationEnvironment", "test",
                "verificationCommit", "abc123",
                "verificationSummary", "failed")));
        assertTrue(board.recordVerification(task.id, java.util.Map.of(
                "verificationCommand", "mvn test -q",
                "verificationExitCode", "0",
                "verificationEnvironment", "JDK 21",
                "verificationCommit", "abc123",
                "verificationSummary", "all tests passed")));
        assertEquals(TaskBoard.Status.DONE, task.status);
    }

    private static EngineeringPlan validPlan() {
        EngineeringPlan plan = new EngineeringPlan();
        plan.planId = "team-1-plan";
        plan.goal = "Ship feature";
        EngineeringPlan.PlanTask explore = new EngineeringPlan.PlanTask();
        explore.taskId = "task-1";
        explore.title = "Explore";
        explore.assignee = "researcher";
        explore.acceptanceCriteria = List.of("Evidence");
        EngineeringPlan.PlanTask deliver = new EngineeringPlan.PlanTask();
        deliver.taskId = "task-2";
        deliver.title = "Deliver";
        deliver.assignee = "owner";
        deliver.dependsOn = List.of("task-1");
        deliver.acceptanceCriteria = List.of("Deliverable");
        plan.tasks = List.of(explore, deliver);
        return plan;
    }
}
