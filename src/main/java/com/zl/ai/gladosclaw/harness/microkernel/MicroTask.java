package com.zl.ai.gladosclaw.harness.microkernel;

import java.util.ArrayList;
import java.util.List;

/**
 * 微内核工作单元。
 */
public class MicroTask {
    private String id;
    private String name;
    private String prompt;
    private String role;
    private boolean requireApproval;
    private List<String> dependsOn = new ArrayList<>();

    private String result;
    private String status = "PENDING"; // PENDING/RUNNING/COMPLETED/FAILED/SKIPPED
    private long tokensUsed;
    private long tokensReserved;
    private long tokensReleased;

    public MicroTask() {}

    public MicroTask(String id, String name, String prompt) {
        this.id = id;
        this.name = name;
        this.prompt = prompt;
    }

    public boolean dependenciesDone(java.util.Map<String, MicroTask> byId) {
        for (String dep : dependsOn) {
            MicroTask d = byId.get(dep);
            if (d == null || !"COMPLETED".equals(d.status)) return false;
        }
        return true;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getPrompt() { return prompt; }
    public void setPrompt(String prompt) { this.prompt = prompt; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public boolean isRequireApproval() { return requireApproval; }
    public void setRequireApproval(boolean requireApproval) { this.requireApproval = requireApproval; }
    public List<String> getDependsOn() { return dependsOn; }
    public void setDependsOn(List<String> dependsOn) { this.dependsOn = dependsOn; }
    public String getResult() { return result; }
    public void setResult(String result) { this.result = result; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public long getTokensUsed() { return tokensUsed; }
    public void setTokensUsed(long tokensUsed) { this.tokensUsed = tokensUsed; }
    public long getTokensReserved() { return tokensReserved; }
    public void setTokensReserved(long tokensReserved) { this.tokensReserved = tokensReserved; }
    public long getTokensReleased() { return tokensReleased; }
    public void setTokensReleased(long tokensReleased) { this.tokensReleased = tokensReleased; }
}
