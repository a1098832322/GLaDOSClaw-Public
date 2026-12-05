package com.zl.ai.gladosclaw.runtime;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Independent model/tool/retry counters sharing one execution deadline. */
public final class ExecutionStageBudget {
    public record Limits(int maxModelRequests, long modelTokenBudget,
                         int maxToolCalls, long toolExecutionBudgetMs,
                         int maxRetries, long modelRequestTimeoutMs,
                         long approvalTimeoutMs, long approvalTotalBudgetMs) {
        public Limits(int maxModelRequests, long modelTokenBudget, int maxToolCalls,
                      long toolExecutionBudgetMs, int maxRetries) {
            this(maxModelRequests, modelTokenBudget, maxToolCalls, toolExecutionBudgetMs,
                    maxRetries, 0, 0, 0);
        }

        public Limits {
            maxModelRequests = Math.max(0, maxModelRequests);
            modelTokenBudget = Math.max(0, modelTokenBudget);
            maxToolCalls = Math.max(0, maxToolCalls);
            toolExecutionBudgetMs = Math.max(0, toolExecutionBudgetMs);
            maxRetries = Math.max(0, maxRetries);
            modelRequestTimeoutMs = Math.max(0, modelRequestTimeoutMs);
            approvalTimeoutMs = Math.max(0, approvalTimeoutMs);
            approvalTotalBudgetMs = Math.max(0, approvalTotalBudgetMs);
        }

        public static Limits unlimited(int maxModelRequests) {
            return new Limits(maxModelRequests, 0, 0, 0, 5, 0, 0, 0);
        }
    }

    private final Limits limits;
    private final AtomicInteger modelRequests = new AtomicInteger();
    private final AtomicLong modelTokens = new AtomicLong();
    private final AtomicInteger toolCalls = new AtomicInteger();
    private final AtomicLong toolTimeMs = new AtomicLong();
    private final AtomicInteger retries = new AtomicInteger();
    private final AtomicLong approvalTimeMs = new AtomicLong();

    public ExecutionStageBudget(Limits limits) {
        this.limits = limits == null ? Limits.unlimited(0) : limits;
    }

    public boolean tryStartModel() {
        if (limits.maxModelRequests() <= 0) return true;
        return modelRequests.incrementAndGet() <= limits.maxModelRequests();
    }

    public boolean recordModelTokens(long tokens) {
        if (tokens <= 0 || limits.modelTokenBudget() <= 0) return true;
        long total = modelTokens.addAndGet(tokens);
        return total <= limits.modelTokenBudget();
    }

    public boolean tryStartTool() {
        if (limits.maxToolCalls() <= 0) return true;
        return toolCalls.incrementAndGet() <= limits.maxToolCalls();
    }

    public boolean recordToolDuration(long durationMs) {
        long total = toolTimeMs.addAndGet(Math.max(0, durationMs));
        return limits.toolExecutionBudgetMs() <= 0 || total <= limits.toolExecutionBudgetMs();
    }

    public boolean tryRetry() {
        return retries.incrementAndGet() <= limits.maxRetries();
    }

    public boolean approvalAllowed(long waitMs) {
        long duration = Math.max(0, waitMs);
        if (limits.approvalTimeoutMs() > 0 && duration > limits.approvalTimeoutMs()) return false;
        long total = approvalTimeMs.addAndGet(duration);
        return limits.approvalTotalBudgetMs() <= 0 || total <= limits.approvalTotalBudgetMs();
    }

    /** Returns the maximum wait allowed for the next approval request. */
    public long approvalWaitTimeoutMs(long fallbackMs) {
        long timeout = Math.max(0, fallbackMs);
        if (limits.approvalTimeoutMs() > 0) {
            timeout = timeout <= 0 ? limits.approvalTimeoutMs()
                    : Math.min(timeout, limits.approvalTimeoutMs());
        }
        if (limits.approvalTotalBudgetMs() > 0) {
            long remaining = limits.approvalTotalBudgetMs() - approvalTimeMs.get();
            if (remaining <= 0) return 0;
            timeout = timeout <= 0 ? remaining : Math.min(timeout, remaining);
        }
        return timeout;
    }

    public long modelRequestTimeoutMs() { return limits.modelRequestTimeoutMs(); }

    public Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("modelRequests", modelRequests.get());
        result.put("modelTokens", modelTokens.get());
        result.put("toolCalls", toolCalls.get());
        result.put("toolExecutionMs", toolTimeMs.get());
        result.put("retries", retries.get());
        result.put("approvalTimeMs", approvalTimeMs.get());
        result.put("modelBudgetExceeded", limits.modelTokenBudget() > 0 && modelTokens.get() > limits.modelTokenBudget());
        result.put("toolBudgetExceeded", limits.toolExecutionBudgetMs() > 0 && toolTimeMs.get() > limits.toolExecutionBudgetMs());
        return result;
    }
}
