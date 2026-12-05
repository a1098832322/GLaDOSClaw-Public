package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;

/**
 * Applies the single authoritative policy decision and, only when needed, opens
 * one approval request.
 *
 * <p>§5 requires one {@code operationId} and one immutable description per
 * operation, with every approval reason merged before any card is shown. This
 * class is that merge point: it evaluates the policy once, records an automatic
 * decision, and otherwise delegates to
 * {@link SecurityApprovalService#requestOperation} which merges concurrent
 * requests for the same fingerprint into a single card.</p>
 */
public final class OperationApproval {
    private OperationApproval() { }

    public static String check(SecurityGuard guard, SecurityApprovalService approvals,
                               String sessionKey, AgentExecutionContext context,
                               OperationDescriptor operation, String justification,
                               String command, String workingDirectory) {
        return check(guard, approvals, sessionKey, context, operation, justification,
                command, workingDirectory, null);
    }

    /**
     * @param snapshotMode execution-time mode snapshot; a live tightening takes
     *                     effect immediately while a relaxation is ignored until
     *                     the next execution captures it.
     */
    public static String check(SecurityGuard guard, SecurityApprovalService approvals,
                               String sessionKey, AgentExecutionContext context,
                               OperationDescriptor operation, String justification,
                               String command, String workingDirectory,
                               AgentSecurityConfig.ApprovalMode snapshotMode) {
        // Maintenance roots are a separate hard gate. Check them before the
        // mode matrix so FULL_AUTO cannot widen a system-maintenance scope.
        if (approvals != null && approvals.isMaintenanceExecution(context)) {
            SecurityApprovalService.ApprovalDecision maintenanceDecision = approvals.requestOperation(
                    sessionKey, context, operation, justification, command, workingDirectory,
                    "MAINTENANCE", java.util.List.of(), "maintenance_scope");
            return maintenanceDecision == SecurityApprovalService.ApprovalDecision.DENIED
                    ? "操作被系统维护范围拒绝（MAINTENANCE）" : null;
        }
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);
        // A top-level request carries an immutable policy snapshot. It must win
        // over mutable process-wide state so concurrent chat turns cannot change
        // one another's approval mode or file scope.
        AgentSecurityConfig.ApprovalMode configuredMode = guard == null && approvals != null
                ? approvals.getApprovalMode() : engine.effectiveMode();
        boolean hasTurnSnapshot = context != null && context.toolInvocationPolicy() != null
                && !context.toolInvocationPolicy().approvalPolicyVersion().isBlank();
        AgentSecurityConfig.ApprovalMode current = hasTurnSnapshot
                ? context.toolInvocationPolicy().approvalMode() : configuredMode;
        AgentSecurityConfig.ApprovalMode effective = lowerAutomation(current, snapshotMode);
        AgentSecurityConfig.FileAccessScope fileAccess = !hasTurnSnapshot
                ? (guard == null ? AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY
                : guard.securityConfig().getFileAccess())
                : context.toolInvocationPolicy().fileAccess();
        AgentSecurityConfig securityConfig = guard == null ? null : guard.securityConfig();
        java.util.List<AgentSecurityConfig.CommandRule> rules = securityConfig == null
                ? AgentSecurityConfig.defaultCommandRules() : securityConfig.getCommandRules();
        ApprovalPolicyEngine.PolicyDecision policy = engine.evaluate(operation, effective, fileAccess, rules);

        // FR-BOT-S04：通道专用硬闸门先于引擎结论生效。进程/网络白名单与禁用
        // 不是"另一种审批"，低风险命令也不能绕过它。
        com.zl.ai.gladosclaw.config.ChannelSecurityPolicy channelPolicy = channelPolicyOf(context);
        if (channelPolicy != null) {
            String gateError = ChannelPolicyGate.hardGate(operation, channelPolicy);
            if (gateError != null) {
                ChannelPolicyGate.audit(sessionKey, operation, channelPolicy,
                        ChannelPolicyGate.Outcome.CHANNEL_GATE_DENY, policy.reasonCode(),
                        actorOf(context), channelOf(context));
                return gateError;
            }
        }

