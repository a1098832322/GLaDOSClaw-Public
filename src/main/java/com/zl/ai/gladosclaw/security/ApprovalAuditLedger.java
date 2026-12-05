package com.zl.ai.gladosclaw.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

/**
 * Bounded, append-only approval audit ledger. Secrets and command bodies are
 * deliberately excluded; operation fingerprints are the correlation key.
 */
public final class ApprovalAuditLedger {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("security.approval.audit");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int DEFAULT_MAX_EVENTS = 10_000;
    private static final List<String> METRIC_NAMES = List.of(
            "requested", "auto_allowed", "grant_reused", "merged", "denied",
            "expired", "revoked", "approved", "cancelled");

    private final int maxEvents;
    private final Deque<ApprovalAuditEvent> events = new ArrayDeque<>();
    private final Map<String, Long> counters = new LinkedHashMap<>();
    /** Latest lifecycle state by operation/approval correlation key. */
    private final Map<String, LifecycleState> lifecycle = new HashMap<>();
    /** N-03：写盘失败事件的有界补记队列；后续成功写盘前按序重放。 */
    private final Deque<ApprovalAuditEvent> replayBuffer = new ArrayDeque<>();
    private static final int MAX_REPLAY_EVENTS = 2_000;
    private Path persistencePath;
    /** N-05：被清理/归档事件的落盘位置（与主账本同目录的 .archive.jsonl）。 */
    private Path archivePath;
    private boolean degraded;
    private long persistenceFailureCount;
    private long replayDroppedCount;
    private long archivedCount;
    private long archiveFailureCount;
    private int retentionDays = 30;

    private enum LifecycleState { PENDING, HUMAN_REVIEW, DISPUTED, EXECUTING, TERMINAL }

    public ApprovalAuditLedger() {
        this(null, DEFAULT_MAX_EVENTS);
    }

    public ApprovalAuditLedger(Path persistencePath) {
        this(persistencePath, DEFAULT_MAX_EVENTS);
    }

    public ApprovalAuditLedger(Path persistencePath, int maxEvents) {
        this.maxEvents = Math.max(100, maxEvents);
        METRIC_NAMES.forEach(name -> counters.put(name, 0L));
        setPersistencePath(persistencePath);
    }

    public synchronized void setPersistencePath(Path path) {
        if (path == null || path.equals(persistencePath)) return;
        persistencePath = path.toAbsolutePath().normalize();
        archivePath = persistencePath.resolveSibling(persistencePath.getFileName() + ".archive.jsonl");
        loadExisting();
    }

    /** N-05：归档文件路径（可追溯的历史事件），未配置持久化时为 null。 */
    public synchronized Path getArchivePath() { return archivePath; }

    /** N-05：已归档事件数（含归档写盘失败者——内存时间线仍已移除）。 */
    public synchronized long archivedCount() { return archivedCount; }

    /** N-05：归档写盘失败次数（归档失败不阻断主流程，但需可观测）。 */
    public synchronized long archiveFailureCount() { return archiveFailureCount; }

    /**
     * N-05：从归档文件读取历史事件（最近 {@code limit} 条，按写入顺序返回）。
     * 归档只用于可追溯查询，不参与内存上限与生命周期计算。
     */
    public synchronized List<ApprovalAuditEvent> archivedEvents(int limit) {
        if (archivePath == null || !Files.isRegularFile(archivePath)) return List.of();
        int bounded = Math.max(1, Math.min(limit <= 0 ? 200 : limit, 5_000));
        try {
            List<String> lines = Files.readAllLines(archivePath, StandardCharsets.UTF_8);
            List<ApprovalAuditEvent> result = new java.util.ArrayList<>();
            for (int i = Math.max(0, lines.size() - bounded); i < lines.size(); i++) {
                String line = lines.get(i);
                if (line == null || line.isBlank()) continue;
                result.add(JSON.readValue(line, ApprovalAuditEvent.class));
            }
            return List.copyOf(result);
        } catch (Exception error) {
            logger.warn("Approval audit archive read failed", Map.of(
                    "path", String.valueOf(archivePath),
                    "error", error.getClass().getSimpleName()));
            return List.of();
        }
    }

