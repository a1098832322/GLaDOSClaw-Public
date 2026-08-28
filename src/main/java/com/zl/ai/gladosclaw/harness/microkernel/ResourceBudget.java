package com.zl.ai.gladosclaw.harness.microkernel;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 微内核资源预算：token 上限 + 时间上限。
 */
public class ResourceBudget {

    private final long tokenBudget;
    private final long maxTimeMs;
    private final long startTime;
    private final AtomicLong tokensUsed = new AtomicLong(0);
    private final AtomicLong tokensReserved = new AtomicLong(0);
    private final AtomicLong tokensReleased = new AtomicLong(0);
    private volatile boolean blocked;

    public ResourceBudget(long tokenBudget, long maxTimeMs) {
        this.tokenBudget = tokenBudget;
        this.maxTimeMs = maxTimeMs;
        this.startTime = System.currentTimeMillis();
    }

    /** 尝试消耗 tokens，超限则置 blocked 并返回 false */
    public boolean tryConsume(long tokens) {
        if (tokens <= 0) return true;
        long reservation = reserve(tokens);
        if (reservation < 0) return false;
        settle(reservation, tokens);
        return !blocked;
    }

    /** Atomically reserves capacity for a task before it starts using the model. */
    public long reserve(long estimatedTokens) {
        if (estimatedTokens <= 0) estimatedTokens = 1;
        if (tokenBudget <= 0) return estimatedTokens;
        while (true) {
            long used = tokensUsed.get();
            long reserved = tokensReserved.get();
            if (used > tokenBudget
                    || reserved > tokenBudget - used
                    || estimatedTokens > tokenBudget - used - reserved) {
                blocked = true;
                return -1;
            }
            if (tokensReserved.compareAndSet(reserved, reserved + estimatedTokens)) {
                return estimatedTokens;
            }
        }
    }

    /** Settles a reservation with actual usage and releases the unused remainder. */
    public void settle(long reservedTokensForTask, long actualTokens) {
        if (reservedTokensForTask < 0) return;
        long actual = Math.max(0, actualTokens);
        if (tokenBudget > 0) {
            while (true) {
                long current = tokensReserved.get();
                long release = Math.min(reservedTokensForTask, current);
                if (tokensReserved.compareAndSet(current, current - release)) break;
            }
        }
        long unused = Math.max(0, reservedTokensForTask - actual);
        tokensReleased.addAndGet(unused);
        long now = tokensUsed.addAndGet(actual);
        if (tokenBudget > 0 && now >= tokenBudget) blocked = true;
    }

    public boolean isExhausted() {
        if (tokenBudget > 0 && tokensUsed.get() >= tokenBudget) return true;
        if (maxTimeMs > 0 && (System.currentTimeMillis() - startTime) >= maxTimeMs) return true;
        return false;
    }

    public boolean isBlocked() { return blocked; }
    public long getTokensUsed() { return tokensUsed.get(); }
    public long getTokenBudget() { return tokenBudget; }
    public long getTokensReserved() { return tokensReserved.get(); }
    public long getTokensReleased() { return tokensReleased.get(); }
}