        if (policy.decision() == ApprovalPolicyEngine.Decision.ALLOW) {
            if (approvals != null) approvals.recordAutoAllowed(sessionKey, context, operation, policy);
            if (channelPolicy != null) {
                ChannelPolicyGate.audit(sessionKey, operation, channelPolicy,
                        ChannelPolicyGate.Outcome.GLOBAL_ALLOW, policy.reasonCode(),
                        actorOf(context), channelOf(context));
            }
            return null;
        }
        if (policy.decision() == ApprovalPolicyEngine.Decision.DENY) {
            if (channelPolicy != null) {
                ChannelPolicyGate.audit(sessionKey, operation, channelPolicy,
                        ChannelPolicyGate.Outcome.HARD_DENY, policy.reasonCode(),
                        actorOf(context), channelOf(context));
            }
            return "操作被安全策略拒绝（" + policy.reasonCode() + "）";
        }

        // FR-BOT-S05：需要人工确认时按通道回退策略处理，绝不无限挂起桌面审批卡。
        if (channelPolicy != null) {
            if (ChannelPolicyGate.isRemoteApprovable(operation, channelPolicy)) {
                ChannelPolicyGate.audit(sessionKey, operation, channelPolicy,
                        ChannelPolicyGate.Outcome.ASK_REMOTE, policy.reasonCode(),
                        actorOf(context), channelOf(context));
                return RemoteApprovalCoordinator.getInstance().requestRemoteApproval(
                        sessionKey, context, operation, policy, channelPolicy, approvals);
            }
            String fallbackDeny = ChannelPolicyGate.noUiFallback(operation, channelPolicy, policy.reasonCode());
            if (fallbackDeny != null) {
                ChannelPolicyGate.audit(sessionKey, operation, channelPolicy,
                        ChannelPolicyGate.Outcome.DENY_NO_UI, policy.reasonCode(),
                        actorOf(context), channelOf(context));
                return fallbackDeny;
            }
            ChannelPolicyGate.audit(sessionKey, operation, channelPolicy,
                    ChannelPolicyGate.Outcome.INHERIT, policy.reasonCode(),
                    actorOf(context), channelOf(context));
        }

        if (approvals == null) {
            return "操作需要用户审批，但当前没有可用的交互审批通道（" + policy.reasonCode() + "）";
        }
        SecurityApprovalService.ApprovalDecision decision = approvals.requestOperation(
                sessionKey, context, operation, justification, command, workingDirectory,
                policy.reasonCode(), policy.matchedRules(), policy.matchedRule());
        return decision == SecurityApprovalService.ApprovalDecision.DENIED
                ? "操作未获批准（" + policy.reasonCode() + "）" : null;
    }

    /** The more conservative (lower automation) of the two modes wins. */
    private static AgentSecurityConfig.ApprovalMode lowerAutomation(
            AgentSecurityConfig.ApprovalMode current,
            AgentSecurityConfig.ApprovalMode snapshot) {
        if (snapshot == null) return current;
        return rank(current) <= rank(snapshot) ? current : snapshot;
    }

    /** 来源通道的专用策略；未配置或为继承模式时返回 {@code null}（零行为变化）。 */
    static com.zl.ai.gladosclaw.config.ChannelSecurityPolicy channelPolicyOf(AgentExecutionContext context) {
        if (context == null || context.toolInvocationPolicy() == null) return null;
        com.zl.ai.gladosclaw.config.ChannelSecurityPolicy policy =
                context.toolInvocationPolicy().channelSecurity();
        return policy != null && policy.isOverriding() ? policy : null;
    }

    /**
     * 审计用 actor。外部通道的 actor 形如 {@code <channel>:<senderId>}
     * （由 MessageRouter.bindAuthoritativeContext 绑定，不接受模型参数覆盖）。
     */
    private static String actorOf(AgentExecutionContext context) {
        return context == null || context.actorId() == null ? "" : context.actorId();
    }

    /** 从 actor 前缀还原来源通道，仅用于审计展示；local:default 视为无通道。 */
    private static String channelOf(AgentExecutionContext context) {
        String actor = actorOf(context);
        int separator = actor.indexOf(':');
        if (separator <= 0) return "";
        String channel = actor.substring(0, separator);
        return "local".equalsIgnoreCase(channel) ? "" : channel;
    }

    private static int rank(AgentSecurityConfig.ApprovalMode mode) {
        return switch (mode == null ? AgentSecurityConfig.ApprovalMode.AUTO : mode) {
            case MANUAL -> 0;
            case AUTO -> 1;
            case FULL_AUTO -> 2;
        };
    }
}
