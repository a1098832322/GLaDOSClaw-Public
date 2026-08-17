package com.zl.ai.gladosclaw.harness.select;

import com.zl.ai.gladosclaw.harness.ArchitectureType;
import com.zl.ai.gladosclaw.harness.TaskProfile;

import java.util.EnumMap;
import java.util.Map;

/**
 * 规则 + 打分制选型器（默认实现，权重可配置）。
 *
 * <p>每架构计算适配度得分，硬规则可覆盖；置信度由"最高分与次高分差距"拉伸 + 规则命中加成。
 */
public class RuleBasedHarnessSelector implements HarnessSelector {

    private final SelectorConfig cfg;

    public RuleBasedHarnessSelector() {
        this(new SelectorConfig());
    }

    public RuleBasedHarnessSelector(SelectorConfig cfg) {
        this.cfg = cfg != null ? cfg : new SelectorConfig();
    }

    public SelectorConfig getConfig() { return cfg; }

    @Override
    public ArchitectureRecommendation recommend(TaskProfile p) {
        Map<ArchitectureType, Double> scores = scoreAll(p);
        ArchitectureType hard = applyHardRules(p);

        ArchitectureType chosen = hard != null ? hard : argmax(scores);
        double top = scores.get(chosen);
        double second = secondMax(scores, chosen);
        double confidence = Math.max(0, Math.min(1,
                (top - second) * cfg.confidenceSpread + (hard != null ? cfg.ruleBoost : 0)));

        ArchitectureRecommendation rec = new ArchitectureRecommendation(
                chosen, confidence, buildReason(chosen, p, scores));
        rec.setSuggestedParameters(suggestParameters(chosen, p));
        rec.setUsedProfile(p);
        return rec;
    }

    /** 各架构适配度打分 */
    private Map<ArchitectureType, Double> scoreAll(TaskProfile p) {
        Map<ArchitectureType, Double> m = new EnumMap<>(ArchitectureType.class);
        double loop = cfg.loopComplexityW * (1 - p.getComplexity() / 5.0)
                + cfg.loopRiskW * (1 - p.getRisk() / 5.0)
                + cfg.loopFeedbackW * (p.getFeedbackQuality() / 5.0);
        double graph = cfg.graphDeterminismW * (p.getDeterminismRequired() / 5.0)
                + cfg.graphComplexityW * (p.getComplexity() / 5.0)
                + cfg.graphParallelW * (1 - p.getParallelismOpportunity() / 5.0)
                + cfg.graphFeedbackW * (p.getFeedbackQuality() / 5.0);
        double budgetPressure = (p.getBudgetTokens() > 0 && p.getBudgetTokens() < cfg.tightBudgetTokens) ? 1.0 : 0.3;
        double micro = cfg.microParallelW * (p.getParallelismOpportunity() / 5.0)
                + cfg.microBudgetW * budgetPressure
                + cfg.microApprovalW * (p.isRequiresHumanApproval() ? 1 : 0)
                + cfg.microComplexityW * (p.getComplexity() / 5.0);
        double multi = cfg.multiComplexityW * (p.getComplexity() / 5.0)
                + cfg.multiRiskW * (p.getRisk() / 5.0)
                + cfg.multiParallelW * (p.getParallelismOpportunity() / 5.0)
                + cfg.multiFeedbackW * (p.getFeedbackQuality() / 5.0);
        m.put(ArchitectureType.LOOP, round(loop));
        m.put(ArchitectureType.GRAPH, round(graph));
        m.put(ArchitectureType.MICROKERNEL, round(micro));
        m.put(ArchitectureType.MULTI_AGENT, round(multi));
        return m;
    }

    /** 硬规则覆盖 */
    private ArchitectureType applyHardRules(TaskProfile p) {
        if (p.isRequiresHumanApproval() && p.getComplexity() >= 4) return ArchitectureType.MICROKERNEL;
        if (p.getComplexity() <= 2 && p.getRisk() <= 2 && !p.isRequiresHumanApproval()) return ArchitectureType.LOOP;
        if (p.getDeterminismRequired() >= 4) return ArchitectureType.GRAPH;
        return null;
    }

    private ArchitectureType argmax(Map<ArchitectureType, Double> scores) {
        ArchitectureType best = ArchitectureType.LOOP;
        double bestVal = -1;
        for (var e : scores.entrySet()) {
            if (e.getValue() > bestVal) { bestVal = e.getValue(); best = e.getKey(); }
        }
        return best;
    }

