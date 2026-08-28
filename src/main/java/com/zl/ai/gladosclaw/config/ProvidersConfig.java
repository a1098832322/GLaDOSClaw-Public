package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * LLM 提供商配置类
 * 支持动态添加/删除多个 LLM 提供商。
 *
 * <p>JSON 序列化会将 Map 展开为平铺的 key-value 属性，
 * 与旧版本格式兼容：{"dashscope": {...}}。</p>
 */
public class ProvidersConfig {

    /** 内部存储：提供商名称 → 配置（线程安全） */
    private final Map<String, ProviderConfig> providerEntries = new ConcurrentHashMap<>();

    public ProvidersConfig() {
        providerEntries.put("dashscope", new ProviderConfig(getDefaultApiBase("dashscope")));
    }

    // ==================== Jackson 序列化 ====================

    /** 将 Map 中的条目序列化为平铺的 JSON 属性。 */
    @JsonAnyGetter
    Map<String, ProviderConfig> providersAsMap() {
        return providerEntries;
    }

    /** 将未知 JSON 属性反序列化到 Map 中。 */
    @JsonAnySetter
    void putProvider(String key, ProviderConfig value) {
        providerEntries.put(key, value);
    }

    // ==================== 向后兼容的具名访问器 ====================

    @JsonIgnore
    public ProviderConfig getDashscope() { return providerEntries.computeIfAbsent("dashscope", k -> new ProviderConfig(getDefaultApiBase(k))); }

    @JsonIgnore
    public void setDashscope(ProviderConfig pc) { providerEntries.put("dashscope", pc); }

    // ==================== 动态提供商管理 ====================

    /**
     * 根据名称获取提供商配置。
     * @param providerName 提供商名称
     * @return 对应的 ProviderConfig，未找到返回 null
     */
    @JsonIgnore
    public ProviderConfig getByName(String providerName) {
        if (providerName == null) return null;
        return providerEntries.get(providerName);
    }

    /**
     * 添加或更新提供商配置。
     * @param name   提供商名称
     * @param config 提供商配置
     */
    public void addProvider(String name, ProviderConfig config) {
        providerEntries.put(name, config);
    }

    /**
     * 删除指定名称的提供商。
     * @param name 提供商名称
     * @return 被删除的配置，若不存在则返回 null
     */
    public ProviderConfig removeProvider(String name) {
        return providerEntries.remove(name);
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
        return new ArrayList<>(providerEntries.values());
    }

    /**
     * 获取第一个有效的 Provider。
     */
    @JsonIgnore
    public Optional<ProviderConfig> getFirstValidProvider() {
        return providerEntries.values().stream()
                .filter(p -> p != null && p.isValid())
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
                return Optional.of(new ProviderWithName(entry.getKey(), pc));
            }
        }

        // 按顺序查找其他有效的 provider
        return providerEntries.entrySet().stream()
                .filter(e -> e.getValue() != null && e.getValue().isValid())
                .map(e -> new ProviderWithName(e.getKey(), e.getValue()))
                .findFirst();
    }

    /**
     * 获取 Provider 对应的名称。
     */
    @JsonIgnore
    public String getProviderName(ProviderConfig provider) {
        return providerEntries.entrySet().stream()
                .filter(e -> e.getValue() == provider)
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
    public static class ProviderWithName {
        public final String name;
        public final ProviderConfig config;

        public ProviderWithName(String name, ProviderConfig config) {
            this.name = name;
            this.config = config;
        }
    }

    /**
     * 通用 Provider 配置。
     */
    @Data
    public static class ProviderConfig {
        /** 线程安全：volatile 确保多线程写入后对其他线程立即可见 */
        private volatile String apiKey;
        private volatile String apiBase;

        /** 显示名称（可中文），仅用于前端展示，不参与内部标识 */
        private volatile String displayName;

        public ProviderConfig() {
            this.apiKey = "";
            this.apiBase = "";
        }

        public ProviderConfig(String defaultApiBase) {
            this.apiKey = "";
            this.apiBase = defaultApiBase;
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
    }
}
