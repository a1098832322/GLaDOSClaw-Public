package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 团队任务看板
 * <p>追踪团队长任务的执行状态，持久化到 {@code <teamsDir>/<teamId>-tasks.json}。
 */
public class TaskBoard {

    private static final int MAX_AUDIT_EVENTS = 200;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public enum Status { PENDING, READY, IN_PROGRESS, VERIFYING, DONE, CANCELLED, BLOCKED, FAILED }

    public static class Task {
        public String id;
        public String title;
        public Status status = Status.PENDING;
        public String assignedTo;     // agent ID
        public String assignedName;   // agent 名称
        public String waitingFor;     // 当前阻塞在哪个 agent
        public String waitingName;
        public String blockedReason;
        public String parentTaskId;
        public String collaborationId;
        public String collaborationRole;
        public List<String> subtaskIds = new ArrayList<>();
        public long planVersion;
        public List<String> dependsOn = new ArrayList<>();
        public List<String> expectedArtifacts = new ArrayList<>();
        public List<String> acceptanceCriteria = new ArrayList<>();
        public Map<String, String> evidence = new HashMap<>();
        public String createdBy;
        public long createdAt;
        public long lastActivityAt;

        public Task() {}
        public Task(String title, String assignedTo, String assignedName, String createdBy) {
            this.id = UUID.randomUUID().toString().substring(0, 8);
            this.title = title;
            this.assignedTo = assignedTo;
            this.assignedName = assignedName;
            this.waitingFor = assignedTo;
            this.waitingName = assignedName;
            this.createdBy = createdBy;
            this.createdAt = System.currentTimeMillis();
            this.lastActivityAt = this.createdAt;
        }
    }

    /**
     * A task event persisted with the board before it is offered to the agent
     * queue. Keeping it in the same file makes a crash recoverable without a
     * cross-file transaction.
     */
    public static class OutboxEvent {
        public String id;
        public String taskId;
        public String senderId;
        public String targetAgentId;
        public String content;
        public int hopCount;
        public Map<String, String> metadata = new HashMap<>();
        public String state = "PENDING";
        public int attempts;
        public long createdAt;
        public long deliveredAt;
        public long lastAttemptAt;

        public OutboxEvent() {}

        public OutboxEvent(String taskId, String senderId, String targetAgentId, String content,
                           int hopCount, Map<String, String> metadata) {
            this.id = UUID.randomUUID().toString().substring(0, 12);
            this.taskId = taskId;
            this.senderId = senderId;
            this.targetAgentId = targetAgentId;
            this.content = content;
            this.hopCount = hopCount;
            if (metadata != null) this.metadata.putAll(metadata);
            this.createdAt = System.currentTimeMillis();
        }

        public boolean isPending() { return "PENDING".equals(state); }
    }

    /** A compact, persisted lifecycle trail for operator diagnosis. */
    public static class AuditEvent {
        public long timestamp;
        public String taskId;
        public String type;
        public String detail;

        public AuditEvent() {}

        AuditEvent(String taskId, String type, String detail) {
            this.timestamp = System.currentTimeMillis();
            this.taskId = taskId;
            this.type = type;
            this.detail = detail;
        }
    }

    public List<Task> tasks = new ArrayList<>();
    public List<OutboxEvent> outboxEvents = new ArrayList<>();
    public List<AuditEvent> auditEvents = new ArrayList<>();

