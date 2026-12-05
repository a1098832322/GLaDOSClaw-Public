package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SubagentControlToolTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void listUsesServerOwnedActorAndOwnerScope() throws Exception {
        SubagentManager manager = mock(SubagentManager.class);
        SubagentControlTool tool = tool(manager);
        SubagentManager.SubagentTask task = task("task-alice", "alice", "web:chat", "root-1", "QUEUED");
        when(manager.listControlTasks("alice", "web:chat", "root-1", null, null)).thenReturn(List.of(task));
        when(manager.taskNode(task, false)).thenReturn(node("task-alice", "QUEUED", "queued"));

        JsonNode result = JSON.readTree(tool.execute(Map.of("action", "list")));

        assertEquals(1, result.path("count").asInt());
        assertEquals("authenticated_owner", result.path("scope").asText());
        assertEquals("task-alice", result.path("tasks").get(0).path("taskId").asText());
        verify(manager).listControlTasks("alice", "web:chat", "root-1", null, null);
    }

    @Test
    void statusDoesNotEnumerateAnInaccessibleTask() {
        SubagentManager manager = mock(SubagentManager.class);
        SubagentControlTool tool = tool(manager);
        when(manager.findControlTask("task-bob", "alice", "web:chat", "root-1")).thenReturn(null);

        String result = tool.execute(Map.of("action", "status", "taskId", "task-bob"));

        assertTrue(result.startsWith("Error:"), result);
        assertFalse(result.contains("task-bob"), result);
    }

    @Test
    void cancelDeduplicatesIdsAndReportsAcceptedResult() throws Exception {
        SubagentManager manager = mock(SubagentManager.class);
        SubagentControlTool tool = tool(manager);
        SubagentManager.SubagentTask task = task("task-1", "alice", "web:chat", "root-1", "QUEUED");
        when(manager.findControlTask("task-1", "alice", "web:chat", "root-1")).thenReturn(task);
        when(manager.controlDescendants("task-1", "alice", "web:chat", "root-1")).thenReturn(List.of());
        when(manager.cancel("task-1")).thenReturn(true);
        when(manager.taskNode(task, false)).thenReturn(node("task-1", "QUEUED", "queued"));

        JsonNode result = JSON.readTree(tool.execute(Map.of(
                "action", "cancel", "taskIds", List.of("task-1", "task-1"))));

        assertEquals(1, result.path("requestedCount").asInt());
        assertEquals(1, result.path("results").size());
        assertEquals("accepted", result.path("results").get(0).path("outcome").asText());
        verify(manager).cancel("task-1");
    }

    @Test
    void cancelRejectsAmbiguousOrOversizedSelectors() {
        SubagentControlTool tool = tool(mock(SubagentManager.class));

        assertTrue(tool.execute(Map.of("action", "cancel")).startsWith("Error:"));
        assertTrue(tool.execute(Map.of("action", "cancel", "taskIds", List.of("task-1"),
                "rootExecutionId", "root-1")).startsWith("Error:"));
        List<String> ids = java.util.stream.IntStream.range(0, 101)
                .mapToObj(index -> "task-" + index).toList();
        assertTrue(tool.execute(Map.of("action", "cancel", "taskIds", ids)).startsWith("Error:"));
    }

    @Test
    void ancestorAuthorityCannotCancelSiblingOrWholeRoot() throws Exception {
        SubagentManager manager = mock(SubagentManager.class);
        SubagentControlTool tool = tool(manager);
        when(manager.taskIdForExecution("exec-1")).thenReturn("parent-task");
        SubagentManager.SubagentTask sibling = task("sibling-task", "alice", "web:chat", "root-1", "RUNNING");
        when(manager.findControlTask("sibling-task", "alice", "web:chat", "root-1")).thenReturn(sibling);
        when(manager.isDescendantTask("sibling-task", "parent-task")).thenReturn(false);

        String siblingResult = tool.execute(Map.of(
                "action", "cancel", "taskIds", List.of("sibling-task")));
        JsonNode siblingJson = JSON.readTree(siblingResult);
        assertEquals("ancestor", siblingJson.path("authority").asText());
        assertEquals("not_found_or_forbidden", siblingJson.path("results").get(0).path("outcome").asText());

        String rootResult = tool.execute(Map.of("action", "cancel", "rootExecutionId", "root-1"));
        assertTrue(rootResult.startsWith("Error:"), rootResult);
        assertTrue(rootResult.contains("后代任务"), rootResult);
    }

    @Test
    void resumeRequiresOwnershipIdempotencyKeyAndTerminalState() throws Exception {
        SubagentManager manager = mock(SubagentManager.class);
        SubagentControlTool tool = tool(manager);

        // 缺少幂等键：拒绝，且不触碰 manager。
        assertTrue(tool.execute(Map.of("action", "resume", "taskId", "task-1")).startsWith("Error:"));
        assertTrue(tool.execute(Map.of("action", "resume", "idempotencyKey", "k1")).startsWith("Error:"));

        // 越权/不存在：不进入恢复路径。
        when(manager.findControlTask("task-1", "alice", "web:chat", "root-1")).thenReturn(null);
        assertTrue(tool.execute(Map.of("action", "resume", "taskId", "task-1",
                "idempotencyKey", "k1")).startsWith("Error:"));

        // 非终态：拒绝恢复。
        SubagentManager.SubagentTask running = task("task-1", "alice", "web:chat", "root-1", "RUNNING");
        when(manager.findControlTask("task-1", "alice", "web:chat", "root-1")).thenReturn(running);
        String notTerminal = tool.execute(Map.of("action", "resume", "taskId", "task-1",
                "idempotencyKey", "k1"));
        assertTrue(notTerminal.contains("尚未进入终态"), notTerminal);

        // 终态 + 幂等键：交给 manager.retry（含 recoveryConfirmed 透传）。
        SubagentManager.SubagentTask failed = task("task-1", "alice", "web:chat", "root-1", "FAILED");
        when(manager.findControlTask("task-1", "alice", "web:chat", "root-1")).thenReturn(failed);
        when(manager.retry("task-1", "alice", "k1", true)).thenReturn("{\"taskId\":\"task-2\"}");
        JsonNode resumed = JSON.readTree(tool.execute(Map.of("action", "resume", "taskId", "task-1",
                "idempotencyKey", "k1", "recoveryConfirmed", true)));
        assertEquals("task-2", resumed.path("taskId").asText());
        verify(manager).retry("task-1", "alice", "k1", true);
    }

    @Test
    void resumeRejectionSurfacesManagerReasonWithoutLeakingInternals() {
        SubagentManager manager = mock(SubagentManager.class);
        SubagentControlTool tool = tool(manager);
        SubagentManager.SubagentTask recovery = task("task-9", "alice", "web:chat", "root-1", "RECOVERY_REQUIRED");
        when(manager.findControlTask("task-9", "alice", "web:chat", "root-1")).thenReturn(recovery);
        when(manager.retry("task-9", "alice", "k9", false))
                .thenThrow(new IllegalArgumentException("服务重启后的任务必须先完成人工核查并确认后才能重试"));

        String result = tool.execute(Map.of("action", "resume", "taskId", "task-9", "idempotencyKey", "k9"));
        assertTrue(result.startsWith("Error:"), result);
        assertTrue(result.contains("人工核查"), result);
    }

    private static SubagentControlTool tool(SubagentManager manager) {
        SubagentControlTool tool = new SubagentControlTool(manager);
        AgentExecutionContext context = new AgentExecutionContext(mock(LLMProvider.class), "test", "model",
                1, 128, 4096, false, 0.0, 1, null, null, 0L, null, null,
                "exec-1", "", "root-1", "alice", "tenant", "project", "web:chat");
        tool.setExecutionContext(context);
        tool.setSessionKey("web:chat");
        return tool;
    }

    private static SubagentManager.SubagentTask task(String id, String owner, String session,
                                                      String root, String state) {
        SubagentManager.SubagentTask task = mock(SubagentManager.SubagentTask.class);
        when(task.getId()).thenReturn(id);
        when(task.getOwnerActor()).thenReturn(owner);
        when(task.getSessionId()).thenReturn(session);
        when(task.getRootExecutionId()).thenReturn(root);
        when(task.getState()).thenReturn(state);
        when(task.getStatus()).thenReturn(state.toLowerCase());
        return task;
    }

    private static ObjectNode node(String taskId, String state, String status) {
        ObjectNode node = JSON.createObjectNode();
        node.put("taskId", taskId);
        node.put("state", state);
        node.put("status", status);
        node.put("cancelRequested", "CANCELLING".equals(state));
        node.put("terminal", false);
        return node;
    }
}