    public synchronized void record(ApprovalAuditEvent event) {
        if (event == null) return;
        // N-03：先尝试补记上次写盘失败的事件（保持落盘顺序），再写入本条。
        flushReplayLocked();
        events.addLast(event);
        rebuildLifecycle();
        boolean archived = pruneLocked();
        rebuildCounters();
        if (!append(event)) {
            // 磁盘失败：事件保留在内存时间线的同时进入有界补记队列，
            // 后续任一次成功写盘前会按序重放；不重执行任何副作用。
            if (replayBuffer.size() >= MAX_REPLAY_EVENTS) {
                replayBuffer.pollFirst();
                replayDroppedCount++;
            }
            replayBuffer.addLast(event);
        } else if (archived) {
            // 本轮发生归档：在主文件追加后压实，保证文件内容与内存时间线一致
            // （否则被归档事件留在文件里，重启后会被重复归档）。
            compactPersistenceLocked();
        }
    }

    /** N-05：把主账本文件重写为当前内存时间线（压实已归档的历史）。 */
    private void compactPersistenceLocked() {
        if (persistencePath == null) return;
        try {
            StringBuilder content = new StringBuilder();
            for (ApprovalAuditEvent event : events) {
                content.append(JSON.writeValueAsString(event)).append(System.lineSeparator());
            }
            AtomicJsonStore.write(persistencePath, content.toString());
        } catch (Exception error) {
            logger.warn("Approval audit ledger compaction failed", Map.of(
                    "path", String.valueOf(persistencePath),
                    "error", error.getClass().getSimpleName()));
        }
    }

    /** N-03：写盘失败事件的补记队列；按序重放，超限时丢最旧并计数。 */
    private void flushReplayLocked() {
        if (replayBuffer.isEmpty()) return;
        while (!replayBuffer.isEmpty()) {
            if (!append(replayBuffer.peekFirst())) return;
            replayBuffer.pollFirst();
        }
        // 补记全部成功：持久化已恢复，解除 degraded。
        degraded = false;
    }

    public synchronized List<ApprovalAuditEvent> events() {
        return List.copyOf(events);
    }

    /** Returns only events attributable to one authenticated operator. */
    public synchronized List<ApprovalAuditEvent> eventsFor(String actor) {
        String owner = actor == null ? "" : actor.trim();
        if (owner.isEmpty()) return List.of();
        return events.stream().filter(event -> owner.equals(event.actor())
                || owner.equals(event.sessionKey())
                || event.sessionKey().startsWith(owner + ":"))
                .toList();
    }

    public synchronized Map<String, Long> metrics() {
        return metricsForEvents(List.copyOf(events), counters);
    }

    /** Same aggregate limited to one authenticated actor; avoids leaking global volume. */
    public synchronized Map<String, Long> metricsFor(String actor) {
        List<ApprovalAuditEvent> visible = eventsFor(actor);
        Map<String, Long> ownCounters = new LinkedHashMap<>();
        for (ApprovalAuditEvent event : visible) {
            ownCounters.merge(event.eventType(), 1L, Long::sum);
        }
        return metricsForEvents(visible, ownCounters);
    }

    private Map<String, Long> metricsForEvents(List<ApprovalAuditEvent> visible,
                                               Map<String, Long> sourceCounters) {
        Map<String, Long> result = new LinkedHashMap<>(sourceCounters);
        long prompts = sourceCounters.getOrDefault("requested", 0L) + sourceCounters.getOrDefault("merged", 0L);
        long decisions = sourceCounters.getOrDefault("approved", 0L) + sourceCounters.getOrDefault("denied", 0L)
                + sourceCounters.getOrDefault("expired", 0L) + sourceCounters.getOrDefault("cancelled", 0L);
        long reuse = sourceCounters.getOrDefault("grant_reused", 0L);
        result.put("manualPromptCount", prompts);
        result.put("approvalClickCount", decisions);
        result.put("grantReuseRate", rate(reuse, reuse + sourceCounters.getOrDefault("approved", 0L)));
        result.put("duplicatePromptRate", rate(sourceCounters.getOrDefault("merged", 0L),
                sourceCounters.getOrDefault("requested", 0L)));
        result.put("approvalWaitMs", visible.stream().mapToLong(ApprovalAuditEvent::waitMs).sum());
        result.put("postApprovalFailures", sourceCounters.getOrDefault("post_approval_failure", 0L));
        result.put("falsePositiveBlocks", sourceCounters.getOrDefault("false_positive_block", 0L));
        if (sourceCounters == counters) {
            result.put("persistenceFailureCount", persistenceFailureCount);
            result.put("degraded", degraded ? 1L : 0L);
            result.put("replayBuffered", (long) replayBuffer.size());
            result.put("replayDropped", replayDroppedCount);
        }
        return Map.copyOf(result);
    }

