package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.RequiredArgsConstructor;
import lombok.Getter;
import lombok.Setter;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * LLM 提供商配置类
 * 支持动态添加/删除多个 LLM 提供商。
 *
 * <p>JSON 序列化会将 Map 展开为平铺的 key-value 属性，
 * 与旧版本格式兼容（例如 {@code {"openai": {...}, "deepseek": {...}}}）。</p>
 */
public class ProvidersConfig {

    /** 内部存储：提供商名称 → 配置（线程安全） */
    private final Map<String, ProviderConfig> providerEntries = new ConcurrentHashMap<>();

    public ProvidersConfig() {
        // 不预置任何提供商：全新安装同样为空，由用户显式添加。历史上这里（以及
        // Config.defaultConfig()）塞入过 example-provider/dashscope 模板，带来两个问题：
        // ① Jackson 反序列化已有配置时会先执行构造函数再填充文件内容，文件中已
        // 删除的提供商会每次重启从默认值“复活”；② 未配置 API Key 的样例提供商
        // 让用户误以为已经可用。
    }

    // ==================== Jackson 序列化 ====================

    /** 将 Map 中的条目序列化为平铺的 JSON 属性。 */
    @JsonAnyGetter
    Map<String, ProviderConfig> providersAsMap() {
        Map<String, ProviderConfig> snapshot = new LinkedHashMap<>();
        providerEntries.forEach((name, config) -> snapshot.put(name, config.copy()));
        return snapshot;
    }

    /** 将未知 JSON 属性反序列化到 Map 中。 */
    @JsonAnySetter
    void putProvider(String key, ProviderConfig value) {
        validateEntry(key, value);
        providerEntries.put(key, value.copy());
    }

    // ==================== 动态提供商管理 ====================

    /**
     * 根据名称获取提供商配置。
     * @param providerName 提供商名称
     * @return 对应配置的快照，未找到返回 null；修改返回值不会改变本配置
     */
    @JsonIgnore
    public ProviderConfig getByName(String providerName) {
        if (providerName == null) return null;
        ProviderConfig config = providerEntries.get(providerName);
        return config == null ? null : config.copy();
    }

    /**
     * 添加或更新提供商配置。
     * @param name   提供商名称
     * @param config 提供商配置
     */
    public void addProvider(String name, ProviderConfig config) {
        validateEntry(name, config);
        providerEntries.put(name, config.copy());
    }

    /** Applies a controlled update to one provider without exposing its stored object. */
    @JsonIgnore
    public void updateProvider(String name, Consumer<ProviderConfig> update) {
        validateEntry(name, getByName(name));
        Objects.requireNonNull(update, "update");
        providerEntries.compute(name, (key, current) -> {
            if (current == null) throw new IllegalArgumentException("Provider not found: " + key);
            ProviderConfig next = current.copy();
            update.accept(next);
            return next;
        });
    }

    /**
     * 删除指定名称的提供商。
     * @param name 提供商名称
     * @return 被删除的配置，若不存在则返回 null
     */
    public ProviderConfig removeProvider(String name) {
        return providerEntries.remove(name);
    }

    private static void validateEntry(String name, ProviderConfig config) {
        if (name == null || name.isBlank() || !name.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("Provider name must be 1-64 ASCII letters, digits, '.', '_' or '-'");
        }
        if (config == null) throw new IllegalArgumentException("Provider config must not be null: " + name);
    }

    /** 获取所有提供商名称列表。 */
    @JsonIgnore
    public Set<String> getProviderNames() {
        return new LinkedHashSet<>(providerEntries.keySet());
    }

    /** 获取当前提供商数量。 */
    @JsonIgnore
    public int getProviderCount() {
        return providerEntries.size();
    }

    // ==================== 查询方法 ====================

    /**
     * 获取所有 Provider，按插入顺序排列。
     */
    @JsonIgnore
    public List<ProviderConfig> getAllProviders() {
        return providerEntries.values().stream().map(ProviderConfig::copy).toList();
    }

    /**
     * 获取第一个有效的 Provider。
     */
    @JsonIgnore
    public Optional<ProviderConfig> getFirstValidProvider() {
        return providerEntries.values().stream()
                .filter(p -> p != null && p.isValid())
                .findFirst()
                .map(ProviderConfig::copy);
    }

    /** Returns the name paired with the first valid provider without identity matching. */
    @JsonIgnore
    public Optional<String> getFirstValidProviderName() {
        return providerEntries.entrySet().stream()
                .filter(entry -> entry.getValue() != null && entry.getValue().isValid())
                .map(Map.Entry::getKey)
                .findFirst();
    }

