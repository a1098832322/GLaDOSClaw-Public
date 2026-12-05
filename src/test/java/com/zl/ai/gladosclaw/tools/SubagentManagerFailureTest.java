package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.providers.LLMException;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubagentManagerFailureTest {

    @TempDir
    Path workspace;

    @Test
    void keepsSensitiveFailureDetailsOutOfUserResult() {
        LLMProvider provider = new FailingProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "test", "model", 1, 128, 7);
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null, new ToolRegistry());

        String result = manager.spawnAndWait("test", "failure-case");
        SubagentManager.SubagentTask task = manager.listTasks().get(0);

        assertEquals("failed", task.getStatus());
        assertEquals("LLM_AUTH", task.getFailureCode());
        assertTrue(task.getFailureDetail().contains("[REDACTED]"));
        assertEquals(task.getFailureDetail(), task.getDiagnostic());
        assertTrue(task.getDiagnostic().length() <= 500);
        assertFalse(result.contains("sk-sensitive-secret"));
        assertTrue(result.contains("LLM_AUTH"));
        manager.shutdown();
    }

    private static final class FailingProvider implements LLMProvider {
        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model, Map<String, Object> options) {
            throw new LLMException("Authorization: Bearer sk-sensitive-secret", "LLM_AUTH");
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
