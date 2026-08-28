package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentMessageQueueTest {

    @Test
    void rejectsMessagesBeyondPerAgentCapacity() {
        AgentMessageQueue queue = new AgentMessageQueue(null, 2, 10);
        queue.enqueue("agent", "one", "sender");
        queue.enqueue("agent", "two", "sender");
        queue.enqueue("agent", "three", "sender");

        assertEquals(2, queue.getQueueSize("agent"));
        assertEquals(2, queue.getTotalPending());
    }

    @Test
    void rejectsMessagesBeyondGlobalCapacity() {
        AgentMessageQueue queue = new AgentMessageQueue(null, 5, 2);
        queue.enqueue("agent-a", "one", "sender");
        queue.enqueue("agent-b", "two", "sender");
        queue.enqueue("agent-c", "three", "sender");

        assertEquals(2, queue.getTotalPending());
        assertEquals(0, queue.getQueueSize("agent-c"));
    }

    @Test
    void reclaimsMessageWhenLeaseExpires() throws Exception {
        AgentMessageQueue queue = new AgentMessageQueue(null, 5, 10, 1_000, 5, 2);
        queue.enqueue("agent", new AgentMessageQueue.QueuedMessage("message-1", "sender", "work"));

        assertEquals(1, queue.dequeueAll("agent").size());
        Thread.sleep(20);

        List<AgentMessageQueue.QueuedMessage> reclaimed = queue.dequeueAll("agent");
        assertEquals(1, reclaimed.size());
        assertEquals("message-1", reclaimed.get(0).getMessageId());
    }

    @Test
    void sendsRepeatedFailuresToDeadLetterQueue() {
        AgentMessageQueue queue = new AgentMessageQueue(null, 5, 10, 1_000, 1_000, 1);
        queue.enqueue("agent", new AgentMessageQueue.QueuedMessage("message-1", "sender", "work"));

        queue.dequeueAll("agent");
        queue.nack("agent", "message-1", "first failure");
        assertEquals(1, queue.dequeueAll("agent").size());
        queue.nack("agent", "message-1", "second failure");

        assertEquals(0, queue.getTotalPending());
        assertEquals(1, queue.getDeadLetterCount("agent"));
    }

    @Test
    void expiresStaleMessagesIntoDeadLetterQueue() throws Exception {
        AgentMessageQueue queue = new AgentMessageQueue(null, 5, 10, 5, 1_000, 1);
        queue.enqueue("agent", new AgentMessageQueue.QueuedMessage("message-1", "sender", "work"));
        Thread.sleep(20);

        assertEquals(0, queue.getQueueSize("agent"));
        assertEquals(1, queue.getDeadLetterCount("agent"));
    }

    @Test
    void rejectsDuplicateActiveMessageIds() {
        AgentMessageQueue queue = new AgentMessageQueue(null, 5, 10);
        assertEquals(AgentMessageQueue.EnqueueResult.ACCEPTED,
                queue.enqueue("agent", new AgentMessageQueue.QueuedMessage("same-id", "sender", "one")));
        assertEquals(AgentMessageQueue.EnqueueResult.DUPLICATE,
                queue.enqueue("agent", new AgentMessageQueue.QueuedMessage("same-id", "sender", "two")));

        assertEquals(1, queue.getQueueSize("agent"));
    }

    @Test
    void exposesCapacityAndHopRejectionReasons() {
        AgentMessageQueue queue = new AgentMessageQueue(null, 1, 1);
        assertEquals(AgentMessageQueue.EnqueueResult.ACCEPTED, queue.enqueue("agent", "one", "sender"));
        assertEquals(AgentMessageQueue.EnqueueResult.AGENT_QUEUE_FULL, queue.enqueue("agent", "two", "sender"));
        assertEquals(AgentMessageQueue.EnqueueResult.HOP_LIMIT, queue.enqueue("other", "work", "sender", 5));
    }

    @Test
    void boundedDequeueKeepsRemainingMessagesPending() {
        AgentMessageQueue queue = new AgentMessageQueue(null, 5, 10);
        queue.enqueue("agent", "one", "sender");
        queue.enqueue("agent", "two", "sender");
        queue.enqueue("agent", "three", "sender");

        assertEquals(2, queue.dequeueBatch("agent", 2).size());
        assertEquals(1, queue.getQueueSize("agent"));
    }

    @Test
    void rejectsCausallyDuplicateMessageUntilOriginalIsAcknowledged() {
        AgentMessageQueue queue = new AgentMessageQueue(null, 5, 10);
        AgentMessageQueue.QueuedMessage first = new AgentMessageQueue.QueuedMessage("one", "sender", "work");
        first.getMetadata().put("dedupeKey", "task-dispatch:team:task");
        AgentMessageQueue.QueuedMessage duplicate = new AgentMessageQueue.QueuedMessage("two", "sender", "work again");
        duplicate.getMetadata().put("dedupeKey", "task-dispatch:team:task");

        assertEquals(AgentMessageQueue.EnqueueResult.ACCEPTED, queue.enqueue("agent", first));
        assertEquals(AgentMessageQueue.EnqueueResult.DUPLICATE, queue.enqueue("agent", duplicate));
        AgentMessageQueue.QueuedMessage claimed = queue.dequeue("agent");
        queue.ack("agent", claimed.getMessageId());
        assertEquals(AgentMessageQueue.EnqueueResult.ACCEPTED, queue.enqueue("agent", duplicate));
    }

    @Test
    void deadLettersPendingAndLeasedMessagesForRemovedAgent() {
        AgentMessageQueue queue = new AgentMessageQueue(null, 5, 10);
        queue.enqueue("agent", "first", "sender");
        queue.enqueue("agent", "second", "sender");
        queue.dequeue("agent");

        assertEquals(2, queue.deadLetterAll("agent", "target agent removed"));
        assertEquals(0, queue.getQueueSize("agent"));
        assertEquals(2, queue.getDeadLetterCount("agent"));
    }

    @Test
    void coalescesPendingStatusUpdatesForTheSameTask() {
        AgentMessageQueue queue = new AgentMessageQueue(null, 5, 10);
        AgentMessageQueue.QueuedMessage first = new AgentMessageQueue.QueuedMessage("status-1", "system", "old");
        first.getMetadata().put("teamId", "team");
        first.getMetadata().put("taskId", "task");
        first.getMetadata().put("eventType", "STATUS_UPDATE");
        AgentMessageQueue.QueuedMessage latest = new AgentMessageQueue.QueuedMessage("status-2", "system", "latest");
        latest.getMetadata().put("teamId", "team");
        latest.getMetadata().put("taskId", "task");
        latest.getMetadata().put("eventType", "STATUS_UPDATE");

        assertEquals(AgentMessageQueue.EnqueueResult.ACCEPTED, queue.enqueue("agent", first));
        assertEquals(AgentMessageQueue.EnqueueResult.ACCEPTED, queue.enqueue("agent", latest));
        assertEquals(1, queue.getQueueSize("agent"));
        assertEquals("latest", queue.dequeue("agent").getContent());
        assertEquals(1, queue.getCoalescedMessages());
    }

    @Test
    void rejectsLowPriorityTrafficAtGlobalHighWaterMark() {
        AgentMessageQueue queue = new AgentMessageQueue(null, 5, 5);
        for (int i = 0; i < 4; i++) {
            assertEquals(AgentMessageQueue.EnqueueResult.ACCEPTED, queue.enqueue("agent-" + i, "work", "user"));
        }
        AgentMessageQueue.QueuedMessage reminder = new AgentMessageQueue.QueuedMessage("reminder", "system", "nudge");
        reminder.getMetadata().put("messageKind", "SYSTEM_REMINDER");

        assertEquals(AgentMessageQueue.EnqueueResult.ADMISSION_REJECTED, queue.enqueue("agent-x", reminder));
        assertEquals(1, queue.getHighWaterRejectedMessages());
    }

    @Test
    void fairlyClaimsDifferentRootTasksBeforeASecondMessageFromOneRoot() {
        AgentMessageQueue queue = new AgentMessageQueue(null, 10, 20);
        for (int i = 0; i < 3; i++) {
            AgentMessageQueue.QueuedMessage message = new AgentMessageQueue.QueuedMessage("a-" + i, "sender", "A");
            message.getMetadata().put("rootRequestId", "root-a");
            message.getMetadata().put("taskId", "task-a");
            queue.enqueue("agent", message);
        }
        AgentMessageQueue.QueuedMessage other = new AgentMessageQueue.QueuedMessage("b-1", "sender", "B");
        other.getMetadata().put("rootRequestId", "root-b");
        other.getMetadata().put("taskId", "task-b");
        queue.enqueue("agent", other);

        List<AgentMessageQueue.QueuedMessage> batch = queue.dequeueBatch("agent", 2);
        assertEquals(2, batch.size());
        assertTrue(batch.stream().anyMatch(message -> "root-a".equals(message.getMetadata().get("rootRequestId"))));
        assertTrue(batch.stream().anyMatch(message -> "root-b".equals(message.getMetadata().get("rootRequestId"))));
    }
}
