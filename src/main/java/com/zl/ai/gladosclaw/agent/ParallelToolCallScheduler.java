package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.ToolCall;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * 有界并行工具调用调度器。
 *
 * <p>将一批相互独立的工具调用以有界并行度执行，结果严格按模型返回顺序
 * （{@code toolCalls} 列表顺序）返回，与 deepseek-harness 调度器语义对齐：</p>
 * <ul>
 *   <li><b>有界滚动池</b>：固定线程池 {@code min(maxParallel, n)} + 原子下标滚动取任务；</li>
 *   <li><b>按模型顺序提交</b>：结果按原始下标写入数组，天然保序，无需额外排序；</li>
 *   <li><b>中止语义</b>：已启动调用排空（不强制中断），未启动调用补合成错误结果
 *       {@link #ABORTED_RESULT}，保证消息序列完整可回放；</li>
 *   <li><b>单工具失败隔离</b>：单工具异常记录为 {@code "Error: ..."}，不中断批次中其他工具。</li>
 * </ul>
 *
 * <p>调用方（{@link ReActExecutor}）负责保证：worker 线程只返回结果字符串，
 * 不写消息列表与会话存储；调用上下文由执行器在各 worker 线程中绑定。</p>
 */
public class ParallelToolCallScheduler {

    /** 中止后未启动调用的合成错误结果 */
    public static final String ABORTED_RESULT = "Error: tool call aborted before dispatch";

    /** 单工具执行器接口（内部含 Hook 逻辑），失败返回以 "Error:" 开头的字符串。 */
    @FunctionalInterface
    public interface ToolCallExecutor {
        String execute(ToolCall toolCall);
    }

    private ParallelToolCallScheduler() {
        // 工具类，禁止实例化
    }

    /**
     * 并行执行一批工具调用。
     *
     * @param toolCalls    模型返回的工具调用（保持模型顺序），可为 null
     * @param executor     单工具执行器（内部含 hook 逻辑）
     * @param maxParallel  最大并行度（>=1；1 等价串行）
     * @param abortCheck   外部中断检查（返回 true 表示应中止），可为 null
     * @return 按模型顺序排列的结果列表，与 toolCalls 一一对应
     */
    public static List<String> executeParallel(
            List<ToolCall> toolCalls,
            ToolCallExecutor executor,
            int maxParallel,
            BooleanSupplier abortCheck) {
        List<ToolCall> calls = toolCalls != null ? toolCalls : List.of();
        int n = calls.size();
        if (n == 0) {
            return List.of();
        }
        // 非法并行度（<=0）归一为 1，走串行兜底，完全等价改造前行为
        int parallel = Math.max(1, maxParallel);
        if (parallel == 1) {
            return executeSerial(calls, executor);
        }
        return executeBounded(calls, executor, parallel, abortCheck);
    }

    /** 串行兜底：逐个执行，行为与改造前的纯串行 for 循环完全一致。 */
    private static List<String> executeSerial(List<ToolCall> calls, ToolCallExecutor executor) {
        List<String> results = new ArrayList<>(calls.size());
        for (ToolCall call : calls) {
            try {
                results.add(executor.execute(call));
            } catch (Exception e) {
                results.add("Error: " + e.getMessage());
            }
        }
        return results;
    }

    /** 有界并行执行。 */
    private static List<String> executeBounded(
            List<ToolCall> calls, ToolCallExecutor executor, int maxParallel, BooleanSupplier abortCheck) {
        int n = calls.size();
        String[] results = new String[n];
        AtomicInteger next = new AtomicInteger();
        AtomicBoolean aborted = new AtomicBoolean(abortCheck != null && abortCheck.getAsBoolean());
        CountDownLatch done = new CountDownLatch(n);
        int poolSize = Math.min(maxParallel, n);
        ExecutorService pool = Executors.newFixedThreadPool(poolSize);
        try {
            // 提交 poolSize 个滚动 worker，原子下标取任务，有界并行
            for (int w = 0; w < poolSize; w++) {
                pool.submit(() -> runLoop(calls, executor, results, next, aborted, abortCheck, done));
            }
            try {
                done.await();
            } catch (InterruptedException e) {
                // 主线程被中断：置中止标志让 worker 尽快跳过未启动调用
                aborted.set(true);
                Thread.currentThread().interrupt();
                // 等待 worker 收尾（已启动的排空，未启动的快速 countDown）
                try {
                    done.await();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        } finally {
            pool.shutdownNow();
        }
        // 补齐未执行位置（中止导致）的合成错误结果，保证与 toolCalls 一一对应
        List<String> resultList = new ArrayList<>(n);
        for (String r : results) {
            resultList.add(r != null ? r : ABORTED_RESULT);
        }
        return resultList;
    }

    /** 单个 worker 的执行循环：滚动取下标 → 检查中止 → 执行 → 写结果 → countDown。 */
    private static void runLoop(
            List<ToolCall> calls, ToolCallExecutor executor, String[] results,
            AtomicInteger next, AtomicBoolean aborted, BooleanSupplier abortCheck, CountDownLatch done) {
        int n = calls.size();
        while (true) {
            int idx = next.getAndIncrement();
            if (idx >= n) {
                break; // 任务取完
            }
            if (aborted.get() || (abortCheck != null && abortCheck.getAsBoolean())) {
                aborted.set(true);
                done.countDown();
                continue; // 该调用不执行，未启动位置由主线程补齐
            }
            try {
                results[idx] = executor.execute(calls.get(idx));
            } catch (Exception e) {
                results[idx] = "Error: " + e.getMessage();
            } finally {
                done.countDown();
            }
        }
    }
}
