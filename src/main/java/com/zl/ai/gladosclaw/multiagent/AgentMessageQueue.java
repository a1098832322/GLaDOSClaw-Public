package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 智能体消息队列
 * <p>
 * 为每个智能体维护独立的消息队列，支持：
 * <ul>
 *   <li>按智能体隔离的消息队列（ConcurrentLinkedQueue）</li>
 *   <li>单智能体内消息按 FIFO 顺序处理</li>
 *   <li>不同智能体之间消息并行处理</li>
 *   <li>线程安全的消息入队/出队操作</li>
 *   <li>消息深度追踪（防循环路由）</li>
 * </ul>
 * </p>
 */
public class AgentMessageQueue {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("multiagent");

    /** 消息跳数上限（防止循环路由） */
    private static final int MAX_HOP_COUNT = 5;

    /** 队列 Map：agentId -> 消息队列 */
    private final ConcurrentHashMap<String, ConcurrentLinkedQueue<QueuedMessage>> queues = new ConcurrentHashMap<>();

    /**
     * 队列中的消息表示。
     */
    public static class QueuedMessage {
        private final String messageId;
        private final String senderAgentId;
        private final String content;
        private final long timestamp;
        private final int hopCount;
        private final Map<String, String> metadata;

        public QueuedMessage(String messageId, String senderAgentId, String content, int hopCount) {
            this.messageId = messageId;
            this.senderAgentId = senderAgentId;
            this.content = content;
            this.hopCount = hopCount;
            this.timestamp = System.currentTimeMillis();
            this.metadata = new HashMap<>();
        }

        public QueuedMessage(String messageId, String senderAgentId, String content) {
            this(messageId, senderAgentId, content, 0);
        }

        public String getMessageId() { return messageId; }
        public String getSenderAgentId() { return senderAgentId; }
        public String getContent() { return content; }
        public long getTimestamp() { return timestamp; }
        public int getHopCount() { return hopCount; }
        public Map<String, String> getMetadata() { return metadata; }

        public QueuedMessage withHopCount(int count) {
            return new QueuedMessage(this.messageId, this.senderAgentId, this.content, count);
        }

        @Override
        public String toString() {
            return "QueuedMessage{id='" + messageId + "', from='" + senderAgentId + "', hops=" + hopCount + "}";
        }
    }

    /**
     * 将消息入队到指定智能体的队列。
     *
     * @param targetAgentId 目标智能体 ID
     * @param message       消息内容
     */
    public void enqueue(String targetAgentId, QueuedMessage message) {
        if (targetAgentId == null || message == null) {
            return;
        }

        // 检查跳数上限
        if (message.getHopCount() >= MAX_HOP_COUNT) {
            logger.warn("Message dropped due to max hop count",
                    Map.of("target", targetAgentId, "from", message.getSenderAgentId(), "hops", message.getHopCount()));
            return;
        }

        ConcurrentLinkedQueue<QueuedMessage> queue = queues.computeIfAbsent(targetAgentId,
                k -> new ConcurrentLinkedQueue<>());
        queue.offer(message);

        logger.debug("Message enqueued",
                Map.of("target", targetAgentId, "from", message.getSenderAgentId() != null ? message.getSenderAgentId() : "system",
                        "queueSize", queue.size()));
    }

    /**
     * 便捷方法：入队一条消息。
     */
    public void enqueue(String targetAgentId, String content, String senderAgentId) {
        String messageId = UUID.randomUUID().toString().substring(0, 8);
        enqueue(targetAgentId, new QueuedMessage(messageId, senderAgentId, content, 0));
    }

    /**
     * 便捷方法：入队一条消息（带跳数）。
     */
    public void enqueue(String targetAgentId, String content, String senderAgentId, int hopCount) {
        String messageId = UUID.randomUUID().toString().substring(0, 8);
        enqueue(targetAgentId, new QueuedMessage(messageId, senderAgentId, content, hopCount));
    }

    /**
     * 取出并移除下一条消息（FIFO）。
     *
     * @param agentId 智能体 ID
     * @return 下一条消息，队列为空时返回 null
     */
    public QueuedMessage dequeue(String agentId) {
        ConcurrentLinkedQueue<QueuedMessage> queue = queues.get(agentId);
        if (queue == null) {
            return null;
        }
        return queue.poll();
    }

    /**
     * 取出并移除所有待处理消息（批量消费）。
     *
     * @param agentId 智能体 ID
     * @return 消息列表（可能为空）
     */
    public List<QueuedMessage> dequeueAll(String agentId) {
        ConcurrentLinkedQueue<QueuedMessage> queue = queues.get(agentId);
        if (queue == null || queue.isEmpty()) {
            return List.of();
        }

        List<QueuedMessage> batch = new ArrayList<>();
        QueuedMessage msg;
        while ((msg = queue.poll()) != null) {
            batch.add(msg);
        }
        return batch;
    }

    /**
     * 获取队列中的所有消息（不移除）。
     *
     * @param agentId 智能体 ID
     * @return 消息列表
     */
    public List<QueuedMessage> peekAll(String agentId) {
        ConcurrentLinkedQueue<QueuedMessage> queue = queues.get(agentId);
        if (queue == null) {
            return List.of();
        }
        return new ArrayList<>(queue);
    }

    /**
     * 获取队列中的消息数量。
     */
    public int getQueueSize(String agentId) {
        ConcurrentLinkedQueue<QueuedMessage> queue = queues.get(agentId);
        return queue != null ? queue.size() : 0;
    }

    /**
     * 检查是否有待处理消息。
     */
    public boolean hasPending(String agentId) {
        return getQueueSize(agentId) > 0;
    }

    /**
     * 获取所有队列的快照。
     *
     * @return agentId -> queue size 的 Map
     */
    public Map<String, Integer> getQueueSizes() {
        Map<String, Integer> snapshot = new HashMap<>();
        queues.forEach((id, q) -> {
            int size = q.size();
            if (size > 0) {
                snapshot.put(id, size);
            }
        });
        return snapshot;
    }

    /**
     * 清空指定智能体的队列。
     */
    public void clear(String agentId) {
        queues.remove(agentId);
    }

    /**
     * 获取总消息数。
     */
    public int getTotalPending() {
        return queues.values().stream().mapToInt(ConcurrentLinkedQueue::size).sum();
    }
}
