package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig.ApprovalMode;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig.CommandRule;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig.FileAccessScope;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * The single authoritative policy entry point (§5, §18).
 *
 * <p>Every operation is described once as an immutable {@link OperationDescriptor}
 * and evaluated once. The engine returns one structured decision: ALLOW, DENY or
 * REQUIRE_APPROVAL (the {@code ASK} decision). It never opens an approval card
 * itself, never calls a model, and never executes anything.</p>
 *
 * <p>Decision inputs are the approval mode (§4.3 matrix), the command approval
 * rules (§7), the file access scope (§6) and the operation classification
 * (R/F/C/H, §4.2). The old sandbox / network / danger-full-access switches are
 * deliberately absent: they no longer take part in the decision (§3.2).</p>
 */
@RequiredArgsConstructor
public final class ApprovalPolicyEngine {
    private final SecurityGuard guard;

    /** Evaluates using the currently effective mode. */
    public PolicyDecision evaluate(OperationDescriptor operation) {
        return evaluate(operation, effectiveMode());
    }

    /** Evaluates using an execution snapshot instead of the mutable current mode. */
    public PolicyDecision evaluate(OperationDescriptor operation, ApprovalMode snapshotMode) {
        ApprovalMode mode = snapshotMode == null ? effectiveMode() : snapshotMode;
        AgentSecurityConfig config = guard == null ? null : guard.securityConfig();
        FileAccessScope fileAccess = config == null
                ? FileAccessScope.WORKSPACE_ONLY : config.getFileAccess();
        List<CommandRule> rules = config == null
                ? AgentSecurityConfig.defaultCommandRules() : config.getCommandRules();
        return evaluate(operation, mode, fileAccess, rules);
    }

