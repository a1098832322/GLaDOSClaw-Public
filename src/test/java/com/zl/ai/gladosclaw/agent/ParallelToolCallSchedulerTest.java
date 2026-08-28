package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.ToolCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.zl.ai.gladosclaw.agent.ParallelToolCallScheduler.ABORTED_RESULT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ParallelToolCallScheduler} 有界并行调度器单元测试。
 *
 * <p>覆盖需求文档 7.1 全部用例：串行兜底、并行保序、异常隔离、中止补齐、空列表、非法并行度。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=ParallelToolCallSchedulerTest</pre>
 */
@DisplayName("ParallelToolCallScheduler 有界并行调度器测试")
class ParallelToolCallSchedulerTest {

    /** 构造 n 个工具调用：名称 t0..tN-1，id 与名称一致。 */
    private static List<ToolCall> calls(int n) {
        List<ToolCall> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            list.add(new ToolCall("id" + i, "t" + i, Map.of("idx", i)));
        }
        return list;
    }

    /** 并发追踪上下文：记录最大并发度与调用次数。 */
    private static class ConcurrencyTracker {
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();
        final AtomicInteger callCount = new AtomicInteger();

        void enter() {
            callCount.incrementAndGet();
            int cur = active.incrementAndGet();
            maxActive.accumulateAndGet(cur, Math::max);
        }

        void exit() {
            active.decrementAndGet();
        }
    }

    private static String resultFor(ToolCall tc) {
        return "result-" + tc.getName();
    }

    // ==================== 串行兜底 ====================

    @Test
    @DisplayName("串行兜底：maxParallel=1 逐个执行且结果保序")
    void serial_maxParallel1_executesOneByOneAndKeepsOrder() {
        ConcurrencyTracker tracker = new ConcurrencyTracker();
        List<String> results = ParallelToolCallScheduler.executeParallel(
                calls(5),
                tc -> {
                    tracker.enter();
                    try {
                        return resultFor(tc);
                    } finally {
                        tracker.exit();
                    }
                },
                1,
                () -> false);

        assertEquals(5, tracker.callCount.get(), "5 个调用都应执行");
        assertEquals(1, tracker.maxActive.get(), "串行模式最大并发度必须为 1");
        assertEquals(List.of("result-t0", "result-t1", "result-t2", "result-t3", "result-t4"),
                results, "结果必须按模型顺序返回");
    }

    // ==================== 并行保序 + 真实并发 ====================

    @Test
    @DisplayName("并行保序：maxParallel=3 时真实并发执行且结果按模型顺序")
    void parallel_keepsModelOrderAndRunsConcurrently() throws Exception {
        int n = 3;
        CyclicBarrier rendezvous = new CyclicBarrier(n); // 3 个 worker 同时抵达，证明并发重叠
        ConcurrencyTracker tracker = new ConcurrencyTracker();

        List<String> results = ParallelToolCallScheduler.executeParallel(
                calls(n),
                tc -> {
                    tracker.enter();
                    try {
                        rendezvous.await(5, TimeUnit.SECONDS);
                        return resultFor(tc);
                    } catch (Exception e) {
                        Thread.currentThread().interrupt();
                        return "Error: " + e.getMessage();
                    } finally {
                        tracker.exit();
                    }
                },
                3,
                () -> false);

        assertEquals(3, tracker.maxActive.get(), "应达到 3 路真实并发");
        assertEquals(List.of("result-t0", "result-t1", "result-t2"), results,
                "并行下结果仍必须按模型顺序返回");
    }

    @Test
    @DisplayName("有界性：maxParallel=2 时并发度不超过 2")
    void parallel_boundedByMaxParallel() {
        ConcurrencyTracker tracker = new ConcurrencyTracker();
        List<String> results = ParallelToolCallScheduler.executeParallel(
                calls(5),
                tc -> {
                    tracker.enter();
                    try {
                        Thread.sleep(30); // 制造重叠窗口，验证并发上限
                        return resultFor(tc);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return "Error: interrupted";
                    } finally {
                        tracker.exit();
                    }
                },
                2,
                () -> false);

        assertEquals(5, tracker.callCount.get());
        assertTrue(tracker.maxActive.get() <= 2, "并发度不得超过 maxParallel=2");
        assertEquals(List.of("result-t0", "result-t1", "result-t2", "result-t3", "result-t4"), results);
    }

    // ==================== 单工具异常隔离 ====================

    @Test
    @DisplayName("单工具异常隔离：失败记为 Error 且批次不中断")
    void singleToolException_isIsolatedAndBatchContinues() {
        List<String> results = ParallelToolCallScheduler.executeParallel(
                calls(4),
                tc -> {
                    if (tc.getName().equals("t1")) {
                        throw new IllegalStateException("boom");
                    }
                    return resultFor(tc);
                },
                2,
                () -> false);

        assertEquals(4, results.size(), "批次不中断，全部调用都有结果");
        assertTrue(results.get(1).startsWith("Error:"), "异常工具应记为 Error");
        assertEquals("result-t0", results.get(0));
        assertEquals("result-t2", results.get(2));
        assertEquals("result-t3", results.get(3));
    }

    // ==================== 中止语义 ====================

    @Test
    @DisplayName("中止语义：已启动调用排空，未启动调用补合成错误，顺序完整")
    void abort_drainsStartedAndFillsUnstarted() throws Exception {
        // 池大小 = min(2, 5) = 2：前 2 个调用启动并阻塞，第三个起未启动
        int n = 5;
        AtomicInteger entered = new AtomicInteger();
        CountDownLatch gate = new CountDownLatch(1);

        List<String> results = ParallelToolCallScheduler.executeParallel(
                calls(n),
                tc -> {
                    // 第 2 个进入的 worker 放行闸门，保证 idx0/idx1 都完成后才可能派发后续
                    if (entered.incrementAndGet() == 2) {
                        gate.countDown();
                    }
                    try {
                        gate.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return resultFor(tc);
                },
                2,
                () -> entered.get() >= 2 // 已有 2 个调用启动后视为中止
        );

        assertEquals(List.of(
                        "result-t0", "result-t1",
                        ABORTED_RESULT, ABORTED_RESULT, ABORTED_RESULT),
                results, "已启动调用排空正常返回，未启动调用补合成错误，顺序完整");
    }

    @Test
    @DisplayName("中止语义：abortCheck 初始即 true 时全部补合成错误")
    void abort_immediate_allAborted() {
        List<String> results = ParallelToolCallScheduler.executeParallel(
                calls(3),
                tc -> resultFor(tc),
                2,
                () -> true);

        assertEquals(List.of(ABORTED_RESULT, ABORTED_RESULT, ABORTED_RESULT), results);
    }

    // ==================== 空列表与非法并行度 ====================

    @Test
    @DisplayName("空列表：返回空列表且不抛异常")
    void emptyList_returnsEmpty() {
        List<String> nullInput = ParallelToolCallScheduler.executeParallel(null, tc -> "x", 2, () -> false);
        List<String> emptyInput = ParallelToolCallScheduler.executeParallel(List.of(), tc -> "x", 2, () -> false);

        assertTrue(nullInput.isEmpty(), "null 输入返回空列表");
        assertTrue(emptyInput.isEmpty(), "空列表输入返回空列表");
    }

    @Test
    @DisplayName("非法并行度：<=0 自动归一为 1，走串行")
    void invalidParallelism_normalizedToSerial() {
        for (int invalid : new int[]{0, -3}) {
            ConcurrencyTracker tracker = new ConcurrencyTracker();
            List<String> results = ParallelToolCallScheduler.executeParallel(
                    calls(3),
                    tc -> {
                        tracker.enter();
                        try {
                            return resultFor(tc);
                        } finally {
                            tracker.exit();
                        }
                    },
                    invalid,
                    () -> false);

            assertEquals(1, tracker.maxActive.get(), "maxParallel=" + invalid + " 应归一为串行");
            assertEquals(List.of("result-t0", "result-t1", "result-t2"), results);
        }
    }
}
