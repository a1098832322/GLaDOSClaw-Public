package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.security.SandboxInvocationPolicy;
import com.zl.ai.gladosclaw.security.SandboxMode;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig.FileAccessScope;
import com.zl.ai.gladosclaw.config.ChannelSecurityPolicy;
import java.util.Set;

/** Immutable per-execution capability policy. */
public record ToolInvocationPolicy(
        Set<String> allowedTools,
        Set<String> deniedTools,
        boolean networkAllowed,
        boolean processAllowed,
        SandboxInvocationPolicy sandboxPolicy,
        AgentSecurityConfig.ApprovalMode approvalMode,
        FileAccessScope fileAccess,
        String approvalPolicyVersion,
        /**
         * 来源通道的专用安全策略快照（FR-BOT-S02）。
         *
         * <p>{@code null} 表示无通道覆盖（Web/CLI/桌面与未配置策略的通道），行为与扩展前一致。
         * 随执行快照流动，因此子 Agent、重试、并发与 Provider 切换自动继承原始 BOT 策略——
         * 这正是它放在本记录而不是执行上下文之外的原因。</p>
         */
        ChannelSecurityPolicy channelSecurity) {
    public ToolInvocationPolicy {
        allowedTools = allowedTools == null ? Set.of() : Set.copyOf(allowedTools);
        deniedTools = deniedTools == null ? Set.of() : Set.copyOf(deniedTools);
        if (sandboxPolicy == null) {
            sandboxPolicy = new SandboxInvocationPolicy(SandboxMode.DANGER_FULL_ACCESS,
                    java.nio.file.Path.of(System.getProperty("user.dir")), networkAllowed, "", false);
        }
        approvalPolicyVersion = approvalPolicyVersion == null ? "" : approvalPolicyVersion;
        approvalMode = approvalMode == null ? AgentSecurityConfig.ApprovalMode.AUTO : approvalMode;
        fileAccess = fileAccess == null ? FileAccessScope.WORKSPACE_ONLY : fileAccess;
    }

    /** Full canonical constructor for callers that do not carry a channel policy. */
    public ToolInvocationPolicy(Set<String> allowedTools, Set<String> deniedTools,
                                boolean networkAllowed, boolean processAllowed,
                                SandboxInvocationPolicy sandboxPolicy,
                                AgentSecurityConfig.ApprovalMode approvalMode,
                                FileAccessScope fileAccess,
                                String approvalPolicyVersion) {
        this(allowedTools, deniedTools, networkAllowed, processAllowed, sandboxPolicy,
                approvalMode, fileAccess, approvalPolicyVersion, null);
    }

    /** Compatibility constructor for callers that do not carry file scope. */
    public ToolInvocationPolicy(Set<String> allowedTools, Set<String> deniedTools,
                                boolean networkAllowed, boolean processAllowed,
                                SandboxInvocationPolicy sandboxPolicy,
                                AgentSecurityConfig.ApprovalMode approvalMode,
                                String approvalPolicyVersion) {
        this(allowedTools, deniedTools, networkAllowed, processAllowed, sandboxPolicy,
                approvalMode, FileAccessScope.WORKSPACE_ONLY, approvalPolicyVersion, null);
    }

    public ToolInvocationPolicy(Set<String> allowedTools, Set<String> deniedTools,
                                boolean networkAllowed, boolean processAllowed) {
        this(allowedTools, deniedTools, networkAllowed, processAllowed, null, null,
                FileAccessScope.WORKSPACE_ONLY, "", null);
    }

    public ToolInvocationPolicy(Set<String> allowedTools, Set<String> deniedTools,
                                boolean networkAllowed, boolean processAllowed,
                                SandboxInvocationPolicy sandboxPolicy) {
        this(allowedTools, deniedTools, networkAllowed, processAllowed, sandboxPolicy, null,
                FileAccessScope.WORKSPACE_ONLY, "", null);
    }

    public static ToolInvocationPolicy permissive() {
        return new ToolInvocationPolicy(Set.of(), Set.of(), true, true, null, null,
                FileAccessScope.WORKSPACE_ONLY, "", null);
    }

    /** 复制并替换来源通道策略，其余字段保持不变。 */
    public ToolInvocationPolicy withChannelSecurity(ChannelSecurityPolicy policy) {
        return new ToolInvocationPolicy(allowedTools, deniedTools, networkAllowed, processAllowed,
                sandboxPolicy, approvalMode, fileAccess, approvalPolicyVersion, policy);
    }

    /** 复制并替换审批模式与文件范围（用于通道策略覆盖），来源通道策略一并带上。 */
    public ToolInvocationPolicy withApproval(AgentSecurityConfig.ApprovalMode mode,
                                             FileAccessScope scope,
                                             ChannelSecurityPolicy policy) {
        return new ToolInvocationPolicy(allowedTools, deniedTools, networkAllowed, processAllowed,
                sandboxPolicy, mode, scope, approvalPolicyVersion, policy);
    }

    /** 是否受通道专用安全策略约束。 */
    public boolean hasChannelSecurity() {
        return channelSecurity != null && channelSecurity.isOverriding();
    }
}
