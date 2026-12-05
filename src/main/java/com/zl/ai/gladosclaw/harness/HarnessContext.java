package com.zl.ai.gladosclaw.harness;

import com.zl.ai.gladosclaw.collaboration.ApprovalCallback;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.runtime.ExecutionStageBudget;
import lombok.Getter;
import lombok.Setter;

import java.util.HashMap;
import java.util.Map;

@Getter
@Setter
/**
 * Harness 任务上下文：用户指令、历史、参数、审批回调、预算。
 */
public class HarnessContext {
    private String goal;
    private String sessionKey;
    private TaskProfile profile;
    private final Map<String, Object> parameters = new HashMap<>();
    private LLMProvider.EnhancedStreamCallback streamCallback;
    private ApprovalCallback approvalCallback;
    private long tokenBudget;
    private ExecutionStageBudget stageBudget;
    private final Map<String, Object> metadata = new HashMap<>();

    public HarnessContext() {}

    public HarnessContext(String goal) { this.goal = goal; }

}
