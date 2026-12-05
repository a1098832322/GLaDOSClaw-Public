package com.zl.ai.gladosclaw.evolution;

import com.zl.ai.gladosclaw.evolution.reflection.ReflectionConfig;
import lombok.Getter;
import lombok.Setter;

/**
 * 进化能力配置，控制反馈收集和 Prompt 优化的行为。
 *
 * 所有进化功能默认关闭，需要显式启用。
 *
 * YAML 配置示例：
 * <pre>
 * agent:
 *   evolution:
 *     feedbackEnabled: true
 *     promptOptimizationEnabled: true
 *     optimizationIntervalHours: 24
 *     adoptionThreshold: 0.7
 *     feedbackRetentionDays: 30
 *     minFeedbacksForOptimization: 10
 * </pre>
 */
public class EvolutionConfig {

    /** 默认进化调度周期（小时），供配置模型和启动/热更新入口共同使用。 */
    public static final int DEFAULT_EVOLUTION_INTERVAL_HOURS = 6;

    // ==================== 优化策略枚举 ====================

    /**
     * Prompt 优化策略枚举。
     */
    public enum OptimizationStrategy {
        /**
         * 自我反思：Agent 回顾最近会话的交互质量，自动生成经验教训并改进 Prompt。
         * 不依赖外部反馈，完全自驱动。
         */
        SELF_REFINE
    }

    // ==================== 进化调度配置 ====================

    /**
     * 进化周期执行间隔（小时），由 EvolutionScheduler 独立调度，与 AI 主动检查解耦。
     */
    @Getter
    private int evolutionIntervalHours = DEFAULT_EVOLUTION_INTERVAL_HOURS;

    // ==================== 反馈收集配置 ====================

    /**
     * 是否启用反馈收集
     */
    @Getter
    @Setter
    private boolean feedbackEnabled = false;

    /**
     * 反馈保留天数
     */
    @Getter
    @Setter
    private int feedbackRetentionDays = 30;

    /**
     * 是否收集隐式反馈（工具成功率等）
     */
    @Getter
    @Setter
    private boolean implicitFeedbackEnabled = true;

    // ==================== 隐式反馈权重配置 ====================

    /**
     * 工具调用成功率对评分的影响权重
     */
    @Getter
    @Setter
    private double toolSuccessWeight = 0.3;

    /**
     * 用户重试次数对评分的惩罚权重
     */
    @Getter
    @Setter
    private double retryPenaltyWeight = 0.2;

    /**
     * 会话消息长度对评分的影响权重
     */
    @Getter
    @Setter
    private double sessionLengthWeight = 0.1;

    // ==================== Prompt 优化配置 ====================

    /**
     * 是否启用 Prompt 优化
     */
    @Getter
    @Setter
    private boolean promptOptimizationEnabled = false;

    /**
     * Prompt 优化策略（默认 SELF_REFINE，即自我反思优化）
     */
    @Getter
    private OptimizationStrategy optimizationStrategy = OptimizationStrategy.SELF_REFINE;

    /**
     * 优化检查间隔（小时）
     */
    @Getter
    @Setter
    private int optimizationIntervalHours = 24;

    /**
     * 新 Prompt 采用的分数阈值（0.0 ~ 1.0）
     * 只有当优化后的评分超过此阈值时才会采用
     */
    @Getter
    private double adoptionThreshold = 0.7;

    // ==================== 高级配置 ====================

    /**
     * 是否自动应用优化。保留字段用于兼容旧配置；Prompt 改进现统一自动采用达到门槛的结果。
     */
    @Getter
    @Setter
    private boolean autoApplyOptimization = true;

    /**
     * 优化时使用的 LLM 温度参数
     */
    @Getter
    @Setter
    private double optimizationTemperature = 0.3;

    /**
     * 优化时的最大 token 数
     */
    @Getter
    @Setter
    private int optimizationMaxTokens = 2048;

    /**
     * 最大保留的优化历史版本数
     */
    @Getter
    @Setter
    private int maxHistoryVersions = 10;

    /**
     * Self-Refine 策略：回顾的最近会话数量
     */
    @Getter
    private int selfRefineSessionCount = 5;

    /**
     * Reflection 2.0（工具级自我调试）配置。默认关闭。
     */
    private ReflectionConfig reflection = new ReflectionConfig();

    // ==================== Getters & Setters ====================

    public void setEvolutionIntervalHours(int evolutionIntervalHours) {
        this.evolutionIntervalHours = Math.max(1, evolutionIntervalHours);
    }

    public void setAdoptionThreshold(double adoptionThreshold) {
        this.adoptionThreshold = Math.max(0.0, Math.min(1.0, adoptionThreshold));
    }

    public void setOptimizationStrategy(OptimizationStrategy optimizationStrategy) {
        this.optimizationStrategy = optimizationStrategy != null
                ? optimizationStrategy : OptimizationStrategy.SELF_REFINE;
    }

    public void setSelfRefineSessionCount(int selfRefineSessionCount) {
        this.selfRefineSessionCount = Math.max(1, selfRefineSessionCount);
    }

    public ReflectionConfig getReflection() {
        if (reflection == null) {
            reflection = new ReflectionConfig();
        }
        return reflection;
    }

    public void setReflection(ReflectionConfig reflection) {
        this.reflection = reflection != null ? reflection : new ReflectionConfig();
    }

    // ==================== 便捷方法 ====================

    /**
     * 检查是否启用了任何进化功能。
     *
     * @return 任一功能启用时返回 true
     */
    public boolean isAnyEvolutionEnabled() {
        return feedbackEnabled || promptOptimizationEnabled || getReflection().isEnabled();
    }

    /**
     * 检查是否可以执行优化。
     *
     * @return 配置允许优化时返回 true
     */
    public boolean canOptimize() {
        return promptOptimizationEnabled;
    }

    @Override
    public String toString() {
        return String.format("EvolutionConfig{feedback=%s, promptOpt=%s, strategy=%s, interval=%dh}",
                feedbackEnabled, promptOptimizationEnabled, optimizationStrategy, optimizationIntervalHours);
    }
}
