package com.zl.ai.gladosclaw.evolution.reflection;

import lombok.Getter;
import lombok.Setter;

/**
 * Reflection 2.0（工具级自我调试）配置。
 *
 * <p>控制以下 4 类行为：
 * <ul>
 *   <li>事件采集：是否开启 / 事件日志保留天数；</li>
 *   <li>失败检测：滑动窗口、成功率阈值、突发阈值；</li>
 *   <li>反思引擎：LLM 反思周期、最小样本量、是否使用独立模型；</li>
 *   <li>自动应用：是否自动通过低影响提案、是否启用 A/B。</li>
 * </ul>
 *
 * <p>所有开关默认关闭，避免增加默认启动负担；一旦在 {@code config.json} 中显式
 * 打开 {@code enabled=true}，{@link ToolCallRecorder} 等组件才会被装配。
 */
public class ReflectionConfig {

    // ==================== 事件采集 ====================

    /** 是否启用 Reflection 2.0 整体功能。 */
    @Getter
    @Setter
    private boolean enabled = false;

    /** 事件日志保留天数（按天清理旧 JSONL 文件）。 */
    @Getter
    private int eventRetentionDays = 14;

    /** 是否在事件中采集参数原文。关闭后仅保留指纹，更隐私友好。 */
    @Getter
    @Setter
    private boolean captureRawArgs = true;

    // ==================== 失败检测 ====================

    /** 滑动窗口分钟数（用于成功率阈值判定）。 */
    @Getter
    private int detectionWindowMinutes = 60;

    /** 窗口内成功率低于此值触发反思。 */
    @Getter
    private double successRateThreshold = 0.7;

    /** 窗口内最小样本量，低于此值不触发反思（避免小样本误报）。 */
    @Getter
    private int minSampleCount = 20;

    /** 同一错误类型在 10 分钟内出现此次数后视为"突发型"失败。 */
    @Getter
    private int burstFailureCount = 5;

    /** 相同参数指纹连续失败此次数后视为"长尾型"失败。 */
    @Getter
    private int tailFailureCount = 3;

    // ==================== 反思引擎 ====================

    /** 两次反思之间的最小间隔（小时），防止高频打扰 LLM。 */
    @Getter
    private int reflectionIntervalHours = 6;

    /** 每次反思给 LLM 的失败样本数上限。 */
    @Getter
    private int maxSamplesPerReflection = 20;

    /** 反思时使用的 LLM 温度，建议较低以产生稳定诊断。 */
    @Getter
    private double reflectionTemperature = 0.2;

    /** 反思 LLM 的最大输出 token。 */
    @Getter
    private int reflectionMaxTokens = 2048;

    /** 若非空，反思使用该模型；否则沿用 Agent 主模型。 */
    @Getter
    private String reflectionModel = "";

    // ==================== 自动应用 ====================

    /** 是否自动应用低影响提案（影响度 < autoApproveImpactBelow）。兼容旧配置名。 */
    @Getter
    @Setter
    private boolean autoApproveLowImpact = true;

    /** 自动通过的影响度上限，0~1。 */
    @Getter
    private double autoApproveImpactBelow = 0.3;

    /** 是否启用 A/B 对照评估新变体。 */
    @Getter
    @Setter
    private boolean abTestEnabled = false;

    /** A/B 评估中新变体流量比例，0~1。 */
    @Getter
    private double abTestTrafficRatio = 0.2;

    /** A/B 观察期（小时），期满后根据成功率决定 promote 或 rollback。 */
    @Getter
    private int abObservationHours = 336;

    // ==================== Getter / Setter ====================

    public void setEventRetentionDays(int eventRetentionDays) {
        this.eventRetentionDays = Math.max(1, eventRetentionDays);
    }

    public void setDetectionWindowMinutes(int detectionWindowMinutes) {
        this.detectionWindowMinutes = Math.max(5, Math.min(60, detectionWindowMinutes));
    }

    public void setSuccessRateThreshold(double successRateThreshold) {
        this.successRateThreshold = Math.max(0.0, Math.min(1.0, successRateThreshold));
    }

    public void setMinSampleCount(int minSampleCount) {
        this.minSampleCount = Math.max(1, minSampleCount);
    }

    public void setBurstFailureCount(int burstFailureCount) {
        this.burstFailureCount = Math.max(1, burstFailureCount);
    }

    public void setTailFailureCount(int tailFailureCount) {
        this.tailFailureCount = Math.max(1, tailFailureCount);
    }

    public void setReflectionIntervalHours(int reflectionIntervalHours) {
        this.reflectionIntervalHours = Math.max(1, reflectionIntervalHours);
    }

    public void setMaxSamplesPerReflection(int maxSamplesPerReflection) {
        this.maxSamplesPerReflection = Math.max(1, maxSamplesPerReflection);
    }

    public void setReflectionTemperature(double reflectionTemperature) {
        this.reflectionTemperature = Math.max(0.0, Math.min(2.0, reflectionTemperature));
    }

    public void setReflectionMaxTokens(int reflectionMaxTokens) {
        this.reflectionMaxTokens = Math.max(256, reflectionMaxTokens);
    }

    public void setReflectionModel(String reflectionModel) {
        this.reflectionModel = reflectionModel == null ? "" : reflectionModel;
    }

    public void setAutoApproveImpactBelow(double autoApproveImpactBelow) {
        this.autoApproveImpactBelow = Math.max(0.0, Math.min(1.0, autoApproveImpactBelow));
    }

    public void setAbTestTrafficRatio(double abTestTrafficRatio) {
        this.abTestTrafficRatio = Math.max(0.0, Math.min(1.0, abTestTrafficRatio));
    }

    public void setAbObservationHours(int abObservationHours) {
        this.abObservationHours = Math.max(1, abObservationHours);
    }
}
