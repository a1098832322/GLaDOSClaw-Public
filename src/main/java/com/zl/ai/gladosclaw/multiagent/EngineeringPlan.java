package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Persisted engineering workflow contract for a team. */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class EngineeringPlan {
    public enum Stage { EXPLORE, PLAN, EXECUTE, VERIFY, DELIVER }
    public enum Status { DRAFT, APPROVED, RUNNING, VERIFYING, DELIVERED, BLOCKED, CANCELLED }

    public String planId;
    public long version = 1;
    public String goal;
    public String constraints = "";
    public String nonGoals = "";
    public Stage stage = Stage.EXPLORE;
    public Status status = Status.DRAFT;
    public String approvalPreset = "DEFAULT_APPROVAL";
    public long budgetTokens;
    public long createdAt = System.currentTimeMillis();
    public long updatedAt = createdAt;
    public List<PlanTask> tasks = new ArrayList<>();
    public List<String> deliverables = new ArrayList<>();
    public List<String> risks = new ArrayList<>();
    public Map<String, String> evidence = new LinkedHashMap<>();

    public static class PlanTask {
        public String taskId;
        public String title;
        public List<String> dependsOn = new ArrayList<>();
        public String assignee;
        public List<String> resources = new ArrayList<>();
        public List<String> expectedArtifacts = new ArrayList<>();
        public List<String> acceptanceCriteria = new ArrayList<>();
        public String risk = "";
        public long budgetTokens;
        public TaskBoard.Status status = TaskBoard.Status.PENDING;
        public Map<String, String> evidence = new LinkedHashMap<>();
    }

    public EngineeringPlan() {}

    public List<String> validate() {
        List<String> errors = new ArrayList<>();
        if (planId == null || planId.isBlank()) errors.add("planId 不能为空");
        if (goal == null || goal.isBlank()) errors.add("goal 不能为空");
        if (version < 1) errors.add("version 必须大于 0");
        Set<String> ids = new HashSet<>();
        for (PlanTask task : tasks == null ? List.<PlanTask>of() : tasks) {
            if (task == null || task.taskId == null || task.taskId.isBlank()) { errors.add("任务缺少 taskId"); continue; }
            if (!ids.add(task.taskId)) errors.add("任务 ID 重复: " + task.taskId);
            if (task.title == null || task.title.isBlank()) errors.add("任务缺少 title: " + task.taskId);
            if (task.assignee == null || task.assignee.isBlank()) errors.add("任务缺少负责人: " + task.taskId);
            if (task.acceptanceCriteria == null || task.acceptanceCriteria.isEmpty()) errors.add("任务缺少验收项: " + task.taskId);
        }
        for (PlanTask task : tasks == null ? List.<PlanTask>of() : tasks) {
            if (task == null || task.dependsOn == null) continue;
            for (String dependency : task.dependsOn) {
                if (!ids.contains(dependency)) errors.add("依赖不存在: " + task.taskId + " -> " + dependency);
            }
        }
        Set<String> visiting = new HashSet<>();
        Set<String> visited = new HashSet<>();
        for (PlanTask task : tasks == null ? List.<PlanTask>of() : tasks) {
            if (task != null && hasCycle(task.taskId, visiting, visited, new HashSet<>())) {
                errors.add("任务依赖存在循环");
                break;
            }
        }
        return errors;
    }

    private boolean hasCycle(String id, Set<String> visiting, Set<String> visited, Set<String> stack) {
        if (id == null || visited.contains(id)) return false;
        if (!stack.add(id)) return true;
        PlanTask current = null;
        for (PlanTask task : tasks == null ? List.<PlanTask>of() : tasks) if (id.equals(task.taskId)) current = task;
        if (current != null && current.dependsOn != null) {
            for (String dependency : current.dependsOn) if (hasCycle(dependency, visiting, visited, stack)) return true;
        }
        stack.remove(id);
        visited.add(id);
        return false;
    }

    public PlanTask task(String taskId) {
        if (tasks == null) tasks = new ArrayList<>();
        return tasks.stream().filter(t -> t != null && taskId != null && taskId.equals(t.taskId)).findFirst().orElse(null);
    }
}
