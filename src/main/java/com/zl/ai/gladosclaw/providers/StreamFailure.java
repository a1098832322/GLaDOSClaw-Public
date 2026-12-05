package com.zl.ai.gladosclaw.providers;

import java.util.Locale;

/**
 * 结构化流式失败（需求 §6.1）。
 *
 * <p>错误不能只保留一条拼接后的字符串：分类必须基于结构化错误码、HTTP 状态、
 * 异常类型与当前流进度。本类同时回答两个问题——"原因层面是否可重试"
 * （{@link #retryableCause()}）与"当前是否允许自动重放"
 * （{@link #safeToReplay()}），二者都满足才进入自动恢复。</p>
 */
public final class StreamFailure {

    /** 失败类型（需求 §6.1）。 */
    public enum Kind {
        /** 本地传输层异常：连接重置、HTTP/2 stream reset 等。 */
        TRANSPORT,
        /** Provider 报告的瞬态上游错误（如 upstream_http2_stream_error）。 */
        UPSTREAM_TRANSIENT,
        /** 流未正常结束（缺 [DONE]、EOF、response.incomplete）。 */
        INCOMPLETE,
        /** 限流。 */
        RATE_LIMIT,
        /** 服务端 5xx。 */
        SERVER_ERROR,
        /** 鉴权失败（401）。 */
        AUTHENTICATION,
        /** 权限/余额/策略拒绝（403）。 */
        AUTHORIZATION,
        /** 请求结构或参数错误（400/404 等确定性错误）。 */
        INVALID_REQUEST,
        /** 上下文超限。 */
        CONTEXT_LIMIT,
        /** 内容策略拒绝。 */
        CONTENT_POLICY,
        /** SSE/JSON 解析失败。 */
        PARSE_ERROR,
        /** 工具调用进行中中断：不可自动重放。 */
        TOOL_AMBIGUOUS,
        /** 用户/Agent 取消。 */
        CANCELLED,
        /** 超时。 */
        TIMEOUT,
        /** 未识别。 */
        UNKNOWN
    }

    private final Kind kind;
    private final String providerCode;
    private final String providerType;
    private final String safeMessage;
    private final boolean retryableCause;
    private final StreamProgressSnapshot progress;
    private final String requestId;
    private final int attempt;
    private final Long retryAfterMs;

    public StreamFailure(Kind kind, String providerCode, String providerType, String safeMessage,
                         boolean retryableCause, StreamProgressSnapshot progress,
                         String requestId, int attempt, Long retryAfterMs) {
        this.kind = kind == null ? Kind.UNKNOWN : kind;
        this.providerCode = providerCode;
        this.providerType = providerType;
        this.safeMessage = safeMessage == null ? "" : safeMessage;
        this.retryableCause = retryableCause;
        this.progress = progress == null ? StreamProgressSnapshot.empty() : progress;
        this.requestId = requestId;
        this.attempt = attempt;
        this.retryAfterMs = retryAfterMs;
    }

    public Kind kind() {
        return kind;
    }

    /** Provider 返回的原始错误码（已限长，不含敏感内容）。 */
    public String providerCode() {
        return providerCode;
    }

    /** Provider 返回的原始错误类型。 */
    public String providerType() {
        return providerType;
    }

    /** 脱敏后的可读错误说明。 */
    public String safeMessage() {
        return safeMessage;
    }

    /** 原因层面是否可重试（不含副作用判定）。 */
    public boolean retryableCause() {
        return retryableCause;
    }

    public StreamProgressSnapshot progress() {
        return progress;
    }

    public String requestId() {
        return requestId;
    }

    public int attempt() {
        return attempt;
    }

    public Long retryAfterMs() {
        return retryAfterMs;
    }

    /** 是否已经产生用户可见输出（文本或 thinking）。 */
    public boolean afterOutput() {
        return progress.outputEmitted();
    }

    public boolean textEmitted() { return progress.textEmitted(); }

    public boolean thinkingEmittedOnly() { return progress.thinkingEmittedOnly(); }

    /** 是否已经出现工具调用信号。 */
    public boolean toolCallStarted() {
        return progress.toolCallStarted();
    }

    /** 是否满足安全重放的输出侧条件。 */
    public boolean safeToReplay() {
        return progress.safeToReplay();
    }

    /** 失败来源（provider_payload / local_transport / local_parse）。 */
    public String failureOrigin() {
        return progress.failureOrigin();
    }

    /** 是否为本地传输层 HTTP/2 相关失败（HTTP/1.1 回退的判定依据）。 */
    public boolean localTransportHttp2() {
        if (!StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT.equals(progress.failureOrigin())) {
            return false;
        }
        String message = safeMessage.toLowerCase(Locale.ROOT);
        // okhttp 的 StreamResetException 消息是 "stream was reset: CANCEL"（不是 "stream reset"），
        // 漏掉这个形态会让最常见的 HTTP/2 失败永远无法触发 HTTP/1.1 回退。
        return message.contains("http/2") || message.contains("http2")
                || message.contains("stream reset") || message.contains("stream was reset")
                || message.contains("protocol error")
                || message.contains("connection shutdown");
    }

    /** 结构化诊断字段（需求 §12.1 允许的字段集合）。 */
    public java.util.Map<String, Object> diagnosticFields() {
        java.util.Map<String, Object> fields = new java.util.LinkedHashMap<>();
        fields.put("failure_kind", kind.name());
        if (providerCode != null && !providerCode.isBlank()) fields.put("provider_error_code", providerCode);
        if (providerType != null && !providerType.isBlank()) fields.put("provider_error_type", providerType);
        fields.put("failure_origin", progress.failureOrigin());
        fields.put("chunk_count", progress.chunkCount());
        fields.put("text_emitted", progress.textEmitted());
        fields.put("thinking_emitted", progress.thinkingEmitted());
        fields.put("tool_call_started", progress.toolCallStarted());
        fields.put("emitted_text_length", progress.emittedTextLength());
        fields.put("attempt", attempt);
        if (retryAfterMs != null) fields.put("retry_after_ms", retryAfterMs);
        return fields;
    }

    @Override
    public String toString() {
        return "StreamFailure{" + kind + " code=" + providerCode + " retryable=" + retryableCause
                + " " + progress + " attempt=" + attempt + "}";
    }
}
