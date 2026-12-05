package com.zl.ai.gladosclaw.providers;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 流式恢复指标（需求 §12.4）。
 *
 * <p>按"指标名 + 安全标签"计数：标签只允许 Provider 名、失败类别、传输方式等
 * 非敏感值，绝不含会话原文、用户明文或请求体。生产部署可将 {@link #snapshot()}
 * 导出到现有指标系统；当前以结构化日志与 API 快照形式提供。</p>
 */
public final class StreamRecoveryMetrics {

    /** 按 Provider 名共享的指标实例：Provider 实例会随热重载重建，指标必须跨实例累积。 */
    private static final Map<String, StreamRecoveryMetrics> REGISTRY = new ConcurrentHashMap<>();

    private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
    private final String providerName;
    private final AtomicLong recoveryLatencyTotalMs = new AtomicLong();
    private final AtomicLong recoveryLatencySamples = new AtomicLong();

    /** 取某个 Provider 的指标实例（不存在时创建）。 */
    public static StreamRecoveryMetrics forProvider(String providerName) {
        String key = providerName == null || providerName.isBlank() ? "unknown" : providerName.trim();
        return REGISTRY.computeIfAbsent(key, StreamRecoveryMetrics::new);
    }

    public StreamRecoveryMetrics() { this("unknown"); }
    private StreamRecoveryMetrics(String providerName) { this.providerName = providerName; }

    /** 某个 Provider 的指标快照；无记录时返回空快照。 */
    public static Map<String, Object> snapshotFor(String providerName) {
        StreamRecoveryMetrics metrics = providerName == null ? null : REGISTRY.get(providerName.trim());
        return metrics == null ? Map.of() : metrics.snapshot();
    }

    private static String key(String metric, String... labels) {
        if (labels == null || labels.length == 0) return metric;
        return metric + "{" + String.join(",", labels) + "}";
    }

    private void increment(String metric, String... labels) {
        counters.computeIfAbsent(key(metric, labels), k -> new AtomicLong()).incrementAndGet();
    }

    public void recordCacheUsage(LLMProtocol protocol, LLMResponse.UsageInfo usage) {
        recordCacheUsage("unknown", protocol, usage);
    }

    public void recordCacheUsage(String model, LLMProtocol protocol, LLMResponse.UsageInfo usage) {
        String label = "chat_protocol=" + protocol.name();
        String modelLabel = "model=" + safe(model).replaceAll("[^a-zA-Z0-9_.-]", "_");
        String providerLabel = "provider=" + safe(providerName).replaceAll("[^a-zA-Z0-9_.-]", "_");
        CacheUsage cache = usage == null ? CacheUsage.unknown() : usage.getCacheUsage();
        if (cache == null) {
            Integer cached = usage.getCachedTokens();
            cache = cached == null ? CacheUsage.unknown() : new CacheUsage(cached > 0 ? CacheUsage.Status.HIT : CacheUsage.Status.MISS,
                    cached, null, null, null, java.util.List.of(), CacheUsage.SourceType.PROVIDER_USAGE, false);
        }
        increment("llm_cache_" + cache.cacheStatus().name().toLowerCase(java.util.Locale.ROOT) + "_requests_total", providerLabel, modelLabel, label);
        if (cache.usageParseError()) increment("llm_cache_usage_parse_error_total", providerLabel, modelLabel, label);
        add("llm_cached_input_tokens_total", cache.cachedInputTokens(), providerLabel, modelLabel, label);
        add("llm_uncached_input_tokens_total", cache.uncachedInputTokens(), providerLabel, modelLabel, label);
        add("llm_cache_creation_input_tokens_total", cache.cacheCreationInputTokens(), providerLabel, modelLabel, label);
        if (usage == null || usage.getCachedTokens() == null) {
            increment("llm_cache_usage_unknown_total", label);
            return;
        }
        increment("llm_cache_usage_measured_total", label);
        if (usage.getCachedTokens() > 0) increment("llm_cache_hit_total", label);
        counters.computeIfAbsent(key("llm_cached_tokens_total", label), ignored -> new AtomicLong())
                .addAndGet(Math.max(0, usage.getCachedTokens()));
    }

    private void add(String metric, Integer value, String... labels) {
        if (value != null) counters.computeIfAbsent(key(metric, labels), ignored -> new AtomicLong()).addAndGet(value);
    }

    /** 一次自动重试已安排。 */
    public void recordRetry(String reason) {
        increment("llm_stream_retry_total", "reason=" + safe(reason));
    }

    /** 重试后成功完成。 */
    public void recordRetrySuccess(int attempt) {
        increment("llm_stream_retry_success_total", "attempt=" + attempt);
    }

    /** 重试预算耗尽。 */
    public void recordRetryExhausted(String reason) {
        increment("llm_stream_retry_exhausted_total", "reason=" + safe(reason));
    }

    /** 已输出后中断（保留部分结果）。 */
    public void recordPartialInterrupted() {
        increment("llm_stream_partial_interrupted_total");
    }

    /** 工具调用状态不确定。 */
    public void recordToolAmbiguous() {
        increment("llm_stream_tool_ambiguous_total");
    }

    /** 传输回退。 */
    public void recordTransportFallback(String from, String to) {
        increment("llm_stream_transport_fallback_total", "from=" + safe(from), "to=" + safe(to));
    }

    /** 传输层成功/失败计数（长期统计与自动选择依据）。 */
    public void recordTransportOutcome(String transport, boolean success) {
        increment(success ? "llm_stream_transport_success_total" : "llm_stream_transport_failure_total",
                "transport=" + safe(transport));
    }

    /** 一次恢复流程的耗时。 */
    public void recordRecoveryLatency(long elapsedMs) {
        recoveryLatencyTotalMs.addAndGet(Math.max(0, elapsedMs));
        recoveryLatencySamples.incrementAndGet();
    }

    /**
     * 友好摘要（供 API/UI 直接展示，避免调用方解析 Prometheus 风格的键名）。
     *
     * <p>"无数据"与"计数为 0"在这里是同一件事：摘要始终返回全部键。</p>
     */
    public Map<String, Object> summary() {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("retries", totalByPrefix("llm_stream_retry_total"));
        summary.put("retrySuccess", totalByPrefix("llm_stream_retry_success_total"));
        summary.put("retryExhausted", totalByPrefix("llm_stream_retry_exhausted_total"));
        summary.put("partialInterrupted", totalByPrefix("llm_stream_partial_interrupted_total"));
        summary.put("toolAmbiguous", totalByPrefix("llm_stream_tool_ambiguous_total"));
        summary.put("transportFallback", totalByPrefix("llm_stream_transport_fallback_total"));
        long samples = recoveryLatencySamples.get();
        summary.put("recoveryLatencyAvgMs",
                samples == 0 ? 0L : recoveryLatencyTotalMs.get() / samples);
        return summary;
    }

    /** 某个 Provider 的友好摘要；无记录时返回全 0 摘要。 */
    public static Map<String, Object> summaryFor(String providerName) {
        String key = providerName == null || providerName.isBlank() ? "unknown" : providerName.trim();
        StreamRecoveryMetrics metrics = REGISTRY.get(key);
        return metrics == null ? new StreamRecoveryMetrics().summary() : metrics.summary();
    }

    private long totalByPrefix(String prefix) {
        long total = 0;
        for (Map.Entry<String, AtomicLong> entry : counters.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                total += entry.getValue().get();
            }
        }
        return total;
    }

    /** 指标快照（含平均值）。 */
    public Map<String, Object> snapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        counters.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> snapshot.put(entry.getKey(), entry.getValue().get()));
        long samples = recoveryLatencySamples.get();
        snapshot.put("llm_stream_recovery_latency_ms_avg",
                samples == 0 ? 0L : recoveryLatencyTotalMs.get() / samples);
        return snapshot;
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? "unknown" : value.trim();
    }
}
