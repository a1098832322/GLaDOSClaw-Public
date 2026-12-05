package com.zl.ai.gladosclaw.collaboration;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExecutionContextRoleModelTest {

    @TempDir
    Path workspace;

    @Test
    void appliesResolvedProviderAndModelForRoleOverride() {
        RecordingProvider caller = new RecordingProvider("caller");
        RecordingProvider roleProvider = new RecordingProvider("role-provider");
        RoleModelBinding fallback = new RoleModelBinding(caller, "caller", "caller-model", "caller_context");
        ExecutionContext context = new ExecutionContext(caller, new ToolRegistry(), workspace.toString(),
                "caller-model", 1, 128, null, fallback,
                (role, ignored) -> new RoleModelBinding(roleProvider, "role-provider", "role-model", "role_model_definition:role"));
        AgentRole role = AgentRole.of("worker", "test").withModel("role");

        assertEquals("role response", context.createAgentExecutor(role).answer("test"));
        assertEquals("role-model", roleProvider.lastModel);
        assertEquals(0, caller.calls);
        assertEquals("role-model", role.getModel());
        assertEquals("role_model_definition:role", role.getModelOverrideSource());
    }

    @Test
    void appliesCallerExecutionBehaviorToRoleExecutor() {
        RecordingProvider provider = new RecordingProvider("caller");
        AgentExecutionContext snapshot = new AgentExecutionContext(provider, "caller", "caller-model",
                1, 321, 4096, true, 0.37, 3, null, null, 12,
                ReasoningProtocol.ENABLE_THINKING);
        RoleModelBinding binding = new RoleModelBinding(provider, "caller", "caller-model", "caller_context",
                ReasoningProtocol.ENABLE_THINKING);
        ExecutionContext context = new ExecutionContext(snapshot, new ToolRegistry(), workspace.toString(), null,
                binding, (role, fallback) -> fallback);

        assertEquals("role response", context.createAgentExecutor(AgentRole.of("worker", "test")).answer("test"));
        assertEquals(321, provider.lastOptions.get("max_tokens"));
        assertEquals(0.37, provider.lastOptions.get("temperature"));
        assertTrue((Boolean) provider.lastOptions.get("enable_thinking"));
    }

    @Test
    void derivesRoleSpecificToolExecutionContextForModelOverride() {
        RecordingProvider caller = new RecordingProvider("caller");
        RecordingProvider roleProvider = new RecordingProvider("role-provider");
        AgentExecutionContext snapshot = new AgentExecutionContext(caller, "caller", "caller-model",
                1, 321, 4096, true, 0.37, 3, null, null, 12,
                ReasoningProtocol.ENABLE_THINKING);
        RoleModelBinding fallback = new RoleModelBinding(caller, "caller", "caller-model", "caller_context");
        ExecutionContext context = new ExecutionContext(snapshot, new ToolRegistry(), workspace.toString(), null,
                fallback, (role, ignored) -> new RoleModelBinding(roleProvider, "role-provider", "role-model",
                        "role_override", ReasoningProtocol.ENABLE_THINKING));

        var executor = context.createAgentExecutor(AgentRole.of("worker", "test").withModel("role"))
                .getReActExecutor();
        assertEquals(roleProvider, executor.getExecutionContext().provider());
        assertEquals("role-provider", executor.getExecutionContext().providerName());
        assertEquals("role-model", executor.getExecutionContext().actualModel());
        assertEquals(0.37, executor.getExecutionContext().temperature());
        assertTrue(executor.getExecutionContext().thinkingEnabled());
        assertEquals(ReasoningProtocol.ENABLE_THINKING, executor.getExecutionContext().reasoningProtocol());
    }

    @Test
    void chargesTaskAnswerAgainstSharedBudget() {
        RecordingProvider provider = new RecordingProvider("caller");
        ExecutionContext context = new ExecutionContext(provider, new ToolRegistry(), workspace.toString(),
                "caller-model", 1, 128);
        SharedContext shared = new SharedContext("topic", "input");
        shared.setTokenBudget(255);

        IllegalStateException failure = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> context.createAgentExecutor(AgentRole.of("worker", "test")).answer(shared, "task"));
        assertTrue(failure.getMessage().contains("Role agent execution failed"));
        assertEquals(0, provider.calls);
    }

    private static final class RecordingProvider implements LLMProvider {
        private final String name;
        private String lastModel;
        private int calls;
        private Map<String, Object> lastOptions;

        private RecordingProvider(String name) {
            this.name = name;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model, Map<String, Object> options) {
            calls++;
            lastModel = model;
            lastOptions = options;
            return new LLMResponse("role response");
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override public String getDefaultModel() { return "default"; }
        @Override public String getName() { return name; }
    }
}
