package com.zl.ai.gladosclaw.providers;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 传输方式短期熔断（需求 §4.2 P2.2 / §8.4 借鉴 Codex；§9.2 方案 E 三态半开）。
 *
 * <p>当某个传输方式（HTTP/2）在短时间内连续出现本地传输层失败时，把它标记为
 * 不健康，后续 turn 直接改用另一个传输方式，避免每个 turn 都重复踩同一个失败路径；
 * 冷却期结束后放行<b>一次</b>探测（半开，CAS 保证同一时刻至多一个探测者），
 * 成功即恢复 CLOSED，失败重新 OPEN 并刷新冷却。</p>
 *
 * <p>状态机：CLOSED → OPEN（连续失败达阈值）→ HALF_OPEN（冷却到期、单探测）→
 * CLOSED（探测成功）或 OPEN（探测失败）。只按传输方式计数，不含用户/会话标识。</p>
 */
public final class StreamTransportCircuitBreaker {

    /** 连续失败达到该次数即熔断。 */
    public static final int FAILURE_THRESHOLD = 3;
    /** 熔断冷却时间：之后放行一次探测。 */
    public static final long COOLDOWN_MS = 300_000L;

    private static final String HTTP2 = "http2";
    private static final String HTTP1 = "http1";

    private static final class State {
        int consecutiveFailures;
        long openedAtMs;
        /** 半开探测进行中：冷却到期后已放行一个探测者（同一时刻至多一个）。 */
        boolean halfOpenProbeInFlight;
    }

    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public StreamTransportCircuitBreaker() {
        this(System::currentTimeMillis);
    }

    /** 测试注入时钟（方案 E 第 3 点：避免等待真实 5 分钟）。 */
    StreamTransportCircuitBreaker(LongSupplier clock) {
        this.clock = clock;
    }

    /** 该传输方式当前是否处于熔断（OPEN，冷却期内不可用）。 */
    public boolean isOpen(String transport) {
        State state = states.get(transport);
        if (state == null || state.openedAtMs == 0) return false;
        return clock.getAsLong() - state.openedAtMs < COOLDOWN_MS;
    }

    /** 是否处于半开（冷却已到期、探测放行中）。 */
    public boolean isHalfOpen(String transport) {
        State state = states.get(transport);
        return state != null && state.halfOpenProbeInFlight;
    }

    /**
     * 决定本次逻辑请求是否作为 HTTP/2 的半开探测（需求 §9.2 方案 E）。
     * 冷却到期后同一时刻只放行一个探测者，其余请求继续 HTTP/1.1。
     */
    public boolean shouldProbeHttp2() {
        State state = states.get(HTTP2);
        if (state == null || state.openedAtMs == 0) return false;
        synchronized (state) {
            if (state.openedAtMs == 0) return false;
            if (clock.getAsLong() - state.openedAtMs < COOLDOWN_MS) return false;
            if (state.halfOpenProbeInFlight) return false;
            state.halfOpenProbeInFlight = true;
            return true;
        }
    }

    /** 记录一次本地传输层失败；达到阈值即打开熔断；半开探测失败则重新熔断。 */
    public void recordTransportFailure(String transport) {
        State state = states.computeIfAbsent(transport, key -> new State());
        synchronized (state) {
            if (state.halfOpenProbeInFlight) {
                // 半开探测失败：回到 OPEN 并刷新冷却时间
                state.halfOpenProbeInFlight = false;
                state.openedAtMs = clock.getAsLong();
                state.consecutiveFailures = FAILURE_THRESHOLD;
                return;
            }
            state.consecutiveFailures++;
            if (state.consecutiveFailures >= FAILURE_THRESHOLD) {
                state.openedAtMs = clock.getAsLong();
            }
        }
    }

    /** 记录一次成功：清零计数并关闭熔断（半开探测成功即恢复 CLOSED）。 */
    public void recordSuccess(String transport) {
        State state = states.get(transport);
        if (state == null) return;
        synchronized (state) {
            state.consecutiveFailures = 0;
            state.openedAtMs = 0;
            state.halfOpenProbeInFlight = false;
        }
    }

    /**
     * 按配置与熔断状态给出本次应使用的传输方式。
     *
     * <p>只在 {@code auto} 模式下调整：HTTP/2 熔断或半开探测期间改用 HTTP/1.1；
     * 显式配置的传输方式不被熔断改写（管理员意图优先），但仍会记录健康状态。</p>
     */
    public StreamRecoveryConfig.Transport preferredTransport(StreamRecoveryConfig.Transport configured) {
        if (configured != StreamRecoveryConfig.Transport.AUTO) return configured;
        return (isOpen(HTTP2) || isHalfOpen(HTTP2))
                ? StreamRecoveryConfig.Transport.HTTP1 : configured;
    }

    /** 熔断状态快照（诊断/统计用）。 */
    public Map<String, Object> snapshot() {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, State> entry : states.entrySet()) {
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("consecutive_failures", entry.getValue().consecutiveFailures);
            item.put("open", isOpen(entry.getKey()));
            item.put("half_open", isHalfOpen(entry.getKey()));
            result.put(entry.getKey(), item);
        }
        return result;
    }

    static String transportKey(StreamRecoveryConfig.Transport transport) {
        return transport == StreamRecoveryConfig.Transport.HTTP1 ? HTTP1 : HTTP2;
    }
}
