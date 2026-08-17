package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.multiagent.MultiAgentService;
import com.zl.ai.gladosclaw.multiagent.TaskBoard;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 任务看板工具 — 允许 Agent 直接操作团队任务（标记完成、取消、查看）。
 */
public class TaskBoardTool implements Tool {

    private final MultiAgentService multiAgentService;

    public TaskBoardTool(MultiAgentService multiAgentService) {
        this.multiAgentService = multiAgentService;
    }

    @Override public String name() { return "task_board"; }

    @Override
    public String description() {
        return "操作团队任务看板。actions: list(查看所有任务), done(标记完成), cancel(取消), start(启动)";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        Map<String, Object> props = new LinkedHashMap<>();

        Map<String, Object> actionParam = new LinkedHashMap<>();
        actionParam.put("type", "string");
        actionParam.put("description", "操作类型: list, done, cancel, start");
        actionParam.put("enum", List.of("list", "done", "cancel", "start"));
        props.put("action", actionParam);

        Map<String, Object> teamIdParam = new LinkedHashMap<>();
        teamIdParam.put("type", "string");
        teamIdParam.put("description", "团队ID（如未提供则使用当前团队上下文）");
        props.put("team_id", teamIdParam);

        Map<String, Object> taskIdParam = new LinkedHashMap<>();
        taskIdParam.put("type", "string");
        taskIdParam.put("description", "任务ID（done/cancel/start 操作时需要）");
        props.put("task_id", taskIdParam);

        params.put("properties", props);
        params.put("required", List.of("action"));
        return params;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String action = (String) args.get("action");
        String teamId = (String) args.getOrDefault("team_id",
                multiAgentService.getThreadTeamId());
        if (teamId == null || teamId.isBlank()) {
            return "错误：无法确定团队ID。请在群聊中操作或明确指定 team_id。";
        }

        TaskBoard tb = multiAgentService.loadTaskBoard(teamId);
        String taskId = (String) args.get("task_id");

        return switch (action) {
            case "list" -> formatTaskList(tb);
            case "done" -> {
                if (taskId == null) yield "错误：标记完成需要 task_id";
                boolean ok = tb.markDone(taskId);
                if (ok) {
                    multiAgentService.saveTaskBoard(teamId, tb);
                    multiAgentService.recordPerformanceEvent(teamId,
                            tb.tasks.stream().filter(t -> t.id.equals(taskId)).findFirst()
                                    .map(t -> t.assignedTo).orElse(null), "taskDone");
                }
                yield ok ? "✅ 任务已标记为完成" : "❌ 标记失败（任务未找到或已取消）";
            }
            case "cancel" -> {
                if (taskId == null) yield "错误：取消需要 task_id";
                boolean ok = tb.markCancelled(taskId);
                if (ok) multiAgentService.saveTaskBoard(teamId, tb);
                yield ok ? "❌ 任务已取消" : "❌ 取消失败（任务未找到或已完成）";
            }
            case "start" -> {
                if (taskId == null) yield "错误：启动需要 task_id";
                boolean ok = false;
                for (var t : tb.tasks) {
                    if (t.id.equals(taskId) && (t.status == TaskBoard.Status.PENDING
                            || t.status == TaskBoard.Status.BLOCKED)) {
                        t.status = TaskBoard.Status.IN_PROGRESS;
                        t.lastActivityAt = System.currentTimeMillis();
                        ok = true;
                        if (t.assignedTo != null) {
                            multiAgentService.sendMessageToAgent("system", t.assignedTo,
                                    "[自动触发] 任务已启动：" + t.title);
                        }
                        break;
                    }
                }
                if (ok) multiAgentService.saveTaskBoard(teamId, tb);
                yield ok ? "▶️ 任务已启动" : "❌ 只能启动等待中或已阻塞的任务";
            }
            default -> "未知操作: " + action;
        };
    }

    private String formatTaskList(TaskBoard tb) {
        var active = tb.tasks.stream()
                .filter(t -> t.status == TaskBoard.Status.IN_PROGRESS || t.status == TaskBoard.Status.PENDING
                        || t.status == TaskBoard.Status.BLOCKED)
                .collect(Collectors.toList());
        if (active.isEmpty()) return "当前无活跃任务。";

        StringBuilder sb = new StringBuilder("当前任务看板：\n\n");
        for (var t : active) {
            String icon = t.status == TaskBoard.Status.IN_PROGRESS ? "🔄" :
                         t.status == TaskBoard.Status.BLOCKED ? "🚫" : "⏳";
            sb.append("- ").append(icon).append(" [").append(t.id).append("] ")
              .append(t.title).append(" → ").append(t.assignedName).append("\n");
        }
        return sb.toString();
    }
}
