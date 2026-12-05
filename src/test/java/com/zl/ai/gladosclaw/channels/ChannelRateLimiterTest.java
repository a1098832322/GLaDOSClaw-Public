package com.zl.ai.gladosclaw.channels;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-CH-R03：渠道限流窗口边界、冷却、key 隔离与有界状态。 */
class ChannelRateLimiterTest {

    private static final ChannelRateLimiter.Limits LIMITS =
            new ChannelRateLimiter.Limits(3, 2, 60);
    /** 不启用突发窗口的纯分钟额度限制。 */
    private static final ChannelRateLimiter.Limits MINUTE_ONLY =
            new ChannelRateLimiter.Limits(3, 0, 60);

    @Test
    void allowsUpToPerMinuteLimitThenDenies() {
        ChannelRateLimiter limiter = new ChannelRateLimiter();
        String key = "limit|telegram|sender:u-1";
        long now = 1_000_000L;

        assertTrue(limiter.check(key, MINUTE_ONLY, now).allowed());
        assertTrue(limiter.check(key, MINUTE_ONLY, now + 1_000).allowed());
        assertTrue(limiter.check(key, MINUTE_ONLY, now + 2_000).allowed());

        ChannelRateLimiter.Decision denied = limiter.check(key, MINUTE_ONLY, now + 3_000);
        assertFalse(denied.allowed());
        assertEquals("rate_limited_per_minute", denied.reason());
    }

    @Test
    void burstWindowTriggersBeforeMinuteQuota() {
        ChannelRateLimiter limiter = new ChannelRateLimiter();
        String key = "limit|telegram|sender:u-2";
        long now = 2_000_000L;
        // burstPer10s = 2：第三条在 10 秒内到达即拒绝（分钟额度 3 尚未用完）
        assertTrue(limiter.check(key, LIMITS, now).allowed());
        assertTrue(limiter.check(key, LIMITS, now + 100).allowed());
        ChannelRateLimiter.Decision burst = limiter.check(key, LIMITS, now + 200);
        assertFalse(burst.allowed());
        assertEquals("rate_limited_burst", burst.reason());
    }

    @Test
    void cooldownDeniesWithoutCountingUntilExpiry() {
        ChannelRateLimiter limiter = new ChannelRateLimiter();
        String key = "limit|telegram|sender:u-3";
        long now = 3_000_000L;
        for (int i = 0; i < 3; i++) limiter.check(key, MINUTE_ONLY, now + i);

        long deniedAt = now + 3_000;
        assertFalse(limiter.check(key, MINUTE_ONLY, deniedAt).allowed());
        // 冷却期内（60s）即使窗口已滑过也拒绝
        long withinCooldown = now + 30_000;
        ChannelRateLimiter.Decision during = limiter.check(key, MINUTE_ONLY, withinCooldown);
        assertFalse(during.allowed());
        assertEquals("rate_limited_cooldown", during.reason());
        // 冷却自首次拒绝（now+3_000）起算 60s，结束且窗口滑出后恢复
        assertTrue(limiter.check(key, MINUTE_ONLY, now + 63_001).allowed());
    }

    @Test
    void keysAreIsolatedAcrossSendersAndChannels() {
        ChannelRateLimiter limiter = new ChannelRateLimiter();
        long now = 4_000_000L;
        String senderA = "limit|telegram|sender:a";
        String senderB = "limit|telegram|sender:b";
        String otherChannel = "limit|discord|sender:a";

        for (int i = 0; i < 3; i++) limiter.check(senderA, LIMITS, now + i);
        assertFalse(limiter.check(senderA, LIMITS, now + 5_000).allowed());
        // 其他发送者、其他渠道不受影响
        assertTrue(limiter.check(senderB, LIMITS, now + 5_000).allowed());
        assertTrue(limiter.check(otherChannel, LIMITS, now + 5_000).allowed());
    }

    @Test
    void noticeThrottleSendsAtMostOncePerCooldown() {
        ChannelRateLimiter limiter = new ChannelRateLimiter();
        String key = "notice|telegram|sender:u-9";
        long now = 5_000_000L;
        assertTrue(limiter.shouldSendNotice(key, 60, now));
        limiter.markNoticeSent(key, now);
        assertFalse(limiter.shouldSendNotice(key, 60, now + 1_000));
        assertFalse(limiter.shouldSendNotice(key, 60, now + 59_000));
        assertTrue(limiter.shouldSendNotice(key, 60, now + 61_000));
    }
}
