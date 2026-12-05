package com.zl.ai.gladosclaw.tools;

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
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 子代理任务的跨回合可见性回归：主对话断开后重新交流，新回合必须仍能查询到
 * 同一 owner 派生、且仍在运行/刚结束的子代理任务。
 *
 * <p>同步子代理的 {@code sessionId} 是合成值（{@code subagent:<taskId>}），跨回合
 * 不应再受会话过滤影响。可见性按 {@code ownerActor} 精确匹配优先；owner 注入
 * 不一致时（如 subagent_control 链路注入 {@code local:default}）按同父会话兜底。
 * 会话鉴权已保证同 session 即同用户，因此兜底不放宽用户边界：不同用户且不同
 * 会话的查询方仍然不可见。</p>
 */
class SubagentCrossTurnVisibilityTest {

    @TempDir Path workspace;

    @Test
    void syncSubagentRemainsVisibleToSameSessionAcrossTurns() throws Exception {
        LLMProvider provider = new ImmediateProvider();
        AgentExecutionContext r1 = context(provider, "web:chat", "root-1", "alice", "exec-1");
        SubagentManager manager = new SubagentManager(() -> r1, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 2, 5000, 5000, 0);
        try {
            // spawn 工具默认走同步路径，origin 为真实会话 web:chat
            manager.spawnAndWaitStream("同步任务", "probe-sync", null, r1, "alice", "web", "chat");
            SubagentManager.SubagentTask task = findLabeled(manager, "probe-sync");
            assertNotNull(task, "同步子代理任务必须存在");
            assertEquals("subagent:" + task.getId(), task.getSessionId(),
                    "同步子代理的 sessionId 是合成值");
            assertEquals("web:chat", task.getParentSessionId(),
                    "同步子代理必须记录真实的父会话");

            // 新回合：同一会话、不同 root —— 必须仍可见（修复前查询不到）
            assertNotNull(manager.findControlTask(task.getId(), "alice", "web:chat", "root-2"),
                    "同会话新回合按 taskId 应可见");
            assertEquals(1, manager.listControlTasks("alice", "web:chat", "root-2", null, null).size(),
                    "同会话新回合 list 应包含该任务");

            // 同一 owner 的跨会话/跨执行树任务也应可见
            assertNotNull(manager.findControlTask(task.getId(), "alice", "web:chat2", "root-2"),
                    "同 owner 跨会话不得被过滤");
            assertEquals(1, manager.listControlTasks("alice", "web:chat2", "root-2", null, null).size(),
                    "同 owner 跨会话 list 应包含该任务");

            // ownerActor 仍是用户间隔离边界：不同用户且不同会话不可见
            assertNull(manager.findControlTask(task.getId(), "bob", "web:chat2", "root-1"),
                    "跨用户且跨会话不得可见");
            assertEquals(0, manager.listControlTasks("bob", "web:chat2", "root-1", null, null).size(),
                    "跨用户且跨会话 list 应为空");
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void backgroundSubagentSameSessionVisibilityIsUnchanged() throws Exception {
        LLMProvider provider = new ImmediateProvider();
        AgentExecutionContext r1 = context(provider, "web:chat", "root-1", "alice", "exec-1");
        SubagentManager manager = new SubagentManager(() -> r1, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 2, 5000, 5000, 0);
        try {
            manager.spawn("后台任务", "probe-bg", "web", "chat", "alice", r1);
            SubagentManager.SubagentTask task = findLabeled(manager, "probe-bg");
            assertNotNull(task);

            assertNotNull(manager.findControlTask(task.getId(), "alice", "web:chat", "root-2"),
                    "后台子代理同会话新回合应可见");
            assertEquals(1, manager.listControlTasks("alice", "web:chat", "root-2", null, null).size());
            assertNotNull(manager.findControlTask(task.getId(), "alice", "web:chat2", "root-2"),
                    "后台子代理同 owner 跨会话应可见");
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void sameSessionVisibleWhenToolActorDiffersFromOwner() throws Exception {
        LLMProvider provider = new ImmediateProvider();
        // spawn 链路注入 owner=alice（正确）
        AgentExecutionContext r1 = context(provider, "web:chat", "root-1", "alice", "exec-1");
        SubagentManager manager = new SubagentManager(() -> r1, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 2, 5000, 5000, 0);
        try {
            manager.spawn("后台任务", "probe-actor", "web", "chat", "alice", r1);
            SubagentManager.SubagentTask task = findLabeled(manager, "probe-actor");
            assertNotNull(task);
            assertEquals("alice", task.getOwnerActor(), "spawn 注入的 owner 必须保留");
            assertEquals("web:chat", task.getParentSessionId());

            // 复现场景：subagent_control 链路注入 actor=local:default（与 owner 不一致），
            // 同会话跨轮查询必须仍可见（修复前 list 为空 / status 返回 not_found_or_forbidden）
            assertNotNull(manager.findControlTask(task.getId(), "local:default", "web:chat", "root-2"),
                    "actor 注入不一致时同会话按 taskId 应可见");
            assertEquals(1, manager.listControlTasks("local:default", "web:chat", "root-2", null, null).size(),
                    "actor 注入不一致时同会话 list 应包含该任务");

            // 兜底不放宽用户边界：不同会话且不同 owner 仍不可见
            assertNull(manager.findControlTask(task.getId(), "local:default", "web:other", "root-2"),
                    "跨会话且 owner 不匹配不得可见");
            assertEquals(0, manager.listControlTasks("local:default", "web:other", "root-2", null, null).size(),
                    "跨会话且 owner 不匹配 list 应为空");
        } finally {
            manager.shutdown();
        }
    }

    private static AgentExecutionContext context(LLMProvider provider, String session, String root,
                                                 String actor, String execId) {
        return new AgentExecutionContext(provider, "test", "model", 1, 128,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, false, AgentConstants.DEFAULT_TEMPERATURE, 1,
                null, HookDispatcher.noop(), 7, new CancellationToken(),
                ToolInvocationPolicy.permissive(),
                execId, "", root, actor, "tenant", "project", session);
    }

    private static SubagentManager.SubagentTask findLabeled(SubagentManager manager, String label) {
        for (int attempt = 0; attempt < 100; attempt++) {
            for (SubagentManager.SubagentTask task : manager.listTasks()) {
                if (label.equals(task.getLabel())) return task;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /** 立即返回的 Provider：让同步/后台子代理快速跑完，便于稳定检查归属与可见性。 */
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
