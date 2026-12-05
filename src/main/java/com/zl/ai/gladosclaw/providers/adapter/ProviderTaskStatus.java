package com.zl.ai.gladosclaw.providers.adapter;

import com.zl.ai.gladosclaw.providers.ImageGenerationResult;

import java.util.List;

/**
 * 异步任务的一次轮询结果（需求 §4.2 / §8.3）。
 *
 * <p>核心是 {@link State#UNKNOWN}：供应商返回了本地无法判定的状态、或轮询本身
 * 失败但任务<b>可能已经计费</b>时，一律归为 UNKNOWN 而不是 FAILED——「未知」
 * 与「失败」的区别决定了能否自动重试，不得混同。</p>
 */
public record ProviderTaskStatus(State state, List<ImageGenerationResult.ImageOutput> images,
                                 String message, String rawStatus) {

    public enum State {
        /** 仍在处理。 */
        RUNNING,
        /** 成功并已取回图片。 */
        SUCCEEDED,
        /** 明确失败（上游给出了失败状态）。 */
        FAILED,
        /** 无法判定（未知状态/轮询异常），不得自动重试。 */
        UNKNOWN
    }

    public ProviderTaskStatus {
        images = images == null ? List.of() : List.copyOf(images);
    }

    public static ProviderTaskStatus running() {
        return new ProviderTaskStatus(State.RUNNING, List.of(), null, null);
    }

    public static ProviderTaskStatus succeeded(List<ImageGenerationResult.ImageOutput> images) {
        return new ProviderTaskStatus(State.SUCCEEDED, images, null, null);
    }

    public static ProviderTaskStatus failed(String message, String rawStatus) {
        return new ProviderTaskStatus(State.FAILED, List.of(), message, rawStatus);
    }

    public static ProviderTaskStatus unknown(String message, String rawStatus) {
        return new ProviderTaskStatus(State.UNKNOWN, List.of(), message, rawStatus);
    }
}
