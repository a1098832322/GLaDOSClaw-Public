package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;

/**
 * "继续生成"的结果合并（需求 §7.5/§7.7/§10.5）。
 *
 * <p>把续写结果合并回原部分消息：去重后追加正文与思考内容，状态回到
 * {@code completed}，递增续写次数并重算内容哈希。抽成静态类是为了让
 * "同一消息延续、绝不新增第二条消息"这条契约可以被直接单测。</p>
 */
final class ContinuationMerge {

    private ContinuationMerge() {}

    /** 合并结果（供日志与测试断言）。 */
    record Result(boolean dedupApplied, int strippedChars, int contentLength, int attempt) {}

    /**
     * 把续写内容合并进目标消息。
     *
     * @param target       原部分消息（会被就地修改）
     * @param response     续写正文
     * @param thinking     本次续写的思考内容（可为空）
     * @param contentHash  合并后内容哈希的计算函数（避免与执行器耦合）
     */
    static Result apply(Message target, String response, String thinking,
                        java.util.function.Function<String, String> contentHash) {
        String previous = target.getContent() == null ? "" : target.getContent();
        ContinuationDeduplicator.Result deduped = ContinuationDeduplicator.strip(previous,
                response == null ? "" : response);
        String merged = previous + deduped.content();
        target.setContent(merged);
        target.setStreamStatus(Message.STREAM_STATUS_COMPLETED);
        target.setStreamInterruptReason(null);
        target.setStreamContentHash(contentHash == null ? null : contentHash.apply(merged));
        int attempt = (target.getContinuationAttempt() == null ? 0 : target.getContinuationAttempt()) + 1;
        target.setContinuationAttempt(attempt);
        if (thinking != null && !thinking.isEmpty()) {
            String existing = target.getThinkingContent() == null ? "" : target.getThinkingContent();
            target.setThinkingContent(existing + thinking);
        }
        return new Result(deduped.dedupApplied(), deduped.strippedChars(), merged.length(), attempt);
    }
}
