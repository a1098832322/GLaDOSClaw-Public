package com.zl.ai.gladosclaw.harness;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.multiagent.MultiAgentService;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import com.zl.ai.gladosclaw.tools.ToolRegistry;

/**
 * Harness 运行依赖包（运行时解析，不急切构建）。
 */
public record HarnessComponents(
        LLMProvider provider,
        ToolRegistry tools,
        SessionManager sessions,
        String model,
        String workspace,
        int maxIterations,
        int maxTokens,
        ModelsConfig modelsConfig,
        TokenUsageStore tokenUsageStore,
        MultiAgentService multiAgentService,
        SecurityApprovalService securityApprovalService) {

    /** 判断 LLM Provider 是否可用 */
    public boolean providerReady() {
        return provider != null;
    }
}