    /** Full evaluation; exposed for tests and for the read-only preview API. */
    public PolicyDecision evaluate(OperationDescriptor operation, ApprovalMode mode,
                                   FileAccessScope fileAccess, List<CommandRule> rules) {
        if (operation == null) {
            return deny(mode, "INVALID_DESCRIPTOR", "操作描述缺失，无法判定");
        }
        // 1. Identity / integrity failures outrank every approval (§5).
        if (operation.hardDeny()) {
            return switch (operation.hardDenyReason()) {
                case PATH_UNRESOLVABLE -> deny(mode, "PATH_UNRESOLVABLE", "无法安全解析执行路径");
                case UNSUPPORTED_UNC -> deny(mode, "UNSUPPORTED_UNC", "不支持的 UNC 路径");
                case INTEGRITY -> deny(mode, "INTEGRITY_DENIED", "操作未通过身份或完整性校验");
            };
        }
        // 不可逆操作（知识库文档删除 / 来源替换）：强制人工确认必须先于
        // FULL_AUTO 快捷放行，避免"全自动模式"绕过删除确认。
        if (operation.forceConfirmation()) {
            return ask(mode, "EXPLICIT_CONFIRMATION_REQUIRED",
                    "该操作不可逆，必须由人工确认", operation.requiredActions());
        }
        boolean incompleteCommand = ShellCommandParser.incomplete(operation);
        // FULL_AUTO is an explicit user-selected product mode: after the UI risk
        // disclosure it skips approval cards entirely, including commands the
        // parser cannot statically prove (redirects, inline -c/-e scripts,
        // command substitution, …) — only the hard-deny/forceConfirmation gates
        // above remain authoritative.
        if (mode == ApprovalMode.FULL_AUTO) {
            return allow(mode, "FULL_AUTO_MODE");
        }
        if (operation.operationKind() == OperationDescriptor.OperationKind.UNKNOWN) {
            return ask(mode, "UNKNOWN_OPERATION", "无法识别该操作的具体效果", operation.requiredActions());
        }

        // 2. Directory scope is evaluated before any approval convenience (§6.1).
        // Keep collecting command-rule evidence below so one card explains both
        // the path exception and every matching rule.
        boolean outsideWorkspace = !operation.withinWorkspace();
        String scopeReasonCode = outsideWorkspace && fileAccess != FileAccessScope.HOST_ACCESSIBLE
                ? "PATH_EXCEPTION_REQUIRED" : "";
        String scopeDetail = outsideWorkspace && fileAccess != FileAccessScope.HOST_ACCESSIBLE
                ? "该路径在当前可访问目录之外，需要单次例外" : "";

        // 2.5 Sensitive directories always require a human: even when the user has
        //     opened up host access, paths that carry credentials, keys or system
        //     state must never be auto-approved by a model. This check runs before
        //     the file-access relaxation below so it cannot be waived by it.
        if (scopeReasonCode.isBlank() && touchesSensitivePath(operation)) {
            scopeReasonCode = "SENSITIVE_PATH";
            scopeDetail = "该操作涉及敏感目录（凭据、密钥或系统状态），必须由人工确认";
        }

        // 3. Scope that cannot be reliably constrained must be reported, never
        //    silently claimed as isolated (§6.3 / A18). However, once the user has
        //    explicitly granted host-accessible scope, the platform's inability to
        //    statically bound a command's paths is no longer a reason to block:
        //    the grant already covers the "where". Risk is then decided by the
        //    mode matrix below (high-impact commands still ask and go to audit).
        if (scopeReasonCode.isBlank() && operation.scopeUnverifiable()
                && fileAccess != FileAccessScope.HOST_ACCESSIBLE) {
            scopeReasonCode = "SCOPE_UNVERIFIABLE";
            scopeDetail = "当前平台无法可靠约束该命令的路径效果，请明确扩大范围或取消";
        }

        // 4. Command rules always force approval, in every mode (U-04 / §7.1).
        List<CommandRuleMatcher.RuleHit> ruleHits = List.of();
        if (operation.operationKind() == OperationDescriptor.OperationKind.PROCESS_EXECUTION) {
            String command = operation.argv().isEmpty() ? "" : operation.argv().get(0);
            ruleHits = CommandRuleMatcher.match(command, rules);
            if (!ruleHits.isEmpty() && scopeReasonCode.isBlank()) {
                return askWithRules(mode, "RULE_MATCH",
                        "命中命令审批规则：" + CommandRuleMatcher.describe(ruleHits),
                        operation.requiredActions(), ruleHits);
            }
        }

        if (!scopeReasonCode.isBlank()) {
            String detail = scopeDetail;
            if (!ruleHits.isEmpty()) {
                detail += "；同时" + CommandRuleMatcher.describe(ruleHits);
            }
            return askWithRules(mode, scopeReasonCode, detail,
                    operation.requiredActions(), ruleHits);
        }

        if (incompleteCommand) {
            // R-A2：AUTO 档"范围内自治"——命令能否被静态解析不再作为拦截理由。
            // 范围已由上面的 scopeReasonCode 判定锁定在工作空间内，解析不完整的
            // 命令（heredoc、-c 内联、for 循环、awk）在 AUTO 下直接放行，交由沙箱兜底。
            // R-A3：该放宽以沙箱能力为前置条件——enforcement == NONE 时不得放宽。
            if (mode == ApprovalMode.AUTO && operation.sandboxEnforcement() != ProcessSandboxProvider.Enforcement.NONE) {
                return allow(mode, "AUTO_SCOPE_SANDBOXED");
            }
            return ask(mode, "COMMAND_PARSE_INCOMPLETE", "命令语法无法完整解析，必须由人工确认",
                    operation.requiredActions());
        }

        // 5. Mode matrix (§4.3).
        return switch (operation.operationKind()) {
            case FILE_READ, DIRECTORY_LIST -> allow(mode, "READ_ONLY");
            // Explicit user-directed task cancellation is a control-plane stop
            // action. Identity and ownership are checked by the tool/manager;
            // it must not create another approval prompt.
            case TASK_CONTROL -> allow(mode, "TASK_CANCELLATION");
            case FILE_WRITE, FILE_EDIT -> evaluateFileChange(operation, mode, outsideWorkspace);
            case PROCESS_EXECUTION -> evaluateProcess(operation, mode);
            case NETWORK_REQUEST -> evaluateNetwork(operation, mode);
            case UNKNOWN -> ask(mode, "UNKNOWN_OPERATION", "无法识别该操作的具体效果", operation.requiredActions());
        };
    }

    /** F: routine in-scope file edits are automatic in AUTO; H: out-of-scope or destructive edits ask. */
    private PolicyDecision evaluateFileChange(OperationDescriptor operation, ApprovalMode mode,
                                              boolean outsideWorkspace) {
        boolean highImpact = operation.delete()
                || operation.risk() == OperationDescriptor.Risk.HIGH
                || operation.risk() == OperationDescriptor.Risk.CRITICAL
                || operation.risk() == OperationDescriptor.Risk.UNKNOWN
                || operation.externalSideEffect()
                || !operation.networkTargets().isEmpty();
        if (!highImpact && !outsideWorkspace) {
            return switch (mode) {
                case MANUAL -> ask(mode, "MODE_REQUIRES_APPROVAL", "手动模式：文件修改需要人工审批",
                        operation.requiredActions());
                case AUTO -> allow(mode, "PROJECT_EDIT");
                case FULL_AUTO -> allow(mode, "FULL_AUTO_MODE");
            };
        }
        // §5.3 / R-A3：路径越界（工作空间外）在 AUTO 下仍需确认——"范围内自治"的
        // 范围就是工作空间，越界不能靠沙箱兜底（三平台均无完整读隔离），必须人工。
        if (outsideWorkspace) {
            return switch (mode) {
                case MANUAL -> ask(mode, "MODE_REQUIRES_APPROVAL",
                        "工作空间外的文件修改需要人工审批", operation.requiredActions());
                case AUTO -> ask(mode, "OUT_OF_SCOPE_FILE_CHANGE",
                        "工作空间外的文件修改需要人工审批（自动模式只覆盖工作空间内）",
                        operation.requiredActions());
                case FULL_AUTO -> allow(mode, "FULL_AUTO_MODE");
            };
        }
        // H: high-impact change within scope.
        return switch (mode) {
            case MANUAL -> ask(mode, "MODE_REQUIRES_APPROVAL",
                    "高影响文件变更需要人工审批", operation.requiredActions());
            case AUTO -> allow(mode, "AUTO_MODE_HIGH_IMPACT");
            case FULL_AUTO -> allow(mode, "FULL_AUTO_MODE");
        };
    }

