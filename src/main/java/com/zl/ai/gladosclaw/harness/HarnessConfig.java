package com.zl.ai.gladosclaw.harness;

import com.zl.ai.gladosclaw.providers.LLMProvider;

import java.util.HashMap;
import java.util.Map;

/**
 * Harness 配置：公共参数 + 各架构专属参数（parameters）。
 */
public class HarnessConfig {

    private ArchitectureType type = ArchitectureType.LOOP;
    private String model;
    private String providerName;
    private String workspace;
    private int maxIterations = 10;
    private int maxTokens = 16384;
    private long timeoutMs = 0;
    private LLMProvider.EnhancedStreamCallback streamCallback;
    /** 最大并行工具调用数（默认 1 = 串行，等价改造前行为） */
    private int maxParallelToolCalls = 1;
    private final Map<String, Object> parameters = new HashMap<>();

    public HarnessConfig() {}

    public static HarnessConfig of(ArchitectureType type) {
        HarnessConfig c = new HarnessConfig();
        c.type = type;
        return c;
    }

    // ---- builder ----
    public HarnessConfig model(String v) { this.model = v; return this; }
    public HarnessConfig providerName(String v) { this.providerName = v; return this; }
    public HarnessConfig workspace(String v) { this.workspace = v; return this; }
    public HarnessConfig maxIterations(int v) { this.maxIterations = v > 0 ? v : 10; return this; }
    public HarnessConfig maxTokens(int v) { this.maxTokens = v > 0 ? v : 16384; return this; }
    public HarnessConfig timeoutMs(long v) { this.timeoutMs = v; return this; }
    public HarnessConfig streamCallback(LLMProvider.EnhancedStreamCallback v) { this.streamCallback = v; return this; }
    public HarnessConfig maxParallelToolCalls(int v) { this.maxParallelToolCalls = Math.max(1, v); return this; }
    public HarnessConfig param(String key, Object value) { this.parameters.put(key, value); return this; }

    // ---- typed getters ----
    public ArchitectureType getType() { return type; }
    public String getModel() { return model; }
    public String getProviderName() { return providerName; }
    public String getWorkspace() { return workspace; }
    public int getMaxIterations() { return maxIterations; }
    public int getMaxTokens() { return maxTokens; }
    public long getTimeoutMs() { return timeoutMs; }
    public LLMProvider.EnhancedStreamCallback getStreamCallback() { return streamCallback; }
    public int getMaxParallelToolCalls() { return maxParallelToolCalls; }
    public Map<String, Object> getParameters() { return parameters; }

    public Object getParam(String key) { return parameters.get(key); }

    @SuppressWarnings("unchecked")
    public <T> T getParam(String key, T defaultValue) {
        Object v = parameters.get(key);
        return v != null ? (T) v : defaultValue;
    }
}
