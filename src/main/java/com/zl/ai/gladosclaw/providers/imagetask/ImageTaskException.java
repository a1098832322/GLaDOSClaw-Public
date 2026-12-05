package com.zl.ai.gladosclaw.providers.imagetask;

import java.io.IOException;

/**
 * 异步生图链路的阶段化失败（需求 §8.2 状态机失败分支）。
 *
 * <p>消息在构造时已经过脱敏限长，可以直接进入工具结果与日志；
 * {@link #afterSubmission()} 供调用方判断是否禁止切换候选模型重试。</p>
 */
public class ImageTaskException extends IOException {

    /** 失败发生的阶段（对应需求 §8.2 的失败分支命名）。 */
    public enum Phase { SUBMIT, POLL, TASK, TIMEOUT, DOWNLOAD, RESULT, CANCELLED }

    private final ImageTaskState state;
    private final Phase phase;

    public ImageTaskException(ImageTaskState state, Phase phase, String message) {
        super(message);
        this.state = state;
        this.phase = phase;
    }

    public ImageTaskException(ImageTaskState state, Phase phase, String message, Throwable cause) {
        super(message, cause);
        this.state = state;
        this.phase = phase;
    }

    /** 失败终态；断言用。 */
    public ImageTaskState state() {
        return state;
    }

    /** 失败阶段。 */
    public Phase phase() {
        return phase;
    }

    /** 失败是否发生在任务成功提交之后（禁止重提/换模型的依据）。 */
    public boolean afterSubmission() {
        return state.afterSubmission();
    }
}