    public synchronized boolean isDegraded() { return degraded; }
    public synchronized boolean isPersistenceConfigured() { return persistencePath != null; }
    public synchronized long persistenceFailureCount() { return persistenceFailureCount; }
    public synchronized Map<String, Object> health() {
        return Map.of(
                "status", degraded ? "DEGRADED" : "HEALTHY",
                "degraded", degraded,
                "persistenceFailureCount", persistenceFailureCount,
                "eventCount", events.size(),
                "retentionDays", retentionDays,
                "archivedCount", archivedCount,
                "archiveFailureCount", archiveFailureCount);
    }

    /** Stable alert projection for an operator dashboard or external notifier. */
    public synchronized List<String> alerts() {
        return degraded ? List.of("APPROVAL_AUDIT_STORAGE_DEGRADED") : List.of();
    }
    public synchronized void setRetentionDays(int days) {
        retentionDays = Math.max(7, Math.min(180, days));
        pruneExpired();
    }

    private long count(String name) { return counters.getOrDefault(name, 0L); }
    private static long rate(long numerator, long denominator) {
        if (denominator <= 0) return 0L;
        return Math.round((numerator * 100.0) / denominator);
    }

    private void pruneExpired() {
        pruneLocked();
        rebuildCounters();
    }

    /** Removes only unprotected history, even when protected entries are oldest. */
    private boolean pruneLocked() {
        long cutoff = System.currentTimeMillis() - retentionDays * 86_400_000L;
        boolean archived = false;
        Iterator<ApprovalAuditEvent> iterator = events.iterator();
        while (iterator.hasNext()) {
            ApprovalAuditEvent event = iterator.next();
            if (event.timestamp() < cutoff && !isProtected(event)) {
                iterator.remove();
                archiveLocked(event);
                archived = true;
            }
        }
        // N-05：数量超限时受保护事件不被删除，而是移入有界归档（可追溯），
        // 保证内存上限不被"全部受保护"击穿；归档本身也有上限并留痕。
        while (events.size() > maxEvents) {
            ApprovalAuditEvent candidate = null;
            for (ApprovalAuditEvent event : events) {
                if (!isProtected(event)) { candidate = event; break; }
            }
            if (candidate == null) {
                // 全部受保护：归档最旧的受保护事件以维持内存上限。
                candidate = events.peekFirst();
            }
            if (candidate == null) break;
            events.remove(candidate);
            archiveLocked(candidate);
            archived = true;
        }
        if (archived) {
            // 归档后压实主文件：否则被归档事件仍留在主文件里，
            // 重启时会再次读入并被重复归档。
            compactPersistenceLocked();
        }
        rebuildLifecycle();
        return archived;
    }

    /** N-05：把被清理/归档的事件追加到归档文件并留痕；归档失败只降级不丢内存。 */
    private void archiveLocked(ApprovalAuditEvent event) {
        archivedCount++;
        if (archivePath == null) return;
        try {
            Path parent = archivePath.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(archivePath, JSON.writeValueAsString(event) + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND);
        } catch (IOException error) {
            archiveFailureCount++;
            logger.warn("Approval audit archive append failed", Map.of(
                    "path", String.valueOf(archivePath),
                    "error", error.getClass().getSimpleName()));
        }
    }

    private boolean isProtected(ApprovalAuditEvent event) {
        LifecycleState state = lifecycle.get(correlationKey(event));
        return state == LifecycleState.PENDING || state == LifecycleState.HUMAN_REVIEW
                || state == LifecycleState.DISPUTED || state == LifecycleState.EXECUTING;
    }

    private void rebuildLifecycle() {
        lifecycle.clear();
        for (ApprovalAuditEvent event : events) {
            String key = correlationKey(event);
            if (key.isBlank()) continue;
            lifecycle.put(key, lifecycleState(event));
        }
    }

    private static LifecycleState lifecycleState(ApprovalAuditEvent event) {
        if ("dispute_marked".equals(event.eventType()) || "DISPUTED".equalsIgnoreCase(event.decision())) {
            return LifecycleState.DISPUTED;
        }
        if ("requested".equals(event.eventType()) || "merged".equals(event.eventType())
                || "audit_requires_human".equals(event.eventType())
                || "PENDING".equalsIgnoreCase(event.decision())
                || "REQUIRE_HUMAN".equalsIgnoreCase(event.decision())) {
            return "audit_requires_human".equals(event.eventType())
                    ? LifecycleState.HUMAN_REVIEW : LifecycleState.PENDING;
        }
        if ("execution_started".equals(event.eventType())
                || "EXECUTING".equalsIgnoreCase(event.decision())) return LifecycleState.EXECUTING;
        return LifecycleState.TERMINAL;
    }

    private static String correlationKey(ApprovalAuditEvent event) {
        if (event == null) return "";
        if (event.operationId() != null && !event.operationId().isBlank()) return "op:" + event.operationId();
        if (event.approvalId() != null && !event.approvalId().isBlank()) return "approval:" + event.approvalId();
        return "";
    }

