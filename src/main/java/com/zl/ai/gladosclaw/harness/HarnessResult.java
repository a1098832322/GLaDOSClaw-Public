package com.zl.ai.gladosclaw.harness;

import java.util.HashMap;
import java.util.Map;

/**
 * Harness 执行结果。
 */
public class HarnessResult {
    private HarnessStatus status;
    private String output = "";
    private String error;
    private String executionId;
    private int steps;
    private long tokensUsed;
    private long startedAt;
    private long completedAt;
    private final Map<String, Object> metadata = new HashMap<>();

    public static HarnessResult completed(String output, String executionId, int steps, long tokensUsed) {
        HarnessResult r = new HarnessResult();
        r.status = HarnessStatus.COMPLETED;
        r.output = output;
        r.executionId = executionId;
        r.steps = steps;
        r.tokensUsed = tokensUsed;
        r.completedAt = System.currentTimeMillis();
        return r;
    }

    public static HarnessResult failed(String executionId, String error) {
        HarnessResult r = new HarnessResult();
        r.status = HarnessStatus.FAILED;
        r.error = error;
        r.executionId = executionId;
        r.completedAt = System.currentTimeMillis();
        return r;
    }

    public static HarnessResult submitted(String executionId, String message) {
        HarnessResult r = new HarnessResult();
        r.status = HarnessStatus.RUNNING;
        r.output = message;
        r.executionId = executionId;
        r.startedAt = System.currentTimeMillis();
        return r;
    }

    public HarnessResult() {}

    public HarnessStatus getStatus() { return status; }
    public void setStatus(HarnessStatus status) { this.status = status; }
    public String getOutput() { return output; }
    public void setOutput(String output) { this.output = output; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
    public String getExecutionId() { return executionId; }
    public void setExecutionId(String executionId) { this.executionId = executionId; }
    public int getSteps() { return steps; }
    public void setSteps(int steps) { this.steps = steps; }
    public long getTokensUsed() { return tokensUsed; }
    public void setTokensUsed(long tokensUsed) { this.tokensUsed = tokensUsed; }
    public long getStartedAt() { return startedAt; }
    public void setStartedAt(long startedAt) { this.startedAt = startedAt; }
    public long getCompletedAt() { return completedAt; }
    public void setCompletedAt(long completedAt) { this.completedAt = completedAt; }
    public Map<String, Object> getMetadata() { return metadata; }
    public HarnessResult withMeta(String key, Object value) { metadata.put(key, value); return this; }
}
