package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class SubagentRetryLineageTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path workspace;

    @Test
    void retryKeepsPersistedParentDepthAndRootInsteadOfUsingControlSession() throws Exception {
        Path state = workspace.resolve("state");
        Files.createDirectories(state);
        ObjectNodeBuilder persisted = new ObjectNodeBuilder(JSON);
        Files.writeString(state.resolve("subagents.json"), persisted.document());

        LLMProvider provider = new FastProvider();
        AgentExecutionContext control = new AgentExecutionContext(provider, "fixture", "model",
                1, 128, 4096, false, 0.0, 1, null, null, 1L, null, null,
                "control-exec", "", "control-root", "alice", "tenant", "project", "web:chat");
        SubagentManager manager = new SubagentManager(() -> control, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1, 5000, 5000, 0);
        try {
            String raw = manager.retry("source-task", "alice", "retry-key", false);
            String retryId = JSON.readTree(raw).path("taskId").asText();
            SubagentManager.SubagentTask retry = manager.getTask(retryId);

            assertNotNull(retry);
            assertEquals("source-task", retry.getRetryOf());
            assertEquals("parent-task", retry.getParentTaskId());
            assertEquals(2, retry.getDepth());
            assertEquals("root-1", retry.getRootExecutionId());
            assertEquals("team-1", retry.getTeamId());
            assertEquals(2, retry.getAttempt());
        } finally {
            manager.shutdown();
        }
    }

    private static final class ObjectNodeBuilder {
        private final ObjectMapper mapper;

        private ObjectNodeBuilder(ObjectMapper mapper) {
            this.mapper = mapper;
        }

        private String document() throws Exception {
            var root = mapper.createObjectNode();
            root.put("schemaVersion", 1);
            root.putObject("retryRequests");
            var tasks = root.putArray("tasks");
            tasks.add(task("parent-task", "completed", null, 1, "root-1", "parent-exec",
                    "team-1", "team-task-1", 1));
            tasks.add(task("source-task", "failed", "parent-task", 2, "root-1", "parent-exec",
                    "team-1", "team-task-1", 1));
            return mapper.writeValueAsString(root);
        }

        private com.fasterxml.jackson.databind.node.ObjectNode task(String id, String status, String parent,
                                                                      int depth, String rootId, String parentExec,
                                                                      String teamId, String teamTaskId, int attempt) {
            var task = mapper.createObjectNode();
            task.put("taskId", id);
            task.put("task", "test task");
            task.put("label", id);
            task.put("originChannel", "web");
            task.put("originChatId", "chat");
            task.put("status", status);
            task.put("createdAt", 1);
            task.put("queuedAt", 1);
            task.put("rootExecutionId", rootId);
            task.put("parentExecutionId", parentExec);
            task.put("parentSessionId", "web:chat");
            task.put("sessionId", "subagent:" + id);
            task.put("ownerActor", "alice");
            task.put("depth", depth);
            task.put("attempt", attempt);
            task.put("teamId", teamId);
            task.put("teamTaskId", teamTaskId);
            task.put("nextRetryAt", 0);
            task.putArray("resources");
            if (parent != null) task.put("parentTaskId", parent);
            return task;
        }
    }

    private static final class FastProvider implements LLMProvider {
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
        @Override public String getName() { return "fixture"; }
    }
}
