package com.zl.ai.gladosclaw.harness;

import com.zl.ai.gladosclaw.providers.LLMProvider;
import lombok.Getter;

import java.util.HashMap;
import java.util.Map;

/**
 * Harness 配置：公共参数 + 各架构专属参数（parameters）。
 */
public class HarnessConfig {

    @Getter
    private ArchitectureType type = ArchitectureType.LOOP;
    @Getter
    private String model;
    @Getter
    private String providerName;
    @Getter
    private String workspace;
    @Getter
    private int maxIterations = 10;
    @Getter
    private int maxTokens = 16384;
    @Getter
    private long timeoutMs = 0;
    /** Team-wide token budget; zero means unlimited. */
    @Getter
    private long teamBudgetTokens = 0;
    /** Team resource conflict behavior. */
    @Getter
    private ResourceConflictPolicy resourceConflictPolicy = ResourceConflictPolicy.REJECT;
    @Getter
    private int modelMaxRequests;
    @Getter
    private long modelTokenBudget;
    @Getter
    private int toolMaxCalls;
    @Getter
    private long toolExecutionBudgetMs;
    @Getter
    private int retryMax = 5;
    @Getter
    private LLMProvider.EnhancedStreamCallback streamCallback;
    /** 最大并行工具调用数（默认 1 = 串行，等价改造前行为） */
    @Getter
    private int maxParallelToolCalls = 1;
    @Getter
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
    public HarnessConfig teamBudgetTokens(long v) { this.teamBudgetTokens = Math.max(0, v); return this; }
    public HarnessConfig resourceConflictPolicy(ResourceConflictPolicy v) {
        this.resourceConflictPolicy = v == null ? ResourceConflictPolicy.REJECT : v;
        return this;
    }
    public HarnessConfig modelMaxRequests(int v) { this.modelMaxRequests = Math.max(0, v); return this; }
    public HarnessConfig modelTokenBudget(long v) { this.modelTokenBudget = Math.max(0, v); return this; }
    public HarnessConfig toolMaxCalls(int v) { this.toolMaxCalls = Math.max(0, v); return this; }
    public HarnessConfig toolExecutionBudgetMs(long v) { this.toolExecutionBudgetMs = Math.max(0, v); return this; }
    public HarnessConfig retryMax(int v) { this.retryMax = Math.max(0, v); return this; }
    public HarnessConfig streamCallback(LLMProvider.EnhancedStreamCallback v) { this.streamCallback = v; return this; }
    public HarnessConfig maxParallelToolCalls(int v) { this.maxParallelToolCalls = Math.max(1, v); return this; }
    public HarnessConfig param(String key, Object value) { this.parameters.put(key, value); return this; }

    // ---- typed getters ----

    public Object getParam(String key) { return parameters.get(key); }

    @SuppressWarnings("unchecked")
    public <T> T getParam(String key, T defaultValue) {
        Object v = parameters.get(key);
        return v != null ? (T) v : defaultValue;
    }
}
