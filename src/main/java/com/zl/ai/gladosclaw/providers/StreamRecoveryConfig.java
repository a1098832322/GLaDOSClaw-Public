package com.zl.ai.gladosclaw.providers;

/**
 * Provider 级流式恢复配置（需求 §9）。
 *
 * <p>由 {@code ProvidersConfig.ProviderConfig} 的字段解析而来；默认值采用比 Codex
 * 更保守的副作用策略：只用于首输出前的安全重试，自动续写默认关闭，
 * 工具调用与结构化输出始终优先安全。</p>
 */
public record StreamRecoveryConfig(
        Mode mode,
        int maxRetries,
        long baseDelayMs,
        long maxDelayMs,
        boolean jitter,
        long maxDurationMs,
        Transport transport,
        long idleTimeoutMs,
        boolean allowTextContinuation,
        int continuationMaxAttempts,
        int networkMaxRetries,
        long networkBaseDelayMs,
        long networkMaxDelayMs) {

    /** Compatibility constructor for callers with an explicit recovery policy. */
    public StreamRecoveryConfig(Mode mode, int maxRetries, long baseDelayMs, long maxDelayMs,
            boolean jitter, long maxDurationMs, Transport transport, long idleTimeoutMs,
            boolean allowTextContinuation, int continuationMaxAttempts) {
        this(mode, maxRetries, baseDelayMs, maxDelayMs, jitter, maxDurationMs, transport,
                idleTimeoutMs, allowTextContinuation, continuationMaxAttempts,
                maxRetries, baseDelayMs, maxDelayMs);
    }

    public RetryBackoff networkBackoff() { return new RetryBackoff(networkBaseDelayMs, networkMaxDelayMs, false); }


    /** 流式恢复主模式（需求 §9.2）。 */
    public enum Mode {
        /** 关闭：任何流式失败都不重试。 */
        DISABLED("disabled"),
        /** 安全模式（默认）：仅首输出前自动重试。 */
        SAFE("safe"),
        /** 续写模式：在安全模式基础上允许纯文本自动续写（需同时开启 allowTextContinuation）。 */
        CONTINUATION("continuation");

        private final String wireValue;

        Mode(String wireValue) {
            this.wireValue = wireValue;
        }

        public String wireValue() {
            return wireValue;
        }

        public static Mode fromWire(String value) {
            if (value == null || value.isBlank()) return SAFE;
            String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
            for (Mode mode : values()) {
                if (mode.wireValue.equals(normalized)) return mode;
            }
            throw new IllegalArgumentException("未知的 streamRecoveryMode：" + value
                    + "（只允许 disabled/safe/continuation）");
        }
    }

    /** 传输偏好（需求 §8.1）。 */
    public enum Transport {
        AUTO("auto"),
        HTTP1("http1"),
        HTTP2("http2");

        private final String wireValue;

        Transport(String wireValue) {
            this.wireValue = wireValue;
        }

        public String wireValue() {
            return wireValue;
        }

        public static Transport fromWire(String value) {
            if (value == null || value.isBlank()) return AUTO;
            String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
            for (Transport transport : values()) {
                if (transport.wireValue.equals(normalized)) return transport;
            }
            throw new IllegalArgumentException("未知的 streamTransport：" + value
                    + "（只允许 auto/http1/http2）");
        }
    }

    // 默认值（需求 §9.2/§9.3；业务重试次数取 5，网络错误使用独立预算）
    public static final int DEFAULT_MAX_RETRIES = 5;
    public static final long DEFAULT_BASE_DELAY_MS = 500L;
    public static final long DEFAULT_MAX_DELAY_MS = 10_000L;
    public static final long DEFAULT_MAX_DURATION_MS = 60_000L;
    public static final long DEFAULT_IDLE_TIMEOUT_MS = 300_000L;
    public static final int DEFAULT_CONTINUATION_MAX_ATTEMPTS = 1;

    /** 默认配置：safe + 5 次业务重试 + 抖动 + auto 传输。 */
    public static StreamRecoveryConfig defaults() {
        return new StreamRecoveryConfig(Mode.SAFE, DEFAULT_MAX_RETRIES, DEFAULT_BASE_DELAY_MS,
                DEFAULT_MAX_DELAY_MS, true, DEFAULT_MAX_DURATION_MS, Transport.AUTO,
                DEFAULT_IDLE_TIMEOUT_MS, false, DEFAULT_CONTINUATION_MAX_ATTEMPTS, 5, 5_000L, 60_000L);
    }

    /** 关闭流式恢复：探测、审计等"一次点击只允许一次上游请求"的场景使用。 */
    public static StreamRecoveryConfig disabled() {
        StreamRecoveryConfig defaults = defaults();
        return new StreamRecoveryConfig(Mode.DISABLED, 0, defaults.baseDelayMs(), defaults.maxDelayMs(),
                defaults.jitter(), defaults.maxDurationMs(), defaults.transport(),
                defaults.idleTimeoutMs(), false, 0);
    }

    /** 是否允许自动重试（disabled 模式一律不重试）。 */
    public boolean retriesEnabled() {
        return mode != Mode.DISABLED && maxRetries > 0;
    }

    /** 是否允许纯文本自动续写（需同时满足模式与开关）。 */
    public boolean textContinuationEnabled() {
        return mode == Mode.CONTINUATION && allowTextContinuation && continuationMaxAttempts > 0;
    }

    /** 退避计算器。 */
    public RetryBackoff backoff() {
        return new RetryBackoff(baseDelayMs, maxDelayMs, jitter);
    }
}
