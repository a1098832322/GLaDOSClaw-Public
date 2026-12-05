package com.zl.ai.gladosclaw.providers;

/**
 * 流式进度跟踪器（需求 §10.2）：解析器在解析过程中更新，失败时产出
 * {@link StreamProgressSnapshot}。
 *
 * <p>只记录计数与布尔量，不保存任何输出正文——快照会进入异常与日志，
 * 必须天然不含用户内容（需求 §12.2）。</p>
 */
final class StreamProgressTracker {

    private int chunkCount;
    private long emittedTextLength;
    private long emittedThinkingLength;
    private boolean toolCallStarted;
    private boolean toolCallCompleted;
    private long lastActivityEpochMs;
    private boolean doneReceived;
    private long bytesSinceHeader;
    private long lastUpstreamReadAt;

    void recordRead(long bytes) {
        if (bytes <= 0) return;
        bytesSinceHeader += bytes;
        lastUpstreamReadAt = System.currentTimeMillis();
    }

    void recordDone() {
        doneReceived = true;
    }


    void recordChunk() {
        chunkCount++;
        lastActivityEpochMs = System.currentTimeMillis();
    }

    void recordText(String content) {
        if (content == null || content.isEmpty()) return;
        emittedTextLength += content.length();
        lastActivityEpochMs = System.currentTimeMillis();
    }

    void recordThinking(String thinking) {
        if (thinking == null || thinking.isEmpty()) return;
        emittedThinkingLength += thinking.length();
        lastActivityEpochMs = System.currentTimeMillis();
    }

    void recordToolCallStarted() {
        toolCallStarted = true;
        lastActivityEpochMs = System.currentTimeMillis();
    }

    void recordToolCallCompleted() {
        toolCallCompleted = true;
        lastActivityEpochMs = System.currentTimeMillis();
    }

    StreamProgressSnapshot snapshot(String failureOrigin) {
        return new StreamProgressSnapshot(chunkCount, emittedTextLength, emittedThinkingLength,
                toolCallStarted, toolCallCompleted, failureOrigin, lastActivityEpochMs,
                doneReceived, bytesSinceHeader, lastUpstreamReadAt);
    }

    int chunkCount() {
        return chunkCount;
    }
}
