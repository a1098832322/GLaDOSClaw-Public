package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.ChannelSecurityPolicy;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通道专用策略的硬闸门与无 UI 回退（FR-BOT-S04 / FR-BOT-S05）。
 *
 * <p>本类只做两件事，且都发生在 {@link ApprovalPolicyEngine} 的结论之上：</p>
 * <ol>
 *   <li><b>硬闸门</b>：进程白名单、网络白名单、进程/网络禁用。这些在引擎判定
 *       <em>之前</em>生效——低风险命令也不能绕过通道白名单。</li>
 *   <li><b>无 UI 回退</b>：引擎判定为 ASK 时，按通道策略决定"立即拒绝"还是"转远程审批"，
 *       绝不因为 BOT 用户不在电脑旁而无限挂起桌面审批卡。</li>
 * </ol>
 *
 * <p>本类不创建审批卡、不阻塞、不执行任何操作。</p>
 */
public final class ChannelPolicyGate {

    /** 决策结果码，与 §9.2 的审计口径一致。 */
    public enum Outcome {
        /** 引擎判定为允许，且未命中通道闸门。 */
        GLOBAL_ALLOW,
        /** 通道策略额外放行（当前实现复用引擎结论，保留码位供审计区分）。 */
        AUTO_ALLOW,
        /** 需要人工确认但 BOT 无 UI，按回退策略拒绝。 */
        DENY_NO_UI,
        /** 命中通道硬闸门（白名单/禁用），与是否有 UI 无关。 */
        CHANNEL_GATE_DENY,
        /** 命中系统硬闸门。 */
        HARD_DENY,
        /** 转远程审批等待确认。 */
        ASK_REMOTE,
        /** 需要人工确认且回退策略为继承全局（可能等待桌面窗口）。 */
        INHERIT
    }

    private ChannelPolicyGate() { }

    /**
     * 通道级硬闸门。返回非空表示必须拒绝，调用方不得再开审批卡。
     *
     * @param operation 已规范化的操作描述
     * @param policy    通道策略；{@code null} 或未覆盖时返回 {@code null}
     */
    public static String hardGate(OperationDescriptor operation, ChannelSecurityPolicy policy) {
        if (operation == null || policy == null || !policy.isOverriding()) return null;
        if (operation.hardDeny()) {
            return "操作未通过身份或完整性校验，远程策略无法放行";
        }
        if (operation.operationKind() == OperationDescriptor.OperationKind.PROCESS_EXECUTION) {
            String executable = operation.argv().isEmpty() ? "" : operation.argv().get(0);
            switch (policy.getProcessPolicy()) {
                case DENY -> {
                    return "当前 BOT 通道策略禁止进程执行";
                }
                case ALLOWLIST -> {
                    if (operation.argv().size() != 1) return "命令语法无法完整解析，通道白名单策略下拒绝";
                    ShellCommandParser.ParseResult parsed = ShellCommandParser.verifiedForCurrentShell(executable);
                    if (!parsed.complete()) return "命令语法无法完整解析，通道白名单策略下拒绝";
                    for (ShellCommandParser.Segment segment : parsed.segments()) {
                        if (!policy.allowsExecutable(segment.raw())) {
                            return "命令不在当前 BOT 通道的白名单内：" + safeExecutable(segment.raw());
                        }
                    }
                }
                case INHERIT -> { }
            }
        }
        if (operation.operationKind() == OperationDescriptor.OperationKind.NETWORK_REQUEST) {
            switch (policy.getNetworkPolicy()) {
                case DENY -> {
                    return "当前 BOT 通道策略禁止外部网络访问";
                }
                case ALLOWLIST -> {
                    if (!operation.networkTargets().isEmpty()) {
                        for (String target : operation.networkTargets()) {
                            if (!policy.allowsNetworkTarget(target)) {
                                return "网络目标不在当前 BOT 通道的白名单内：" + safeTarget(target);
                            }
                        }
                    } else if (operation.externalSideEffect()) {
                        // 无法枚举目标的外发请求在白名单模式下保守拒绝
                        return "当前 BOT 通道仅允许白名单内的网络目标，该请求的目标无法确认";
                    }
                }
                case INHERIT -> { }
            }
        }
        return null;
    }

    /**
     * 需要人工确认时的回退结论。
     *
     * @return 稳定错误消息（拒绝）或 {@code null} 表示交回既有审批流程
     */
    public static String noUiFallback(OperationDescriptor operation, ChannelSecurityPolicy policy,
                                      String reasonCode) {
        if (policy == null || !policy.isOverriding()) return null;
        return switch (policy.getApprovalFallback()) {
            case DENY -> denyMessage(reasonCode);
            // INHERIT：沿用现有机制（可能等待桌面窗口），此处交回调用方
            case INHERIT, REMOTE_APPROVAL -> null;
        };
    }