    /**
     * 获取第一个可用的 Provider（优先本地服务，其次其他有效 provider）。
     */
    @JsonIgnore
    public Optional<ProviderWithName> getFirstAvailableProvider() {
        // 优先查找本地服务（只需 apiBase 即可）
        for (Map.Entry<String, ProviderConfig> entry : providerEntries.entrySet()) {
            ProviderConfig pc = entry.getValue();
            if (pc != null && pc.isValidForLocal()) {
                return Optional.of(new ProviderWithName(entry.getKey(), pc.copy()));
            }
        }

        // 按顺序查找其他有效的 provider
        return providerEntries.entrySet().stream()
                .filter(e -> e.getValue() != null && e.getValue().isValid())
                .map(e -> new ProviderWithName(e.getKey(), e.getValue().copy()))
                .findFirst();
    }

    /**
     * 获取 Provider 对应的名称。
     */
    @JsonIgnore
    public String getProviderName(ProviderConfig provider) {
        return providerEntries.entrySet().stream()
                .filter(e -> Objects.equals(e.getValue(), provider))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse("unknown");
    }

    /**
     * 根据 Provider 名称获取默认的 API Base URL。
     */
    public static String getDefaultApiBase(String providerName) {
        return switch (providerName) {
            case "dashscope" -> "https://dashscope.aliyuncs.com/compatible-mode/v1";
            case "openai" -> "https://api.openai.com/v1";
            case "openrouter" -> "https://openrouter.ai/api/v1";
            case "anthropic" -> "https://api.anthropic.com/v1";
            case "deepseek" -> "https://api.deepseek.com";
            case "zhipu" -> "https://open.bigmodel.cn/api/paas/v4";
            case "gemini" -> "https://generativelanguage.googleapis.com/v1beta/openai";
            case "groq" -> "https://api.groq.com/openai/v1";
            case "ollama" -> "http://localhost:11434/v1";
            default -> "https://api.openai.com/v1";
        };
    }

    // ==================== 内部类 ====================

    /**
     * Provider 配置及其名称。
     */
    @RequiredArgsConstructor
    public static class ProviderWithName {
        public final String name;
        public final ProviderConfig config;

    }

    @Getter
    @Setter
    /**
     * 通用 Provider 配置。
     */
    public static class ProviderConfig {
        /** 线程安全：volatile 确保多线程写入后对其他线程立即可见 */
        private volatile String apiKey;
        private volatile String apiBase;
        @com.fasterxml.jackson.annotation.JsonProperty("media_adapter_id")
        private String mediaAdapterId;

        /** 显示名称（可中文），仅用于前端展示，不参与内部标识 */
        private volatile String displayName;

        // ==================== 流式恢复配置（需求 §9） ====================
        // 缺省值即默认策略：safe 模式、首输出前最多 5 次业务重试，网络错误独立预算、指数退避 + 抖动、auto 传输。

        /** 流式恢复主模式：disabled / safe / continuation。 */
        private volatile String streamRecoveryMode = "safe";
        /** 首次请求之外的重试次数（0..5）。 */
        private volatile Integer streamMaxRetries = 5;
        private volatile Integer networkMaxRetries = 5;
        private volatile Long networkRetryBaseDelayMs = 5_000L;
        private volatile Long networkRetryMaxDelayMs = 60_000L;
        /** 退避基准（毫秒，100..10000）。 */
        private volatile Long streamRetryBaseDelayMs = 500L;
        /** 单次等待上限（毫秒，500..30000）；Retry-After 另有 60 秒硬上限。 */
        private volatile Long streamRetryMaxDelayMs = 10_000L;
        /** 退避是否加入抖动。 */
        private volatile Boolean streamRetryJitter = true;
        /** 恢复总时限（毫秒，1000..300000）。 */
        private volatile Long streamRecoveryMaxDurationMs = 60_000L;
        /** 传输偏好：auto / http1 / http2。 */
        private volatile String streamTransport = "auto";
        /** 流空闲等待时间（毫秒，1000..3600000）。 */
        private volatile Long streamIdleTimeoutMs = 300_000L;
        /** 是否允许纯文本自动续写（仅在 mode=continuation 时生效）。 */
        private volatile Boolean allowTextContinuation = false;
        /** 自动续写最大次数（0..2）。 */
        private volatile Integer continuationMaxAttempts = 1;

