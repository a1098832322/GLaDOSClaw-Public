package com.zl.ai.gladosclaw.harness.microkernel;

import com.zl.ai.gladosclaw.harness.HarnessComponents;
import com.zl.ai.gladosclaw.harness.HarnessConfig;
import com.zl.ai.gladosclaw.harness.HarnessContext;
import com.zl.ai.gladosclaw.harness.HarnessResult;
import com.zl.ai.gladosclaw.harness.HarnessStatus;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 微内核状态机与 worker 池生命周期（ARCH-P0-02 / ARCH-P1-08）。
 *
 * <p>核心回归：abort 与完成竞争时 ABORTED 必须优先且终态不可逆；中止后的结果
 * 不得上报为 COMPLETED；worker 池关闭需等待终止而不是 fire-and-forget。</p>
 */
class MicrokernelStateMachineTest {

    private static final String PLAN_JSON =
            "{\"tasks\":[{\"id\":\"t1\",\"name\":\"任务一\",\"prompt\":\"做一件事\","
                    + "\"role\":\"worker\",\"requireApproval\":false,\"dependsOn\":[]}]}";

    /** 规划阶段阻塞、由测试放行的假 provider，用于精确制造"执行中"窗口。 */
    private static final class BlockingPlannerProvider implements LLMProvider {
        private final CountDownLatch planningGate;
        private final AtomicInteger planningCalls = new AtomicInteger();

        BlockingPlannerProvider(CountDownLatch planningGate) {
            this.planningGate = planningGate;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            if (planningCalls.incrementAndGet() == 1) {
                try {
                    planningGate.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new LLMResponse(PLAN_JSON);
            }
            return new LLMResponse("worker done");
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                      String model, Map<String, Object> options,
                                      StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override public String getDefaultModel() { return "fixture-model"; }
        @Override public String getName() { return "blocking-planner"; }
    }

    private static final class ImmediateProvider implements LLMProvider {
        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            return new LLMResponse(PLAN_JSON);
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                      String model, Map<String, Object> options,
                                      StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override public String getDefaultModel() { return "fixture-model"; }
        @Override public String getName() { return "immediate"; }
    }

    private MicrokernelHarness harness(LLMProvider provider) {
        HarnessComponents components = new HarnessComponents(
                provider, new ToolRegistry(), null, "test-model", null, 1, 128,
                null, null, null, null);
        return new MicrokernelHarness(components, new HarnessConfig());
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), "等待状态超时");
    }

    // ---------- 状态机 ----------

    @Test
    void startsInIdle() {
        assertEquals(HarnessStatus.IDLE, harness(new ImmediateProvider()).getStatus());
    }

    @Test
    void abortAtIdleDoesNotCorruptState() {
        MicrokernelHarness h = harness(new ImmediateProvider());

        h.abort();

        assertEquals(HarnessStatus.IDLE, h.getStatus(), "未执行时 abort 不应置为 ABORTED");
    }

    /** 竞争路径：abort 先到，则完成不得覆盖，终态必须是 ABORTED。 */
    @Test
    void abortDuringExecutionBecomesAbortedAndIsNotReportedAsCompleted() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        MicrokernelHarness h = harness(new BlockingPlannerProvider(gate));
        AtomicReference<HarnessResult> resultRef = new AtomicReference<>();

        Thread runner = new Thread(() -> {
            try {
                resultRef.set(h.execute(new HarnessContext("session-micro")));
            } catch (Exception e) {
                // 中止语义由结果断言覆盖
            }
        });
        runner.start();

        waitUntil(() -> h.getStatus() == HarnessStatus.RUNNING, 10_000);
        h.abort();
        assertEquals(HarnessStatus.ABORTING, h.getStatus(), "abort 后应为 ABORTING");

        gate.countDown();
        runner.join(15_000);
        assertFalse(runner.isAlive(), "执行线程应已结束");

        assertEquals(HarnessStatus.ABORTED, h.getStatus(), "ABORTING 只能进入 ABORTED");
        assertNotNull(resultRef.get());
        assertNotEquals(HarnessStatus.COMPLETED, resultRef.get().getStatus(),
                "被中止的执行不得上报为 COMPLETED");
    }

    /** 终态不可逆：完成后 abort 不得把状态改回 ABORTED。 */
    @Test
    void abortAfterCompletionIsIgnored() throws Exception {
        MicrokernelHarness h = harness(new ImmediateProvider());

        HarnessResult result = h.execute(new HarnessContext("session-done"));

        assertEquals(HarnessStatus.COMPLETED, result.getStatus());
        assertEquals(HarnessStatus.COMPLETED, h.getStatus());

        h.abort();

        assertEquals(HarnessStatus.COMPLETED, h.getStatus(), "终态不可被 abort 改写");
    }

    @Test
    void providerMissingReturnsFailedWithoutCorruptingState() throws Exception {
        MicrokernelHarness h = harness(null);

        HarnessResult result = h.execute(new HarnessContext("session-noprovider"));

        assertEquals(HarnessStatus.FAILED, result.getStatus());
    }

    /** 池的关闭必须等待终止；完成后不得留下可用的池引用。 */
    @Test
    void workerPoolIsTerminatedAfterExecution() throws Exception {
        MicrokernelHarness h = harness(new ImmediateProvider());

        HarnessResult result = h.execute(new HarnessContext("session-pool"));

        assertEquals(HarnessStatus.COMPLETED, result.getStatus());
        // 重复执行不应因残留池而复用/报错：新执行使用新池
        HarnessResult second = h.execute(new HarnessContext("session-pool-2"));
        assertEquals(HarnessStatus.COMPLETED, second.getStatus());
    }

    @Test
    void terminalStateClassificationForMicrokernelStates() {
        assertTrue(HarnessStatus.ABORTED.isTerminal());
        assertTrue(HarnessStatus.COMPLETED.isTerminal());
        assertTrue(HarnessStatus.BLOCKED.isTerminal());
        assertFalse(HarnessStatus.ABORTING.isTerminal());
    }
}
