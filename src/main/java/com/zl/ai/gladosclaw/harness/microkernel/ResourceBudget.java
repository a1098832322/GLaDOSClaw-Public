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
    private volatile boolean blocked;

    public ResourceBudget(long tokenBudget, long maxTimeMs) {
        this.tokenBudget = tokenBudget;
        this.maxTimeMs = maxTimeMs;
        this.startTime = System.currentTimeMillis();
    }

    /** 尝试消耗 tokens，超限则置 blocked 并返回 false */
    public boolean tryConsume(long tokens) {
        if (tokens <= 0) return true;
        long now = tokensUsed.addAndGet(tokens);
        if (tokenBudget > 0 && now >= tokenBudget) {
            blocked = true;
        }
        return !blocked;
    }

    public boolean isExhausted() {
        if (tokenBudget > 0 && tokensUsed.get() >= tokenBudget) return true;
        if (maxTimeMs > 0 && (System.currentTimeMillis() - startTime) >= maxTimeMs) return true;
        return false;
    }

    public boolean isBlocked() { return blocked; }
    public long getTokensUsed() { return tokensUsed.get(); }
    public long getTokenBudget() { return tokenBudget; }
}
