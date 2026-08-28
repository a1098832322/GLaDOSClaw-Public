package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AgentMessageQueueMetadataTest {
    @Test
    void countsAndClearsPendingTeamMessages() {
        AgentMessageQueue queue = new AgentMessageQueue();
        AgentMessageQueue.QueuedMessage first = new AgentMessageQueue.QueuedMessage("m1", "a", "one", 0);
        first.getMetadata().putAll(Map.of("teamId", "team-1", "messageKind", "AGENT_PRIVATE"));
        AgentMessageQueue.QueuedMessage second = new AgentMessageQueue.QueuedMessage("m2", "a", "two", 0);
        second.getMetadata().put("teamId", "team-2");
        queue.enqueue("b", first);
        queue.enqueue("b", second);

        assertEquals(1, queue.countByMetadata("teamId", "team-1"));
        assertEquals(1, queue.clearByMetadata("teamId", "team-1"));
        assertEquals(0, queue.countByMetadata("teamId", "team-1"));
        assertEquals(1, queue.countByMetadata("teamId", "team-2"));
    }
}
