package com.zl.ai.gladosclaw.harness;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.agent.ReActExecutor;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.ReasoningLevels;
import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 从 {@link HarnessContext} 元数据构建团队请求级权威执行上下文。
 *
 * <p>团队自动路由（Harness）此前只把发起人/安全选择写进元数据，但各 harness 执行器
 * 直接以无上下文的方式跑工具，导致工具裁决回退全局默认 + WORKSPACE_ONLY（FR-06
 * 发布门禁「自动路由丢策略」）。此处把元数据还原成与团队广播成员路径一致的
 * turn 上下文，供 loop/graph/microkernel 执行器在工具调用前注入。</p>
 */
public final class HarnessSecurityContexts {

    private HarnessSecurityContexts() {}

    /** 无安全选择且无发起人时返回 null（调用方保持原有无上下文行为）。 */
    public static AgentExecutionContext build(HarnessContext context, ReActExecutor executor,
                                              SecurityApprovalService approvals, String workspace) {
        Selection sel = selection(context);
        if (sel == null) return null;
        ToolInvocationPolicy policy = policy(context.getMetadata(), sel, approvals, workspace);
        return executor.buildTeamTurnContext(policy, sel.actorId, rootExecutionId(context), sel.teamId);
    }

    /** 面向无单一 ReActExecutor 的 harness（如 graph）——直接按 provider/model 构造 turn 上下文。 */
    public static AgentExecutionContext buildFromProvider(LLMProvider provider, String providerName, String model,
                                                         int maxIterations, int maxTokens, HarnessContext context,
                                                         SecurityApprovalService approvals, String workspace) {
        Selection sel = selection(context);
        if (sel == null) return null;
        ToolInvocationPolicy policy = policy(context.getMetadata(), sel, approvals, workspace);
        String rootExecutionId = rootExecutionId(context);
        return new AgentExecutionContext(provider, providerName, model, maxIterations, maxTokens,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, false, AgentConstants.DEFAULT_TEMPERATURE, 1,
                null, HookDispatcher.noop(), 0L, new CancellationToken(),
                policy, rootExecutionId, "", rootExecutionId,
                sel.actorId == null || sel.actorId.isBlank() ? "local:default" : sel.actorId,
                "instance:default", "", rootExecutionId,
                ReasoningProtocol.NONE, ReasoningLevels.DEFAULT, List.of(), null,
                sel.teamId == null ? "" : sel.teamId,
                // provider/model 直接构造（无模型定义可查）：快照按缺失处理，读取方回退全局查询
                "", false, "");
    }

    private static Selection selection(HarnessContext context) {
        String modeStr = str(context.getMetadata().get("securityApprovalMode"));
        String accessStr = str(context.getMetadata().get("securityFileAccess"));
        String actorId = str(context.getMetadata().get("actorId"));
        String teamId = str(context.getMetadata().get("teamId"));
        if (modeStr == null && accessStr == null && actorId == null) return null;
        return new Selection(parseMode(modeStr), parseScope(accessStr), actorId, teamId);
    }

    private static ToolInvocationPolicy policy(Map<String, Object> metadata, Selection sel,
                                               SecurityApprovalService approvals, String workspace) {
        if (approvals == null) return null;
        // 提交时固化快照优先：Harness 异步执行不得回溯活配置（TS-02）。
        Map<String, String> snapshot = new java.util.HashMap<>();
        if (metadata != null) {
            for (Map.Entry<String, Object> entry : metadata.entrySet()) {
                snapshot.put(entry.getKey(), entry.getValue() == null ? null : String.valueOf(entry.getValue()));
            }
        }
        ToolInvocationPolicy fromSnapshot = approvals.policyFromSnapshot(workspace, snapshot);
        if (fromSnapshot != null) return fromSnapshot;
        ToolInvocationPolicy base = approvals.buildBasePolicy(workspace);
        if (base == null) return null;
        return SecurityApprovalService.applySecuritySelection(base, sel.mode, sel.scope);
    }

    private static String str(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    /** 执行根：优先取提交时固化的 rootExecutionId，缺省才随机（TS-02）。 */
    private static String rootExecutionId(HarnessContext context) {
        Object value = context.getMetadata().get(SecurityApprovalService.META_ROOT_EXECUTION_ID);
        String id = value == null ? null : String.valueOf(value);
        return (id == null || id.isBlank()) ? "turn-" + UUID.randomUUID() : id;
    }

    private static AgentSecurityConfig.ApprovalMode parseMode(String value) {
        if (value == null) return null;
        try {
            return AgentSecurityConfig.ApprovalMode.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static AgentSecurityConfig.FileAccessScope parseScope(String value) {
        if (value == null) return null;
        try {
            return AgentSecurityConfig.FileAccessScope.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private record Selection(AgentSecurityConfig.ApprovalMode mode, AgentSecurityConfig.FileAccessScope scope,
                             String actorId, String teamId) {}
}