    /** Returns a detached snapshot suitable for reads outside the board lock. */
    public TaskBoard copy() {
        TaskBoard copy = new TaskBoard();
        for (Task source : tasks) {
            Task target = new Task();
            target.id = source.id;
            target.title = source.title;
            target.status = source.status;
            target.assignedTo = source.assignedTo;
            target.assignedName = source.assignedName;
            target.waitingFor = source.waitingFor;
            target.waitingName = source.waitingName;
            target.blockedReason = source.blockedReason;
            target.parentTaskId = source.parentTaskId;
            target.collaborationId = source.collaborationId;
            target.collaborationRole = source.collaborationRole;
            target.subtaskIds = new ArrayList<>(source.subtaskIds == null ? List.of() : source.subtaskIds);
            target.planVersion = source.planVersion;
            target.dependsOn = new ArrayList<>(source.dependsOn == null ? List.of() : source.dependsOn);
            target.expectedArtifacts = new ArrayList<>(source.expectedArtifacts == null ? List.of() : source.expectedArtifacts);
            target.acceptanceCriteria = new ArrayList<>(source.acceptanceCriteria == null ? List.of() : source.acceptanceCriteria);
            target.evidence = new HashMap<>(source.evidence == null ? Map.of() : source.evidence);
            target.createdBy = source.createdBy;
            target.createdAt = source.createdAt;
            target.lastActivityAt = source.lastActivityAt;
            copy.tasks.add(target);
        }
        for (OutboxEvent source : outboxEvents == null ? List.<OutboxEvent>of() : outboxEvents) {
            OutboxEvent target = new OutboxEvent();
            target.id = source.id;
            target.taskId = source.taskId;
            target.senderId = source.senderId;
            target.targetAgentId = source.targetAgentId;
            target.content = source.content;
            target.hopCount = source.hopCount;
            target.metadata = new HashMap<>(source.metadata == null ? Map.of() : source.metadata);
            target.state = source.state;
            target.attempts = source.attempts;
            target.createdAt = source.createdAt;
            target.deliveredAt = source.deliveredAt;
            target.lastAttemptAt = source.lastAttemptAt;
            copy.outboxEvents.add(target);
        }
        for (AuditEvent source : auditEvents == null ? List.<AuditEvent>of() : auditEvents) {
            AuditEvent target = new AuditEvent();
            target.timestamp = source.timestamp;
            target.taskId = source.taskId;
            target.type = source.type;
            target.detail = source.detail;
            copy.auditEvents.add(target);
        }
        return copy;
    }

    // -------------------------------------------------------------------------
    // 工厂方法
    // -------------------------------------------------------------------------

    static TaskBoard load(File file) {
        if (!file.exists()) return new TaskBoard();
        TaskBoard board = AtomicJsonStore.readJsonOrNull(file.toPath(), MAPPER, TaskBoard.class);
        return board != null ? board : new TaskBoard();
    }

    void save(File file) throws IOException {
        AtomicJsonStore.write(file.toPath(), MAPPER.writeValueAsString(this));
    }

    // -------------------------------------------------------------------------
    // 便捷方法
    // -------------------------------------------------------------------------

    public Task addTask(String title, String assignedTo, String assignedName, String createdBy) {
        Task t = new Task(title, assignedTo, assignedName, createdBy);
        tasks.add(t);
        addAudit(t.id, "TASK_CREATED", "assigned to " + (assignedName == null ? assignedTo : assignedName));
        return t;
    }

    public OutboxEvent addOutboxEvent(String taskId, String senderId, String targetAgentId, String content,
                                      int hopCount, Map<String, String> metadata) {
        OutboxEvent event = new OutboxEvent(taskId, senderId, targetAgentId, content, hopCount, metadata);
        outboxEvents.add(event);
        addAudit(taskId, "OUTBOX_CREATED", String.valueOf(metadata == null ? "" : metadata.get("eventType")));
        return event;
    }

    public void addAudit(String taskId, String type, String detail) {
        if (auditEvents == null) auditEvents = new ArrayList<>();
        auditEvents.add(new AuditEvent(taskId, type, detail));
        while (auditEvents.size() > MAX_AUDIT_EVENTS) auditEvents.remove(0);
    }

    /** 将任务标记为进行中 */
    public boolean markInProgress(String taskId) {
        for (Task t : tasks) {
            if (t.id.equals(taskId) && (t.status == Status.PENDING || t.status == Status.READY || t.status == Status.BLOCKED)) {
                t.status = Status.IN_PROGRESS;
                t.lastActivityAt = System.currentTimeMillis();
                addAudit(taskId, "TASK_STARTED", "task marked in progress");
                return true;
            }
        }
        return false;
    }

    /** 将任务标记为已取消 */
    public boolean markCancelled(String taskId) {
        for (Task t : tasks) {
            if (t.id.equals(taskId) && t.status != Status.DONE && t.status != Status.CANCELLED) {
                t.status = Status.CANCELLED;
                t.lastActivityAt = System.currentTimeMillis();
                addAudit(taskId, "TASK_CANCELLED", "task cancelled");
                return true;
            }
        }
        return false;
    }