        public ProviderConfig() {
            this.apiKey = "";
            this.apiBase = "";
        }

        public ProviderConfig(String defaultApiBase) {
            this.apiKey = "";
            this.apiBase = defaultApiBase;
        }

        public ProviderConfig(ProviderConfig source) {
            this.apiKey = source == null ? "" : source.apiKey;
            this.apiBase = source == null ? "" : source.apiBase;
            this.displayName = source == null ? null : source.displayName;
            this.mediaAdapterId = source == null ? null : source.mediaAdapterId;
            if (source != null) {
                this.streamRecoveryMode = source.streamRecoveryMode;
                this.streamMaxRetries = source.streamMaxRetries;
                this.networkMaxRetries = source.networkMaxRetries;
                this.networkRetryBaseDelayMs = source.networkRetryBaseDelayMs;
                this.networkRetryMaxDelayMs = source.networkRetryMaxDelayMs;
                this.streamRetryBaseDelayMs = source.streamRetryBaseDelayMs;
                this.streamRetryMaxDelayMs = source.streamRetryMaxDelayMs;
                this.streamRetryJitter = source.streamRetryJitter;
                this.streamRecoveryMaxDurationMs = source.streamRecoveryMaxDurationMs;
                this.streamTransport = source.streamTransport;
                this.streamIdleTimeoutMs = source.streamIdleTimeoutMs;
                this.allowTextContinuation = source.allowTextContinuation;
                this.continuationMaxAttempts = source.continuationMaxAttempts;
            }
        }

        public ProviderConfig copy() { return new ProviderConfig(this); }

        /**
         * 解析为运行期流式恢复配置（需求 §9.2/§9.4）。
         *
         * <p>数值一律钳制到合法区间（服务端硬上限优先，配置只能收紧）；未知枚举值
         * 抛 {@link IllegalArgumentException}——配置保存与启动校验会先行拒绝，
         * 这里保证手工改坏的配置不会静默降级成另一种模式。</p>
         */
        @JsonIgnore
        public com.zl.ai.gladosclaw.providers.StreamRecoveryConfig resolveStreamRecovery() {
            var defaults = com.zl.ai.gladosclaw.providers.StreamRecoveryConfig.defaults();
            return new com.zl.ai.gladosclaw.providers.StreamRecoveryConfig(
                    com.zl.ai.gladosclaw.providers.StreamRecoveryConfig.Mode.fromWire(streamRecoveryMode),
                    clamp(streamMaxRetries, 0, 5, defaults.maxRetries()),
                    clamp(streamRetryBaseDelayMs, 100L, 10_000L, defaults.baseDelayMs()),
                    clamp(streamRetryMaxDelayMs, 500L, 30_000L, defaults.maxDelayMs()),
                    streamRetryJitter == null ? defaults.jitter() : streamRetryJitter,
                    clamp(streamRecoveryMaxDurationMs, 1_000L, 300_000L, defaults.maxDurationMs()),
                    com.zl.ai.gladosclaw.providers.StreamRecoveryConfig.Transport.fromWire(streamTransport),
                    clamp(streamIdleTimeoutMs, 1_000L, 3_600_000L, defaults.idleTimeoutMs()),
                    allowTextContinuation != null && allowTextContinuation,
                    clamp(continuationMaxAttempts, 0, 2, defaults.continuationMaxAttempts()),
                    clamp(networkMaxRetries, 0, 20, defaults.networkMaxRetries()),
                    clamp(networkRetryBaseDelayMs, 100L, 60_000L, defaults.networkBaseDelayMs()),
                    clamp(networkRetryMaxDelayMs, 500L, 60_000L, defaults.networkMaxDelayMs()));
        }