    /**
     * C/H command matrix (§4.3). Classification comes from the concrete command
     * (§4.2), never from the program name alone.
     */
    private PolicyDecision evaluateProcess(OperationDescriptor operation, ApprovalMode mode) {
        String command = operation.argv().isEmpty() ? "" : operation.argv().get(0);
        boolean highImpact = CommandRiskClassifier.isHighImpactOrUnknown(command)
                || operation.risk() == OperationDescriptor.Risk.HIGH
                || operation.risk() == OperationDescriptor.Risk.CRITICAL
                || operation.risk() == OperationDescriptor.Risk.UNKNOWN
                || operation.externalSideEffect()
                || !operation.networkTargets().isEmpty();
        if (highImpact) {
            if (mode == ApprovalMode.AUTO && !operation.networkTargets().isEmpty()
                    && !operation.networkConfined()) {
                return ask(mode, "NETWORK_NOT_CONFINED",
                        "当前网络操作没有可验证的网络隔离能力，必须由人工确认",
                        operation.requiredActions());
            }
            return switch (mode) {
                // MANUAL 下高危/效果未知的命令仍先过 AI 审计，AI 认定仍高危才
                // 落到人工卡（由审计服务按 ASK 决策触发）。AUTO 的范围已被 UI 锁定在
                // 双根工作空间（默认 + 会话当前）内：命令本身越界已在上面的
                // scopeReasonCode 判定里拦住，走到这里说明路径确实在工作空间内，
                // 高危与否不再要求人工，与 evaluateFileChange 的 AUTO 分支一致。
                case MANUAL -> ask(mode, "MODE_REQUIRES_APPROVAL",
                        "高影响或效果未知的命令需要审批", operation.requiredActions());
                case AUTO -> allow(mode, "AUTO_MODE_HIGH_IMPACT");
                case FULL_AUTO -> allow(mode, "FULL_AUTO_MODE");
            };
        }
        return switch (mode) {
            case MANUAL -> ask(mode, "MODE_REQUIRES_APPROVAL", "手动模式：命令执行需要人工审批",
                    operation.requiredActions());
            case AUTO -> allow(mode, "LOW_RISK_PROCESS");
            case FULL_AUTO -> allow(mode, "FULL_AUTO_MODE");
        };
    }

    /**
     * True when the operation targets a directory that holds credentials, keys or
     * system state. Such operations always require a human, regardless of the
     * file-access scope the user granted — an "allow outside workspace" grant is
     * about reach, not about waiving the protection of secrets (§6.3).
     */
    private static boolean touchesSensitivePath(OperationDescriptor operation) {
        if (operation == null) return false;
        List<String> candidates = new java.util.ArrayList<>(operation.canonicalPaths());
        candidates.addAll(operation.argv());
        if (operation.cwd() != null && !operation.cwd().isBlank()) {
            candidates.add(operation.cwd());
        }
        for (String raw : candidates) {
            if (raw == null || raw.isBlank()) continue;
            String value = raw.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
            for (String marker : SENSITIVE_PATH_MARKERS) {
                if (value.contains(marker)) return true;
            }
        }
        return false;
    }

    /**
     * Path fragments whose contents are secrets or host control state.
     *
     * <p>Single shared list ({@link SensitivePathMarkers}) so the approval
     * engine, the outbound media boundary and the sandbox read masking deny
     * exactly the same paths.</p>
     */
    static final List<String> SENSITIVE_PATH_MARKERS = SensitivePathMarkers.MARKERS;

