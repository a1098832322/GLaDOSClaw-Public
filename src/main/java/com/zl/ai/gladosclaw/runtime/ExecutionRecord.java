package com.zl.ai.gladosclaw.runtime;

import com.zl.ai.gladosclaw.harness.ArchitectureType;

import java.util.Map;

/** Mutable projection of one execution; the event stream remains the source of truth. */
public final class ExecutionRecord {
    private final String executionId;
    private final String parentExecutionId;
    private final String rootSessionId;
    private final ArchitectureType architectureType;
    private final long startedAt;
    private volatile long endedAt;
    private volatile String status = "IDLE";
    private volatile String summary = "";

    public ExecutionRecord(String executionId, String parentExecutionId,
                           String rootSessionId, ArchitectureType architectureType) {
        this.executionId = executionId;
        this.parentExecutionId = parentExecutionId;
        this.rootSessionId = rootSessionId;
        this.architectureType = architectureType;
        this.startedAt = System.currentTimeMillis();
    }

    public synchronized void apply(ExecutionEvent event) {
        if (!executionId.equals(event.executionId())) return;
        Object eventStatus = event.payload().get("status");
        if (eventStatus != null) status = String.valueOf(eventStatus);
        switch (event.type()) {
            case EXECUTION_STARTED -> status = "RUNNING";
            case EXECUTION_COMPLETED -> { status = "COMPLETED"; endedAt = event.timestamp(); }
            case EXECUTION_CANCELLED -> { status = "ABORTED"; endedAt = event.timestamp(); }
            case EXECUTION_FAILED -> { status = "FAILED"; endedAt = event.timestamp(); }
            case EXECUTION_TIMED_OUT -> { status = "TIMED_OUT"; endedAt = event.timestamp(); }
            default -> { }
        }
        Object error = event.payload().get("error");
        if (error != null) summary = String.valueOf(error);
    }

    public String getExecutionId() { return executionId; }
    public String getParentExecutionId() { return parentExecutionId; }
    public String getRootSessionId() { return rootSessionId; }
    public ArchitectureType getArchitectureType() { return architectureType; }
    public long getStartedAt() { return startedAt; }
    public long getEndedAt() { return endedAt; }
    public String getStatus() { return status; }
    public String getSummary() { return summary; }
}
