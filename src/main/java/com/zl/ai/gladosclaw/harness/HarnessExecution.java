package com.zl.ai.gladosclaw.harness;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Harness 异步执行封装：executionId + Future + 状态轮询。
 */
public class HarnessExecution {

    private final String id;
    private final Harness harness;
    private final HarnessContext context;
    private volatile HarnessStatus status;
    private volatile HarnessResult result;
    private Future<?> future;
    private final long startedAt = System.currentTimeMillis();

    public HarnessExecution(String id, Harness harness, HarnessContext context) {
        this.id = id;
        this.harness = harness;
        this.context = context;
        this.status = HarnessStatus.IDLE;
    }

    /** 在后台线程启动执行 */
    public void start(ExecutorService executor) {
        this.status = HarnessStatus.RUNNING;
        this.future = executor.submit(() -> {
            try {
                result = harness.execute(context);
                if (result != null) status = result.getStatus();
            } catch (Exception e) {
                status = HarnessStatus.FAILED;
                result = HarnessResult.failed(id, String.valueOf(e.getMessage()));
            }
        });
    }

    /** 轮询状态（后台线程完成后自动刷新） */
    public HarnessStatus getStatus() {
        if (status == HarnessStatus.RUNNING && future != null && future.isDone()) {
            status = result != null ? result.getStatus() : HarnessStatus.FAILED;
        }
        return status;
    }

    /** 阻塞等待执行完成（超时返回当前状态） */
    public HarnessResult await(long timeoutMs) {
        if (future != null) {
            try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                // 超时或中断：返回当前状态
            }
        }
        return result;
    }

    public void abort() {
        harness.abort();
        if (future != null) future.cancel(true);
    }

    public String getId() { return id; }
    public Harness getHarness() { return harness; }
    public HarnessContext getContext() { return context; }
    public HarnessResult getResult() { return result; }
    public long getStartedAt() { return startedAt; }
    public HarnessStatus getStatusDirect() { return status; }
}
