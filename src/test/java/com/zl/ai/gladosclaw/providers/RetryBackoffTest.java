package com.zl.ai.gladosclaw.providers;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流式重试退避（需求 §7.2 / §13）。
 *
 * <p>本地退避指数增长并封顶；{@code Retry-After} 优先但有 60 秒硬上限——
 * 任何配置都不能让请求线程被上游建议值无限阻塞。</p>
 */
@DisplayName("流式重试退避计算")
class RetryBackoffTest {

    @Test
    @DisplayName("无抖动时按 base * 2^(n-1) 指数增长")
    void exponentialGrowthWithoutJitter() {
        RetryBackoff backoff = new RetryBackoff(100L, 10_000L, false);

        assertEquals(100L, backoff.delayFor(1, null), "第 1 次重试 = base");
        assertEquals(200L, backoff.delayFor(2, null));
        assertEquals(400L, backoff.delayFor(3, null));
        assertEquals(800L, backoff.delayFor(4, null));
        assertEquals(1600L, backoff.delayFor(5, null));
    }

    @Test
    @DisplayName("增长封顶于 maxDelayMs，不会无限翻倍")
    void growthIsCappedAtMaxDelay() {
        RetryBackoff backoff = new RetryBackoff(100L, 1000L, false);

        assertEquals(800L, backoff.delayFor(4, null));
        assertEquals(1000L, backoff.delayFor(5, null), "raw=1600 应被压到上限 1000");
        assertEquals(1000L, backoff.delayFor(9, null));
        assertEquals(1000L, backoff.delayFor(30, null), "极大次数也不得超过上限");
        assertEquals(1000L, backoff.delayFor(200, null), "指数位移必须被钳制，不能溢出成负数");
    }

    @Test
    @DisplayName("retryAttempt <= 0 等价于第一次重试（不得为负或 0 延迟）")
    void nonPositiveAttemptUsesBaseDelay() {
        RetryBackoff backoff = new RetryBackoff(250L, 1000L, false);

        assertEquals(250L, backoff.delayFor(0, null));
        assertEquals(250L, backoff.delayFor(-3, null));
    }

    @Test
    @DisplayName("抖动落在 [0.9, 1.1) × 封顶值区间内（四舍五入后含右端点）")
    void jitterStaysWithinBand() {
        RetryBackoff backoff = new RetryBackoff(1000L, 1000L, true);

        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (int i = 0; i < 400; i++) {
            long delay = backoff.delayFor(1, null);
            assertTrue(delay >= 900L && delay <= 1100L,
                    "抖动必须落在 [900, 1100] 内，实际: " + delay);
            min = Math.min(min, delay);
            max = Math.max(max, delay);
        }
        assertTrue(max - min > 0, "抖动应当真的产生差异，而不是恒定值");
    }

    @Test
    @DisplayName("抖动后仍不低于 1ms（不会算出 0 或负数）")
    void jitterNeverProducesNonPositiveDelay() {
        RetryBackoff backoff = new RetryBackoff(1L, 1L, true);

        for (int i = 0; i < 200; i++) {
            assertTrue(backoff.delayFor(1, null) >= 1L);
        }
    }

    @Test
    @DisplayName("Retry-After 优先于本地指数退避，即使超过 maxDelayMs")
    void retryAfterTakesPrecedenceOverLocalBackoff() {
        RetryBackoff backoff = new RetryBackoff(100L, 1000L, false);

        assertEquals(5000L, backoff.delayFor(1, 5000L),
                "Provider 建议值优先于本地上限（上限只用于本地退避）");
        assertEquals(1500L, backoff.delayFor(9, 1500L), "Retry-After 存在时不看次数");
    }

    @Test
    @DisplayName("Retry-After 被 60 秒硬顶，异常大的建议值不得无限阻塞")
    void retryAfterIsHardCappedAtSixtySeconds() {
        RetryBackoff backoff = new RetryBackoff(100L, 1000L, false);

        assertEquals(RetryBackoff.RETRY_AFTER_MAX_MS, backoff.delayFor(1, 600_000L));
        assertEquals(60_000L, RetryBackoff.RETRY_AFTER_MAX_MS, "决策值就是 60 秒");
        assertEquals(RetryBackoff.RETRY_AFTER_MAX_MS, backoff.delayFor(1, Long.MAX_VALUE));
    }

    @Test
    @DisplayName("Retry-After = 0 立即返回 0（不等待）")
    void zeroRetryAfterReturnsImmediately() {
        RetryBackoff backoff = new RetryBackoff(100L, 1000L, true);

        assertEquals(0L, backoff.delayFor(1, 0L));
        assertEquals(0L, backoff.delayFor(5, 0L), "抖动不得把 0 变成正数");
    }

    @Test
    @DisplayName("负的 Retry-After 视为未提供，回落到本地退避")
    void negativeRetryAfterFallsBackToLocalBackoff() {
        RetryBackoff backoff = new RetryBackoff(200L, 1000L, false);

        assertEquals(200L, backoff.delayFor(1, -1L));
    }

    @Test
    @DisplayName("构造参数被收口：base 至少 1ms，max 不小于 base")
    void constructorClampsInputs() {
        RetryBackoff degenerate = new RetryBackoff(0L, 0L, false);

        assertTrue(degenerate.delayFor(1, null) >= 1L, "base 0 会被钳到 1ms");
        assertEquals(1L, degenerate.delayFor(1, null));

        RetryBackoff inverted = new RetryBackoff(1000L, 10L, false);
        assertEquals(1000L, inverted.delayFor(1, null), "max < base 时按 base 收口");
    }

    @Test
    @DisplayName("默认配置的退避器：base=500ms、max=10s")
    void defaultsBackoffUsesConfiguredValues() {
        RetryBackoff backoff = StreamRecoveryConfig.defaults().backoff();

        long first = backoff.delayFor(1, null);
        assertTrue(first >= 450L && first <= 550L, "默认 base 500ms 加抖动，实际: " + first);
    }
}
