package com.zl.ai.gladosclaw.harness;

/**
 * Harness 执行状态。
 */
public enum HarnessStatus {
    IDLE,
    /** 已提交但尚未开始执行（ARCH-P2-01：与 RUNNING 区分，便于排查排队问题） */
    QUEUED,
    RUNNING,
    /** 已请求中止但执行线程尚未停止（ARCH-P1-08：ABORTING 之后只能进入 ABORTED） */
    ABORTING,
    /** 等待人工审批（微内核） */
    WAITING_APPROVAL,
    COMPLETED,
    FAILED,
    ABORTED,
    /** 资源预算耗尽 */
    BLOCKED;

    /** 是否为不可再转移的终态。 */
    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == ABORTED || this == BLOCKED;
    }
}
