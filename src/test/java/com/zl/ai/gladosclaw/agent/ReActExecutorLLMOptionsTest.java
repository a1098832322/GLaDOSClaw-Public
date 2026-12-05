package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ReActExecutor#buildLLMOptions()} 的推理参数路由。
 *
 * <p>回归背景：不同模型路由对推理开关使用不同请求协议。协议必须来自模型配置，
 * 不能根据提供商名称或模型名猜测；未配置协议时必须 fail-closed。</p>
 */
class ReActExecutorLLMOptionsTest {

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildOptions(String model, String providerName,
                                             ReasoningProtocol protocol, boolean thinking) throws Exception {
        return buildOptions(model, providerName, protocol, thinking, "medium");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildOptions(String model, String providerName,
                                             ReasoningProtocol protocol, boolean thinking,
                                             String level) throws Exception {
        ReActExecutor executor = new ReActExecutor(null, null, null, model, providerName, 5, 16384);
        executor.setThinkingEnabled(thinking);
        executor.setReasoningProtocol(protocol);
        executor.setReasoningLevel(level);
        Method method = ReActExecutor.class.getDeclaredMethod("buildLLMOptions");
        method.setAccessible(true);
        return (Map<String, Object>) method.invoke(executor);
    }

    @Test
    void routeConfiguredForReasoningEffortUsesOnlyThatParameter() throws Exception {
        Map<String, Object> options = buildOptions("Qwen3.8-27B", "any-provider",
                ReasoningProtocol.REASONING_EFFORT, true);

        assertEquals("medium", options.get("reasoning_effort"));
        assertFalse(options.containsKey("thinking"));
        assertFalse(options.containsKey("enable_thinking"));
    }

    @Test
    void thinkingObjectProtocolSendsOnlyThinkingObject() throws Exception {
        Map<String, Object> options = buildOptions("deepseek-flash", "any-provider",
                ReasoningProtocol.THINKING_OBJECT, true);

        assertFalse(options.containsKey("reasoning_effort"));
        assertEquals(Map.of("type", "enabled"), options.get("thinking"));
        assertFalse(options.containsKey("enable_thinking"));
    }

    @Test
    void enableThinkingProtocolSendsOnlyEnableThinking() throws Exception {
        Map<String, Object> options = buildOptions("qwen3-thinking", "any-provider",
                ReasoningProtocol.ENABLE_THINKING, true);

        assertEquals(Boolean.TRUE, options.get("enable_thinking"));
        assertFalse(options.containsKey("reasoning_effort"));
        assertFalse(options.containsKey("thinking"));
    }

    @Test
    void openAiStyleModelsKeepUsingReasoningEffort() throws Exception {
        Map<String, Object> options = buildOptions("gpt-5.6-luna", "any-provider",
                ReasoningProtocol.REASONING_EFFORT, true);

        assertEquals("medium", options.get("reasoning_effort"));
        assertFalse(options.containsKey("thinking"));
        assertFalse(options.containsKey("enable_thinking"));
    }

    @Test
    void usesTheSelectedReasoningEffortLevel() throws Exception {
        Map<String, Object> options = buildOptions("custom-reasoning-model", "any-provider",
                ReasoningProtocol.REASONING_EFFORT, true, "high");

        assertEquals("high", options.get("reasoning_effort"));
    }

    @Test
    void disabledThinkingSendsNoReasoningControls() throws Exception {
        Map<String, Object> options = buildOptions("Qwen3.8-27B", "any-provider",
                ReasoningProtocol.REASONING_EFFORT, false);

        assertFalse(options.containsKey("thinking"));
        assertFalse(options.containsKey("enable_thinking"));
        assertFalse(options.containsKey("reasoning_effort"));
    }

    @Test
    void enabledThinkingWithoutRouteProtocolFailsClosed() throws Exception {
        Map<String, Object> options = buildOptions("some-model", "some-provider",
                ReasoningProtocol.NONE, true);

        assertFalse(options.containsKey("thinking"));
        assertFalse(options.containsKey("enable_thinking"));
        assertFalse(options.containsKey("reasoning_effort"));
    }

    @Test
    void requestSelectionOverridesConfiguredLevelForThisExecution() throws Exception {
        ReActExecutor executor = new ReActExecutor(null, null, null,
                "configured-model", "configured-provider", 5, 16384);
        executor.setThinkingEnabled(false);
        executor.setReasoningProtocol(ReasoningProtocol.REASONING_EFFORT);
        executor.setReasoningLevel("low");

        Map<String, Object> options = executor.withReasoningSelection(
                new ReasoningSelection(true, "high"), () -> buildOptionsReflectively(executor));

        assertEquals("high", options.get("reasoning_effort"));
    }

    @Test
    void requestSelectionCanDisableConfiguredThinkingForThisExecution() throws Exception {
        ReActExecutor executor = new ReActExecutor(null, null, null,
                "configured-model", "configured-provider", 5, 16384);
        executor.setThinkingEnabled(true);
        executor.setReasoningProtocol(ReasoningProtocol.REASONING_EFFORT);
        executor.setReasoningLevel("medium");

        Map<String, Object> options = executor.withReasoningSelection(
                new ReasoningSelection(false, "high"), () -> buildOptionsReflectively(executor));

        assertFalse(options.containsKey("reasoning_effort"));
    }

    /* ---------- THINK-01：显式关闭必须发送厂商认可的禁用值 ---------- */

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildOptionsWithDisable(String disableValue,
                                                        ReasoningProtocol protocol) throws Exception {
        ReActExecutor executor = new ReActExecutor(null, null, null,
                "disable-model", "disable-provider", 5, 16384);
        executor.setThinkingEnabled(false);
        executor.setReasoningProtocol(protocol);
        executor.setReasoningLevel("medium");
        executor.setReasoningLevels(protocol == ReasoningProtocol.REASONING_EFFORT
                ? List.of("low", "medium", "high") : List.of("default"));
        executor.setReasoningDisableValue(disableValue);
        return executor.withReasoningSelection(
                new ReasoningSelection(false, ""), () -> buildOptionsReflectively(executor));
    }

    @Test
    void explicitDisableSendsReasoningEffortNone() throws Exception {
        Map<String, Object> options = buildOptionsWithDisable("none", ReasoningProtocol.REASONING_EFFORT);

        assertEquals("none", options.get("reasoning_effort"));
    }

    @Test
    void explicitDisableSendsEnableThinkingFalse() throws Exception {
        Map<String, Object> options = buildOptionsWithDisable("false", ReasoningProtocol.ENABLE_THINKING);

        assertEquals(Boolean.FALSE, options.get("enable_thinking"));
    }

    @Test
    void explicitDisableSendsThinkingObjectDisabled() throws Exception {
        Map<String, Object> options = buildOptionsWithDisable("disabled", ReasoningProtocol.THINKING_OBJECT);

        assertEquals(Map.of("type", "disabled"), options.get("thinking"));
    }

    @Test
    void fixedThinkingModelOmitsParameterAndReportsCannotDisable() throws Exception {
        Map<String, Object> options = buildOptionsWithDisable(null, ReasoningProtocol.THINKING_OBJECT);

        assertFalse(options.containsKey("thinking"));
        assertFalse(options.containsKey("reasoning_effort"));
        assertFalse(options.containsKey("enable_thinking"));
    }

    @Test
    void globalDefaultOffStillOmitsParametersAndReportsNotRequested() throws Exception {
        ReActExecutor executor = new ReActExecutor(null, null, null,
                "default-model", "default-provider", 5, 16384);
        executor.setThinkingEnabled(false);
        executor.setReasoningProtocol(ReasoningProtocol.REASONING_EFFORT);
        executor.setReasoningLevels(List.of("low", "medium", "high"));
        executor.setReasoningDisableValue("none");

        Map<String, Object> options = buildOptionsReflectively(executor);

        // 无请求级意图时不猜测厂商禁用值，避免让存量用户首个请求多打一次 400。
        assertFalse(options.containsKey("reasoning_effort"));
        assertEquals(ReActExecutor.ReasoningOutcome.STATUS_NOT_REQUESTED,
                executor.getReasoningOutcome().status());
    }

    @Test
    void outOfSetRequestedLevelReportsDegradedAndUsesConfiguredFallback() throws Exception {
        ReActExecutor executor = new ReActExecutor(null, null, null,
                "limited-model", "limited-provider", 5, 16384);
        executor.setThinkingEnabled(true);
        executor.setReasoningProtocol(ReasoningProtocol.REASONING_EFFORT);
        executor.setReasoningLevel("low");
        executor.setReasoningLevels(List.of("low", "high"));

        Map<String, Object> options = executor.withReasoningSelection(
                new ReasoningSelection(true, "medium"), () -> buildOptionsReflectively(executor));

        assertEquals("low", options.get("reasoning_effort"));
        assertEquals(ReActExecutor.ReasoningOutcome.STATUS_DEGRADED, executor.getReasoningOutcome().status());
        assertEquals("medium", executor.getReasoningOutcome().requestedLevel());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildOptionsReflectively(ReActExecutor executor) throws Exception {
        Method method = ReActExecutor.class.getDeclaredMethod("buildLLMOptions");
        method.setAccessible(true);
        return (Map<String, Object>) method.invoke(executor);
    }
}
