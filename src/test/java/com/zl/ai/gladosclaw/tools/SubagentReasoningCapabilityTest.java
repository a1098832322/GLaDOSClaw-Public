package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.agent.ReActExecutor;
import com.zl.ai.gladosclaw.agent.ReasoningSelection;
import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 子代理必须继承父上下文声明的思考档位能力。
 *
 * <p>回归背景：{@code SubagentManager.createExecutor} 只拷贝了协议与档位，没有拷贝
 * 支持档位集合和显式关闭值。子代理于是拿不到"这个模型支持哪些档位"，不会按声明集合
 * 回退；显式关闭也一律回报 {@code cannot_disable}。</p>
 *
 * <p>断言对象是子代理任务真实持有、真实发请求用的那个执行器，而不是另建的替身。</p>
 */
class SubagentReasoningCapabilityTest {

    @TempDir Path workspace;

    private static final class NoopProvider implements LLMProvider {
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

    private AgentExecutionContext context(LLMProvider provider, List<String> levels, String disableValue) {
        return new AgentExecutionContext(provider, "fixture", "model", 1, 128,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, true, AgentConstants.DEFAULT_TEMPERATURE, 1,
                null, HookDispatcher.noop(), 7, new CancellationToken(),
                ToolInvocationPolicy.permissive(), "exec-1", "", "exec-1",
                "local:default", "instance:default", "", "exec-1",
                ReasoningProtocol.REASONING_EFFORT, "medium", levels, disableValue, "", "", false, "");
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + 5000L;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) Thread.sleep(10L);
        assertTrue(condition.getAsBoolean(), "timed out waiting for subagent task");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> buildOptions(ReActExecutor executor) throws Exception {
        Method method = ReActExecutor.class.getDeclaredMethod("buildLLMOptions");
        method.setAccessible(true);
        return (Map<String, Object>) method.invoke(executor);
    }

    /** 跑完一个子代理任务，返回它实际持有并用于发请求的执行器。 */
    private ReActExecutor subagentExecutor(AgentExecutionContext context) throws Exception {
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 4);
        try {
            String taskJson = manager.spawn("reason about levels", null, "web", "one", "alice", context);
            var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(taskJson);
            SubagentManager.SubagentTask task = manager.getTask(node.path("taskId").asText());
            waitFor(() -> "SUCCEEDED".equals(task.getState()));
            ReActExecutor executor = task.getExecutor();
            assertNotNull(executor, "子代理任务应当保留它实际使用的执行器");
            return executor;
        } finally {
            manager.shutdown();
        }
    }

    /**
     * 回归点 1：父上下文声明 low/high、配置档位是 medium（不在集合内）时，子代理必须
     * 回退到声明集合里的档位。没有继承档位集合时它会直接把 medium 发出去。
     */
    @Test
    void subagentValidatesLevelAgainstInheritedDeclaredSet() throws Exception {
        ReActExecutor executor = subagentExecutor(context(new NoopProvider(), List.of("low", "high"), "none"));

        assertEquals(List.of("low", "high"), executor.getReasoningLevels(),
                "子代理必须继承父上下文声明的档位集合");
        assertEquals("low", buildOptions(executor).get("reasoning_effort"),
                "子代理必须按声明的档位集合回退，而不是原样发送未声明档位");
    }

    /** 回归点 2：继承到关闭值后，子代理的显式关闭要真的发出参数，而不是被静默省略。 */
    @Test
    void subagentCanExplicitlyDisableThinking() throws Exception {
        ReActExecutor executor = subagentExecutor(context(new NoopProvider(), List.of("low", "high"), "none"));

        assertEquals("none", executor.getReasoningDisableValue(),
                "子代理必须继承父上下文的显式关闭值");
        Map<String, Object> options = executor.withReasoningSelection(new ReasoningSelection(false, ""),
                () -> buildOptions(executor));

        assertEquals("none", options.get("reasoning_effort"),
                "子代理必须把显式关闭值发出去：" + options);
        assertEquals(ReActExecutor.ReasoningOutcome.STATUS_DISABLED,
                executor.getReasoningOutcome().status());
    }

    /** 回归点 3：父上下文没有关闭值时，子代理仍应如实回报不可关闭，不得臆造参数。 */
    @Test
    void subagentWithoutDisableValueStillReportsCannotDisable() throws Exception {
        ReActExecutor executor = subagentExecutor(context(new NoopProvider(), List.of("low", "high"), null));

        assertNull(executor.getReasoningDisableValue());
        Map<String, Object> options = executor.withReasoningSelection(new ReasoningSelection(false, ""),
                () -> buildOptions(executor));

        assertFalse(options.containsKey("reasoning_effort"), "固定思考模型不得臆造关闭参数：" + options);
        assertEquals(ReActExecutor.ReasoningOutcome.STATUS_CANNOT_DISABLE,
                executor.getReasoningOutcome().status());
    }
}
