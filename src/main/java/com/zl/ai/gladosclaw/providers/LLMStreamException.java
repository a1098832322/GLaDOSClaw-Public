package com.zl.ai.gladosclaw.providers;

import java.io.IOException;

/**
 * 流式响应失败，按语义分类。
 *
 * <p>背景：此前 {@code StreamResponseParser} 抛出的所有失败都是裸 {@link IOException}，
 * 调用方无法区分"上游在流里报了错"、"某个 chunk 不是合法 JSON"和"流提前结束"，
 * 只能一律归为 {@code LLM_RESPONSE_PARSE}，用户于是看到「提供商返回了无法解析的响应」——
 * 哪怕实际原因是上游返回了明确的错误（如 context_length_exceeded），
 * 或响应体根本没解析、只是连接被中途关闭。</p>
 *
 * <p>传输层的中断（连接重置、读超时、用户取消）<b>不</b>使用本类型：它们由 okhttp/okio
 * 直接抛出，调用方据此与"解析器自己判定出的语义失败"区分开。</p>
 *
 * <p>2.6.x 起本异常额外携带结构化诊断：Provider 原始错误码/类型、失败来源、进度快照
 * 与 `Retry-After`。调用方通过 {@link #kind()} 判断失败语义；
 * 恢复策略不得依赖完整错误消息字符串做判断（需求 §10.3）。</p>
 */
public class LLMStreamException extends IOException {

    /** 失败语义。 */
    public enum Kind {
        /** 上游在流里返回了错误（SSE {@code event: error} 或 chunk 里的 {@code error} 字段）。 */
        UPSTREAM_ERROR,
        /** chunk 不是可解析的响应体。 */
        CHUNK_PARSE,
        /** 响应声明工具调用，但调用缺少名称或整批调用缺失，不能当作正常回答。 */
        INVALID_TOOL_CALLS,
        /** 流在收到 [DONE] 之前结束。 */
        INCOMPLETE,
        /**
         * 读取过程中传输层中断（连接重置、HTTP/2 stream reset 等）。
         *
         * <p>与裸 {@link IOException} 的区别：本类型携带进度快照，恢复策略据此判断
         * 是否已经输出过内容——已经输出过的流<b>不得</b>自动重放（需求 §7.4）。</p>
         */
        TRANSPORT
    }

    private String responseId;
    private String status;
    private String incompleteReason;

    public String responseId() { return responseId; }
    public String status() { return status; }
    public String incompleteReason() { return incompleteReason; }

    public LLMStreamException withResponseMetadata(String responseId, String status, String incompleteReason) {
        this.responseId = responseId;
        this.status = status;
        this.incompleteReason = incompleteReason;
        return this;
    }

    private final Kind kind;
    private final String providerCode;
    private final String providerType;
    private final StreamProgressSnapshot progress;
    private final Long retryAfterMs;
    private final String errorSummary;

    public LLMStreamException(Kind kind, String message) {
        this(kind, message, null, null, null, null, null);
    }

    public LLMStreamException(Kind kind, String message, Throwable cause) {
        this(kind, message, cause, null, null, null, null);
    }

    public LLMStreamException(Kind kind, String message, Throwable cause, String providerCode,
                              String providerType, StreamProgressSnapshot progress, Long retryAfterMs) {
        this(kind, message, cause, providerCode, providerType, progress, retryAfterMs, null);
    }

    public LLMStreamException(Kind kind, String message, Throwable cause, String providerCode,
                              String providerType, StreamProgressSnapshot progress, Long retryAfterMs,
                              String errorSummary) {
        super(message, cause);
        this.kind = kind;
        this.providerCode = providerCode;
        this.providerType = providerType;
        this.progress = progress;
        this.retryAfterMs = retryAfterMs;
        this.errorSummary = errorSummary == null ? null : ProviderLogSanitizer.safeErrorSummary(errorSummary);
    }

    public Kind kind() {
        return kind;
    }

    /** Provider 返回的原始错误码（如 {@code upstream_http2_stream_error}）；未知为 null。 */
    public String providerCode() {
        return providerCode;
    }

    /** Provider 返回的原始错误类型；未知为 null。 */
    public String providerType() {
        return providerType;
    }

    /** 上游错误详情的脱敏摘要，总长不超过 200 字符；未提供为 null。 */
    public String errorSummary() {
        return errorSummary;
    }

    /** 失败时的流进度快照；老构造路径为 null（调用方按空快照处理）。 */
    public StreamProgressSnapshot progress() {
        return progress;
    }

    /** Provider 建议的重试等待毫秒数；未提供为 null。 */
    public Long retryAfterMs() {
        return retryAfterMs;
    }

    /** 是否已经产生用户可见输出（文本或 thinking）。 */
    public boolean afterOutput() {
        return progress != null && progress.outputEmitted();
    }

    /** 是否已经出现工具调用信号。 */
    public boolean toolCallStarted() {
        return progress != null && progress.toolCallStarted();
    }

    /** 是否满足安全重放的输出侧条件。 */
    public boolean safeToReplay() {
        return progress == null || progress.safeToReplay();
    }

    /** 带进度快照的副本（解析器在已构造异常后补齐快照时使用）。 */
    public LLMStreamException withProgress(StreamProgressSnapshot snapshot) {
        return new LLMStreamException(kind, getMessage(), getCause(), providerCode, providerType,
                snapshot, retryAfterMs, errorSummary).withResponseMetadata(responseId, status, incompleteReason);
    }
}
