package com.zl.ai.gladosclaw.harness;

import com.zl.ai.gladosclaw.harness.loop.LoopBasedHarness;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.runtime.ExecutionEvent;
import com.zl.ai.gladosclaw.runtime.ExecutionEventStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Harness 状态机与事件存储降级（ARCH-P2-01 / ARCH-P1-06）。
 *
 * <p>核心回归：失败或中止后 {@code getStatus()} 必须保留终态，不得回落到 IDLE，
 * 否则"从未启动"与"已失败/已中止"无法区分；事件存储故障必须可见而不是静默吞掉。</p>
 */
class HarnessStateMachineTest {

    private LoopBasedHarness loopHarness() {
        HarnessComponents components = new HarnessComponents(
                null, null, null, "test-model", null, 1, 128,
                null, null, null, null);
        return new LoopBasedHarness(components, new HarnessConfig());
    }

    // ---------- LoopBasedHarness 状态机 ----------

    @Test
    void startsInIdle() {
        assertEquals(HarnessStatus.IDLE, loopHarness().getStatus());
    }

    /** 修复前：provider 未配置时返回 failed 结果，但 harness 状态仍是 IDLE。 */
    @Test
    void keepsFailedTerminalStateInsteadOfRevertingToIdle() throws Exception {
        LoopBasedHarness harness = loopHarness();

        HarnessResult result = harness.execute(new HarnessContext("session-1"));

        assertEquals(HarnessStatus.FAILED, result.getStatus());
        assertEquals(HarnessStatus.FAILED, harness.getStatus(),
                "失败后必须保留 FAILED 终态，不能回落为 IDLE");
        assertNotEquals(HarnessStatus.IDLE, harness.getStatus());
    }

    @Test
    void abortAtIdleDoesNotCorruptState() {
        LoopBasedHarness harness = loopHarness();

        harness.abort();

        assertEquals(HarnessStatus.IDLE, harness.getStatus(),
                "未执行时 abort 不应把状态改成 ABORTED");
    }

    @Test
    void abortAtTerminalStateIsIgnored() throws Exception {
        LoopBasedHarness harness = loopHarness();
        harness.execute(new HarnessContext("session-1")); // → FAILED

        harness.abort();

        assertEquals(HarnessStatus.FAILED, harness.getStatus(), "终态不可被 abort 改写");
    }

    /**
     * 中止优先级：执行中调用 abort 后，即使模型随后正常返回，也不得被当成 COMPLETED。
     * 用阻塞式假 provider 精确控制"执行中"这个窗口。
     */
    @Test
    void abortDuringExecutionWinsOverCompletion() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        LLMProvider blockingProvider = new LLMProvider() {
            @Override
            public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                    String model, Map<String, Object> options) {
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new LLMResponse("late response");
            }