    private double secondMax(Map<ArchitectureType, Double> scores, ArchitectureType chosen) {
        double second = -1;
        for (var e : scores.entrySet()) {
            if (e.getKey() != chosen && e.getValue() > second) second = e.getValue();
        }
        return second < 0 ? scores.get(chosen) : second;
    }

    /** 推荐参数 */
    private Map<String, Object> suggestParameters(ArchitectureType type, TaskProfile p) {
        Map<String, Object> params = new java.util.HashMap<>();
        switch (type) {
            case LOOP -> {
                params.put("maxIterations", Math.max(6, 6 + p.getComplexity() * 2));
                params.put("temperature", p.getComplexity() <= 2 ? 0.4 : 0.7);
            }
            case GRAPH -> {
                params.put("generateWorkflow", true);
                params.put("checkpointEnabled", p.getDeterminismRequired() >= 4);
                params.put("maxRetries", 2);
            }
            case MICROKERNEL -> {
                params.put("workerPoolSize", Math.min(8, 2 + p.getParallelismOpportunity()));
                params.put("budgetTokens", p.getBudgetTokens() > 0 ? p.getBudgetTokens() : 0L);
                params.put("approvalPolicy", p.isRequiresHumanApproval() ? "ALL" : "RISKY_ACTIONS");
            }
            case MULTI_AGENT -> {
                params.put("useTeam", true);
            }
        }
        return params;
    }

    private String buildReason(ArchitectureType type, TaskProfile p, Map<ArchitectureType, Double> scores) {
        return switch (type) {
            case LOOP -> "任务复杂度低(" + p.getComplexity() + "/5)且风险低(" + p.getRisk() + "/5)，适合单 Agent 循环直接执行";
            case GRAPH -> "任务流程确定性高(" + p.getDeterminismRequired() + "/5)，适合 DAG 固定流水线执行";
            case MICROKERNEL -> (p.isRequiresHumanApproval() ? "需要人工审批" : "存在并行机会或资源预算管控需求")
                    + "，适合微内核控制平面+Worker 池执行";
            case MULTI_AGENT -> "任务复杂度高(" + p.getComplexity() + "/5)、需要多专业技能协作，适合多智能体团队";
        };
    }

    private static double round(double v) { return Math.round(v * 1000.0) / 1000.0; }

    @Override
    public TaskProfile parseProfile(String naturalLanguage) {
        // 规则引擎本身不做 NL 解析，委托给启发式；若被直接调用则返回默认画像
        return heuristicProfile(naturalLanguage);
    }

    /** 启发式 NL → TaskProfile（LLM 不可用时的 fallback） */
    public static TaskProfile heuristicProfile(String nl) {
        TaskProfile p = new TaskProfile().taskDescription(nl);
        String t = nl == null ? "" : nl.toLowerCase();
        // 复杂度：关键词 + 长度
        int complexity = 3;
        if (t.length() > 200) complexity++;
        if (t.contains("简单") || t.contains("一句话") || t.contains("回答") || t.contains("翻译")) complexity = Math.max(1, complexity - 1);
        if (t.contains("复杂") || t.contains("系统") || t.contains("架构") || t.contains("多个") || t.contains("项目")) complexity = Math.min(5, complexity + 1);
        // 风险
        int risk = 2;
        if (t.contains("删除") || t.contains("drop") || t.contains("format") || t.contains("生产")
                || t.contains("覆盖") || t.contains("支付") || t.contains("sudo")) risk = Math.min(5, risk + 2);
        // 反馈质量：需要迭代/评估/评审则高
        int feedback = 3;
        if (t.contains("评估") || t.contains("评审") || t.contains("迭代") || t.contains("优化") || t.contains("改进")) feedback = 4;
        // 审批
        boolean approval = t.contains("审批") || t.contains("确认后") || t.contains("人工") || risk >= 4;
        // 并行机会
        int parallel = t.contains("并行") || t.contains("多个文件") || t.contains("批量") ? 4 : 2;
        // 确定性
        int determinism = t.contains("按流程") || t.contains("流水线") || t.contains("固定步骤") || t.contains("依次") ? 4 : 2;
        return p.complexity(complexity).risk(risk).feedbackQuality(feedback)
                .requiresHumanApproval(approval).parallelismOpportunity(parallel).determinismRequired(determinism);
    }
}
