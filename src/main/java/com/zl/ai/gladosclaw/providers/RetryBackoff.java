package com.zl.ai.gladosclaw.providers;

import java.util.concurrent.ThreadLocalRandom;

/**
 * 流式重试退避计算（需求 §7.2）。
 *
 * <p>本地退避为指数增长并封顶于 {@code streamRetryMaxDelayMs}，可加抖动；
 * Provider 给出的 {@code Retry-After} 优先，但硬性封顶 {@link #RETRY_AFTER_MAX_MS}
 * （决策：上限 60 秒），且总恢复时限由恢复策略单独把关——任何配置都不能让请求
 * 线程被无限阻塞。</p>
 */
public final class RetryBackoff {

    /** Provider 建议等待的硬上限（需求 §17 决策 5：不超过 60 秒）。 */
    public static final long RETRY_AFTER_MAX_MS = 60_000L;

    private final long baseDelayMs;
    private final long maxDelayMs;
    private final boolean jitter;

    public RetryBackoff(long baseDelayMs, long maxDelayMs, boolean jitter) {
        this.baseDelayMs = Math.max(1L, baseDelayMs);
        this.maxDelayMs = Math.max(this.baseDelayMs, maxDelayMs);
        this.jitter = jitter;
    }

    /**
     * 计算下一次重试前的等待时间。
     *
     * @param retryAttempt 第几次重试（从 1 开始）
     * @param retryAfterMs Provider 建议的等待；null 表示未提供或解析失败
     */
    public long delayFor(int retryAttempt, Long retryAfterMs) {
        if (retryAfterMs != null && retryAfterMs >= 0) {
            // 优先遵循 Provider 建议，但封顶，避免恶意/异常值无限阻塞
            return Math.min(retryAfterMs, RETRY_AFTER_MAX_MS);
        }
        int exponent = Math.min(Math.max(retryAttempt - 1, 0), 16);
        long raw = baseDelayMs * (1L << exponent);
        if (raw <= 0) raw = maxDelayMs;
        long capped = Math.min(raw, maxDelayMs);
        if (!jitter) return capped;
        // 抖动区间 [0.9, 1.1)
        double factor = 0.9 + ThreadLocalRandom.current().nextDouble() * 0.2;
        return Math.max(1L, Math.round(capped * factor));
    }
}
