package com.zl.ai.gladosclaw.agent;

/**
 * 续写结果的边界重叠检测（需求 §7.7）。
 *
 * <p>模型"接着写"时常会重复上一段结尾。仅靠 prompt 指令不足以保证不重复，因此
 * 服务端做一次有限的边界去重：取已输出内容的尾部与续写结果的开头，找最长连续
 * 重叠片段；只有重叠足够长时才丢弃续写前缀，找不到可靠重叠时不强行删除内容。</p>
 *
 * <p>只适用于纯文本回复：JSON/XML/代码补丁、工具参数、生图参数等需要字节级精确的
 * 输出一律不去重（调用方负责判断）。日志只记录是否去重与长度，不记录原文。</p>
 */
public final class ContinuationDeduplicator {

    /** 参与比较的最大字符数（需求 §7.7：各取最多 4096 字符）。 */
    public static final int MAX_WINDOW_CHARS = 4096;
    /**
     * 视为"可靠重叠"的最短长度。
     *
     * <p>取值 6：中文一个字即一个字符，16 个字符已接近一整句话，会把正常续写误判为
     * 重复；而 6 个字符（约 6 个汉字，如"接下来要讲的是"）既能识别模型重复上一段
     * 结尾的典型行为，又不会因为单个标点或两三个字的起手词（"因此"、"另外"）误删内容。</p>
     */
    public static final int MIN_OVERLAP_CHARS = 6;

    private ContinuationDeduplicator() {}

    /** 去重结果。 */
    public record Result(String content, boolean dedupApplied, int strippedChars) {}

    /**
     * 去掉续写结果开头与已输出内容尾部重复的部分。
     *
     * @param previous     已输出内容（可为 null/空）
     * @param continuation 续写结果（可为 null/空）
     */
    public static Result strip(String previous, String continuation) {
        if (continuation == null || continuation.isEmpty()) {
            return new Result("", false, 0);
        }
        if (previous == null || previous.isEmpty()) {
            return new Result(continuation, false, 0);
        }
        String tail = previous.length() <= MAX_WINDOW_CHARS
                ? previous : previous.substring(previous.length() - MAX_WINDOW_CHARS);
        String head = continuation.length() <= MAX_WINDOW_CHARS
                ? continuation : continuation.substring(0, MAX_WINDOW_CHARS);
        int overlap = longestOverlap(tail, head);
        if (overlap < MIN_OVERLAP_CHARS) {
            return new Result(continuation, false, 0);
        }
        return new Result(continuation.substring(overlap), true, overlap);
    }

    /**
     * 求 tail 的后缀与 head 的前缀的最长公共长度。
     *
     * <p>从最长可能值向下找，命中即返回——重叠长度上限是窗口大小，实际文本通常
     * 很快命中，成本可控（O(n²) 最坏情况仅在完全重复时出现）。</p>
     */
    static int longestOverlap(String tail, String head) {
        int max = Math.min(tail.length(), head.length());
        for (int length = max; length > 0; length--) {
            if (tail.regionMatches(tail.length() - length, head, 0, length)) {
                return length;
            }
        }
        return 0;
    }
}
