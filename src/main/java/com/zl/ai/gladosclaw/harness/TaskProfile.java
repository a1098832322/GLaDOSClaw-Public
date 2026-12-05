package com.zl.ai.gladosclaw.harness;

import lombok.Getter;
import lombok.Setter;

/**
 * 任务特征画像，用于 Harness 选型。
 */
public class TaskProfile {
    /** 复杂度 1..5 */
    @Getter
    private int complexity = 3;
    /** 风险等级 1..5 */
    @Getter
    private int risk = 2;
    /** 反馈质量 1..5（迭代反馈越充分，适合探索型） */
    @Getter
    private int feedbackQuality = 3;
    /** token 预算，0=未知/不限 */
    @Getter
    private long budgetTokens = 0;
    /** 是否必须人工审批 */
    @Getter
    private boolean requiresHumanApproval = false;
    /** 并行机会 1..5 */
    @Getter
    private int parallelismOpportunity = 2;
    /** 确定性要求 1..5（固定流水线/可检查点） */
    @Getter
    private int determinismRequired = 2;
    /** 任务描述（用于自然语言解析与解释文案） */
    @Getter
    @Setter
    private String taskDescription;

    public TaskProfile() {}

    // ---- fluent builder ----
    public TaskProfile complexity(int v) { this.complexity = clamp(v); return this; }
    public TaskProfile risk(int v) { this.risk = clamp(v); return this; }
    public TaskProfile feedbackQuality(int v) { this.feedbackQuality = clamp(v); return this; }
    public TaskProfile budgetTokens(long v) { this.budgetTokens = Math.max(0, v); return this; }
    public TaskProfile requiresHumanApproval(boolean v) { this.requiresHumanApproval = v; return this; }
    public TaskProfile parallelismOpportunity(int v) { this.parallelismOpportunity = clamp(v); return this; }
    public TaskProfile determinismRequired(int v) { this.determinismRequired = clamp(v); return this; }
    public TaskProfile taskDescription(String v) { this.taskDescription = v; return this; }

    private static int clamp(int v) { return Math.max(1, Math.min(5, v)); }

}
