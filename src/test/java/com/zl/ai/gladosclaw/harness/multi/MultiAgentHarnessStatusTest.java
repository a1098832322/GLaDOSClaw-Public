package com.zl.ai.gladosclaw.harness.multi;

import com.zl.ai.gladosclaw.multiagent.AgentRegistry;
import com.zl.ai.gladosclaw.harness.HarnessComponents;
import com.zl.ai.gladosclaw.harness.HarnessConfig;
import com.zl.ai.gladosclaw.harness.HarnessStatus;
import com.zl.ai.gladosclaw.multiagent.AgentDefinition;
import com.zl.ai.gladosclaw.multiagent.AgentMessageQueue;
import com.zl.ai.gladosclaw.multiagent.MultiAgentService;
import com.zl.ai.gladosclaw.multiagent.TaskBoard;
import com.zl.ai.gladosclaw.multiagent.TeamDefinition;
import com.zl.ai.gladosclaw.multiagent.TeamRegistry;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * MultiAgentHarness.getStatus() 的状态派生（ARCH-P1-02 回归）。
 *
 * <p>getStatus 是被高频轮询的热路径，现已改为读取任务状态最小投影而不做看板深拷贝。
 * 本测试锁定派生判定与数据源解耦：所有分支经由真实 {@link MultiAgentService} +
 * 投影路径得到与原实现一致的结果。</p>
 */
class MultiAgentHarnessStatusTest {

    @TempDir
    Path workspace;

    private record Fixture(MultiAgentService service, MultiAgentHarness harness) {}

    private Fixture fixture() throws java.io.IOException {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        agents.create(AgentDefinition.builder("leader", "Leader", "lead")
                .provider("fixture").model("fixture-model").build());
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        teams.create(TeamDefinition.builder("team-status", "Status").addMember("leader")
                .leaderId("leader").build());

        MultiAgentService service = new MultiAgentService(agents, teams, new AgentMessageQueue(),
                null, new com.zl.ai.gladosclaw.tools.ToolRegistry(),
                new SessionManager(workspace.resolve("sessions").toString()), workspace.toString(),
                4, 1024, false, null, null, null, false);

        HarnessConfig config = new HarnessConfig();
        config.getParameters().put("teamId", "team-status");
        HarnessComponents components = new HarnessComponents(
                null, null, null, "test-model", null, 1, 128,
                null, null, service, null);
        return new Fixture(service, new MultiAgentHarness(components, config));
    }

    private String addTask(MultiAgentService service, String title) {
        return service.mutateTaskBoard("team-status", board ->
                board.addTask(title, "leader", "Leader", "user").id);
    }

    private void setStatus(MultiAgentService service, String taskId, TaskBoard.Status status) {
        service.mutateTaskBoard("team-status", board -> {
            for (TaskBoard.Task task : board.tasks) {
                if (task.id.equals(taskId)) {
                    task.status = status;
                    if (status == TaskBoard.Status.BLOCKED) {
                        task.blockedReason = "waiting for dependency";
                    }
                }
            }
            return null;
        });
    }

    @Test
    void emptyBoardDerivesRunning() throws Exception {
        Fixture f = fixture();

        assertEquals(HarnessStatus.RUNNING, f.harness().getStatus(),
                "尚无已提交任务时视为执行中");
    }

    @Test
    void pendingTaskDerivesRunning() throws Exception {
        Fixture f = fixture();
        addTask(f.service(), "task-1");

        assertEquals(HarnessStatus.RUNNING, f.harness().getStatus());
    }

    @Test
    void blockedTaskDerivesBlocked() throws Exception {
        Fixture f = fixture();
        String taskId = addTask(f.service(), "task-1");
        setStatus(f.service(), taskId, TaskBoard.Status.BLOCKED);

        assertEquals(HarnessStatus.BLOCKED, f.harness().getStatus());
    }

    @Test
    void allCancelledDerivesAborted() throws Exception {
        Fixture f = fixture();
        String a = addTask(f.service(), "task-1");
        String b = addTask(f.service(), "task-2");
        setStatus(f.service(), a, TaskBoard.Status.CANCELLED);
        setStatus(f.service(), b, TaskBoard.Status.CANCELLED);

        assertEquals(HarnessStatus.ABORTED, f.harness().getStatus());
    }

    @Test
    void allDoneDerivesCompleted() throws Exception {
        Fixture f = fixture();
        String a = addTask(f.service(), "task-1");
        String b = addTask(f.service(), "task-2");
        setStatus(f.service(), a, TaskBoard.Status.DONE);
        setStatus(f.service(), b, TaskBoard.Status.DONE);

        assertEquals(HarnessStatus.COMPLETED, f.harness().getStatus());
    }

    /** 优先级回归：存在阻塞任务时不得被其余完成态掩盖为 COMPLETED。 */
    @Test
    void blockedBeatsCompleted() throws Exception {
        Fixture f = fixture();
        String done = addTask(f.service(), "done");
        String blocked = addTask(f.service(), "blocked");
        setStatus(f.service(), done, TaskBoard.Status.DONE);
        setStatus(f.service(), blocked, TaskBoard.Status.BLOCKED);

        assertEquals(HarnessStatus.BLOCKED, f.harness().getStatus());
    }

    @Test
    void pendingBeatsCompleted() throws Exception {
        Fixture f = fixture();
        String done = addTask(f.service(), "done");
        addTask(f.service(), "pending");
        setStatus(f.service(), done, TaskBoard.Status.DONE);

        assertEquals(HarnessStatus.RUNNING, f.harness().getStatus());
    }

    @Test
    void missingServiceOrTeamDerivesIdle() {
        HarnessComponents withoutService = new HarnessComponents(
                null, null, null, "test-model", null, 1, 128,
                null, null, null, null);
        HarnessConfig config = new HarnessConfig();
        config.getParameters().put("teamId", "team-status");
        assertEquals(HarnessStatus.IDLE, new MultiAgentHarness(withoutService, config).getStatus());

        HarnessComponents noTeamConfig = new HarnessComponents(
                null, null, null, "test-model", null, 1, 128,
                null, null, null, null);
        assertEquals(HarnessStatus.IDLE, new MultiAgentHarness(noTeamConfig, new HarnessConfig()).getStatus());
    }
}