    /** 将任务标记为已完成 */
    public boolean markDone(String taskId) {
        for (Task t : tasks) {
            if (t.id.equals(taskId) && t.status != Status.DONE
                    && !hasUnsuccessfulDescendant(t)
                    && (t.planVersion == 0 || hasVerificationEvidence(t))) {
                t.status = Status.DONE;
                t.lastActivityAt = System.currentTimeMillis();
                addAudit(taskId, "TASK_DONE", "task marked done");
                return true;
            }
        }
        return false;
    }

    /**
     * Recomputes aggregate collaboration cards from their children. The parent
     * is never marked DONE until every child is terminal-success. A failed,
     * cancelled or blocked child leaves an actionable parent state instead of
     * allowing the summary card to report a false success.
     */
    public int refreshCollaborationAggregates() {
        int changed = 0;
        for (Task aggregate : tasks) {
            if (!"aggregate".equals(aggregate.collaborationRole)
                    || aggregate.subtaskIds == null || aggregate.subtaskIds.isEmpty()) continue;
            List<Task> children = aggregate.subtaskIds.stream()
                    .map(this::findTask)
                    .filter(java.util.Objects::nonNull).toList();
            if (children.size() != aggregate.subtaskIds.size()) continue;
            Status next = aggregateStatus(children);
            if (aggregate.status != next) {
                aggregate.status = next;
                aggregate.lastActivityAt = System.currentTimeMillis();
                changed++;
            }
            if (next == Status.BLOCKED || next == Status.FAILED) {
                String reason = children.stream()
                        .filter(child -> child.status == Status.BLOCKED || child.status == Status.FAILED
                                || child.status == Status.CANCELLED)
                        .map(child -> child.id + ":" + child.status)
                        .collect(Collectors.joining(","));
                aggregate.blockedReason = "CHILD_NOT_SUCCESSFUL:" + reason;
            } else if (next == Status.DONE) {
                aggregate.blockedReason = null;
                if (aggregate.evidence == null) aggregate.evidence = new HashMap<>();
                aggregate.evidence.put("aggregateStatus", "all children verified");
                aggregate.evidence.put("childCount", String.valueOf(children.size()));
            }
            addAudit(aggregate.id, "AGGREGATE_RECOMPUTED", next.name());
        }
        return changed;
    }

    private Status aggregateStatus(List<Task> children) {
        if (children.stream().anyMatch(child -> child.status == Status.FAILED)) return Status.FAILED;
        if (children.stream().anyMatch(child -> child.status == Status.CANCELLED
                || child.status == Status.BLOCKED)) return Status.BLOCKED;
        if (children.stream().allMatch(child -> child.status == Status.DONE)) return Status.DONE;
        if (children.stream().anyMatch(child -> child.status == Status.VERIFYING)) return Status.VERIFYING;
        if (children.stream().anyMatch(child -> child.status == Status.IN_PROGRESS)) return Status.IN_PROGRESS;
        return Status.PENDING;
    }

    private boolean hasUnsuccessfulDescendant(Task parent) {
        return parent.subtaskIds != null && parent.subtaskIds.stream()
                .map(this::findTask).filter(java.util.Objects::nonNull)
                .anyMatch(child -> child.status != Status.DONE);
    }

    private Task findTask(String taskId) {
        return tasks.stream().filter(task -> task != null && java.util.Objects.equals(task.id, taskId))
                .findFirst().orElse(null);
    }

