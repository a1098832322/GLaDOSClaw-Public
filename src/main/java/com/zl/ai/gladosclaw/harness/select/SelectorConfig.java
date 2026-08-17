package com.zl.ai.gladosclaw.harness.select;

import java.util.Map;

/**
 * 选型器配置：各架构适配度打分权重（可配置、可扩展）。
 */
public class SelectorConfig {

    // LOOP 适配度权重
    public double loopComplexityW = 0.5;   // (1-复杂度/5)
    public double loopRiskW = 0.3;         // (1-风险/5)
    public double loopFeedbackW = 0.2;     // 反馈质量/5

    // GRAPH 适配度权重
    public double graphDeterminismW = 0.4; // 确定性/5
    public double graphComplexityW = 0.3;  // 复杂度/5
    public double graphParallelW = 0.2;    // (1-并行/5)
    public double graphFeedbackW = 0.1;    // 反馈质量/5

    // MICROKERNEL 适配度权重
    public double microParallelW = 0.3;    // 并行/5
    public double microBudgetW = 0.3;      // 预算压力
    public double microApprovalW = 0.2;    // 需人工审批
    public double microComplexityW = 0.2;  // 复杂度/5

    // MULTI_AGENT 适配度权重
    public double multiComplexityW = 0.4;  // 复杂度/5
    public double multiRiskW = 0.3;        // 风险/5
    public double multiParallelW = 0.2;    // 并行/5
    public double multiFeedbackW = 0.1;    // 反馈质量/5

    /** 置信度拉伸系数 */
    public double confidenceSpread = 3.0;
    /** 硬规则命中时的置信度加成 */
    public double ruleBoost = 0.15;

    /** 低 token 预算阈值（触发预算压力） */
    public long tightBudgetTokens = 5000;

    /** 从 Map 覆盖权重（config.json → HarnessSettings.selectorWeights） */
    public void applyOverrides(Map<String, Double> overrides) {
        if (overrides == null) return;
        apply("loopComplexityW", overrides, v -> loopComplexityW = v);
        apply("loopRiskW", overrides, v -> loopRiskW = v);
        apply("loopFeedbackW", overrides, v -> loopFeedbackW = v);
        apply("graphDeterminismW", overrides, v -> graphDeterminismW = v);
        apply("graphComplexityW", overrides, v -> graphComplexityW = v);
        apply("graphParallelW", overrides, v -> graphParallelW = v);
        apply("graphFeedbackW", overrides, v -> graphFeedbackW = v);
        apply("microParallelW", overrides, v -> microParallelW = v);
        apply("microBudgetW", overrides, v -> microBudgetW = v);
        apply("microApprovalW", overrides, v -> microApprovalW = v);
        apply("microComplexityW", overrides, v -> microComplexityW = v);
        apply("multiComplexityW", overrides, v -> multiComplexityW = v);
        apply("multiRiskW", overrides, v -> multiRiskW = v);
        apply("multiParallelW", overrides, v -> multiParallelW = v);
        apply("multiFeedbackW", overrides, v -> multiFeedbackW = v);
        if (overrides.containsKey("confidenceSpread")) confidenceSpread = overrides.get("confidenceSpread");
        if (overrides.containsKey("ruleBoost")) ruleBoost = overrides.get("ruleBoost");
        if (overrides.containsKey("tightBudgetTokens")) tightBudgetTokens = overrides.get("tightBudgetTokens").longValue();
    }

    private void apply(String key, Map<String, Double> map, java.util.function.DoubleConsumer setter) {
        Double v = map.get(key);
        if (v != null) setter.accept(v);
    }
}
