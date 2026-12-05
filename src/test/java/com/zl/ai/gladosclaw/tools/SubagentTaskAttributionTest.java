package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 任务响应的轮次归属契约：前端状态栏据此判断“哪些任务属于本轮”。
 *
 * <p>任务必须返回稳定的 {@code rootExecutionId}；缺少轮次字段的旧任务由
 * {@code attribution=unknown} 显式标记，前端不得静默归入当前轮次。</p>
 */
class SubagentTaskAttributionTest {

    @TempDir Path workspace;

    @Test
    void spawnedTaskCarriesTurnRootAndKnownAttribution() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = context(provider, new CancellationToken(), "turn-root-alpha");
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 2, 5000, 5000, 0);
        try {
            manager.spawn("归属检查", null, "web", "one", "alice", context);
            SubagentManager.SubagentTask task = firstTask(manager);
            assertNotNull(task);

            ObjectNode node = manager.taskNode(task, false);
            assertEquals("turn-root-alpha", node.path("rootExecutionId").asText());
            assertEquals("turn-root-alpha", node.path("parentExecutionId").asText());
            assertEquals("known", node.path("attribution").asText());
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    @Test
    void teamTaskExposesPlanAndTeamForStatusBarGrouping() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = context(provider, new CancellationToken(), "turn-root-beta");
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 2, 5000, 5000, 0);
        try {
            manager.spawnForTeam("团队任务", null, "web", "team-a", "alice", "team-1", "task-1", "plan-1", 3, 1);
            SubagentManager.SubagentTask task = firstTask(manager);
            assertNotNull(task);

            ObjectNode node = manager.taskNode(task, false);
            assertEquals("team-1", node.path("teamId").asText());
            assertEquals("plan-1", node.path("planId").asText());
            assertEquals(3, node.path("planVersion").asLong());
            assertEquals("turn-root-beta", node.path("rootExecutionId").asText());
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    @Test
    void legacyPersistedTaskWithoutTurnRootIsMarkedAsUnknownAttribution() throws Exception {
        // 旧版本落盘的任务没有轮次字段：恢复后必须显式标记为归属未知。
        Path stateDir = workspace.resolve("state");
        java.nio.file.Files.createDirectories(stateDir);
        java.nio.file.Files.writeString(stateDir.resolve("subagents.json"),
                "{\"schemaVersion\":1,\"tasks\":[{\"taskId\":\"subagent-legacy-1\",\"task\":\"legacy\","
                        + "\"label\":\"历史任务\",\"status\":\"SUCCEEDED\",\"rootExecutionId\":\"\","
                        + "\"createdAt\":1,\"ownerActor\":\"alice\"}]}");

        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = context(provider, new CancellationToken(), "turn-root-gamma");
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 2, 5000, 5000, 0);
        try {
            SubagentManager.SubagentTask task = manager.getTask("subagent-legacy-1");
            assertNotNull(task, "历史任务必须能从持久化状态恢复");

            ObjectNode node = manager.taskNode(task, false);
            assertEquals("", node.path("rootExecutionId").asText());
            assertEquals("unknown", node.path("attribution").asText(),
                    "缺少轮次字段的任务必须标记为归属未知，不能静默归入当前轮次");
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    private static AgentExecutionContext context(LLMProvider provider, CancellationToken token, String executionId) {
        return new AgentExecutionContext(provider, "fixture", "model", 1, 128,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, false, AgentConstants.DEFAULT_TEMPERATURE, 1,
                null, HookDispatcher.noop(), 7, token,
                ToolInvocationPolicy.permissive(), executionId, "", executionId);
    }

    private static SubagentManager.SubagentTask firstTask(SubagentManager manager) {
        for (int attempt = 0; attempt < 100; attempt++) {
            List<SubagentManager.SubagentTask> tasks = manager.listTasks();
            if (!tasks.isEmpty()) return tasks.get(0);
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /** 阻塞型 Provider：让任务停留在非终态，便于稳定检查归属字段。 */
    private static final class BlockingProvider implements LLMProvider {
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model,
                                Map<String, Object> options) {
            try {
                release.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.util.concurrent.CancellationException("cancelled");
            }
            return new LLMResponse("done");
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, LLMProvider.StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override public String getDefaultModel() { return "model"; }
        @Override public String getName() { return "fixture"; }
    }
}
