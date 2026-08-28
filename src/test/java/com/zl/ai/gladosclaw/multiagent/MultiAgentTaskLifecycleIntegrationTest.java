package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises user request -> leader delegation -> worker completion using a deterministic local provider. */
class MultiAgentTaskLifecycleIntegrationTest {
    private static final Pattern TASK_ID = Pattern.compile("任务ID: `([A-Za-z0-9_-]+)`");
    @TempDir Path workspace;

    @Test
    void completesDelegatedTaskWithoutAgentPrivateReplyLoop() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        agents.create(AgentDefinition.builder("leader", "Leader", "lead")
                .provider("fixture").model("fixture-model").build());
        agents.create(AgentDefinition.builder("worker", "Worker", "work")
                .provider("fixture").model("fixture-model").build());
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        teams.create(TeamDefinition.builder("team-flow", "Flow").addMember("leader").addMember("worker")
                .leaderId("leader").build());

        LocalFlowProvider provider = new LocalFlowProvider();
        MultiAgentService service = new MultiAgentService(agents, teams, new AgentMessageQueue(), provider,
                new ToolRegistry(), new SessionManager(workspace.resolve("sessions").toString()), workspace.toString(),
                4, 1024, false, null, null, null, false);
        service.start();
        try {
            service.broadcastToTeam("user", "team-flow", "please implement the change");
            waitUntil(() -> service.loadTaskBoard("team-flow").tasks.stream()
                    .anyMatch(task -> task.status == TaskBoard.Status.DONE), 10_000L);

            TaskBoard board = service.loadTaskBoard("team-flow");
            assertEquals(1, board.tasks.size());
            assertEquals(TaskBoard.Status.DONE, board.tasks.get(0).status);
            assertTrue(board.outboxEvents.stream().allMatch(event -> !event.isPending()));
            assertEquals(0, service.getPendingMessageCount("worker"));
        } finally {
            service.stop();
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L);
        }
        assertTrue(condition.getAsBoolean(), "timed out waiting for task lifecycle");
    }

    private static final class LocalFlowProvider implements LLMProvider {
        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model,
                                Map<String, Object> options) {
            String system = messages.get(0).getContent();
            String prompt = messages.get(messages.size() - 1).getContent();
            if (system.contains("lead")) return new LLMResponse("[@worker: implement the change]");
            Matcher matcher = TASK_ID.matcher(prompt);
            if (system.contains("work") && matcher.find()) {
                return new LLMResponse("implemented [TASK_COMPLETE:" + matcher.group(1) + "]");
            }
            return new LLMResponse("[SKIP]");
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override public String getDefaultModel() { return "fixture-model"; }
        @Override public String getName() { return "fixture"; }
    }
}