    private void rebuildCounters() {
        counters.clear();
        METRIC_NAMES.forEach(name -> counters.put(name, 0L));
        for (ApprovalAuditEvent event : events) {
            counters.compute(event.eventType(), (key, value) -> value == null ? 1L : value + 1L);
        }
    }

    private void loadExisting() {
        events.clear();
        METRIC_NAMES.forEach(name -> counters.put(name, 0L));
        if (persistencePath == null || !Files.isRegularFile(persistencePath)) return;
        try {
            for (String line : Files.readAllLines(persistencePath, StandardCharsets.UTF_8)) {
                if (line == null || line.isBlank()) continue;
                ApprovalAuditEvent event = JSON.readValue(line, ApprovalAuditEvent.class);
                events.addLast(event);
                counters.compute(event.eventType(), (key, value) -> value == null ? 1L : value + 1L);
            }
            rebuildLifecycle();
            pruneLocked();
            rebuildCounters();
            degraded = false;
            // 载入成功后立即尝试补记此前写盘失败的事件（N-03）。
            flushReplayLocked();
        } catch (Exception error) {
            degraded = true;
            logger.error("Approval audit ledger load failed", Map.of(
                    "path", String.valueOf(persistencePath),
                    "error", error.getClass().getSimpleName()));
        }
    }

    private boolean append(ApprovalAuditEvent event) {
        if (persistencePath == null) return true;
        try {
            Path parent = persistencePath.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(persistencePath, JSON.writeValueAsString(event) + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND);
            return true;
        } catch (IOException error) {
            degraded = true;
            persistenceFailureCount++;
            logger.error("Approval audit ledger append failed", Map.of(
                    "path", String.valueOf(persistencePath),
                    "error", error.getClass().getSimpleName(),
                    "failureCount", String.valueOf(persistenceFailureCount)));
            return false;
        }
    }

    public record ApprovalAuditEvent(
            long timestamp,
            String eventType,
            String approvalId,
            String operationId,
            String toolId,
            String operationKind,
            String decision,
            String preset,
            String policyVersion,
            String actor,
            String sessionKey,
            String rootExecutionId,
            String matchedRule,
            String scope,
            boolean sandboxAvailable,
            List<String> capabilities,
            long waitMs,
            Integer exitCode,
            String resultSummary,
            long durationMs,
            String teamId) {
        public ApprovalAuditEvent(long timestamp, String eventType, String approvalId,
                                  String operationId, String toolId, String operationKind,
                                  String decision, String preset, String policyVersion,
                                  String actor, String sessionKey, String rootExecutionId,
                                  String matchedRule, String scope, boolean sandboxAvailable,
                                  List<String> capabilities) {
            this(timestamp, eventType, approvalId, operationId, toolId, operationKind,
                    decision, preset, policyVersion, actor, sessionKey, rootExecutionId,
                    matchedRule, scope, sandboxAvailable, capabilities, 0L, null, "", 0L, "");
        }

        public ApprovalAuditEvent(long timestamp, String eventType, String approvalId,
                                  String operationId, String toolId, String operationKind,
                                  String decision, String preset, String policyVersion,
                                  String actor, String sessionKey, String rootExecutionId,
                                  String matchedRule, String scope, boolean sandboxAvailable,
                                  List<String> capabilities, long waitMs) {
            this(timestamp, eventType, approvalId, operationId, toolId, operationKind,
                    decision, preset, policyVersion, actor, sessionKey, rootExecutionId,
                    matchedRule, scope, sandboxAvailable, capabilities, waitMs, null, "", 0L, "");
        }

        public ApprovalAuditEvent {
            eventType = safe(eventType);
            approvalId = safe(approvalId);
            operationId = safe(operationId);
            toolId = safe(toolId);
            operationKind = safe(operationKind);
            decision = safe(decision);
            preset = safe(preset);
            policyVersion = safe(policyVersion);
            actor = safe(actor);
            sessionKey = safe(sessionKey);
            rootExecutionId = safe(rootExecutionId);
            matchedRule = safe(matchedRule);
            scope = safe(scope);
            capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
            waitMs = Math.max(0L, waitMs);
            resultSummary = safe(resultSummary);
            durationMs = Math.max(0L, durationMs);
            teamId = safe(teamId);
        }

        private static String safe(String value) {
            if (value == null) return "";
            String normalized = value.replaceAll("[\\r\\n]", " ").trim();
            return normalized.length() > 512 ? normalized.substring(0, 512) : normalized;
        }
    }
}
