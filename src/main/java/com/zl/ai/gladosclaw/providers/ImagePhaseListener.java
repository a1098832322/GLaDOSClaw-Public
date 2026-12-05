package com.zl.ai.gladosclaw.providers;

/**
 * 生图任务阶段回调（需求 §5.3/§7.2）。
 *
 * <p>函数式方法 {@link #onPhase(String, String)} 与历史的
 * {@code BiConsumer<String, String>} lambda 形态完全兼容；需要结构化进度时
 * 覆写 {@link #onPhase(String, String, Integer, String)}。</p>
 *
 * <p>进度约定（§5.3/§7.2）：{@code progress} 只有在
 * {@code progressSource=STRUCTURED_PROVIDER} 且经过 0..100 范围与单调校验时
 * 才允许为数值；供应商普通文本中的百分比永远不进入本回调。</p>
 */
@FunctionalInterface
public interface ImagePhaseListener {

    /** 阶段推进（无结构化进度；调用方按 LOCAL_PHASE/INDETERMINATE 处理）。 */
    void onPhase(String phase, String label);

    default void onMediaTaskSnapshot(com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot snapshot) throws java.io.IOException {}

    /** Called synchronously after video submission and before the first poll. */
    default void onVideoSubmitted(String providerTaskId, String providerRequestId, String providerModel)
            throws java.io.IOException {
    }

    /** Called after a provider returns a result URL, before any local download begins. */
    default void onVideoResultAvailable(String resultHost, String resultFingerprint,
                                         Long resultExpiresAt) throws java.io.IOException {
    }

    /** Called immediately before each bounded video download attempt. */
    default void onVideoDownloadAttempt(int attempt) throws java.io.IOException {
    }

    /**
     * 携带结构化进度的阶段推进。
     *
     * @param progress       0..100 的整数；null 表示本阶段无可信进度
     * @param progressSource STRUCTURED_PROVIDER / LOCAL_PHASE / INDETERMINATE
     */
    default void onPhase(String phase, String label, Integer progress, String progressSource) {
        onPhase(phase, label);
    }
}
