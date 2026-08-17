package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 团队任务看板
 * <p>追踪团队长任务的执行状态，持久化到 {@code <teamsDir>/<teamId>-tasks.json}。
 */
public class TaskBoard {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public enum Status { PENDING, IN_PROGRESS, DONE, CANCELLED, BLOCKED }

    public static class Task {
        public String id;
        public String title;
        public Status status = Status.PENDING;
        public String assignedTo;     // agent ID
        public String assignedName;   // agent 名称
        public String waitingFor;     // 当前阻塞在哪个 agent
        public String waitingName;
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

    public List<Task> tasks = new ArrayList<>();

    // -------------------------------------------------------------------------
    // 工厂方法
    // -------------------------------------------------------------------------

    static TaskBoard load(File file) {
        if (!file.exists()) return new TaskBoard();
        try { return MAPPER.readValue(file, TaskBoard.class); }
        catch (IOException e) { return new TaskBoard(); }
    }

    void save(File file) throws IOException {
        file.getParentFile().mkdirs();
        MAPPER.writeValue(file, this);
    }

    // -------------------------------------------------------------------------
    // 便捷方法
    // -------------------------------------------------------------------------

    public Task addTask(String title, String assignedTo, String assignedName, String createdBy) {
        Task t = new Task(title, assignedTo, assignedName, createdBy);
        tasks.add(t);
        return t;
    }

    /** 将任务标记为进行中 */
    public boolean markInProgress(String taskId) {
        for (Task t : tasks) {
            if (t.id.equals(taskId) && t.status == Status.PENDING) {
                t.status = Status.IN_PROGRESS;
                t.lastActivityAt = System.currentTimeMillis();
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
                return true;
            }
        }
        return false;
    }

    /** 将任务标记为已完成 */
    public boolean markDone(String taskId) {
        for (Task t : tasks) {
            if (t.id.equals(taskId) && t.status != Status.DONE) {
                t.status = Status.DONE;
                t.lastActivityAt = System.currentTimeMillis();
                return true;
            }
        }
        return false;
    }

    /** 更新阻塞点 */
    public void updateWaiting(String taskId, String agentId, String agentName) {
        for (Task t : tasks) {
            if (t.id.equals(taskId)) {
                t.waitingFor = agentId;
                t.waitingName = agentName;
                t.lastActivityAt = System.currentTimeMillis();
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
                .filter(t -> t.status == Status.PENDING || t.status == Status.IN_PROGRESS)
                .collect(Collectors.toList());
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
