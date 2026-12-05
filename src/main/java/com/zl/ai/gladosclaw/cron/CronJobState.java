package com.zl.ai.gladosclaw.cron;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
/**
 * 定时任务状态追踪类
 * 记录任务的执行状态、下次运行时间、上次运行时间及错误信息
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CronJobState {

    private Long nextRunAtMs;
    private Long lastRunAtMs;
    private String lastStatus;
    private String lastError;
    /** Durable execution lease. RUNNING with a missing/expired lease is recovered on startup. */
    private String runId;
    private Long leaseExpiresAtMs;
    /** 运行历史环（R-C3），环形保留最近 20 条。 */
    private List<RunRecord> runs = new ArrayList<>();

    public static final int RUN_HISTORY_CAPACITY = 20;

    public CronJobState() {}

    /** Appends a run record and evicts the oldest beyond {@link #RUN_HISTORY_CAPACITY}. */
    public void addRun(RunRecord record) {
        if (runs == null) runs = new ArrayList<>();
        runs.add(record);
        while (runs.size() > RUN_HISTORY_CAPACITY) {
            runs.remove(0);
        }
    }

    /** Success/failure/last-failure summary for the board and {@code cron list}. */
    public long successCount() {
        if (runs == null) return 0;
        return runs.stream().filter(RunRecord::isSuccess).count();
    }

    public long failureCount() {
        if (runs == null) return 0;
        return runs.stream().filter(r -> !r.isSuccess()).count();
    }

    public Long lastFailureAtMs() {
        if (runs == null) return null;
        Long latest = null;
        for (RunRecord r : runs) {
            if (!r.isSuccess() && (latest == null || r.getEndedAtMs() > latest)) {
                latest = r.getEndedAtMs();
            }
        }
        return latest;
    }

    /** True when the most recent run failed or timed out (board "needs attention"). */
    public boolean hasRecentFailure() {
        if (runs == null || runs.isEmpty()) return false;
        RunRecord latest = runs.get(runs.size() - 1);
        return !latest.isSuccess();
    }

}
