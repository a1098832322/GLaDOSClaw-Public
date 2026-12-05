package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 用户实测复现：第一轮 spawn 后台子代理（owner=admin，Web 会话注入正确），
 * 主对话断开后，下一轮 subagent_control 链路注入 actor=local:default（身份
 * 丢失），同会话查询必须仍能看到子代理。
 *
 * <p>这是对 SubagentCrossTurnVisibilityTest 的端到端升级：完整走
 * SubagentControlTool 工具入口（list/status），而非直接调 manager。</p>
 */
class SubagentControlCrossTurnReproTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path workspace;

    @Test
    void repro_actorMismatchSameSessionStillVisible() throws Exception {
        LLMProvider provider = new ImmediateProvider();

        // 第一轮执行上下文：Web 会话 web:chat，owner=admin
        AgentExecutionContext spawnCtx = context(provider, "web:chat", "turn-root-1", "admin", "exec-1");
        SubagentManager manager = new SubagentManager(() -> spawnCtx, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 2, 5000, 5000, 0);
        try {
            // 第一轮：spawn 一个后台子代理（模拟 4 个核验任务之一），owner=admin
            String spawnOut = manager.spawn("跨轮核验任务", "跨轮复现", "web", "chat", "admin", spawnCtx);
            String taskId = JSON.readTree(spawnOut).path("taskId").asText();
            assertNotNull(taskId, "spawn 返回应含 taskId");
            // 等待任务进入 QUEUED 并注册
            waitTask(manager, taskId);
            SubagentManager.SubagentTask task = findById(manager, taskId);
            assertEquals("admin", task.getOwnerActor(), "spawn 注入 owner 必须为 admin");
            assertEquals("web:chat", task.getParentSessionId(), "父会话必须为 web:chat");

            // 第二轮：subagent_control 链路 actor 注入丢失 → local:default，
            // 但同会话 web:chat 查询必须可见（修复前 list 返回空 / status not_found）
            AgentExecutionContext ctlCtx = context(provider, "web:chat", "turn-root-2", "local:default", "exec-2");
            SubagentControlTool tool = new SubagentControlTool(manager);
            tool.setExecutionContext(ctlCtx);
            tool.setSessionKey("web:chat");

            String listOut = tool.execute(Map.of("action", "list"));
            JsonNode list = JSON.readTree(listOut);
            assertEquals("authenticated_owner", list.path("scope").asText());
            System.out.println("[复现] subagent_control list 返回: " + listOut);
            assertEquals(1, list.path("count").asInt(),
                    "actor 不一致但同会话时 list 必须能查到子代理（修复前为 0）");
            assertEquals(taskId, list.path("tasks").get(0).path("taskId").asText());

            String statusOut = tool.execute(Map.of("action", "status", "taskId", taskId));
            System.out.println("[复现] subagent_control status 返回: " + statusOut);
            assertEquals(false, statusOut.startsWith("Error:"),
                    "actor 不一致但同会话时 status 必须成功（修复前为 not_found_or_forbidden）");
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void repro_differentSessionStillInvisible() throws Exception {
        LLMProvider provider = new ImmediateProvider();
        AgentExecutionContext spawnCtx = context(provider, "web:chat", "turn-root-1", "admin", "exec-1");
        SubagentManager manager = new SubagentManager(() -> spawnCtx, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 2, 5000, 5000, 0);
        try {
            String spawnOut = manager.spawn("隔离任务", "隔离复现", "web", "chat", "admin", spawnCtx);
            String taskId = JSON.readTree(spawnOut).path("taskId").asText();
            waitTask(manager, taskId);

            // 不同会话 + 非 owner：必须仍不可见（兜底不放宽用户边界）
            AgentExecutionContext ctlCtx = context(provider, "web:other", "turn-root-2", "local:default", "exec-2");
            SubagentControlTool tool = new SubagentControlTool(manager);
            tool.setExecutionContext(ctlCtx);
            tool.setSessionKey("web:other");

            JsonNode list = JSON.readTree(tool.execute(Map.of("action", "list")));
            assertEquals(0, list.path("count").asInt(), "跨会话必须不可见");
            String statusOut = tool.execute(Map.of("action", "status", "taskId", taskId));
            assertEquals(true, statusOut.startsWith("Error:"), "跨会话 status 必须拒绝");
        } finally {
            manager.shutdown();
        }
    }

    private static void waitTask(SubagentManager manager, String taskId) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            if (findById(manager, taskId) != null) return;
            Thread.sleep(10);
        }
        throw new AssertionError("task not registered: " + taskId);
    }

    private static SubagentManager.SubagentTask findById(SubagentManager manager, String taskId) {
        for (SubagentManager.SubagentTask task : manager.listTasks()) {
            if (taskId.equals(task.getId())) return task;
        }
        return null;
    }

    private static AgentExecutionContext context(LLMProvider provider, String session, String root,
                                                 String actor, String execId) {
        return new AgentExecutionContext(provider, "test", "model", 1, 128,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, false, AgentConstants.DEFAULT_TEMPERATURE, 1,
                null, HookDispatcher.noop(), 7, new CancellationToken(),
                ToolInvocationPolicy.permissive(),
                execId, "", root, actor, "tenant", "project", session);
    }

    /** 立即返回的 Provider：后台子代理快速跑完。 */
    private static final class ImmediateProvider implements LLMProvider {
        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model,
                                Map<String, Object> options) {
            return new LLMResponse("done");
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override public String getDefaultModel() { return "model"; }
        @Override public String getName() { return "test"; }
    }
}
