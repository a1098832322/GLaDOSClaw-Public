package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.security.AuditLog;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AI-facing query and cancellation controls for owned subagent tasks.
 *
 * <p>The model supplies task selectors only. Actor is injected by the execution
 * service and is never accepted as a tool argument. Visibility is determined by
 * ownership; session and execution-tree membership are not used for filtering.</p>
 */
@RequiredArgsConstructor
public final class SubagentControlTool implements Tool, ExecutionContextAware, SessionAware {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_TASK_IDS = 100;
    private static final String NOT_FOUND = "not_found_or_forbidden";

    private final SubagentManager manager;
    private final ThreadLocal<AgentExecutionContext> executionContext = new ThreadLocal<>();
    private final ThreadLocal<String> sessionKey = new ThreadLocal<>();

    @Override
    public String name() {
        return "subagent_control";
    }

    @Override
    public String description() {
        return "查询和停止当前用户所属的子代理任务，与后台任务面板可见范围一致。action=list 列出安全摘要，"
                + "action=status 查询单个任务，action=cancel 取消一个或多个任务或一个执行树，"
                + "action=resume 以新尝试恢复一个已失败/已取消/已超时/重启待核实的任务。"
                + "取消是幂等的；受理运行中任务后会返回 cancelling，必须再次查询确认最终状态。"
                + "恢复不会续跑旧执行线程，而是新建一次尝试；重启待核实（RECOVERY_REQUIRED）必须先确认已核查外部副作用。"
                + "任务提示词、结果和凭证不会通过此工具返回。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        Map<String, Object> properties = new LinkedHashMap<>();

        Map<String, Object> action = new LinkedHashMap<>();
        action.put("type", "string");
        action.put("enum", List.of("list", "status", "cancel", "resume"));
        action.put("description", "要执行的控制动作。");
        properties.put("action", action);

        Map<String, Object> taskId = new LinkedHashMap<>();
        taskId.put("type", "string");
        taskId.put("description", "status 或 cancel 使用的单个任务 ID。");
        properties.put("taskId", taskId);

        Map<String, Object> taskIds = new LinkedHashMap<>();
        taskIds.put("type", "array");
        taskIds.put("items", Map.of("type", "string"));
        taskIds.put("description", "cancel 使用的任务 ID 数组，最多100个，重复项会去重。");
        properties.put("taskIds", taskIds);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "string");
        root.put("description", "list 的过滤条件或 cancel 要取消的完整 rootExecutionId。");
        properties.put("rootExecutionId", root);

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("type", "string");
        state.put("description", "list 的状态过滤，例如 QUEUED、RUNNING、CANCELLING、SUCCEEDED。");
        properties.put("state", state);

        Map<String, Object> descendants = new LinkedHashMap<>();
        descendants.put("type", "boolean");
        descendants.put("description", "cancel taskIds 时是否递归包含后代任务；不会包含兄弟任务。");
        descendants.put("default", false);
        properties.put("includeDescendants", descendants);

        Map<String, Object> idempotencyKey = new LinkedHashMap<>();
        idempotencyKey.put("type", "string");
        idempotencyKey.put("description", "resume 的幂等键：同一任务用同一键重复调用只创建一次新尝试。");
        properties.put("idempotencyKey", idempotencyKey);

        Map<String, Object> recoveryConfirmed = new LinkedHashMap<>();
        recoveryConfirmed.put("type", "boolean");
        recoveryConfirmed.put("description",
                "resume 重启待核实（RECOVERY_REQUIRED）任务时必须为 true，表示已人工核查外部副作用。");
        recoveryConfirmed.put("default", false);
        properties.put("recoveryConfirmed", recoveryConfirmed);

