package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;
import lombok.Getter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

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

    /** Explicit admission outcome. Callers must not report delivery before ACCEPTED. */
    public enum EnqueueResult {
        ACCEPTED,
        INVALID,
        HOP_LIMIT,
        DUPLICATE,
        AGENT_QUEUE_FULL,
        GLOBAL_QUEUE_FULL,
        ADMISSION_REJECTED
    }

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("multiagent");

    /** 消息跳数上限（防止循环路由） */
    private static final int MAX_HOP_COUNT = 5;
    private static final int DEFAULT_MAX_MESSAGES_PER_AGENT = 1_000;
    private static final int DEFAULT_MAX_TOTAL_MESSAGES = 10_000;
    private static final long DEFAULT_MESSAGE_TTL_MS = 24 * 60 * 60 * 1000L;
    private static final long DEFAULT_LEASE_MS = 5 * 60 * 1000L;
    private static final int DEFAULT_MAX_RETRIES = 3;

    /** 队列 Map：agentId -> 消息队列 */
    private final ConcurrentHashMap<String, ConcurrentLinkedQueue<QueuedMessage>> queues = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, ClaimedMessage>> inflight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, DeadLetterMessage>> deadLetters = new ConcurrentHashMap<>();
    private final Set<String> activeMessageIds = ConcurrentHashMap.newKeySet();
    private final Set<String> activeDedupeKeys = ConcurrentHashMap.newKeySet();
    private final Path persistenceFile;
    private final ObjectMapper mapper = new ObjectMapper();
    @Getter
    private final int maxMessagesPerAgent;
    @Getter
    private final int maxTotalMessages;
    @Getter
    private final long messageTtlMs;
    @Getter
    private final long leaseMs;
    @Getter
    private final int maxRetries;
    private final Object admissionLock = new Object();
    private final AtomicLong coalescedMessages = new AtomicLong();
    private final AtomicLong highWaterRejectedMessages = new AtomicLong();
    private final ConcurrentHashMap<String, Integer> schedulingCursors = new ConcurrentHashMap<>();

    public AgentMessageQueue() { this(null); }

    public AgentMessageQueue(Path persistenceFile) {
        this(persistenceFile, DEFAULT_MAX_MESSAGES_PER_AGENT, DEFAULT_MAX_TOTAL_MESSAGES);
    }

    public AgentMessageQueue(Path persistenceFile, int maxMessagesPerAgent, int maxTotalMessages) {
        this(persistenceFile, maxMessagesPerAgent, maxTotalMessages,
                DEFAULT_MESSAGE_TTL_MS, DEFAULT_LEASE_MS, DEFAULT_MAX_RETRIES);
    }

    public AgentMessageQueue(Path persistenceFile, int maxMessagesPerAgent, int maxTotalMessages,
                             long messageTtlMs, long leaseMs, int maxRetries) {
        this.persistenceFile = persistenceFile;
        this.maxMessagesPerAgent = Math.max(1, maxMessagesPerAgent);
        this.maxTotalMessages = Math.max(1, maxTotalMessages);
        this.messageTtlMs = Math.max(1, messageTtlMs);
        this.leaseMs = Math.max(1, leaseMs);
        this.maxRetries = Math.max(0, maxRetries);
        load();
    }

    @Getter
    /**
     * 队列中的消息表示。
     */
    public static class QueuedMessage {
        private final String messageId;
        private final String senderAgentId;
        private final String content;
        private final long timestamp;
        private final int hopCount;
        private final int retryCount;
        private final Map<String, String> metadata;

        public QueuedMessage(String messageId, String senderAgentId, String content, int hopCount) {
            this(messageId, senderAgentId, content, System.currentTimeMillis(), hopCount, 0, Map.of());
        }

        private QueuedMessage(String messageId, String senderAgentId, String content, long timestamp,
                              int hopCount, int retryCount, Map<String, String> metadata) {
            this.messageId = messageId;
            this.senderAgentId = senderAgentId;
            this.content = content;
            this.hopCount = hopCount;
            this.timestamp = timestamp;
            this.retryCount = retryCount;
            this.metadata = new HashMap<>(metadata);
        }

        public QueuedMessage(String messageId, String senderAgentId, String content) {
            this(messageId, senderAgentId, content, 0);
        }

        public QueuedMessage withHopCount(int count) {
            return new QueuedMessage(this.messageId, this.senderAgentId, this.content, timestamp,
                    count, retryCount, metadata);
        }

        private QueuedMessage withRetryCount(int count) {
            return new QueuedMessage(this.messageId, this.senderAgentId, this.content, timestamp,
                    hopCount, count, metadata);
        }

        @Override
        public String toString() {
            return "QueuedMessage{id='" + messageId + "', from='" + senderAgentId
                    + "', hops=" + hopCount + ", retries=" + retryCount + "}";
        }
    }

    private record ClaimedMessage(QueuedMessage message, long claimedAt) {}

    private record DeadLetterMessage(QueuedMessage message, String reason, long failedAt) {}

    /**
     * 将消息入队到指定智能体的队列。
     *
     * @param targetAgentId 目标智能体 ID
     * @param message       消息内容
     */
    public EnqueueResult enqueue(String targetAgentId, QueuedMessage message) {
        if (targetAgentId == null || targetAgentId.isBlank() || message == null
                || message.getMessageId() == null || message.getMessageId().isBlank()) {
            return EnqueueResult.INVALID;
        }

        // 检查跳数上限
        if (message.getHopCount() >= MAX_HOP_COUNT) {
            logger.warn("Message dropped due to max hop count",
                    Map.of("target", targetAgentId, "from", message.getSenderAgentId(), "hops", message.getHopCount()));
            return EnqueueResult.HOP_LIMIT;
        }

        synchronized (admissionLock) {
            cleanupExpired(targetAgentId, System.currentTimeMillis());
            if (activeMessageIds.contains(message.getMessageId())) {
                logger.warn("Duplicate message rejected", Map.of("target", targetAgentId,
                        "messageId", message.getMessageId()));
                return EnqueueResult.DUPLICATE;
            }
            String dedupeKey = message.getMetadata().get("dedupeKey");
            if (dedupeKey != null && !dedupeKey.isBlank() && activeDedupeKeys.contains(dedupeKey)) {
                logger.warn("Causally duplicate message rejected", Map.of("target", targetAgentId,
                        "dedupeKey", dedupeKey));
                return EnqueueResult.DUPLICATE;
            }
            ConcurrentLinkedQueue<QueuedMessage> queue = queues.computeIfAbsent(targetAgentId,
                    k -> new ConcurrentLinkedQueue<>());
            if (isLowPriority(message) && pendingAndInflightCount() >= highWaterMark()) {
                highWaterRejectedMessages.incrementAndGet();
                logger.warn("Low-priority message rejected at queue high-water mark", Map.of(
                        "target", targetAgentId, "pending", pendingAndInflightCount(),
                        "high_water_mark", highWaterMark()));
                return EnqueueResult.ADMISSION_REJECTED;
            }
            coalesceObsoleteStatus(queue, message);
            if (queue.size() >= maxMessagesPerAgent) {
                logger.warn("Message rejected because queue capacity is exhausted", Map.of(
                        "target", targetAgentId, "per_agent_limit", maxMessagesPerAgent,
                        "total_limit", maxTotalMessages));
                return EnqueueResult.AGENT_QUEUE_FULL;
            }
            if (getTotalPending() >= maxTotalMessages) {
                logger.warn("Message rejected because global queue capacity is exhausted", Map.of(
                        "target", targetAgentId, "total_limit", maxTotalMessages));
                return EnqueueResult.GLOBAL_QUEUE_FULL;
            }
            queue.offer(message);
            activeMessageIds.add(message.getMessageId());
            if (dedupeKey != null && !dedupeKey.isBlank()) activeDedupeKeys.add(dedupeKey);
        }
        persist();

        logger.debug("Message enqueued",
                Map.of("target", targetAgentId, "from", message.getSenderAgentId() != null ? message.getSenderAgentId() : "system",
                        "queueSize", getQueueSize(targetAgentId)));
        return EnqueueResult.ACCEPTED;
    }

    /**
     * 便捷方法：入队一条消息。
     */
    public EnqueueResult enqueue(String targetAgentId, String content, String senderAgentId) {
        String messageId = UUID.randomUUID().toString().substring(0, 8);
        return enqueue(targetAgentId, new QueuedMessage(messageId, senderAgentId, content, 0));
    }

    /**
     * 便捷方法：入队一条消息（带跳数）。
     */
    public EnqueueResult enqueue(String targetAgentId, String content, String senderAgentId, int hopCount) {
        String messageId = UUID.randomUUID().toString().substring(0, 8);
        return enqueue(targetAgentId, new QueuedMessage(messageId, senderAgentId, content, hopCount));
    }

    /**
     * 取出并移除下一条消息（FIFO）。
     *
     * @param agentId 智能体 ID
     * @return 下一条消息，队列为空时返回 null
     */
    public QueuedMessage dequeue(String agentId) {
        synchronized (admissionLock) {
            cleanupExpired(agentId, System.currentTimeMillis());
            ConcurrentLinkedQueue<QueuedMessage> queue = queues.get(agentId);
            if (queue == null) {
                return null;
            }
            QueuedMessage message = queue.poll();
            if (message != null) {
                inflight.computeIfAbsent(agentId, k -> new ConcurrentHashMap<>())
                        .put(message.getMessageId(), new ClaimedMessage(message, System.currentTimeMillis()));
                persist();
            }
            return message;
        }
    }

    /**
     * 取出并移除所有待处理消息（批量消费）。
     *
     * @param agentId 智能体 ID
     * @return 消息列表（可能为空）
     */
    public List<QueuedMessage> dequeueAll(String agentId) {
        return dequeueBatch(agentId, Integer.MAX_VALUE);
    }

    /** Claims no more than {@code maxBatchSize} messages to apply backpressure to workers. */
    public List<QueuedMessage> dequeueBatch(String agentId, int maxBatchSize) {
        if (maxBatchSize <= 0) return List.of();
        synchronized (admissionLock) {
            cleanupExpired(agentId, System.currentTimeMillis());
            ConcurrentLinkedQueue<QueuedMessage> queue = queues.get(agentId);
            if (queue == null || queue.isEmpty()) {
                return List.of();
            }

            List<QueuedMessage> batch = selectFairBatch(agentId, queue, maxBatchSize);
            ConcurrentHashMap<String, ClaimedMessage> claims = inflight.computeIfAbsent(agentId,
                    k -> new ConcurrentHashMap<>());
            long claimedAt = System.currentTimeMillis();
            for (QueuedMessage msg : batch) {
                claims.put(msg.getMessageId(), new ClaimedMessage(msg, claimedAt));
            }
            persist();
            return batch;
        }
    }

    /** Acknowledge successful processing of a claimed message. */
    public void ack(String agentId, String messageId) {
        if (agentId == null || messageId == null) return;
        Map<String, ClaimedMessage> claims = inflight.get(agentId);
        if (claims != null) {
            ClaimedMessage claim = claims.remove(messageId);
            if (claim != null) deactivate(claim.message());
        }
        persist();
    }

    /** 将缺少权威 teamId 的历史控制消息隔离到 DLQ，不允许猜测团队后执行。 */
    public int deadLetterMissingTeamContext(String agentId, List<QueuedMessage> messages) {
        if (agentId == null || messages == null || messages.isEmpty()) return 0;
        int moved = 0;
        synchronized (admissionLock) {
            Map<String, ClaimedMessage> claims = inflight.get(agentId);
            for (QueuedMessage message : messages) {
                if (message == null || !"system".equals(message.getSenderAgentId())
                        || message.getMetadata().getOrDefault("messageKind", "").isBlank()
                        || message.getMetadata().containsKey("teamId")) continue;
                ClaimedMessage claim = claims == null ? null : claims.remove(message.getMessageId());
                if (claim != null) {
                    deadLetter(agentId, claim.message(), "MISSING_TEAM_CONTEXT");
                    moved++;
                }
            }
        }
        if (moved > 0) persist();
        return moved;
    }

    /** Requeues a failed claim or sends it to the dead-letter queue after the retry limit. */
    public void nack(String agentId, String messageId, String reason) {
        if (agentId == null || messageId == null) return;
        synchronized (admissionLock) {
            Map<String, ClaimedMessage> claims = inflight.get(agentId);
            ClaimedMessage claim = claims == null ? null : claims.remove(messageId);
            if (claim == null) return;

            QueuedMessage retry = claim.message().withRetryCount(claim.message().getRetryCount() + 1);
            if (retry.getRetryCount() > maxRetries || isExpired(retry, System.currentTimeMillis())) {
                deadLetter(agentId, retry, reason == null ? "retry limit or TTL exceeded" : reason);
            } else {
                queues.computeIfAbsent(agentId, k -> new ConcurrentLinkedQueue<>()).offer(retry);
            }
        }
        persist();
    }

    public List<QueuedMessage> getDeadLetterMessages(String agentId) {
        Map<String, DeadLetterMessage> messages = deadLetters.get(agentId);
        if (messages == null) return List.of();
        return messages.values().stream().map(DeadLetterMessage::message).toList();
    }

    public int getDeadLetterCount(String agentId) {
        Map<String, DeadLetterMessage> messages = deadLetters.get(agentId);
        return messages == null ? 0 : messages.size();
    }

    /** Counts dead-letter messages carrying a metadata field without exposing mutable queue state. */
    public int countDeadLettersByMetadata(String key, String value) {
        if (key == null || value == null) return 0;
        int count = 0;
        for (ConcurrentHashMap<String, DeadLetterMessage> messages : deadLetters.values()) {
            for (DeadLetterMessage deadLetter : messages.values()) {
                if (value.equals(deadLetter.message().getMetadata().get(key))) count++;
            }
        }
        return count;
    }

    /**
     * 获取队列中的所有消息（不移除）。
     *
     * @param agentId 智能体 ID
     * @return 消息列表
     */
    public List<QueuedMessage> peekAll(String agentId) {
        cleanupExpired(agentId, System.currentTimeMillis());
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
        cleanupExpired(agentId, System.currentTimeMillis());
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
        synchronized (admissionLock) {
            Optional.ofNullable(queues.remove(agentId)).ifPresent(q -> q.forEach(this::deactivate));
            Optional.ofNullable(inflight.remove(agentId)).ifPresent(q -> q.values().forEach(claim -> deactivate(claim.message())));
            deadLetters.remove(agentId);
        }
        persist();
    }

    /**
     * 获取总消息数。
     */
    public int getTotalPending() {
        cleanupExpiredAll();
        return queues.values().stream().mapToInt(ConcurrentLinkedQueue::size).sum()
                + inflight.values().stream().mapToInt(Map::size).sum();
    }

    /** Counts pending and inflight messages carrying a metadata field. */
    public int countByMetadata(String key, String value) {
        if (key == null || value == null) return 0;
        cleanupExpiredAll();
        int count = 0;
        for (ConcurrentLinkedQueue<QueuedMessage> queue : queues.values()) {
            for (QueuedMessage message : queue) {
                if (value.equals(message.getMetadata().get(key))) count++;
            }
        }
        for (ConcurrentHashMap<String, ClaimedMessage> claims : inflight.values()) {
            for (ClaimedMessage claim : claims.values()) {
                if (value.equals(claim.message().getMetadata().get(key))) count++;
            }
        }
        return count;
    }

    /** Removes pending and inflight messages belonging to a team run. */
    public int clearByMetadata(String key, String value) {
        if (key == null || value == null) return 0;
        int[] removed = {0};
        synchronized (admissionLock) {
            queues.forEach((agentId, queue) -> queue.removeIf(message -> {
                if (!value.equals(message.getMetadata().get(key))) return false;
                deactivate(message);
                removed[0]++;
                return true;
            }));
            inflight.forEach((agentId, claims) -> claims.entrySet().removeIf(entry -> {
                if (!value.equals(entry.getValue().message().getMetadata().get(key))) return false;
                deactivate(entry.getValue().message());
                removed[0]++;
                return true;
            }));
        }
        if (removed[0] > 0) persist();
        return removed[0];
    }

    /** Moves all pending and leased messages for a removed target agent into its DLQ. */
    public int deadLetterAll(String agentId, String reason) {
        if (agentId == null || agentId.isBlank()) return 0;
        int[] moved = {0};
        synchronized (admissionLock) {
            ConcurrentLinkedQueue<QueuedMessage> queue = queues.remove(agentId);
            if (queue != null) {
                QueuedMessage message;
                while ((message = queue.poll()) != null) {
                    deadLetter(agentId, message, reason == null ? "target agent removed" : reason);
                    moved[0]++;
                }
            }
            ConcurrentHashMap<String, ClaimedMessage> claims = inflight.remove(agentId);
            if (claims != null) {
                for (ClaimedMessage claim : claims.values()) {
                    deadLetter(agentId, claim.message(), reason == null ? "target agent removed" : reason);
                    moved[0]++;
                }
            }
        }
        if (moved[0] > 0) persist();
        return moved[0];
    }

    public long getCoalescedMessages() { return coalescedMessages.get(); }
    public long getHighWaterRejectedMessages() { return highWaterRejectedMessages.get(); }

    private int highWaterMark() {
        return Math.max(1, (maxTotalMessages * 8) / 10);
    }

    /** Selects one message per root/task before taking a second message from any key. */
    private List<QueuedMessage> selectFairBatch(String agentId, ConcurrentLinkedQueue<QueuedMessage> queue,
                                                int maxBatchSize) {
        List<QueuedMessage> snapshot = new ArrayList<>(queue);
        Map<String, List<QueuedMessage>> grouped = new LinkedHashMap<>();
        for (QueuedMessage message : snapshot) {
            String root = message.getMetadata().getOrDefault("rootRequestId", "message:" + message.getMessageId());
            String task = message.getMetadata().getOrDefault("taskId", "-");
            grouped.computeIfAbsent(root + ":" + task, ignored -> new ArrayList<>()).add(message);
        }
        List<List<QueuedMessage>> groups = new ArrayList<>(grouped.values());
        List<QueuedMessage> selected = new ArrayList<>();
        if (!groups.isEmpty()) {
            int start = Math.floorMod(schedulingCursors.getOrDefault(agentId, 0), groups.size());
            for (int i = 0; i < groups.size() && selected.size() < maxBatchSize; i++) {
                QueuedMessage message = groups.get((start + i) % groups.size()).get(0);
                if (queue.remove(message)) selected.add(message);
            }
            schedulingCursors.put(agentId, start + 1);
        }
        QueuedMessage next;
        while (selected.size() < maxBatchSize && (next = queue.poll()) != null) selected.add(next);
        return selected;
    }

    private int pendingAndInflightCount() {
        return queues.values().stream().mapToInt(ConcurrentLinkedQueue::size).sum()
                + inflight.values().stream().mapToInt(Map::size).sum();
    }

    private boolean isLowPriority(QueuedMessage message) {
        String kind = message.getMetadata().get("messageKind");
        String eventType = message.getMetadata().get("eventType");
        return "AGENT_PRIVATE".equals(kind) || "SYSTEM_REMINDER".equals(kind)
                || "STATUS_UPDATE".equals(eventType);
    }

    /** Keeps only the newest pending status/reminder for one target and task. */
    private void coalesceObsoleteStatus(ConcurrentLinkedQueue<QueuedMessage> queue, QueuedMessage incoming) {
        String eventType = incoming.getMetadata().get("eventType");
        String taskId = incoming.getMetadata().get("taskId");
        if (taskId == null || taskId.isBlank()
                || (!"STATUS_UPDATE".equals(eventType) && !"SYSTEM_REMINDER".equals(eventType))) return;
        String teamId = incoming.getMetadata().get("teamId");
        queue.removeIf(existing -> {
            if (!taskId.equals(existing.getMetadata().get("taskId"))
                    || !java.util.Objects.equals(teamId, existing.getMetadata().get("teamId"))) return false;
            String oldType = existing.getMetadata().get("eventType");
            if (!"STATUS_UPDATE".equals(oldType) && !"SYSTEM_REMINDER".equals(oldType)) return false;
            deactivate(existing);
            coalescedMessages.incrementAndGet();
            return true;
        });
    }

    private synchronized void persist() {
        if (persistenceFile == null) return;
        try {
            Files.createDirectories(persistenceFile.getParent());
            List<Map<String, Object>> records = new ArrayList<>();
            queues.forEach((agent, q) -> q.forEach(m -> records.add(record(agent, m, "pending"))));
            inflight.forEach((agent, q) -> q.values().forEach(claim -> {
                Map<String, Object> record = record(agent, claim.message(), "inflight");
                record.put("claimedAt", claim.claimedAt());
                records.add(record);
            }));
            deadLetters.forEach((agent, q) -> q.values().forEach(deadLetter -> {
                Map<String, Object> record = record(agent, deadLetter.message(), "dead_letter");
                record.put("failureReason", deadLetter.reason());
                record.put("failedAt", deadLetter.failedAt());
                records.add(record);
            }));
            AtomicJsonStore.write(persistenceFile, mapper.writeValueAsString(records));
        } catch (Exception e) {
            logger.warn("Failed to persist agent message queue", Map.of("error", e.getMessage()));
        }
    }

    private Map<String, Object> record(String agent, QueuedMessage m, String state) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("agent", agent); r.put("id", m.getMessageId()); r.put("sender", m.getSenderAgentId());
        r.put("content", m.getContent()); r.put("hops", m.getHopCount()); r.put("timestamp", m.getTimestamp());
        r.put("retries", m.getRetryCount());
        r.put("metadata", m.getMetadata()); r.put("state", state); return r;
    }

    private void load() {
        if (persistenceFile == null) return;
        try {
            List<Map<String, Object>> records = AtomicJsonStore.readJsonOrNull(
                    persistenceFile, mapper, new TypeReference<>() {});
            if (records == null) return;
            long now = System.currentTimeMillis();
            for (Map<String, Object> r : records) {
                String id = String.valueOf(r.get("id"));
                String sender = r.get("sender") == null ? null : String.valueOf(r.get("sender"));
                QueuedMessage m = new QueuedMessage(id, sender, String.valueOf(r.get("content")),
                        longValue(r.get("timestamp"), now), intValue(r.get("hops"), 0),
                        intValue(r.get("retries"), 0), Map.of());
                Object md = r.get("metadata");
                if (md instanceof Map<?, ?> map) map.forEach((k, v) -> m.getMetadata().put(String.valueOf(k), String.valueOf(v)));
                String agent = String.valueOf(r.get("agent"));
                String state = String.valueOf(r.getOrDefault("state", "pending"));
                if ("dead_letter".equals(state)) {
                    deadLetters.computeIfAbsent(agent, k -> new ConcurrentHashMap<>()).put(id,
                            new DeadLetterMessage(m, String.valueOf(r.getOrDefault("failureReason", "unknown")),
                                    longValue(r.get("failedAt"), now)));
                } else if (isExpired(m, now)) {
                    deadLetter(agent, m, "message TTL exceeded during recovery");
                } else {
                    // In-flight records are deliberately recovered as pending after restart.
                    queues.computeIfAbsent(agent, k -> new ConcurrentLinkedQueue<>()).offer(m);
                    activeMessageIds.add(id);
                    String dedupeKey = m.getMetadata().get("dedupeKey");
                    if (dedupeKey != null && !dedupeKey.isBlank()) activeDedupeKeys.add(dedupeKey);
                }
            }
        } catch (Exception e) {
            logger.warn("Failed to load agent message queue", Map.of("error", e.getMessage()));
        }
    }

    private void cleanupExpiredAll() {
        long now = System.currentTimeMillis();
        Set<String> agents = new HashSet<>();
        agents.addAll(queues.keySet());
        agents.addAll(inflight.keySet());
        for (String agent : agents) cleanupExpired(agent, now);
    }

    /** Reclaims expired leases and expires stale pending/inflight messages. */
    private void cleanupExpired(String agentId, long now) {
        if (agentId == null) return;
        ConcurrentLinkedQueue<QueuedMessage> queue = queues.get(agentId);
        if (queue != null) {
            queue.removeIf(message -> {
                if (!isExpired(message, now)) return false;
                deactivate(message);
                deadLetter(agentId, message, "message TTL exceeded");
                return true;
            });
        }

        Map<String, ClaimedMessage> claims = inflight.get(agentId);
        if (claims == null) return;
        claims.forEach((messageId, claim) -> {
            if (isExpired(claim.message(), now)) {
                if (claims.remove(messageId, claim)) {
                    deactivate(claim.message());
                    deadLetter(agentId, claim.message(), "message TTL exceeded while leased");
                }
            } else if (now - claim.claimedAt() >= leaseMs && claims.remove(messageId, claim)) {
                queues.computeIfAbsent(agentId, k -> new ConcurrentLinkedQueue<>()).offer(claim.message());
                logger.warn("Expired message lease reclaimed", Map.of("agent", agentId, "messageId", messageId));
            }
        });
    }

    private boolean isExpired(QueuedMessage message, long now) {
        return now - message.getTimestamp() >= messageTtlMs;
    }

    private void deadLetter(String agentId, QueuedMessage message, String reason) {
        deactivate(message);
        deadLetters.computeIfAbsent(agentId, k -> new ConcurrentHashMap<>()).put(message.getMessageId(),
                new DeadLetterMessage(message, reason, System.currentTimeMillis()));
        logger.warn("Message moved to dead-letter queue", Map.of("agent", agentId,
                "messageId", message.getMessageId(), "reason", reason));
    }

    private static int intValue(Object value, int fallback) {
        return value instanceof Number number ? number.intValue() : fallback;
    }

    private static long longValue(Object value, long fallback) {
        return value instanceof Number number ? number.longValue() : fallback;
    }

    private void deactivate(QueuedMessage message) {
        if (message == null) return;
        activeMessageIds.remove(message.getMessageId());
        String dedupeKey = message.getMetadata().get("dedupeKey");
        if (dedupeKey != null && !dedupeKey.isBlank()) activeDedupeKeys.remove(dedupeKey);
    }
}