            @Override
            public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                          String model, Map<String, Object> options,
                                          StreamCallback callback) {
                return chat(messages, tools, model, options);
            }

            @Override public String getDefaultModel() { return "fixture-model"; }
            @Override public String getName() { return "blocking-fixture"; }
        };

        HarnessComponents components = new HarnessComponents(
                blockingProvider, new com.zl.ai.gladosclaw.tools.ToolRegistry(), null,
                "test-model", null, 1, 128, null, null, null, null);
        LoopBasedHarness harness = new LoopBasedHarness(components, new HarnessConfig());

        java.util.concurrent.atomic.AtomicReference<HarnessResult> resultRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread runner = new Thread(() -> {
            try {
                resultRef.set(harness.execute(new HarnessContext("session-abort")));
            } catch (Exception e) {
                // 测试只关心中止语义，异常由结果断言覆盖
            }
        });
        runner.start();

        // 等执行真正进入 RUNNING 再中止
        long deadline = System.currentTimeMillis() + 10_000;
        while (harness.getStatus() != HarnessStatus.RUNNING
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(HarnessStatus.RUNNING, harness.getStatus(), "应进入 RUNNING 状态");

        harness.abort();
        assertEquals(HarnessStatus.ABORTING, harness.getStatus(), "中止后应进入 ABORTING");

        release.countDown();
        runner.join(10_000);
        assertFalse(runner.isAlive(), "执行线程应已结束");

        assertEquals(HarnessStatus.ABORTED, harness.getStatus(), "ABORTING 只能进入 ABORTED");
        assertNotNull(resultRef.get());
        assertNotEquals(HarnessStatus.COMPLETED, resultRef.get().getStatus(),
                "被中止的执行不得上报为 COMPLETED");
    }

    // ---------- HarnessResult 终态一致性 ----------

    @Test
    void abortedResultIsNotReportedAsCompleted() {
        HarnessResult result = HarnessResult.aborted("exec-1", "partial output", 42);

        assertEquals(HarnessStatus.ABORTED, result.getStatus());
        assertNotEquals(HarnessStatus.COMPLETED, result.getStatus());
        assertEquals("partial output", result.getOutput());
        assertEquals(42, result.getTokensUsed());
        assertNotNull(result.getError());
    }

    @Test
    void terminalStateClassification() {
        assertTrue(HarnessStatus.COMPLETED.isTerminal());
        assertTrue(HarnessStatus.FAILED.isTerminal());
        assertTrue(HarnessStatus.ABORTED.isTerminal());
        assertTrue(HarnessStatus.BLOCKED.isTerminal());

        assertFalse(HarnessStatus.IDLE.isTerminal());
        assertFalse(HarnessStatus.QUEUED.isTerminal());
        assertFalse(HarnessStatus.RUNNING.isTerminal());
        assertFalse(HarnessStatus.ABORTING.isTerminal());
        assertFalse(HarnessStatus.WAITING_APPROVAL.isTerminal());
    }

    // ---------- 事件存储降级（ARCH-P1-06） ----------

    /** 始终写入失败的存储，模拟磁盘满 / 权限拒绝 / JSONL 损坏。 */
    private static final class FailingEventStore implements ExecutionEventStore {
        @Override
        public void append(ExecutionEvent event) {
            throw new IllegalStateException("disk full");
        }
    }

    private static final class StubHarness implements Harness {
        @Override
        public HarnessResult execute(HarnessContext context) {
            return HarnessResult.completed("done", "exec-1", 1, 5);
        }

        @Override
        public void abort() { }

        @Override
        public HarnessStatus getStatus() {
            return HarnessStatus.COMPLETED;
        }

        @Override
        public ArchitectureType getType() {
            return ArchitectureType.LOOP;
        }
    }

    @Test
    void eventStoreFailureIsObservableAndDoesNotKillExecution() throws Exception {
        HarnessExecution execution = new HarnessExecution("exec-1", new StubHarness(),
                new HarnessContext("session-1"), new FailingEventStore());
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            execution.start(pool);
            execution.await(10_000);

            // 执行本身应当照常完成（丢审计不应杀掉任务）
            assertEquals(HarnessStatus.COMPLETED, execution.getResult().getStatus());
            assertEquals("done", execution.getResult().getOutput());

            // 但降级必须可见，而不是像修复前那样静默吞掉
            assertTrue(execution.isEventStoreDegraded(), "事件存储故障必须置降级标记");
            assertTrue(execution.getEventStoreFailures() > 0, "必须累计失败次数供告警使用");
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void healthyEventStoreIsNotMarkedDegraded() throws Exception {
        java.util.List<ExecutionEvent> appended = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        ExecutionEventStore store = new ExecutionEventStore() {
            @Override
            public void append(ExecutionEvent event) {
                appended.add(event);
            }

        };

        HarnessExecution execution = new HarnessExecution("exec-2", new StubHarness(),
                new HarnessContext("session-2"), store);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            execution.start(pool);
            execution.await(10_000);

            assertFalse(execution.isEventStoreDegraded());
            assertEquals(0, execution.getEventStoreFailures());
            assertFalse(appended.isEmpty(), "正常存储应收到事件");
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
