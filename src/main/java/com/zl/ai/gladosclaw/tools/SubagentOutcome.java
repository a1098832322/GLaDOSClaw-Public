package com.zl.ai.gladosclaw.tools;

/** Stable terminal outcome for an individual subagent run. */
public enum SubagentOutcome {
    SUCCESS, FAILED, CANCELLED, TIMED_OUT, REJECTED, INFRASTRUCTURE_ERROR, RECOVERY_REQUIRED
}
