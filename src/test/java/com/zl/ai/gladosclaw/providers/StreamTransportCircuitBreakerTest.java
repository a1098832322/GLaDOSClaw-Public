package com.zl.ai.gladosclaw.providers;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 传输方式短期熔断（需求 §4.2 P2.2 / §8.4）。
 *
 * <p>连续本地传输失败达到阈值后，auto 模式改走 HTTP/1.1，避免每个 turn 重复踩同一失败路径；
 * 但显式配置的传输方式（管理员意图）不被熔断改写。</p>
 */
@DisplayName("传输方式熔断")
class StreamTransportCircuitBreakerTest {

    private static final StreamRecoveryConfig.Transport AUTO = StreamRecoveryConfig.Transport.AUTO;
    private static final StreamRecoveryConfig.Transport HTTP1 = StreamRecoveryConfig.Transport.HTTP1;
    private static final StreamRecoveryConfig.Transport HTTP2 = StreamRecoveryConfig.Transport.HTTP2;

    @Test
    @DisplayName("阈值之前不熔断：2 次失败仍是 auto")
    void belowThresholdStaysAuto() {
        StreamTransportCircuitBreaker breaker = new StreamTransportCircuitBreaker();

        breaker.recordTransportFailure("http2");
        breaker.recordTransportFailure("http2");

        assertFalse(breaker.isOpen("http2"), "2 次未达阈值");
        assertEquals(AUTO, breaker.preferredTransport(AUTO));
        assertEquals(3, StreamTransportCircuitBreaker.FAILURE_THRESHOLD, "阈值决策值为 3");
    }

    @Test
    @DisplayName("连续 3 次失败 → 熔断，auto 改走 HTTP/1.1")
    void threeConsecutiveFailuresOpenBreaker() {
        StreamTransportCircuitBreaker breaker = new StreamTransportCircuitBreaker();

        breaker.recordTransportFailure("http2");
        breaker.recordTransportFailure("http2");
        assertFalse(breaker.isOpen("http2"));

        breaker.recordTransportFailure("http2");

        assertTrue(breaker.isOpen("http2"), "第 3 次失败必须熔断");
        assertEquals(HTTP1, breaker.preferredTransport(AUTO), "auto 模式应改用 HTTP/1.1");
    }

    @Test
    @DisplayName("熔断后成功一次 → 计数清零并关闭熔断")
    void successClosesBreaker() {
        StreamTransportCircuitBreaker breaker = new StreamTransportCircuitBreaker();
        for (int i = 0; i < 3; i++) breaker.recordTransportFailure("http2");
        assertTrue(breaker.isOpen("http2"));

        breaker.recordSuccess("http2");

        assertFalse(breaker.isOpen("http2"), "成功必须恢复健康状态");
        assertEquals(AUTO, breaker.preferredTransport(AUTO));
    }

    @Test
    @DisplayName("成功会清零连续计数：失败 2 次 + 成功 + 失败 2 次 仍不熔断")
    void successResetsConsecutiveCounter() {
        StreamTransportCircuitBreaker breaker = new StreamTransportCircuitBreaker();

        breaker.recordTransportFailure("http2");
        breaker.recordTransportFailure("http2");
        breaker.recordSuccess("http2");
        breaker.recordTransportFailure("http2");
        breaker.recordTransportFailure("http2");

        assertFalse(breaker.isOpen("http2"), "必须是「连续」失败，中间成功要清零");
    }

    @Test
    @DisplayName("显式 http1 / http2 配置不被熔断改写（管理员意图优先）")
    void explicitTransportIsNeverRewritten() {
        StreamTransportCircuitBreaker breaker = new StreamTransportCircuitBreaker();
        for (int i = 0; i < 5; i++) breaker.recordTransportFailure("http2");
        assertTrue(breaker.isOpen("http2"));

        assertEquals(HTTP2, breaker.preferredTransport(HTTP2),
                "显式要求 HTTP/2 时不因熔断改协议");
        assertEquals(HTTP1, breaker.preferredTransport(HTTP1),
                "显式要求 HTTP/1.1 时保持 HTTP/1.1");
    }

    @Test
    @DisplayName("按传输方式分别计数：http1 的失败不会熔断 http2")
    void countersArePerTransport() {
        StreamTransportCircuitBreaker breaker = new StreamTransportCircuitBreaker();

        for (int i = 0; i < 5; i++) breaker.recordTransportFailure("http1");

        assertTrue(breaker.isOpen("http1"));
        assertFalse(breaker.isOpen("http2"), "另一个传输方式的健康状态不受影响");
        assertEquals(AUTO, breaker.preferredTransport(AUTO),
                "熔断的是 http1，auto 本来就优先 http2，无需改写");
    }

