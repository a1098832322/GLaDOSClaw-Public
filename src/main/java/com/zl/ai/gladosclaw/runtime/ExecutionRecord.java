package com.zl.ai.gladosclaw.runtime;

import com.zl.ai.gladosclaw.harness.ArchitectureType;
import lombok.Getter;

import java.util.Map;

/** Mutable projection of one execution; the event stream remains the source of truth. */
public final class ExecutionRecord {
    @Getter
    private final String executionId;
    @Getter
    private final String parentExecutionId;
    @Getter
    private final String rootSessionId;
    @Getter
    private final ArchitectureType architectureType;
    @Getter
    private final long startedAt;
    @Getter
    private volatile long endedAt;
    @Getter
    private volatile String status = "IDLE";
    @Getter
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

}
