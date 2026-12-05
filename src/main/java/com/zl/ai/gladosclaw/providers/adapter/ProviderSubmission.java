package com.zl.ai.gladosclaw.providers.adapter;

import com.zl.ai.gladosclaw.providers.ImageGenerationResult;

/**
 * 一次提交的结果（需求 §4.2）：要么同步协议直接拿到图片，要么异步协议拿到任务引用。
 *
 * <p>两种形态显式区分，调用方不得把「提交成功」当成「生成成功」——异步协议在
 * 提交后失败必须走 {@link ProviderTaskStatus} / UNKNOWN 语义，而不是换模型重试
 * （那会重复计费，§8.2）。</p>
 */
public record ProviderSubmission(Kind kind, ImageGenerationResult result, ProviderTaskRef ref) {

    public enum Kind {
        /** 同步协议：响应里就是最终结果。 */
        COMPLETED,
        /** 异步协议：任务已在上游创建，需要轮询。 */
        TASK_CREATED
    }

    public static ProviderSubmission completed(ImageGenerationResult result) {
        return new ProviderSubmission(Kind.COMPLETED, result, null);
    }

    public static ProviderSubmission taskCreated(ProviderTaskRef ref) {
        return new ProviderSubmission(Kind.TASK_CREATED, null, ref);
    }
}
