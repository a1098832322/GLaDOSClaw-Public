package com.zl.ai.gladosclaw.image.plan;

import com.zl.ai.gladosclaw.providers.CostQuote;
import java.util.UUID;

/**
 * 一次执行的授权凭据（需求 §4.1 / §8.4）。
 *
 * <p>把「谁、凭什么、授权了哪一份计划」记成一个可核对的凭据。费用确认与安全授权
 * 是两件独立的事，因此 {@link #costConfirmed()} 单独成字段：安全侧放行不代表用户
 * 已同意花钱（需求明示二者分开裁决）。</p>
 *
 * <p>{@link #covers(ExecutionPlan)} 是唯一的有效性判据——它比对 planHash，
 * 所以「配置改完再拿旧授权跑」会被拒绝，而不是悄悄按新配置执行。</p>
 *
 * @param authorizationId 凭据 ID（审计用）
 * @param source          授权来源
 * @param costConfirmed   费用是否已由用户确认（费用未知时必须显式确认为 true）
 * @param planHash        被授权计划的指纹
 * @param actor           授权人（会话 actor）
 * @param at              授权时刻
 */
public record PlanAuthorization(String authorizationId, Source source, boolean costConfirmed,
                                String planHash, String actor, long at) {

    public enum Source {
        /** 工具调用的人工确认（generate_image 的 OperationApproval）。 */
        TOOL_APPROVAL,
        /** Web 直连：用户显式点击即视为授权。 */
        DIRECT_UI,
        /** 配置向导的最小真实生图自检。 */
        MINIMAL_SELF_CHECK
    }

    /** 为某个计划开具凭据；{@code costConfirmed} 必须由调用方按费用三态决定。 */
    public static PlanAuthorization forPlan(ExecutionPlan plan, Source source,
                                            boolean costConfirmed, String actor) {
        if (plan == null) throw new IllegalArgumentException("ExecutionPlan 不能为空");
        return new PlanAuthorization("auth-" + UUID.randomUUID(), source, costConfirmed,
                plan.planHash(), actor, System.currentTimeMillis());
    }

    /**
     * 本凭据是否覆盖给定计划。
     *
     * <p>三个条件缺一不可：费用已确认、hash 一致、ID 非空。</p>
     */
    public boolean covers(ExecutionPlan plan) {
        return authorizationId != null && !authorizationId.isBlank()
                && costConfirmed
                && plan != null
                && planHash != null && planHash.equals(plan.planHash());
    }

    /** 不覆盖时的人话原因（供确认弹窗与错误消息直接展示）。 */
    public String rejectionReason(ExecutionPlan plan) {
        if (authorizationId == null || authorizationId.isBlank()) return "尚未获得授权";
        if (!costConfirmed) return "费用未确认";
        if (plan == null || !planHash.equals(plan.planHash())) {
            return "计划已变化（模型/参数/费用与授权时不一致），需要重新确认";
        }
        return "授权有效";
    }
}