    /** Records deterministic verification evidence and only then closes an engineering task. */
    public boolean recordVerification(String taskId, Map<String, String> evidence) {
        if (evidence == null || evidence.isEmpty()) return false;
        String[] required = {"verificationCommand", "verificationExitCode", "verificationEnvironment",
                "verificationCommit", "verificationSummary"};
        for (String key : required) {
            if (evidence.get(key) == null || evidence.get(key).isBlank()) return false;
        }
        if (!"0".equals(evidence.get("verificationExitCode"))
                && !"passed".equalsIgnoreCase(evidence.get("verificationStatus"))) return false;
        for (Task t : tasks) {
            if (t.id.equals(taskId) && (t.status == Status.IN_PROGRESS || t.status == Status.VERIFYING)) {
                if (t.evidence == null) t.evidence = new HashMap<>();
                t.evidence.putAll(evidence);
                t.evidence.put("verificationStatus", "passed");
                t.lastActivityAt = System.currentTimeMillis();
                t.status = Status.DONE;
                addAudit(taskId, "TASK_VERIFIED", evidence.get("verificationCommand"));
                return true;
            }
        }
        return false;
    }

    public boolean hasVerificationEvidence(Task task) {
        if (task == null || task.evidence == null) return false;
        return "passed".equalsIgnoreCase(task.evidence.get("verificationStatus"))
                && task.evidence.get("verificationCommand") != null
                && task.evidence.get("verificationExitCode") != null
                && task.evidence.get("verificationEnvironment") != null
                && task.evidence.get("verificationCommit") != null
                && task.evidence.get("verificationSummary") != null;
    }

    /** 更新阻塞点 */
    public void updateWaiting(String taskId, String agentId, String agentName) {
        for (Task t : tasks) {
            if (t.id.equals(taskId)) {
                t.waitingFor = agentId;
                t.waitingName = agentName;
                t.lastActivityAt = System.currentTimeMillis();
                addAudit(taskId, "TASK_WAITING", "waiting for " + (agentName == null ? agentId : agentName));
                return;
            }
        }
    }

    /** 获取所有未完成的任务 */
    public List<Task> getActiveTasks() {
        return tasks.stream()
                .filter(t -> t.status != Status.DONE)
                .collect(Collectors.toList());
    }

    /** 获取所有进行中的任务（非完成） */
    public List<Task> getPendingAndActive() {
        return tasks.stream()
                .filter(t -> t.status == Status.PENDING || t.status == Status.READY
                        || t.status == Status.IN_PROGRESS || t.status == Status.VERIFYING)
                .collect(Collectors.toList());
    }

    /** Returns the first pending task whose dependencies are all terminal-success. */
    public Task nextReadyTask() {
        for (Task task : tasks) {
            if (task != null && task.status == Status.PENDING && dependenciesSatisfied(task)) return task;
        }
        return null;
    }

    public boolean dependenciesSatisfied(Task task) {
        if (task == null || task.dependsOn == null) return true;
        for (String dependency : task.dependsOn) {
            Task prerequisite = tasks.stream().filter(item -> item != null && dependency != null
                    && dependency.equals(item.id)).findFirst().orElse(null);
            if (prerequisite == null || prerequisite.status != Status.DONE) return false;
        }
        return true;
    }

    /** 构建超时未活动的卡住任务列表（排除已完成和已取消） */
    public List<Task> getStalledTasks(long stallMs) {
        long now = System.currentTimeMillis();
        return tasks.stream()
                .filter(t -> t.status != Status.DONE && t.status != Status.CANCELLED)
                .filter(t -> (now - t.lastActivityAt) > stallMs)
                .collect(Collectors.toList());
    }

    /** 构建 prompt 注入文本 */
    public String buildPromptSection(boolean showRelativeTime) {
        List<Task> active = getPendingAndActive();
        if (active.isEmpty()) return "";

        StringBuilder sb = new StringBuilder();
        sb.append("## ⚠️ 未完成的团队任务\n\n");
        sb.append("团队当前有以下任务尚未完成，请关注进度：\n\n");
        for (Task t : active) {
            String icon = t.status == Status.IN_PROGRESS ? "🔄" : "⏳";
            sb.append("- ").append(icon).append(" **").append(t.title).append("**");
            sb.append("（任务ID: `").append(t.id).append("`）");
            sb.append("  → 当前在 ").append(t.waitingName);
            if (showRelativeTime && t.status == Status.IN_PROGRESS) {
                long min = (System.currentTimeMillis() - t.lastActivityAt) / 60000;
                sb.append("（").append(min).append(" 分钟前活动）");
            }
            sb.append("\n");
        }
        sb.append("\n");
        return sb.toString();
    }
}
