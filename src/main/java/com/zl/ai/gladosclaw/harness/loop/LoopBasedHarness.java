package com.zl.ai.gladosclaw.harness.loop;

import com.zl.ai.gladosclaw.agent.ReActExecutor;
import com.zl.ai.gladosclaw.harness.ArchitectureType;
import com.zl.ai.gladosclaw.harness.Harness;
import com.zl.ai.gladosclaw.harness.HarnessComponents;
import com.zl.ai.gladosclaw.harness.HarnessConfig;
import com.zl.ai.gladosclaw.harness.HarnessContext;
import com.zl.ai.gladosclaw.harness.HarnessException;
import com.zl.ai.gladosclaw.harness.HarnessResult;
import com.zl.ai.gladosclaw.harness.HarnessStatus;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.runtime.ExecutionEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 循环驱动型 Harness：单 Agent while 循环调用 LLM 并执行工具，直到满足停止条件。
 *
 * <p>复用 {@link ReActExecutor} 的全部能力（迭代上限、abort、token 追踪、流式）。
 */
public class LoopBasedHarness implements Harness {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");

    private final HarnessComponents components;
    private final HarnessConfig config;
    private ReActExecutor executor;
    private volatile boolean running;
    private String executionId;
    private volatile CancellationToken cancellationToken;

    public LoopBasedHarness(HarnessComponents components, HarnessConfig config) {
        this.components = components;
        this.config = config;
    }

    /** 惰性创建 ReActExecutor（每次执行时若 provider 已换则重建） */
    private ReActExecutor getExecutor() {
        if (executor == null) {
            String providerName = config.getProviderName() != null ? config.getProviderName()
                    : (components.provider() != null ? components.provider().getName() : null);
            String model = config.getModel() != null ? config.getModel() : components.model();
            executor = new ReActExecutor(
                    components.provider(), components.tools(), components.sessions(),
                    model, providerName, config.getMaxIterations(), config.getMaxTokens());
            executor.setMaxParallelToolCalls(config.getMaxParallelToolCalls());
            if (components.tokenUsageStore() != null) {
                executor.setTokenUsageStore(components.tokenUsageStore());
            }
            if (config.getParam("temperature") instanceof Number temp) {
                executor.setTemperature(temp.doubleValue());
            }
            if (config.getParam("thinkingEnabled") instanceof Boolean thinking) {
                executor.setThinkingEnabled(thinking);
            }
        }
        return executor;
    }

    @Override
    public HarnessResult execute(HarnessContext context) throws HarnessException {
        if (components.provider() == null) {
            return HarnessResult.failed(executionId, "LLM Provider 未配置");
        }
        this.executionId = "loop-" + UUID.randomUUID().toString().substring(0, 8);
        this.running = true;
        this.cancellationToken = new CancellationToken();
        ReActExecutor ex = getExecutor();
        ex.setExecutionId(executionId);
        Object sink = context.getMetadata().get("executionEventSink");
        if (sink instanceof java.util.function.Consumer<?> consumer) {
            @SuppressWarnings("unchecked")
            java.util.function.Consumer<ExecutionEvent> eventSink = (java.util.function.Consumer<ExecutionEvent>) consumer;
            ex.setExecutionEventSink(eventSink);
        }
        long started = System.currentTimeMillis();
        try {
            List<Message> messages = new ArrayList<>();
            String systemPrompt = config.getParam("systemPrompt", "");
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                messages.add(new Message("system", systemPrompt));
            }
            messages.add(new Message("user", context.getGoal()));

            String sessionKey = context.getSessionKey() != null
                    ? context.getSessionKey() : "harness:" + executionId;
            String output = ex.execute(messages, sessionKey, cancellationToken);
            long tokens = ex.getLastUsage() != null
                    ? ex.getLastUsage().getTotalTokens() : 0;

            HarnessResult result = HarnessResult.completed(output, executionId, 1, tokens);
            result.setStartedAt(started);
            logger.info("Loop harness completed", Map.of(
                    "executionId", executionId, "tokens", tokens,
                    "outputLength", output != null ? output.length() : 0));
            return result;
        } catch (Exception e) {
            logger.warn("Loop harness failed", Map.of("executionId", executionId, "error", e.getMessage()));
            return HarnessResult.failed(executionId, String.valueOf(e.getMessage()));
        } finally {
            this.running = false;
            this.cancellationToken = null;
        }
    }

    @Override
    public void abort() {
        if (executor != null) {
            executor.abort();
        }
        if (cancellationToken != null) cancellationToken.cancel();
    }

    @Override
    public HarnessStatus getStatus() {
        return running ? HarnessStatus.RUNNING
                : (executor != null && executor.isRunning() ? HarnessStatus.RUNNING : HarnessStatus.IDLE);
    }

    @Override
    public ArchitectureType getType() {
        return ArchitectureType.LOOP;
    }
}
