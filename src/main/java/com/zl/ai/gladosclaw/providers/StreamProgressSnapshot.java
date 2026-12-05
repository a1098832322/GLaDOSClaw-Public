package com.zl.ai.gladosclaw.providers;

/**
 * 流式响应进度快照（需求 §5.3 / §10.2）。
 *
 * <p>安全重放的判定不能只看"有没有出错"，必须知道当前已经向用户输出了什么：
 * 文本、思考内容、工具调用各自独立计数，任一工具调用信号出现即视为不可安全重放。
 * 快照随 {@link LLMStreamException} 一起抛出，供恢复策略与日志使用。</p>
 */
public final class StreamProgressSnapshot {

    /** 失败来源：Provider 通过 SSE 返回的错误载荷。 */
    public static final String ORIGIN_PROVIDER_PAYLOAD = "provider_payload";
    /** 失败来源：本地传输层（连接重置、HTTP/2 stream reset 等）。 */
    public static final String ORIGIN_LOCAL_TRANSPORT = "local_transport";
    /** 失败来源：本地解析（SSE/JSON 格式问题）。 */
    public static final String ORIGIN_LOCAL_PARSE = "local_parse";
    /** 未失败/未知来源。 */
    public static final String ORIGIN_NONE = "none";

    private final int chunkCount;
    private final long emittedTextLength;
    private final long emittedThinkingLength;
    private final boolean toolCallStarted;
    private final boolean toolCallCompleted;
    private final String failureOrigin;
    private final long lastActivityEpochMs;
    private final boolean doneReceived;
    private final long bytesSinceHeader;
    private final long lastUpstreamReadAt;
    private final Boolean replaySafeOverride;

    public StreamProgressSnapshot(int chunkCount, long emittedTextLength, long emittedThinkingLength,
                                  boolean toolCallStarted, boolean toolCallCompleted,
                                  String failureOrigin, long lastActivityEpochMs) {
        this(chunkCount, emittedTextLength, emittedThinkingLength, toolCallStarted,
                toolCallCompleted, failureOrigin, lastActivityEpochMs, false, 0L, 0L);
    }

    /** 传输计数只包含解码后的响应字节，不保存正文。 */
    public StreamProgressSnapshot(int chunkCount, long emittedTextLength, long emittedThinkingLength,
                                  boolean toolCallStarted, boolean toolCallCompleted,
                                  String failureOrigin, long lastActivityEpochMs, boolean doneReceived,
                                  long bytesSinceHeader, long lastUpstreamReadAt) {
        this.doneReceived = doneReceived;
        this.bytesSinceHeader = bytesSinceHeader;
        this.lastUpstreamReadAt = lastUpstreamReadAt;
        this.chunkCount = chunkCount;
        this.emittedTextLength = emittedTextLength;
        this.emittedThinkingLength = emittedThinkingLength;
        this.toolCallStarted = toolCallStarted;
        this.toolCallCompleted = toolCallCompleted;
        this.failureOrigin = failureOrigin == null ? ORIGIN_NONE : failureOrigin;
        this.lastActivityEpochMs = lastActivityEpochMs;
        this.replaySafeOverride = null;
    }

    /** 尚未开始任何输出的初始快照。 */
    public static StreamProgressSnapshot empty() {
        return new StreamProgressSnapshot(0, 0, 0, false, false, ORIGIN_NONE, 0L);
    }

    public boolean doneReceived() { return doneReceived; }

    public long bytesSinceHeader() { return bytesSinceHeader; }

    public long lastUpstreamReadAt() { return lastUpstreamReadAt; }

    public int chunkCount() {
        return chunkCount;
    }

    public long emittedTextLength() {
        return emittedTextLength;
    }

    public long emittedThinkingLength() {
        return emittedThinkingLength;
    }

    public boolean toolCallStarted() {
        return toolCallStarted;
    }

    public boolean toolCallCompleted() {
        return toolCallCompleted;
    }

    public String failureOrigin() {
        return failureOrigin;
    }

    public long lastActivityEpochMs() {
        return lastActivityEpochMs;
    }

    /** 是否已向用户发送过可见文本。 */
    public boolean textEmitted() {
        return emittedTextLength > 0;
    }

    /** 是否已向用户发送过 thinking 内容。 */
    public boolean thinkingEmitted() {
        return emittedThinkingLength > 0;
    }

    public boolean thinkingEmittedOnly() { return thinkingEmitted() && !textEmitted(); }

    /** 是否已产生任何用户可见输出。 */
    public boolean outputEmitted() {
        return textEmitted() || thinkingEmitted();
    }

    /**
     * 是否满足"安全重放"的输出侧条件（需求 §5.4）：
     * 没有正文、没有任何工具调用信号；仅思考内容允许重新生成。
     */
    public boolean safeToReplay() {
        return replaySafeOverride != null ? replaySafeOverride : !textEmitted() && !toolCallStarted;
    }

    /** Provider-specific override without falsifying output counters. */
    public StreamProgressSnapshot withReplaySafety(boolean safe) {
        return new StreamProgressSnapshot(chunkCount, emittedTextLength, emittedThinkingLength,
                toolCallStarted, toolCallCompleted, failureOrigin, lastActivityEpochMs,
                doneReceived, bytesSinceHeader, lastUpstreamReadAt, safe);
    }

    /** 带指定失败来源的副本。 */
    public StreamProgressSnapshot withFailureOrigin(String origin) {
        return new StreamProgressSnapshot(chunkCount, emittedTextLength, emittedThinkingLength,
                toolCallStarted, toolCallCompleted, origin, lastActivityEpochMs,
                doneReceived, bytesSinceHeader, lastUpstreamReadAt, replaySafeOverride);
    }

    private StreamProgressSnapshot(int chunkCount, long emittedTextLength, long emittedThinkingLength,
                                   boolean toolCallStarted, boolean toolCallCompleted,
                                   String failureOrigin, long lastActivityEpochMs, boolean doneReceived,
                                   long bytesSinceHeader, long lastUpstreamReadAt, Boolean replaySafeOverride) {
        this.doneReceived = doneReceived;
        this.bytesSinceHeader = bytesSinceHeader;
        this.lastUpstreamReadAt = lastUpstreamReadAt;
        this.chunkCount = chunkCount;
        this.emittedTextLength = emittedTextLength;
        this.emittedThinkingLength = emittedThinkingLength;
        this.toolCallStarted = toolCallStarted;
        this.toolCallCompleted = toolCallCompleted;
        this.failureOrigin = failureOrigin == null ? ORIGIN_NONE : failureOrigin;
        this.lastActivityEpochMs = lastActivityEpochMs;
        this.replaySafeOverride = replaySafeOverride;
    }

    @Override
    public String toString() {
        return "chunks=" + chunkCount + " textLen=" + emittedTextLength
                + " thinkingLen=" + emittedThinkingLength + " toolCall=" + toolCallStarted
                + " origin=" + failureOrigin;
    }
}