        /**
         * 流式恢复配置的合法性校验（需求 §9.4）：未知枚举值拒绝，数值越界拒绝。
         *
         * @return 空表示通过；非空为可直接展示的中文错误
         */
        @JsonIgnore
        public java.util.Optional<String> streamRecoveryViolation() {
            try {
                com.zl.ai.gladosclaw.providers.StreamRecoveryConfig.Mode.fromWire(streamRecoveryMode);
            } catch (IllegalArgumentException e) {
                return java.util.Optional.of(e.getMessage());
            }
            try {
                com.zl.ai.gladosclaw.providers.StreamRecoveryConfig.Transport.fromWire(streamTransport);
            } catch (IllegalArgumentException e) {
                return java.util.Optional.of(e.getMessage());
            }
            java.util.Optional<String> range = firstOutOfRange(
                    "streamMaxRetries", streamMaxRetries, 0L, 5L,
                    "networkMaxRetries", networkMaxRetries, 0L, 20L,
                    "networkRetryBaseDelayMs", networkRetryBaseDelayMs, 100L, 60_000L,
                    "networkRetryMaxDelayMs", networkRetryMaxDelayMs, 500L, 60_000L,
                    "streamRetryBaseDelayMs", streamRetryBaseDelayMs, 100L, 10_000L,
                    "streamRetryMaxDelayMs", streamRetryMaxDelayMs, 500L, 30_000L,
                    "streamRecoveryMaxDurationMs", streamRecoveryMaxDurationMs, 1_000L, 300_000L,
                    "streamIdleTimeoutMs", streamIdleTimeoutMs, 1_000L, 3_600_000L,
                    "continuationMaxAttempts", continuationMaxAttempts, 0L, 2L);
            return range;
        }

        private static java.util.Optional<String> firstOutOfRange(Object... pairs) {
            for (int i = 0; i + 3 < pairs.length; i += 4) {
                String name = String.valueOf(pairs[i]);
                Number value = (Number) pairs[i + 1];
                long min = (Long) pairs[i + 2];
                long max = (Long) pairs[i + 3];
                if (value == null) continue;
                long actual = value.longValue();
                if (actual < min || actual > max) {
                    return java.util.Optional.of(name + " 必须在 " + min + "~" + max
                            + " 之间，当前：" + actual);
                }
            }
            return java.util.Optional.empty();
        }

        private static int clamp(Integer value, int min, int max, int fallback) {
            if (value == null) return fallback;
            return Math.max(min, Math.min(value, max));
        }

        private static long clamp(Long value, long min, long max, long fallback) {
            if (value == null) return fallback;
            return Math.max(min, Math.min(value, max));
        }

        /**
         * 检查此 Provider 是否有效（已配置 apiKey）。
         */
        @JsonIgnore
        public boolean isValid() {
            return apiKey != null && !apiKey.isEmpty();
        }

        /**
         * 检查是否为本地服务并且有效（只需 apiBase）。
         */
        @JsonIgnore
        public boolean isValidForLocal() {
            return hasApiBase();
        }

        /**
         * 检查是否配置了 API Base。
         */
        @JsonIgnore
        public boolean hasApiBase() {
            return apiBase != null && !apiBase.isEmpty();
        }

        /**
         * 获取 API Base，如果未配置则返回默认值。
         */
        public String getApiBaseOrDefault(String defaultBase) {
            return (apiBase != null && !apiBase.isEmpty()) ? apiBase : defaultBase;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof ProviderConfig that)) return false;
            return Objects.equals(apiKey, that.apiKey)
                    && Objects.equals(apiBase, that.apiBase)
                    && Objects.equals(displayName, that.displayName)
                    && Objects.equals(streamRecoveryMode, that.streamRecoveryMode)
                    && Objects.equals(streamMaxRetries, that.streamMaxRetries)
                    && Objects.equals(networkMaxRetries, that.networkMaxRetries)
                    && Objects.equals(networkRetryBaseDelayMs, that.networkRetryBaseDelayMs)
                    && Objects.equals(networkRetryMaxDelayMs, that.networkRetryMaxDelayMs)
                    && Objects.equals(streamRetryBaseDelayMs, that.streamRetryBaseDelayMs)
                    && Objects.equals(streamRetryMaxDelayMs, that.streamRetryMaxDelayMs)
                    && Objects.equals(streamRetryJitter, that.streamRetryJitter)
                    && Objects.equals(streamRecoveryMaxDurationMs, that.streamRecoveryMaxDurationMs)
                    && Objects.equals(streamTransport, that.streamTransport)
                    && Objects.equals(streamIdleTimeoutMs, that.streamIdleTimeoutMs)
                    && Objects.equals(allowTextContinuation, that.allowTextContinuation)
                    && Objects.equals(continuationMaxAttempts, that.continuationMaxAttempts);
        }

        @Override
        public int hashCode() {
            return Objects.hash(apiKey, apiBase, displayName, streamRecoveryMode, streamMaxRetries,
                    networkMaxRetries, networkRetryBaseDelayMs, networkRetryMaxDelayMs,
                    streamRetryBaseDelayMs, streamRetryMaxDelayMs, streamRetryJitter,
                    streamRecoveryMaxDurationMs, streamTransport, streamIdleTimeoutMs,
                    allowTextContinuation, continuationMaxAttempts);
        }
    }
}
