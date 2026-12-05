package com.zl.ai.gladosclaw.webtools;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link TokenBucket} 的确定性 burst / qps 行为。
 *
 * <p>通过注入时钟避免真实等待；所有 acquire 都保持在 burst 内。</p>
 */
class TokenBucketTest {

    @Test
    void initialBurstIsImmediatelyAvailable() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        TokenBucket bucket = new TokenBucket(2, 3, clock::get);

        assertEquals(3.0, bucket.availableTokens(), 1e-6);

        bucket.acquire();
        bucket.acquire();
        bucket.acquire();

        assertEquals(0.0, bucket.availableTokens(), 1e-6);
    }

    @Test
    void refillsAtConfiguredQpsAndCapsAtBurst() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        TokenBucket bucket = new TokenBucket(2, 3, clock::get);

        bucket.acquire();
        bucket.acquire();
        bucket.acquire();
        assertEquals(0.0, bucket.availableTokens(), 1e-6);

        // 0.5 秒 @ 2 QPS → 1 个令牌
        clock.addAndGet(500_000_000L);
        assertEquals(1.0, bucket.availableTokens(), 1e-6);
        bucket.acquire();
        assertEquals(0.0, bucket.availableTokens(), 1e-6);

        // 2 秒 @ 2 QPS → 4 个，但 burst=3 封顶
        clock.addAndGet(2_000_000_000L);
        assertEquals(3.0, bucket.availableTokens(), 1e-6);
    }

    @Test
    void oneQpsOneBurstWaitsForFullSecond() {
        AtomicLong clock = new AtomicLong(0L);
        TokenBucket bucket = new TokenBucket(1, 1, clock::get);

        bucket.acquire();
        assertEquals(0.0, bucket.availableTokens(), 1e-6);

        clock.addAndGet(999_000_000L);
        assertEquals(0.999, bucket.availableTokens(), 1e-6);

        clock.addAndGet(1_000_000L);
        assertEquals(1.0, bucket.availableTokens(), 1e-6);
    }
}
