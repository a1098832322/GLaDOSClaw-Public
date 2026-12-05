package com.zl.ai.gladosclaw.session;

import com.fasterxml.jackson.annotation.JsonAlias;
import lombok.Getter;
import lombok.Setter;

import java.util.UUID;

/**
 * Compact, persisted activity projection used by both history and live chat.
 *
 * <p>The projection is versioned: {@link #getSchemaVersion()} lets a reader tell
 * which field set it is looking at.  Real-time SSE and the history endpoint must
 * emit the same field set for the same execution event, otherwise the console
 * needs two rendering paths and one of them silently rots.</p>
 */
public class ExecutionEventRecord {

    /** Contract version shared by the live SSE envelope and this projection. */
    public static final String SCHEMA_VERSION = "1";

    @Getter
    @Setter
    private String schemaVersion = SCHEMA_VERSION;
    @Getter
    @Setter
    private String eventId = UUID.randomUUID().toString();
    @Getter
    @Setter
    private long sequence;
    @Getter
    @Setter
    private String sessionId;
    /**
     * Root execution id of the turn this event belongs to.
     *
     * <p>Named {@code rootExecutionId}, not {@code turnId}: the value written
     * here has always been the root execution id minted by the runtime, and
     * {@code turnId} in {@code /api/turns/current} is a different identifier.</p>
     */
    @Getter
    private String rootExecutionId;
    @Getter
    @Setter
    private String messageId;
    @Getter
    @Setter
    private String activityId;
    @Getter
    @Setter
    private String parentActivityId;
    @Getter
    @Setter
    private String kind;
    @Getter
    @Setter
    private String phase;
    @Getter
    @Setter
    private String status;
    @Getter
    @Setter
    private String label;
    @Getter
    private String argsSummary;
    @Getter
    private String resultSummary;
    @Getter
    @Setter
    private FileChangeRecord fileChange;
    @Getter
    @Setter
    private com.zl.ai.gladosclaw.tools.WorkspaceDeletionTracker.Result workspaceDeletions;
    @Getter
    @Setter
    private String providerName;
    @Getter
    @Setter
    private String actualModel;
    @Getter
    @Setter
    private String attemptId;
    @Getter
    @Setter
    private String retryOf;
    @Getter
    @Setter
    private String semanticPhase;
    @Getter
    @Setter
    private long timestamp = System.currentTimeMillis();
    @Getter
    @Setter
    private long startedAt;
    @Getter
    @Setter
    private long endedAt;
    @Getter
    @Setter
    private int messageIndex = -1;

    public ExecutionEventRecord() {
    }

    public ExecutionEventRecord(String activityId, long sequence, String sessionId, String rootExecutionId,
                                int messageIndex, String kind, String phase, String status,
                                String label, String argsSummary, String resultSummary) {
        this.activityId = activityId;
        this.sequence = sequence;
        this.sessionId = sessionId;
        this.rootExecutionId = rootExecutionId;
        this.messageIndex = messageIndex;
        this.kind = kind;
        this.phase = phase;
        this.status = status;
        this.label = label;
        this.argsSummary = sanitize(argsSummary, 500);
        this.resultSummary = sanitize(resultSummary, 500);
        this.startedAt = timestamp;
    }

    public static String sanitize(String value, int maxLength) {
        if (value == null) return "";
        String safe = value.replaceAll("(?i)(Bearer\\s+)[^\\s,;]+", "$1[REDACTED]")
                .replaceAll("(?i)(api[_-]?key|token|password|secret)\\s*[=:]\\s*[^,;\\s}]+", "$1=[REDACTED]");
        return safe.length() <= maxLength ? safe : safe.substring(0, maxLength) + "…";
    }

    @JsonAlias("turnId")
    public void setRootExecutionId(String rootExecutionId) { this.rootExecutionId = rootExecutionId; }

    public void setArgsSummary(String argsSummary) { this.argsSummary = sanitize(argsSummary, 500); }

    public void setResultSummary(String resultSummary) { this.resultSummary = sanitize(resultSummary, 500); }

}
