package com.zl.ai.gladosclaw.cron;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Getter;
import lombok.Setter;

/**
 * One completed execution of a cron job (R-C3). Kept in a bounded ring on the
 * job state so the board and {@code cron list} can answer "how did the last N
 * runs go" without replaying logs.
 */
@Getter
@Setter
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RunRecord {

    /** Execution lease id (the runId used for the CAS guard). */
    private String runId;
    private long startedAtMs;
    private long endedAtMs;
    /** ok / error / timeout / skipped. */
    private String status;
    /** Truncated to 500 chars. */
    private String error;
    private String summary;
    /** The approval mode that took effect for this run. */
    private String approvalMode;
    /** The sandbox enforcement level for this run (FULL/PARTIAL/NONE). */
    private String sandboxEnforcement;
    /** global / task / task-temporary. */
    private String permissionSource;

    public RunRecord() {}

    public RunRecord(String runId, long startedAtMs, long endedAtMs, String status,
                     String error, String summary, String approvalMode,
                     String sandboxEnforcement, String permissionSource) {
        this.runId = runId;
        this.startedAtMs = startedAtMs;
        this.endedAtMs = endedAtMs;
        this.status = status;
        this.error = error == null ? null : truncate(error, 500);
        this.summary = summary == null ? null : truncate(summary, 500);
        this.approvalMode = approvalMode;
        this.sandboxEnforcement = sandboxEnforcement;
        this.permissionSource = permissionSource;
    }

    public boolean isSuccess() { return "ok".equals(status); }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
