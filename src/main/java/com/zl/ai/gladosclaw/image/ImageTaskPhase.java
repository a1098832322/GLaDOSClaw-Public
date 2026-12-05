package com.zl.ai.gladosclaw.image;

import java.util.Optional;

/**
 * 统一生图任务阶段（需求 §4.2 状态机 + §5.3 阶段枚举）。
 *
 * <p>合法推进路径（只能前进，失败/取消/结果未知可从任意非终态进入）：</p>
 * <pre>
 * CREATED → [AWAITING_AUTHORIZATION] → SUBMITTING → SUBMITTED → QUEUED → GENERATING
 *         → IN_PROGRESS → DOWNLOADING → VALIDATING → SUCCEEDED
 * 任意非终态 → FAILED / CANCELLED / UNKNOWN
 * </pre>
 *
 * <p>同步生图通常只经过 CREATED → SUBMITTING → GENERATING → VALIDATING → SUCCEEDED
 * （SUBMITTED/QUEUED/IN_PROGRESS 仅异步任务协议会给出）；供应商普通文本中的百分比
 * 不会在这里产生任何阶段。</p>
 */
public enum ImageTaskPhase {

    CREATED,
    /**
     * 计划已冻结但尚未获得授权（需求 §4.1/§8.4）：费用未知时不得默认放行，
     * 任务停在这里等待显式确认，期间不发起任何上游请求。
     */
    AWAITING_AUTHORIZATION,
    SUBMITTING,
    SUBMITTED,
    QUEUED,
    GENERATING,
    IN_PROGRESS,
    DOWNLOADING,
    VALIDATING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    /**
     * 结果不可判定（需求 §4.2/§8.2）：任务已提交到供应商，但轮询网络失败或超时——
     * 供应商侧可能已出图（可能已计费），也可能没有。是终态，且与 {@link #FAILED}
     * 分开：后者可以放心重试，前者必须由用户确认后再新建任务，避免重复计费。
     */
    UNKNOWN;

    private static final ImageTaskPhase[] ORDER = {
            CREATED, AWAITING_AUTHORIZATION, SUBMITTING, SUBMITTED, QUEUED, GENERATING,
            IN_PROGRESS, DOWNLOADING, VALIDATING, SUCCEEDED
    };

    /** 是否终态。 */
    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELLED || this == UNKNOWN;
    }

    private int runningRank() {
        for (int i = 0; i < ORDER.length; i++) {
            if (ORDER[i] == this) return i;
        }
        return -1;
    }

    /**
     * 校验一次阶段推进是否合法；非法推进返回 empty，调用方应保持原阶段
     * （供应商状态异常倒退时不得把任务打回过去，也不得因此失败）。
     */
    public static Optional<ImageTaskPhase> transition(ImageTaskPhase from, ImageTaskPhase to) {
        if (from == null) return Optional.ofNullable(to);
        if (to == null || to == from) return Optional.empty();
        if (from.isTerminal()) return Optional.empty();
        if (to == FAILED || to == CANCELLED || to == UNKNOWN) return Optional.of(to);
        if (to.isTerminal()) {
            // SUCCEEDED：只能按阶段顺序到达（VALIDATING 之后）
            return to.runningRank() >= from.runningRank() ? Optional.of(to) : Optional.empty();
        }
        if (to.runningRank() < from.runningRank()) return Optional.empty();
        return Optional.of(to);
    }

    /**
     * 任务级状态（需求 §4.1 status 字段）：由阶段推导。
     *
     * <p>{@link #AWAITING_AUTHORIZATION} 刻意与 {@code RUNNING} 归为一类：它没有
     * 独立的终态语义，前端「按 status 过滤活动任务」的既有契约（只见 CREATED/RUNNING）
     * 因此无需修改——真正需要区分授权态的界面读 {@code phase} 而非 {@code status}。</p>
     */
    public String status() {
        if (this == SUCCEEDED || this == FAILED || this == CANCELLED || this == UNKNOWN) return name();
        return this == CREATED ? "CREATED" : "RUNNING";
    }

    /**
     * 本阶段是否「已经提交到供应商」——重启恢复用它区分「提交前失败可安全重试」
     * 与「提交后结果未知」。
     */
    public boolean submittedToProvider() {
        return switch (this) {
            case SUBMITTED, QUEUED, GENERATING, IN_PROGRESS, DOWNLOADING, VALIDATING -> true;
            default -> false;
        };
    }
}
