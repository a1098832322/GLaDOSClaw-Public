package com.zl.ai.gladosclaw.harness;

import com.zl.ai.gladosclaw.collaboration.ApprovalCallback;
import com.zl.ai.gladosclaw.providers.LLMProvider;

import java.util.HashMap;
import java.util.Map;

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
    private final Map<String, Object> metadata = new HashMap<>();

    public HarnessContext() {}

    public HarnessContext(String goal) { this.goal = goal; }

    public String getGoal() { return goal; }
    public void setGoal(String goal) { this.goal = goal; }
    public String getSessionKey() { return sessionKey; }
    public void setSessionKey(String sessionKey) { this.sessionKey = sessionKey; }
    public TaskProfile getProfile() { return profile; }
    public void setProfile(TaskProfile profile) { this.profile = profile; }
    public Map<String, Object> getParameters() { return parameters; }
    public LLMProvider.EnhancedStreamCallback getStreamCallback() { return streamCallback; }
    public void setStreamCallback(LLMProvider.EnhancedStreamCallback streamCallback) { this.streamCallback = streamCallback; }
    public ApprovalCallback getApprovalCallback() { return approvalCallback; }
    public void setApprovalCallback(ApprovalCallback approvalCallback) { this.approvalCallback = approvalCallback; }
    public long getTokenBudget() { return tokenBudget; }
    public void setTokenBudget(long tokenBudget) { this.tokenBudget = tokenBudget; }
    public Map<String, Object> getMetadata() { return metadata; }
}
