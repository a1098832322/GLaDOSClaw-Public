package com.zl.ai.gladosclaw.harness;

/**
 * Harness 执行状态。
 */
public enum HarnessStatus {
    IDLE,
    RUNNING,
    /** 等待人工审批（微内核） */
    WAITING_APPROVAL,
    COMPLETED,
    FAILED,
    ABORTED,
    /** 资源预算耗尽 */
    BLOCKED
}