        params.put("properties", properties);
        params.put("required", List.of("action"));
        return params;
    }

    @Override
    public void setExecutionContext(AgentExecutionContext context) {
        if (context == null) executionContext.remove();
        else executionContext.set(context);
    }

    @Override
    public void setSessionKey(String value) {
        if (value == null || value.isBlank()) sessionKey.remove();
        else sessionKey.set(value);
    }

    @Override
    public void clearSessionKey() {
        sessionKey.remove();
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        AgentExecutionContext context = executionContext.get();
        String currentSession = sessionKey.get();
        if (manager == null) return error("子代理管理器未配置");
        if (context == null || context.actorId() == null || context.actorId().isBlank()) {
            return error("子代理控制缺少认证身份");
        }
        if (currentSession == null || currentSession.isBlank()) {
            return error("子代理控制缺少认证会话");
        }

        String action = text(args, "action");
        if (!List.of("list", "status", "cancel", "resume").contains(action)) {
            return error("action 必须是 list、status、cancel 或 resume");
        }
        return switch (action) {
            case "list" -> list(args, context, currentSession);
            case "status" -> status(args, context, currentSession);
            case "cancel" -> cancel(args, context, currentSession);
            case "resume" -> resume(args, context, currentSession);
            default -> error("不支持的控制动作");
        };
    }

    /**
     * N-18：resume 恢复控制——对已失败/已取消/已超时/重启待核实的任务新建一次尝试。
     * 不续跑旧线程；重启待核实必须显式确认已核查外部副作用；幂等键防重复创建。
     */
    private String resume(Map<String, Object> args, AgentExecutionContext context, String currentSession) {
        String taskId = optionalText(args, "taskId");
        if (taskId == null) return error("resume 需要 taskId");
        if (taskId.length() > 256) return error("taskId 过长");
        String idempotencyKey = optionalText(args, "idempotencyKey");
        if (idempotencyKey == null) return error("resume 需要 idempotencyKey（同一任务同一键只创建一次尝试）");
        if (idempotencyKey.length() > 128) return error("idempotencyKey 过长");
        boolean recoveryConfirmed = Boolean.TRUE.equals(args.get("recoveryConfirmed"));

        // 复用与 status/cancel 相同的归属过滤：越权任务不进入恢复路径。
        SubagentManager.SubagentTask task = manager.findControlTask(
                taskId, context.actorId(), currentSession, context.rootExecutionId());
        if (task == null) {
            audit("resume", taskId, NOT_FOUND);
            return error("子代理任务不存在或无权访问");
        }
        if (!isTerminal(task)) {
            audit("resume", taskId, "REJECTED:" + task.getState());
            return error("任务尚未进入终态，不能恢复：" + task.getState());
        }
        try {
            String result = manager.retry(taskId, context.actorId(), idempotencyKey, recoveryConfirmed);
            audit("resume", taskId, "ALLOW");
            return result;
        } catch (IllegalArgumentException rejected) {
            audit("resume", taskId, "REJECTED");
            return error(rejected.getMessage() == null ? "恢复被拒绝" : rejected.getMessage());
        }
    }

    private String list(Map<String, Object> args, AgentExecutionContext context, String currentSession) {
        String root = optionalText(args, "rootExecutionId");
        String state = optionalText(args, "state");
        List<SubagentManager.SubagentTask> tasks = manager.listControlTasks(
                context.actorId(), currentSession, context.rootExecutionId(), root, state);
        ObjectNode result = JSON.createObjectNode();
        result.put("action", "list");
        result.put("scope", "authenticated_owner");
        ArrayNode items = result.putArray("tasks");
        for (SubagentManager.SubagentTask task : tasks) items.add(manager.taskNode(task, false));
        result.put("count", tasks.size());
        audit("list", root == null ? "session" : root, "ALLOW");
        return write(result);
    }

    private String status(Map<String, Object> args, AgentExecutionContext context, String currentSession) {
        String taskId = optionalText(args, "taskId");
        if (taskId == null) return error("status 需要 taskId");
        SubagentManager.SubagentTask task = manager.findControlTask(
                taskId, context.actorId(), currentSession, context.rootExecutionId());
        if (task == null) {
            audit("status", taskId, NOT_FOUND);
            return error("子代理任务不存在或无权访问");
        }
        ObjectNode result = manager.taskNode(task, false);
        result.put("action", "status");
        result.put("cancelRequested", isCancelRequested(task));
        result.put("terminal", isTerminal(task));
        audit("status", taskId, "ALLOW");
        return write(result);
    }

    private String cancel(Map<String, Object> args, AgentExecutionContext context, String currentSession) {
        String root = optionalText(args, "rootExecutionId");
        String ancestorTaskId = manager.taskIdForExecution(context.executionId());
        String authority = ancestorTaskId == null ? "user" : "ancestor";
        boolean hasRoot = root != null;
        boolean hasTaskIds = args != null && args.containsKey("taskIds");
        if (hasRoot && hasTaskIds) return error("cancel 只能指定 taskIds 或 rootExecutionId 其中一个");
        if (!hasRoot && !hasTaskIds) return error("cancel 需要 taskIds 或 rootExecutionId");
        if ("ancestor".equals(authority) && hasRoot) {
            audit("cancel", root, "REJECTED_ANCESTOR_ROOT");
            return error("子代理只能取消自身后代任务，不能按 rootExecutionId 取消整棵执行树");
        }

        boolean includeDescendants = Boolean.TRUE.equals(args.get("includeDescendants"));
        Set<String> requestedIds = new LinkedHashSet<>();
        Map<String, SubagentManager.SubagentTask> targets = new LinkedHashMap<>();
        ArrayNode results = JSON.createArrayNode();

        if (hasRoot) {
            List<SubagentManager.SubagentTask> rootTasks = manager.listControlTasks(
                    context.actorId(), currentSession, context.rootExecutionId(), root, null);
            if (rootTasks.isEmpty()) {
                audit("cancel", root, NOT_FOUND);
                return write(rootResult(root, results, 0, authority));
            }
            for (SubagentManager.SubagentTask task : rootTasks) {
                requestedIds.add(task.getId());
                targets.put(task.getId(), task);
            }
            List<SubagentManager.SubagentTask> cancelled = manager.cancelControlRoot(
                    root, context.actorId(), currentSession, context.rootExecutionId());
            Set<String> accepted = cancelled.stream().map(SubagentManager.SubagentTask::getId)
                    .collect(java.util.stream.Collectors.toSet());
            for (SubagentManager.SubagentTask task : targets.values()) {
                appendCancelResult(results, task, accepted.contains(task.getId()));
            }
            audit("cancel", root, "ALLOW:" + results.size());
            return write(rootResult(root, results, requestedIds.size(), authority));
        }

        List<String> rawIds = taskIdList(args.get("taskIds"));
        if (rawIds == null) return error("taskIds 必须是字符串数组");
        if (rawIds.isEmpty()) return error("taskIds 不能为空");
        if (rawIds.size() > MAX_TASK_IDS) return error("taskIds 一次最多包含100个任务");
        requestedIds.addAll(rawIds);
        for (String taskId : requestedIds) {
            if (taskId.length() > 256) return error("taskId 过长");
            SubagentManager.SubagentTask task = manager.findControlTask(
                    taskId, context.actorId(), currentSession, context.rootExecutionId());
            if (task == null || (ancestorTaskId != null && !manager.isDescendantTask(taskId, ancestorTaskId))) {
                appendMissing(results, taskId);
                audit("cancel", taskId, NOT_FOUND);
                continue;
            }
            targets.put(taskId, task);
            if (includeDescendants) {
                for (SubagentManager.SubagentTask descendant : manager.controlDescendants(
                        taskId, context.actorId(), currentSession, context.rootExecutionId())) {
                    targets.putIfAbsent(descendant.getId(), descendant);
                }
            }
        }
        for (SubagentManager.SubagentTask task : targets.values()) {
            boolean accepted = !isTerminal(task) && manager.cancel(task.getId());
            appendCancelResult(results, task, accepted);
            audit("cancel", task.getId(), accepted ? "ALLOW:" + task.getState() : "REJECTED");
        }
        return write(cancelResult(results, requestedIds.size(), includeDescendants, authority));
    }

    private ObjectNode rootResult(String root, ArrayNode results, int requested, String authority) {
        ObjectNode result = cancelResult(results, requested, true, authority);
        result.put("rootExecutionId", root);
        return result;
    }

    private ObjectNode cancelResult(ArrayNode results, int requested, boolean root, String authority) {
        ObjectNode result = JSON.createObjectNode();
        result.put("action", "cancel");
        result.put("targetType", root ? "root" : "tasks");
        result.put("authority", authority);
        result.put("requestedCount", requested);
        result.set("results", results);
        result.put("acceptedCount", countOutcome(results, "accepted"));
        result.put("alreadyTerminalCount", countOutcome(results, "already_terminal"));
        result.put("notFoundOrForbiddenCount", countOutcome(results, NOT_FOUND));
        result.put("failedCount", countOutcome(results, "failed"));
        return result;
    }

    private void appendCancelResult(ArrayNode results, SubagentManager.SubagentTask task,
                                    boolean accepted) {
        ObjectNode item = manager.taskNode(task, false);
        item.put("outcome", accepted ? "accepted" : isTerminal(task) ? "already_terminal" : "failed");
        item.put("cancelRequested", isCancelRequested(task) || accepted);
        item.put("terminal", isTerminal(task));
        results.add(item);
    }

    private void appendMissing(ArrayNode results, String taskId) {
        ObjectNode item = JSON.createObjectNode();
        item.put("taskId", taskId);
        item.put("outcome", NOT_FOUND);
        item.put("cancelRequested", false);
        item.put("terminal", false);
        results.add(item);
    }

    private static int countOutcome(ArrayNode results, String outcome) {
        int count = 0;
        for (var item : results) if (outcome.equals(item.path("outcome").asText())) count++;
        return count;
    }

    private static List<String> taskIdList(Object value) {
        if (!(value instanceof java.util.Collection<?> list)) return null;
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String text) || text.isBlank()) return null;
            result.add(text);
        }
        return result;
    }

    private static String text(Map<String, Object> args, String name) {
        if (args == null) return "";
        Object value = args.get(name);
        return value instanceof String string ? string.trim() : "";
    }

    private static String optionalText(Map<String, Object> args, String name) {
        String value = text(args, name);
        return value.isBlank() ? null : value;
    }

    private static boolean isTerminal(SubagentManager.SubagentTask task) {
        return task == null || switch (task.getState()) {
            case "SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT", "REJECTED", "RECOVERY_REQUIRED" -> true;
            default -> false;
        };
    }

    private static boolean isCancelRequested(SubagentManager.SubagentTask task) {
        return task != null && ("CANCELLING".equals(task.getState()) || "CANCELLED".equals(task.getState())
                || "TIMING_OUT".equals(task.getState()));
    }

    private void audit(String action, String target, String result) {
        AgentExecutionContext context = executionContext.get();
        AuditLog.event("subagent.control." + action,
                context == null ? "" : context.actorId(), target, result);
    }

    private static String error(String message) {
        return "Error: " + message;
    }

    private static String write(ObjectNode node) {
        try {
            return JSON.writeValueAsString(node);
        } catch (Exception e) {
            return error("无法生成子代理控制结果");
        }
    }
}
