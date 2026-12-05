package com.zl.ai.gladosclaw.providers;

/**
 * 流式恢复决策（需求 §7.1 / §7.4 / §7.8 / §8.2）。
 *
 * <p>决策顺序体现"副作用优先"：先看工具调用（最高保护边界），再看已输出内容，
 * 再看错误原因是否可重试，最后才看预算与传输回退资格。</p>
 */
public final class StreamRecoveryPolicy {

    /** 决策结果。 */
    public enum Action {
        /** 首输出前安全重试（同一 requestId，attempt+1）。 */
        RETRY,
        /** 本地 HTTP/2 传输失败：改用 HTTP/1.1 重发一次。 */
        FALLBACK_TRANSPORT,
        /** 禁止重试：错误原因不可重试或预算耗尽，按失败返回。 */
        GIVE_UP_SAFE,
        /** 已产生输出：保留部分结果，进入部分中断流程（不自动重放）。 */
        GIVE_UP_PARTIAL,
        /** 已出现工具调用：工具状态不确定，禁止自动重放。 */
        GIVE_UP_TOOL_AMBIGUOUS,
        /** 恢复被配置关闭。 */
        GIVE_UP_DISABLED
    }

    private final StreamRecoveryConfig config;

    public StreamRecoveryPolicy(StreamRecoveryConfig config) {
        this.config = config == null ? StreamRecoveryConfig.defaults() : config;
    }

    public StreamRecoveryConfig config() {
        return config;
    }

    /**
     * 判定当前失败应如何处理。
     *
     * @param failure 结构化失败
     * @param state   本次逻辑请求的恢复状态
     * @param nextDelayMs 若重试，预计的退避等待（用于总时限判定）
     */
    public Action decide(StreamFailure failure, StreamRecoveryState state, long nextDelayMs) {
        if (failure == null) return Action.GIVE_UP_SAFE;
        if (!config.retriesEnabled()) return Action.GIVE_UP_DISABLED;
        // 1. 工具调用是最高优先级保护边界（需求 §7.8）
        if (failure.toolCallStarted()) return Action.GIVE_UP_TOOL_AMBIGUOUS;
        // 2. 正文不得重放；仅思考内容仍需经过错误类型、取消与预算判断。
        if (failure.textEmitted()) return Action.GIVE_UP_PARTIAL;
        if (!failure.safeToReplay()) return Action.GIVE_UP_PARTIAL;
        // 3. 取消/超时预算之外的语义错误
        if (failure.kind() == StreamFailure.Kind.CANCELLED) return Action.GIVE_UP_SAFE;
        if (!failure.retryableCause()) return Action.GIVE_UP_SAFE;
        // 4. 预算：重试次数与总恢复时限
        if (isNetworkFailure(failure)) {
            if (state.networkRetriesDone() >= config.networkMaxRetries()) return Action.GIVE_UP_SAFE;
        } else if (state.retriesDone() >= config.maxRetries()) return Action.GIVE_UP_SAFE;
        if (state.exceedsDurationBudget(config.maxDurationMs(), nextDelayMs)) return Action.GIVE_UP_SAFE;
        // 5. 本地 HTTP/2 传输失败：auto 模式下允许一次性 HTTP/1.1 回退
        if (failure.localTransportHttp2()
                && config.transport() == StreamRecoveryConfig.Transport.AUTO
                && !state.transportFallbackUsed()) {
            return Action.FALLBACK_TRANSPORT;
        }
        return Action.RETRY;
    }

    public static boolean isNetworkFailure(StreamFailure failure) {
        return failure != null && failure.kind() == StreamFailure.Kind.TRANSPORT
                && StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT.equals(failure.failureOrigin());
    }

    /** 是否应把失败当作"部分中断"上报给上层（用于前端展示继续入口）。 */
    public static boolean isPartialInterruption(Action action) {
        return action == Action.GIVE_UP_PARTIAL;
    }

    /** 是否属于"工具状态不确定"的安全失败。 */
    public static boolean isToolAmbiguous(Action action) {
        return action == Action.GIVE_UP_TOOL_AMBIGUOUS;
    }
}
