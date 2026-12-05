package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TeamRemainingRequirementsTest {
    @Test
    void statusVersionIncrementsOnlyWhenStatusChanges() {
        AgentDefinition agent = AgentDefinition.builder("agent", "Agent", "prompt").build();
        assertEquals(1L, agent.getStatusVersion());
        agent.setStatus("idle");
        assertEquals(1L, agent.getStatusVersion());
        agent.setStatus("busy");
        assertEquals(2L, agent.getStatusVersion());
        agent.setStatus("offline");
        assertEquals(3L, agent.getStatusVersion());
        assertTrue(agent.transitionStatus("offline", "idle"));
        assertEquals(4L, agent.getStatusVersion());
    }

    @Test
    void captainSummaryRequiresStructuredThreeSections() {
        assertFalse(MultiAgentService.isStructuredCaptainSummary("普通群聊消息"));
        assertFalse(MultiAgentService.isStructuredCaptainSummary("[队长汇报]\n任务进度：完成"));
        assertTrue(MultiAgentService.isStructuredCaptainSummary(
                "[队长汇报]\n任务进度：完成\n结论/产出：已交付\n待办事项：无"));
    }

    @Test
    void missingTeamControlMessageMovesToDeadLetterQueue() {
        AgentMessageQueue queue = new AgentMessageQueue(null, 20, 100);
        AgentMessageQueue.QueuedMessage message = new AgentMessageQueue.QueuedMessage(
                "control-1", "system", "[评分回合] 请评分");
        message.getMetadata().put("messageKind", "SYSTEM_REMINDER");
        assertEquals(AgentMessageQueue.EnqueueResult.ACCEPTED, queue.enqueue("agent", message));
        List<AgentMessageQueue.QueuedMessage> claimed = queue.dequeueBatch("agent", 10);
        assertEquals(1, claimed.size());
        assertEquals(1, queue.deadLetterMissingTeamContext("agent", claimed));
        assertEquals(1, queue.getDeadLetterCount("agent"));
        assertEquals("control-1", queue.getDeadLetterMessages("agent").get(0).getMessageId());
    }
}
