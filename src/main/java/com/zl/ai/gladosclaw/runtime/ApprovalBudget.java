package com.zl.ai.gladosclaw.runtime;

import com.zl.ai.gladosclaw.collaboration.ApprovalCallback;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Shared approval protocol for callback-based approval entry points. */
public final class ApprovalBudget {
    private static final long DEFAULT_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(10);
    private static final ExecutorService CALLBACK_EXECUTOR = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "approval-callback");
        thread.setDaemon(true);
        return thread;
    });

    private ApprovalBudget() {}

    /**
     * Invokes a callback under the same single-request and cumulative wait budget
     * used by the other approval gateways. A callback failure, cancellation or
     * timeout is always converted to an explicit rejection.
     */
    public static ApprovalCallback.ApprovalResult request(
            ApprovalCallback callback,
            ApprovalCallback.ApprovalContext context,
            ExecutionStageBudget budget,
            CancellationToken cancellationToken) {
        if (callback == null) return ApprovalCallback.ApprovalResult.reject("审批回调不可用");
        if (cancellationToken != null && cancellationToken.isCancelled()) {
            return ApprovalCallback.ApprovalResult.reject("审批已取消");
        }

        long timeoutMs = budget == null
                ? DEFAULT_TIMEOUT_MS : budget.approvalWaitTimeoutMs(DEFAULT_TIMEOUT_MS);
        if (timeoutMs <= 0) return ApprovalCallback.ApprovalResult.reject("审批等待预算已用尽");

        long started = System.nanoTime();
        CompletableFuture<ApprovalCallback.ApprovalResult> future =
                CompletableFuture.supplyAsync(() -> callback.requestApproval(context), CALLBACK_EXECUTOR);
        CancellationToken.Registration cancellation = cancellationToken == null
                ? () -> { } : cancellationToken.onCancel(() -> future.cancel(true));
        try {
            ApprovalCallback.ApprovalResult result = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            long elapsedMs = elapsedMillis(started);
            if (budget != null && !budget.approvalAllowed(elapsedMs)) {
                return ApprovalCallback.ApprovalResult.reject("审批等待预算已用尽");
            }
            if (result == null) return ApprovalCallback.ApprovalResult.reject("审批回调未返回结果");
            return result;
        } catch (TimeoutException e) {
            future.cancel(true);
            // Future.get can report a timeout at a sub-millisecond boundary;
            // charge the full enforced deadline so the cumulative budget cannot
            // be bypassed by timer rounding.
            if (budget != null) budget.approvalAllowed(timeoutMs);
            return ApprovalCallback.ApprovalResult.reject("审批等待超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            recordWait(budget, started);
            return ApprovalCallback.ApprovalResult.reject("审批等待被中断");
        } catch (ExecutionException | java.util.concurrent.CancellationException e) {
            recordWait(budget, started);
            String reason = e.getCause() == null ? e.getMessage() : e.getCause().getMessage();
            return ApprovalCallback.ApprovalResult.reject(
                    reason == null || reason.isBlank() ? "审批回调执行失败" : "审批回调执行失败: " + reason);
        } finally {
            cancellation.close();
        }
    }

    private static void recordWait(ExecutionStageBudget budget, long started) {
        if (budget != null) budget.approvalAllowed(elapsedMillis(started));
    }

    private static long elapsedMillis(long started) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - started));
    }
}
