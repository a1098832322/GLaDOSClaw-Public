package com.zl.ai.gladosclaw.providers.imagetask;

/**
 * 异步生图任务状态机（需求 §8.2）。
 *
 * <p>首期由服务端在一次工具调用内同步走完整个状态机；状态枚举用于日志、
 * 诊断与测试断言，不持久化、不对外推送进度（后台任务中心另立需求）。</p>
 */
public enum ImageTaskState {

    VALIDATING,
    SUBMITTING,
    /** 已取得 task_id；此后任何失败都不得重新提交生图任务（避免重复计费）。 */
    SUBMITTED,
    QUEUED,
    IN_PROGRESS,
    DOWNLOADING,
    VALIDATING_IMAGES,
    STORED,
    COMPLETED,

    // 失败终态
    SUBMIT_FAILED,
    SUBMISSION_UNKNOWN,
    PERSISTENCE_FAILED,
    POLL_FAILED,
    TASK_FAILED,
    TIMEOUT,
    DOWNLOAD_FAILED,
    RESULT_INVALID,
    STORAGE_FAILED,
    CANCELLED;

    /**
     * 是否终态。
     *
     * <p>显式列举而非比较 {@code ordinal()}：状态机即将新增 {@code UNKNOWN}
     * 一类「无法判定」的终态，靠声明顺序推出的结论会在插入枚举常量时静默失真
     * （需求 §8.2 前置重构）。</p>
     *
     * <p>注：旧实现为 {@code ordinal() >= SUBMIT_FAILED.ordinal()}，因
     * {@code COMPLETED} 声明在失败态之前而被意外排除在终态之外；本方法当时
     * 无任何调用方，故此处按语义显式改正。</p>
     */
    public boolean isTerminal() {
        return switch (this) {
            case COMPLETED, SUBMISSION_UNKNOWN, SUBMIT_FAILED, PERSISTENCE_FAILED, POLL_FAILED, TASK_FAILED, TIMEOUT,
                 DOWNLOAD_FAILED, RESULT_INVALID, STORAGE_FAILED, CANCELLED -> true;
            default -> false;
        };
    }

    /**
     * 该失败是否发生在任务成功提交之后。
     *
     * <p>为 true 时调用方不得切换候选模型重新生成——任务已在供应商侧创建，
     * 重新提交会重复计费（需求 §8.2「已得到 task ID 后，轮询网络失败不得重新
     * 提交生图任务」）。</p>
     */
    public boolean afterSubmission() {
        return this == SUBMISSION_UNKNOWN || this == PERSISTENCE_FAILED || this == POLL_FAILED || this == TASK_FAILED || this == TIMEOUT
                || this == DOWNLOAD_FAILED || this == RESULT_INVALID || this == STORAGE_FAILED;
    }
}
