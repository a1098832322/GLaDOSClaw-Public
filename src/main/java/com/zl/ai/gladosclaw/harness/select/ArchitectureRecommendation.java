package com.zl.ai.gladosclaw.harness.select;

import com.zl.ai.gladosclaw.harness.ArchitectureType;
import com.zl.ai.gladosclaw.harness.TaskProfile;

import java.util.HashMap;
import java.util.Map;

/**
 * 选型推荐结果。
 */
public class ArchitectureRecommendation {

    private ArchitectureType type;
    private double confidence;
    private String reason;
    private Map<String, Object> suggestedParameters = new HashMap<>();
    private TaskProfile usedProfile;

    public ArchitectureRecommendation() {}

    public ArchitectureRecommendation(ArchitectureType type, double confidence, String reason) {
        this.type = type;
        this.confidence = confidence;
        this.reason = reason;
    }

    public ArchitectureType getType() { return type; }
    public void setType(ArchitectureType type) { this.type = type; }
    public double getConfidence() { return confidence; }
    public void setConfidence(double confidence) { this.confidence = confidence; }
    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }
    public Map<String, Object> getSuggestedParameters() { return suggestedParameters; }
    public void setSuggestedParameters(Map<String, Object> suggestedParameters) { this.suggestedParameters = suggestedParameters; }
    public TaskProfile getUsedProfile() { return usedProfile; }
    public void setUsedProfile(TaskProfile usedProfile) { this.usedProfile = usedProfile; }
}