    /**
     * 稳定、可读、不泄露内部细节的拒绝模板（§9.3）。
     *
     * <p>刻意<b>不</b>提示用户"把全局安全模式改成全自动"——那会扩大 Web/CLI/桌面
     * 的风险范围，是需求明确禁止的解决路径。</p>
     */
    public static String denyMessage(String reasonCode) {
        return "当前操作被远程安全策略拒绝：需要人工确认，但当前 BOT 通道未启用远程审批。\n"
                + "你可以：\n"
                + "1. 在电脑端完成授权；或\n"
                + "2. 在环境配置 → 安全配置 → BOT 通道安全中调整该通道策略。\n"
                + "（原因码：" + (reasonCode == null || reasonCode.isBlank() ? "REMOTE_DENY" : reasonCode) + "）";
    }

    /**
     * 该操作是否允许走远程审批（§6.3.2-9）。
     *
     * <p>高风险系统操作、凭据读取、任意外发和破坏性操作<b>永远</b>不能被 BOT 远程批准，
     * 必须硬拒绝。</p>
     */
    public static boolean isRemoteApprovable(OperationDescriptor operation, ChannelSecurityPolicy policy) {
        if (operation == null || policy == null || !policy.isOverriding()) return false;
        if (policy.getApprovalFallback() != ChannelSecurityPolicy.ApprovalFallback.REMOTE_APPROVAL) return false;
        if (operation.hardDeny()) return false;
        if (operation.delete()) return false;
        if (operation.risk() == OperationDescriptor.Risk.CRITICAL) return false;
        if (operation.externalSideEffect() && operation.networkTargets().isEmpty()
                && operation.operationKind() == OperationDescriptor.OperationKind.NETWORK_REQUEST) {
            // 目标不明的外发一律不可远程批准
            return false;
        }
        return !touchesSensitivePath(operation);
    }

    /** 是否命中敏感目录（凭据、密钥、系统状态）。 */
    public static boolean touchesSensitivePath(OperationDescriptor operation) {
        if (operation == null) return false;
        java.util.List<String> candidates = new java.util.ArrayList<>(operation.canonicalPaths());
        candidates.addAll(operation.argv());
        if (operation.cwd() != null && !operation.cwd().isBlank()) candidates.add(operation.cwd());
        for (String raw : candidates) {
            if (raw == null || raw.isBlank()) continue;
            String value = raw.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
            for (String marker : ApprovalPolicyEngine.SENSITIVE_PATH_MARKERS) {
                if (value.contains(marker)) return true;
            }
        }
        return false;
    }

    /** 决策审计（§9.2）：区分全局允许、BOT 自动允许、无 UI 拒绝、硬闸门与远程审批。 */
    public static void audit(String sessionKey, OperationDescriptor operation,
                             ChannelSecurityPolicy policy, Outcome outcome, String reasonCode,
                             String actor, String channel) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("channel", channel == null ? "" : channel);
        extra.put("channel_policy_mode", policy == null ? "NONE" : policy.getMode().name());
        extra.put("approval_fallback", policy == null ? "NONE" : policy.getApprovalFallback().name());
        extra.put("operation_kind", operation == null ? "UNKNOWN" : operation.operationKind().name());
        extra.put("risk", operation == null ? "UNKNOWN" : operation.risk().name());
        extra.put("tool", operation == null ? "" : operation.toolId());
        extra.put("decision", outcome.name());
        extra.put("reason_code", reasonCode == null ? "" : reasonCode);
        extra.put("session", sessionKey == null ? "" : sessionKey);
        if (outcome == Outcome.HARD_DENY || outcome == Outcome.CHANNEL_GATE_DENY || outcome == Outcome.DENY_NO_UI) {
            AuditLog.denied("bot.policyDecision", actor, operation == null ? "" : operation.toolId(),
                    reasonCode == null ? outcome.name() : reasonCode, extra);
        } else {
            AuditLog.event("bot.policyDecision", actor, operation == null ? "" : operation.toolId(),
                    outcome.name(), extra);
        }
    }

    private static String safeExecutable(String executable) {
        if (executable == null || executable.isBlank()) return "(空)";
        String value = executable.replaceAll("[\\r\\n]", " ").trim();
        return value.length() > 80 ? value.substring(0, 80) + "…" : value;
    }

    private static String safeTarget(String target) {
        if (target == null || target.isBlank()) return "(空)";
        String value = target.replaceAll("[\\r\\n]", " ").trim();
        return value.length() > 120 ? value.substring(0, 120) + "…" : value;
    }
}