    /**
     * Network side effects follow the mode matrix, not a separate network switch
     * (§3.2). An unrecognized or external-effect request is H; a read-only fetch
     * of a known target is C.
     */
    private PolicyDecision evaluateNetwork(OperationDescriptor operation, ApprovalMode mode) {
        if (mode == ApprovalMode.AUTO && !operation.networkConfined()) {
            return ask(mode, "NETWORK_NOT_CONFINED",
                    "当前网络操作没有可验证的网络隔离能力，必须由人工确认",
                    operation.requiredActions());
        }
        boolean highImpact = operation.externalSideEffect()
                || operation.risk() == OperationDescriptor.Risk.HIGH
                || operation.risk() == OperationDescriptor.Risk.CRITICAL
                || operation.risk() == OperationDescriptor.Risk.UNKNOWN
                || operation.write() || operation.delete();
        if (highImpact) {
            return switch (mode) {
                // 网络请求与命令执行同一套规则（§4.3）：MANUAL 下高危/外部发送
                // 仍先过 AI 审计，AI 认定仍高危才弹人工卡。多数网络操作不携带本地
                // 路径（withinWorkspace 恒为 true），少数携带路径的（发送/摄取本地
                // 文件）若越界已在上面的 scope 检查里被拦住、不会走到这里；走到这里
                // 即代表范围已确认在工作空间内，与命令执行的 AUTO 分支保持一致不再
                // 强制人工。
                case MANUAL -> ask(mode, "MODE_REQUIRES_APPROVAL",
                        "网络访问或外部发送需要审批", operation.requiredActions());
                case AUTO -> allow(mode, "AUTO_MODE_HIGH_IMPACT");
                case FULL_AUTO -> allow(mode, "FULL_AUTO_MODE");
            };
        }
        return switch (mode) {
            case MANUAL -> ask(mode, "MODE_REQUIRES_APPROVAL", "手动模式：网络访问需要人工审批",
                    operation.requiredActions());
            case AUTO -> allow(mode, "LOW_RISK_NETWORK");
            case FULL_AUTO -> allow(mode, "FULL_AUTO_MODE");
        };
    }

    /** The mode currently in force on the guard, or the AUTO default. */
    public ApprovalMode effectiveMode() {
        return guard == null || guard.getApprovalMode() == null
                ? ApprovalMode.AUTO : guard.getApprovalMode();
    }

    /** Read-only file access scope currently in force. */
    public FileAccessScope effectiveFileAccess() {
        AgentSecurityConfig config = guard == null ? null : guard.securityConfig();
        return config == null ? FileAccessScope.WORKSPACE_ONLY : config.getFileAccess();
    }

    private static PolicyDecision allow(ApprovalMode mode, String reasonCode) {
        return new PolicyDecision(Decision.ALLOW, reasonCode, reasonCode, List.of(),
                mode, List.of(), List.of());
    }

    private static PolicyDecision ask(ApprovalMode mode, String reasonCode, String detail,
                                      List<String> capabilities) {
        return askWithRules(mode, reasonCode, detail, capabilities, List.of());
    }

    private static PolicyDecision askWithRules(ApprovalMode mode, String reasonCode, String detail,
                                               List<String> capabilities,
                                               List<CommandRuleMatcher.RuleHit> ruleHits) {
        return new PolicyDecision(Decision.ASK, reasonCode, detail, capabilities,
                mode, ruleHits, List.of());
    }

    private static PolicyDecision deny(ApprovalMode mode, String reasonCode, String detail) {
        return new PolicyDecision(Decision.DENY, reasonCode, detail, List.of(),
                mode, List.of(), List.of(reasonCode));
    }

    public enum Decision { ALLOW, ASK, DENY }

    /**
     * One authoritative decision for one operation.
     *
     * @param decision          ALLOW / ASK (requires approval) / DENY
     * @param reasonCode        stable reason code (§12.2)
     * @param matchedRule       human-readable explanation of the trigger
     * @param requiredCapabilities capabilities the operation needs
     * @param effectiveMode     approval mode used for this evaluation
     * @param matchedRules      command rule hits, merged (never one card per rule)
     * @param blockedBy         denial reasons
     */
    public record PolicyDecision(Decision decision, String reasonCode, String matchedRule,
                                 List<String> requiredCapabilities,
                                 ApprovalMode effectiveMode,
                                 List<CommandRuleMatcher.RuleHit> matchedRules,
                                 List<String> blockedBy) {
        public PolicyDecision {
            decision = decision == null ? Decision.DENY : decision;
            reasonCode = reasonCode == null ? "UNKNOWN" : reasonCode;
            matchedRule = matchedRule == null ? "" : matchedRule;
            requiredCapabilities = requiredCapabilities == null ? List.of() : List.copyOf(requiredCapabilities);
            effectiveMode = effectiveMode == null ? ApprovalMode.AUTO : effectiveMode;
            matchedRules = matchedRules == null ? List.of() : List.copyOf(matchedRules);
            blockedBy = blockedBy == null ? List.of() : List.copyOf(blockedBy);
        }

        public boolean requiresApproval() { return decision == Decision.ASK; }
    }
}
