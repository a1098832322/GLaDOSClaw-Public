package com.zl.ai.gladosclaw.harness.loop;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.agent.ReActExecutor;
import com.zl.ai.gladosclaw.harness.ArchitectureType;
import com.zl.ai.gladosclaw.harness.HarnessSecurityContexts;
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
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 循环驱动型 Harness：单 Agent while 循环调用 LLM 并执行工具，直到满足停止条件。
 *
 * <p>复用 {@link ReActExecutor} 的全部能力（迭代上限、abort、token 追踪、流式）。
 */
@RequiredArgsConstructor
public class LoopBasedHarness implements Harness {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");

    private final HarnessComponents components;
    private final HarnessConfig config;
    private ReActExecutor executor;
    private String executionId;
    private volatile CancellationToken cancellationToken;

    /**
     * 显式状态机（ARCH-P2-01）。
     *
     * <p>此前用 {@code volatile boolean running} 推断状态，失败或中止后
     * {@link #getStatus()} 会回落到 IDLE，使"从未启动"与"已失败/已中止"无法区分。
     * 现在状态单向推进：IDLE/QUEUED → RUNNING → COMPLETED / FAILED / ABORTED，
     * 且 ABORTING 只可能进入 ABORTED。</p>
     */
    private final java.util.concurrent.atomic.AtomicReference<HarnessStatus> status =
            new java.util.concurrent.atomic.AtomicReference<>(HarnessStatus.IDLE);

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
            executor.setSecurityApprovalService(components.securityApprovalService());
        }
        return executor;
    }

    @Override
    public HarnessResult execute(HarnessContext context) throws HarnessException {
        if (components.provider() == null) {
            transition(HarnessStatus.IDLE, HarnessStatus.FAILED);
            return HarnessResult.failed(executionId, "LLM Provider 未配置");
        }
        // 同一实例并发执行会共享 executor 与 executionId，明确拒绝而不是静默串扰
        HarnessStatus previous = status.get();
        if (previous == HarnessStatus.RUNNING || previous == HarnessStatus.ABORTING) {
            return HarnessResult.failed(executionId, "该 LoopBasedHarness 实例正在执行中，请勿并发调用 execute");
        }
        this.executionId = "loop-" + UUID.randomUUID().toString().substring(0, 8);
        this.status.set(HarnessStatus.RUNNING);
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
            // 团队自动路由：把发起人/安全选择注入工具执行上下文，避免回退全局默认（FR-06）。
            AgentExecutionContext turnContext = HarnessSecurityContexts.build(
                    context, ex, components.securityApprovalService(), components.workspace());
            String output = turnContext == null
                    ? ex.execute(messages, sessionKey, cancellationToken)
                    : ex.withExecutionContext(turnContext, () -> ex.execute(messages, sessionKey, cancellationToken));
            long tokens = ex.getLastUsage() != null
                    ? ex.getLastUsage().getTotalTokens() : 0;

            // 若期间收到 abort，ABORTING 优先：完成态不得覆盖，结果也不能报成功（终态不可逆）
            if (status.get() == HarnessStatus.ABORTING) {
                logger.info("Loop harness aborted before completion", Map.of(
                        "executionId", executionId, "tokens", tokens));
                return HarnessResult.aborted(executionId, output, tokens);
            }
            transition(HarnessStatus.RUNNING, HarnessStatus.COMPLETED);
            HarnessResult result = HarnessResult.completed(output, executionId, 1, tokens);
            result.setStartedAt(started);
            logger.info("Loop harness completed", Map.of(
                    "executionId", executionId, "tokens", tokens,
                    "outputLength", output != null ? output.length() : 0));
            return result;
        } catch (Exception e) {
            transition(HarnessStatus.RUNNING, HarnessStatus.FAILED);
            logger.warn("Loop harness failed", Map.of("executionId", executionId, "error", e.getMessage()));
            return HarnessResult.failed(executionId, String.valueOf(e.getMessage()));
        } finally {
            // ABORTING → ABORTED；若异常绕过 catch 提前退出，兜底为 FAILED
            if (!transition(HarnessStatus.ABORTING, HarnessStatus.ABORTED)) {
                transition(HarnessStatus.RUNNING, HarnessStatus.FAILED);
            }
            this.cancellationToken = null;
        }
    }

    @Override
    public void abort() {
        // 仅在执行中才置 ABORTING；已处于终态时保持终态不被改写
        transition(HarnessStatus.RUNNING, HarnessStatus.ABORTING);
        if (executor != null) {
            executor.abort();
        }
        if (cancellationToken != null) cancellationToken.cancel();
    }

    /** 仅在当前状态匹配时推进，返回是否推进成功。 */
    private boolean transition(HarnessStatus from, HarnessStatus to) {
        if (status.compareAndSet(from, to)) {
            logger.debug("Loop harness state transition", Map.of(
                    "executionId", String.valueOf(executionId),
                    "from", from.name(), "to", to.name()));
            return true;
        }
        return false;
    }

    @Override
    public HarnessStatus getStatus() {
        return status.get();
    }

    @Override
    public ArchitectureType getType() {
        return ArchitectureType.LOOP;
    }
}
