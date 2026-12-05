package com.zl.ai.gladosclaw.harness.select;

import com.zl.ai.gladosclaw.harness.ArchitectureType;
import com.zl.ai.gladosclaw.harness.TaskProfile;
import lombok.Getter;
import lombok.Setter;

import java.util.HashMap;
import java.util.Map;

/**
 * 选型推荐结果。
 */
public class ArchitectureRecommendation {

    @Getter
    @Setter
    private ArchitectureType type;
    @Getter
    @Setter
    private double confidence;
    @Getter
    @Setter
    private String reason;
    @Getter
    private Map<String, Object> suggestedParameters = new HashMap<>();
    @Getter
    @Setter
    private TaskProfile usedProfile;

    public ArchitectureRecommendation() {}

    public ArchitectureRecommendation(ArchitectureType type, double confidence, String reason) {
        this.type = type;
        this.confidence = confidence;
        this.reason = reason;
    }

    public void setSuggestedParameters(Map<String, Object> suggestedParameters) { this.suggestedParameters = suggestedParameters; }

}