    @Test
    @DisplayName("未记录过的传输方式视为健康")
    void unknownTransportIsHealthy() {
        StreamTransportCircuitBreaker breaker = new StreamTransportCircuitBreaker();

        assertFalse(breaker.isOpen("http2"));
        assertFalse(breaker.isOpen("never-seen"));
        assertEquals(AUTO, breaker.preferredTransport(AUTO));
    }

    @Test
    @DisplayName("冷却时间为 5 分钟（决策值），冷却后自动半开放行探测")
    void cooldownIsFiveMinutes() {
        assertEquals(300_000L, StreamTransportCircuitBreaker.COOLDOWN_MS);
    }

    @Test
    @DisplayName("快照暴露按传输方式的连续失败数与熔断状态，不含用户/会话标识")
    void snapshotIsSafeAndStructured() {
        StreamTransportCircuitBreaker breaker = new StreamTransportCircuitBreaker();
        breaker.recordTransportFailure("http2");
        breaker.recordTransportFailure("http2");

        Map<String, Object> snapshot = breaker.snapshot();

        assertEquals(1, snapshot.size(), "只应出现被记录过的传输方式");
        @SuppressWarnings("unchecked")
        Map<String, Object> http2 = (Map<String, Object>) snapshot.get("http2");
        assertEquals(2, http2.get("consecutive_failures"));
        assertEquals(false, http2.get("open"));

        breaker.recordTransportFailure("http2");
        @SuppressWarnings("unchecked")
        Map<String, Object> opened = (Map<String, Object>) breaker.snapshot().get("http2");
        assertEquals(3, opened.get("consecutive_failures"));
        assertEquals(true, opened.get("open"));
    }

    @Test
    @DisplayName("半开探测：冷却到期后同一时刻只放行一个探测者，其余继续 HTTP/1.1（§9.2 方案 E）")
    void halfOpenSingleProbe() {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        StreamTransportCircuitBreaker breaker = new StreamTransportCircuitBreaker(now::get);
        for (int i = 0; i < 3; i++) breaker.recordTransportFailure("http2");
        assertTrue(breaker.isOpen("http2"));

        // 冷却到期
        now.set(1_000_000L + StreamTransportCircuitBreaker.COOLDOWN_MS + 1);
        assertFalse(breaker.isOpen("http2"), "冷却到期后不再处于 OPEN");

        // 第一个探测者获得探测权，第二个被拒
        assertTrue(breaker.shouldProbeHttp2(), "第一个请求应获得半开探测权");
        assertFalse(breaker.shouldProbeHttp2(), "探测进行中第二个请求不得再探测");
        // 探测期间非探测请求走 HTTP/1.1
        assertTrue(breaker.isHalfOpen("http2"));
        assertEquals(HTTP1, breaker.preferredTransport(AUTO));

        // 探测成功 → CLOSED，恢复 auto
        breaker.recordSuccess("http2");
        assertFalse(breaker.isHalfOpen("http2"));
        assertEquals(AUTO, breaker.preferredTransport(AUTO));
    }

    @Test
    @DisplayName("半开探测失败 → 重新熔断并刷新冷却")
    void halfOpenProbeFailureReopens() {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        StreamTransportCircuitBreaker breaker = new StreamTransportCircuitBreaker(now::get);
        for (int i = 0; i < 3; i++) breaker.recordTransportFailure("http2");
        assertTrue(breaker.isOpen("http2"));

        now.set(1_000_000L + StreamTransportCircuitBreaker.COOLDOWN_MS + 1);
        assertTrue(breaker.shouldProbeHttp2());
        breaker.recordTransportFailure("http2");  // 探测失败

        assertFalse(breaker.isHalfOpen("http2"), "探测失败后半开状态结束");
        assertTrue(breaker.isOpen("http2"), "探测失败必须重新熔断");
        assertEquals(HTTP1, breaker.preferredTransport(AUTO));
    }

    @Test
    @DisplayName("transportKey 映射：HTTP1 → http1，其余 → http2")
    void transportKeyMapping() {
        assertEquals("http1", StreamTransportCircuitBreaker.transportKey(HTTP1));
        assertEquals("http2", StreamTransportCircuitBreaker.transportKey(HTTP2));
        assertEquals("http2", StreamTransportCircuitBreaker.transportKey(AUTO),
                "auto 下的主通道是 HTTP/2");
    }

    @Test
    @DisplayName("成功记录不会为未出现过的传输方式创建状态（快照保持干净）")
    void successOnUnknownTransportIsNoop() {
        StreamTransportCircuitBreaker breaker = new StreamTransportCircuitBreaker();

        breaker.recordSuccess("http2");

        assertTrue(breaker.snapshot().isEmpty(), "没有失败过的传输方式不该出现在快照里");
        assertFalse(breaker.isOpen("http2"));
    }
}
