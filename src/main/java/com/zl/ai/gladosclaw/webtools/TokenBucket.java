package com.zl.ai.gladosclaw.webtools;

import java.util.function.LongSupplier;

/**
 * 本地令牌桶限流器。
 *
 * <p>语义：超出 QPS 时<b>排队等待</b>而不是失败（需求 §7.3 / 验收标准）。每个
 * provider（描述符）一个实例；内网请求使用更严格的 1 QPS 实例。</p>
 *
 * <p>{@link #acquire()} 为 {@code synchronized}，等待期间释放锁，其他线程可继续
 * 补充令牌。线程被中断时恢复中断标记并直接返回（不抛失败）。</p>
 *
 * <p>时钟通过 {@link LongSupplier} 注入（默认 {@link System#nanoTime()}），便于
 * 单元测试确定性地验证 burst / qps 行为。</p>
 */
public final class TokenBucket {

    private final double capacity;
    /** 每纳秒补充的令牌数。 */
    private final double refillPerNano;
    private final LongSupplier nanoTime;

    private double tokens;
    private long lastRefillNanos;

    public TokenBucket(int qps, int burst) {
        this(qps, burst, System::nanoTime);
    }

    public TokenBucket(int qps, int burst, LongSupplier nanoTime) {
        int safeQps = Math.max(1, qps);
        int safeBurst = Math.max(1, burst);
        this.capacity = safeBurst;
        this.refillPerNano = safeQps / 1_000_000_000.0d;
        this.tokens = safeBurst;
        this.nanoTime = nanoTime == null ? System::nanoTime : nanoTime;
        this.lastRefillNanos = this.nanoTime.getAsLong();
    }

    /**
     * 获取一个令牌；不足时等待到可获取为止。
     */
    public synchronized void acquire() {
        while (true) {
            refill();
            if (tokens >= 1.0d) {
                tokens -= 1.0d;
                return;
            }
            long waitNanos = (long) Math.ceil((1.0d - tokens) / refillPerNano);
            long millis = waitNanos / 1_000_000L;
            int nanos = (int) (waitNanos % 1_000_000L);
            try {
                wait(Math.max(1L, millis), nanos);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 当前可用令牌数（先按注入时钟补充）；供确定性测试与诊断使用。 */
    synchronized double availableTokens() {
        refill();
        return tokens;
    }

    private void refill() {
        long now = nanoTime.getAsLong();
        long elapsed = now - lastRefillNanos;
        if (elapsed > 0) {
            tokens = Math.min(capacity, tokens + elapsed * refillPerNano);
            lastRefillNanos = now;
        }
    }
}
