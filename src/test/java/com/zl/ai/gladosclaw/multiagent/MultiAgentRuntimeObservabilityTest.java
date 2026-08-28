package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiAgentRuntimeObservabilityTest {
    @TempDir Path workspace;

    @Test
    void segmentsTaskContextByAgentRoleAndKeepsItBounded() throws Exception {
        Fixture fixture = fixture();
        fixture.service.mutateTaskBoard("team-runtime", board -> {
            board.addTask("leader-only planning", "leader", "Leader", "leader");
            board.addTask("worker implementation", "worker", "Worker", "leader");
            return null;
        });
        fixture.service.recordSystemMessage("team-runtime", "任务「worker implementation」已完成，等待复核。");
        for (int i = 0; i < 20; i++) {
            fixture.service.recordUserMessage("team-runtime", "recent message " + i + " " + "x".repeat(300));
        }

        String leaderContext = fixture.service.getTeamChatContext("team-runtime", 20, "leader");
        String workerContext = fixture.service.getTeamChatContext("team-runtime", 20, "worker");

        assertTrue(leaderContext.contains("leader-only planning"));
        assertTrue(leaderContext.contains("worker implementation"));
        assertTrue(workerContext.contains("worker implementation"));
        assertFalse(workerContext.contains("leader-only planning"));
        assertTrue(leaderContext.length() <= 5_401);
        assertTrue(workerContext.length() <= 3_601);
    }

    @Test
    void aggregatesTaskOutboxQueueAndAuditStateForOperators() throws Exception {
        Fixture fixture = fixture();
        fixture.service.mutateTaskBoard("team-runtime", board -> {
            TaskBoard.Task active = board.addTask("active", "worker", "Worker", "leader");
            board.markInProgress(active.id);
            TaskBoard.Task blocked = board.addTask("blocked", "worker", "Worker", "leader");
            blocked.status = TaskBoard.Status.BLOCKED;
            blocked.blockedReason = "outbox delivery rejected: ADMISSION_REJECTED";
            board.addAudit(blocked.id, "TASK_BLOCKED", blocked.blockedReason);
            TaskBoard.OutboxEvent failed = board.addOutboxEvent(blocked.id, "leader", "worker", "blocked", 0,
                    Map.of("taskId", blocked.id, "eventType", "TASK_DISPATCH"));
            failed.state = "FAILED";
            failed.attempts = 2;
            failed.lastAttemptAt = System.currentTimeMillis();
            board.addAudit(blocked.id, "OUTBOX_FAILED", "delivery rejected: ADMISSION_REJECTED");
            return null;
        });
        AgentMessageQueue.QueuedMessage message = new AgentMessageQueue.QueuedMessage("runtime-message", "leader", "work", 0);
        message.getMetadata().put("teamId", "team-runtime");
        assertEquals(AgentMessageQueue.EnqueueResult.ACCEPTED, fixture.queue.enqueue("worker", message));

        Map<String, Object> runtime = fixture.service.getTeamRuntimeSnapshot("team-runtime");
        @SuppressWarnings("unchecked")
        Map<String, Integer> tasks = (Map<String, Integer>) runtime.get("taskCounts");
        @SuppressWarnings("unchecked")
        Map<String, Integer> outbox = (Map<String, Integer>) runtime.get("outboxCounts");

        assertEquals(1, runtime.get("queuePendingOrInflight"));
        assertEquals(1, tasks.get("IN_PROGRESS"));
        assertEquals(1, tasks.get("BLOCKED"));
        assertEquals(1, outbox.get("FAILED"));
        assertTrue(runtime.containsKey("latestOutboxFailure"));
        assertFalse(((java.util.List<?>) runtime.get("recentTaskAudit")).isEmpty());
    }

    private Fixture fixture() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        agents.create(AgentDefinition.builder("leader", "Leader", "lead").provider("fixture").model("fixture-model").build());
        agents.create(AgentDefinition.builder("worker", "Worker", "work").provider("fixture").model("fixture-model").build());
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        teams.create(TeamDefinition.builder("team-runtime", "Runtime")
                .addMember("leader").addMember("worker").leaderId("leader").build());
        AgentMessageQueue queue = new AgentMessageQueue();
        MultiAgentService service = new MultiAgentService(agents, teams, queue, null, new ToolRegistry(),
                new SessionManager(workspace.resolve("sessions").toString()), workspace.toString(),
                4, 1024, false, null, null, null, false);
        return new Fixture(service, queue);
    }

    private record Fixture(MultiAgentService service, AgentMessageQueue queue) {}
}
