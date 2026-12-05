package com.zl.ai.gladosclaw.providers;

/**
 * 一次逻辑流式请求的恢复状态（需求 §5.1：同一 requestId，独立 attempt）。
 *
 * <p>记录已用重试次数、已等待总时长、当前传输方式与是否已尝试过 HTTP/1.1 回退，
 * 供 {@link StreamRecoveryPolicy} 判断预算与回退资格。</p>
 */
public final class StreamRecoveryState {

    private final long recoveryStartedAtMs;
    private long firstFailureAtMs;
    private int attempts;          // 已发起的物理请求次数（首次为 1）
    private int networkRetriesDone;
    private int retriesDone;       // 已消耗的自动重试次数
    private long waitedMs;         // 累计退避等待
    private boolean transportFallbackUsed;

    private final java.util.function.LongSupplier clock;

    public StreamRecoveryState() {
        this(System::currentTimeMillis);
    }

    StreamRecoveryState(java.util.function.LongSupplier clock) {
        this.clock = clock;
        this.recoveryStartedAtMs = clock.getAsLong();
    }

    void recordAttempt() {
        attempts++;
    }

    void recordRetry(long delayMs) {
        retriesDone++;
        waitedMs += Math.max(0, delayMs);
    }

    void recordNetworkRetry(long delayMs) {
        networkRetriesDone++;
        waitedMs += Math.max(0, delayMs);
    }

    public int networkRetriesDone() { return networkRetriesDone; }
    public int totalRetriesDone() { return retriesDone + networkRetriesDone; }

    void recordTransportFallback() {
        transportFallbackUsed = true;
    }

    public int attempts() {
        return attempts;
    }

    public int retriesDone() {
        return retriesDone;
    }

    public long waitedMs() {
        return waitedMs;
    }

    public boolean transportFallbackUsed() {
        return transportFallbackUsed;
    }

    /** 从首次请求开始算起的恢复耗时（含退避等待与实际请求时间）。 */
    public long elapsedMs() {
        return clock.getAsLong() - recoveryStartedAtMs;
    }

    public long remainingDurationMs(long maxDurationMs) {
        return Math.max(0, maxDurationMs - recoveryElapsedMs());
    }

    private long recoveryElapsedMs() {
        return firstFailureAtMs == 0 ? 0 : Math.max(0, clock.getAsLong() - firstFailureAtMs);
    }

    /** 从首次失败开始计恢复预算，长时间正常思考不能提前耗尽重连额度。 */
    public boolean exceedsDurationBudget(long maxDurationMs, long nextDelayMs) {
        if (firstFailureAtMs == 0) firstFailureAtMs = clock.getAsLong();
        return Math.max(0, nextDelayMs) >= remainingDurationMs(maxDurationMs);
    }
}
