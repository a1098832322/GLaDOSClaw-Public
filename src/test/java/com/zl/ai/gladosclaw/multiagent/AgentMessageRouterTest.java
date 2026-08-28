package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentMessageRouterTest {
    @TempDir
    Path tempDir;

    @Test
    void validatesTargetAndPreservesTeamContext() throws Exception {
        AgentRegistry registry = new AgentRegistry(tempDir.toString());
        registry.create(AgentDefinition.builder("target", "Target", "answer")
                .provider("fixture")
                .model("fixture-model")
                .build());
        AgentMessageQueue queue = new AgentMessageQueue();
        AgentMessageRouter router = new AgentMessageRouter(registry, queue, () -> "team-a");

        assertEquals(AgentMessageQueue.EnqueueResult.ACCEPTED, router.send("sender", "target", "work", 0));
        AgentMessageQueue.QueuedMessage message = queue.dequeue("target");
        assertEquals("work", message.getContent());
        assertEquals("team-a", message.getMetadata().get("teamId"));
    }

    @Test
    void rejectsUnknownInvalidAndOverHoppedMessages() throws Exception {
        AgentRegistry registry = new AgentRegistry(tempDir.toString());
        registry.create(AgentDefinition.builder("target", "Target", "answer")
                .provider("fixture")
                .model("fixture-model")
                .build());
        AgentMessageQueue queue = new AgentMessageQueue();
        AgentMessageRouter router = new AgentMessageRouter(registry, queue, () -> "team-a");

        assertEquals(AgentMessageQueue.EnqueueResult.INVALID, router.send("sender", "missing", "work", 0));
        assertEquals(AgentMessageQueue.EnqueueResult.INVALID, router.send("sender", "target", " ", 0));
        assertEquals(AgentMessageQueue.EnqueueResult.HOP_LIMIT, router.send("sender", "target", "work", 5));
        assertEquals(0, queue.getTotalPending());
    }

    @Test
    void rejectsRoutesAcrossTeamBoundary() throws Exception {
        AgentRegistry registry = new AgentRegistry(tempDir.toString());
        registry.create(AgentDefinition.builder("leader", "Leader", "lead").provider("fixture").model("fixture-model").build());
        registry.create(AgentDefinition.builder("member", "Member", "work").provider("fixture").model("fixture-model").build());
        registry.create(AgentDefinition.builder("outsider", "Outsider", "work").provider("fixture").model("fixture-model").build());
        TeamRegistry teams = new TeamRegistry(tempDir.toString(), registry);
        teams.create(TeamDefinition.builder("team-a", "Team A").addMember("leader").addMember("member")
                .leaderId("leader").build());
        AgentMessageRouter router = new AgentMessageRouter(registry, teams, new AgentMessageQueue(),
                () -> "team-a", () -> "root-1", null);

        assertEquals(AgentMessageQueue.EnqueueResult.ACCEPTED, router.send("leader", "member", "work", 0,
                Map.of("eventType", "TASK_DISPATCH", "taskId", "task-1", "requiresReply", "true")));
        assertEquals(AgentMessageQueue.EnqueueResult.INVALID, router.send("leader", "outsider", "work", 0));
        assertEquals(AgentMessageQueue.EnqueueResult.INVALID, router.send("outsider", "member", "work", 0));
    }

    @Test
    void rejectsUntypedAgentPrivateMessageInsideATeam() throws Exception {
        AgentRegistry registry = new AgentRegistry(tempDir.toString());
        registry.create(AgentDefinition.builder("a", "A", "lead").provider("fixture").model("fixture-model").build());
        registry.create(AgentDefinition.builder("b", "B", "work").provider("fixture").model("fixture-model").build());
        TeamRegistry teams = new TeamRegistry(tempDir.toString(), registry);
        teams.create(TeamDefinition.builder("team-b", "Team B").addMember("a").addMember("b").leaderId("a").build());
        AgentMessageRouter router = new AgentMessageRouter(registry, teams, new AgentMessageQueue(),
                () -> "team-b", () -> "root-1", null);

        assertEquals(AgentMessageQueue.EnqueueResult.INVALID, router.send("a", "b", "chat", 0));
    }
}
