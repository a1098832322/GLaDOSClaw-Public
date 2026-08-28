package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Covers the persisted task state -> outbox replay -> queue delivery boundary without a live model. */
class MultiAgentOutboxIntegrationTest {
    @TempDir Path workspace;

    @Test
    void replaysPersistedDispatchAfterServiceRestart() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        agents.create(AgentDefinition.builder("worker", "Worker", "implementation")
                .provider("fixture").model("fixture-model").build());
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        teams.create(TeamDefinition.builder("team-outbox", "Outbox team").addMember("worker").build());

        MultiAgentService first = service(agents, teams);
        String taskId = first.mutateTaskBoard("team-outbox", board -> {
            TaskBoard.Task task = board.addTask("recoverable work", "worker", "Worker", "system");
            board.addOutboxEvent(task.id, "system", "worker", "recoverable work", 0,
                    Map.of("taskId", task.id, "eventType", "TASK_DISPATCH", "rootRequestId", "root-1",
                            "requiresReply", "true", "dedupeKey", "task-dispatch:team-outbox:" + task.id));
            return task.id;
        });

        MultiAgentService recovered = service(agents, teams);
        Method drain = MultiAgentService.class.getDeclaredMethod("drainTaskOutbox", String.class);
        drain.setAccessible(true);
        drain.invoke(recovered, "team-outbox");

        TaskBoard board = recovered.loadTaskBoard("team-outbox");
        assertEquals(TaskBoard.Status.IN_PROGRESS, board.tasks.get(0).status);
        assertEquals("DELIVERED", board.outboxEvents.get(0).state);
        assertEquals(taskId, recovered.getPendingMessages("worker").get(0).getMetadata().get("taskId"));
        assertTrue(recovered.getPendingMessages("worker").get(0).getContent().contains("recoverable work"));
    }

    private MultiAgentService service(AgentRegistry agents, TeamRegistry teams) {
        return new MultiAgentService(agents, teams, new AgentMessageQueue(), null, new ToolRegistry(),
                new SessionManager(workspace.resolve("sessions").toString()), workspace.toString(),
                4, 1024, false, null, null, null, false);
    }
}
