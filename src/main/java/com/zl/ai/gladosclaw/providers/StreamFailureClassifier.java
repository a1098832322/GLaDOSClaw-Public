package com.zl.ai.gladosclaw.providers;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;

/**
 * 流式失败分类器（需求 §6.1–§6.4）。
 *
 * <p>分类依据是结构化字段（HTTP 状态、Provider 错误 code/type、异常类型）与当前流
 * 进度，不做模糊的字符串包含判断；Provider 错误码优先使用既有白名单；上游未提供有效错误码/类型时允许安全重试。</p>
 *
 * <p>关键区分（需求 §6.4 / §8.3）：Provider 通过 SSE 返回的
 * {@code upstream_http2_stream_error} 属于 {@code provider_payload}，只能按 Provider
 * 瞬态错误处理，<b>不得</b>据此断言本地 HTTP/1.1 回退能修复；只有本地传输层的
 * HTTP/2 stream reset / protocol error 才是传输回退的触发条件。</p>
 */
public final class StreamFailureClassifier {

    /** Provider 错误码白名单：只有这些明确表示"稍后重试可能成功"。 */
    private static final Set<String> TRANSIENT_PROVIDER_CODES = Set.of(
            "upstream_http2_stream_error",
            "server_error",
            "temporarily_unavailable",
            "internal_error",
            "service_unavailable",
            "overloaded_error",
            "server_is_overloaded",
            "server_overloaded",
            "overloaded",
            "rate_limit_exceeded");

    /** Provider 错误码白名单：确定性错误，绝不重试。 */
    private static final Set<String> PERMANENT_PROVIDER_CODES = Set.of(
            "invalid_request_error",
            "invalid_api_key",
            "authentication_error",
            "permission_error",
            "insufficient_quota",
            "billing_hard_limit_reached",
            "not_found_error",
            "context_length_exceeded",
            "content_filter",
            "content_policy_violation",
            "model_not_found",
            "unsupported_parameter");

    /** 缺少有效错误信息时的泛化占位值；明确但未知的值不在此列。 */
    private static final Set<String> GENERIC_PROVIDER_ERRORS = Set.of("", "error", "unknown", "internal");

    private StreamFailureClassifier() {}

    /** 分类 SSE/解析层抛出的结构化异常。 */
    public static StreamFailure fromStreamException(LLMStreamException e, int attempt, String requestId) {
        StreamProgressSnapshot progress = e.progress() == null
                ? StreamProgressSnapshot.empty() : e.progress();
        StreamFailure.Kind kind = switch (e.kind()) {
            case UPSTREAM_ERROR -> classifyProviderCode(e.providerCode(), e.providerType());
            case INCOMPLETE -> StreamFailure.Kind.INCOMPLETE;
            case CHUNK_PARSE, INVALID_TOOL_CALLS -> StreamFailure.Kind.PARSE_ERROR;
            // 读取中传输中断：按传输失败处理（可重试），但快照里的已输出状态优先决定是否重放
            case TRANSPORT -> hasCause(e, SocketTimeoutException.class)
                    ? StreamFailure.Kind.TIMEOUT : StreamFailure.Kind.TRANSPORT;
        };
        if (e.kind() == LLMStreamException.Kind.UPSTREAM_ERROR && kind == StreamFailure.Kind.UNKNOWN
                && isUnidentifiedUpstreamError(e.providerCode(), e.providerType())) {
            kind = StreamFailure.Kind.UPSTREAM_TRANSIENT;
        }
        boolean retryable = isRetryableCause(kind);
        return new StreamFailure(kind, e.providerCode(), e.providerType(),
                ProviderLogSanitizer.safeExcerpt(e.getMessage(), 200), retryable,
                progress, requestId, attempt, e.retryAfterMs());
    }

    /** 分类 HTTP 状态码失败（非 2xx 响应）。 */
    public static StreamFailure fromHttpStatus(int status, String errorPreview,
                                               StreamProgressSnapshot progress,
                                               int attempt, String requestId, Long retryAfterMs) {
        StreamFailure.Kind kind;
        boolean retryable;
        if (status == 524) {
            kind = StreamFailure.Kind.SERVER_ERROR;
            retryable = false; // Origin timeout must never use fast 5xx retries.
        } else if (status == 408) {
            kind = StreamFailure.Kind.TIMEOUT;
            retryable = true;
        } else if (status == 429) {
            kind = StreamFailure.Kind.RATE_LIMIT;
            retryable = true;
        } else if (status >= 500) {
            kind = StreamFailure.Kind.SERVER_ERROR;
            retryable = true;
        } else if (status == 401) {
            kind = StreamFailure.Kind.AUTHENTICATION;
            retryable = false;
        } else if (status == 403) {
            kind = StreamFailure.Kind.AUTHORIZATION;
            retryable = false;
        } else {
            // 400/404 等：先看 Provider 错误码是否给出更精确的类别
            String preview = errorPreview == null ? "" : errorPreview.toLowerCase(Locale.ROOT);
            if (preview.contains("context_length") || preview.contains("maximum context")
                    || preview.contains("too many tokens")) {
                kind = StreamFailure.Kind.CONTEXT_LIMIT;
            } else if (preview.contains("content_filter") || preview.contains("content policy")
                    || preview.contains("content_policy")) {
                kind = StreamFailure.Kind.CONTENT_POLICY;
            } else {
                kind = StreamFailure.Kind.INVALID_REQUEST;
            }
            retryable = false;
        }
        return new StreamFailure(kind, null, null,
                ProviderLogSanitizer.safeExcerpt(errorPreview, 200), retryable,
                progress == null ? StreamProgressSnapshot.empty()
                        : progress.withFailureOrigin(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD),
                requestId, attempt, retryAfterMs);
    }

    /** 分类本地传输层异常。 */
    public static StreamFailure fromTransport(IOException e, StreamProgressSnapshot progress,
                                              int attempt, String requestId) {
        StreamFailure.Kind kind = StreamFailure.Kind.TRANSPORT;
        if (hasCause(e, SocketTimeoutException.class)) {
            kind = StreamFailure.Kind.TIMEOUT;
        } else if (e instanceof UnknownHostException) {
            kind = StreamFailure.Kind.TRANSPORT;
        } else if (e instanceof ConnectException || e instanceof SocketException) {
            kind = StreamFailure.Kind.TRANSPORT;
        } else if (e instanceof LLMStreamException) {
            // 由调用方走 fromStreamException；这里兜底避免误分类
            kind = StreamFailure.Kind.INCOMPLETE;
        }
        return new StreamFailure(kind, null, null, describeTransport(e), true,
                progress == null ? StreamProgressSnapshot.empty()
                        : progress.withFailureOrigin(StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT),
                requestId, attempt, null);
    }

    /** 按 Provider 错误码/类型判定类别（需求 §6.4：upstream_http2_stream_error → UPSTREAM_TRANSIENT）。 */
    public static StreamFailure.Kind classifyProviderCode(String providerCode, String providerType) {
        String code = providerCode == null ? "" : providerCode.trim().toLowerCase(Locale.ROOT);
        String type = providerType == null ? "" : providerType.trim().toLowerCase(Locale.ROOT);
        String combined = code.isEmpty() ? type : code;
        if (TRANSIENT_PROVIDER_CODES.contains(combined)) return StreamFailure.Kind.UPSTREAM_TRANSIENT;
        if (PERMANENT_PROVIDER_CODES.contains(combined)) {
            if (combined.contains("context_length")) return StreamFailure.Kind.CONTEXT_LIMIT;
            if (combined.contains("content_filter") || combined.contains("content_policy")) {
                return StreamFailure.Kind.CONTENT_POLICY;
            }
            if (combined.contains("auth") || combined.contains("api_key")) {
                return StreamFailure.Kind.AUTHENTICATION;
            }
            if (combined.contains("permission") || combined.contains("quota")
                    || combined.contains("billing")) {
                return StreamFailure.Kind.AUTHORIZATION;
            }
            return StreamFailure.Kind.INVALID_REQUEST;
        }
        // 错误类型字段也可能表达瞬态语义
        if (type.contains("upstream") || combined.contains("http2") || combined.contains("stream_error")) {
            return StreamFailure.Kind.UPSTREAM_TRANSIENT;
        }
        return StreamFailure.Kind.UNKNOWN;
    }

    /**
     * 两个字段都缺失或仅包含泛化占位值，才是未提供有效分类信息的上游错误。
     * 任一字段包含明确值时，保留既有分类；不根据错误 message 推测其含义。
     */
    public static boolean isUnidentifiedUpstreamError(String providerCode, String providerType) {
        String code = providerCode == null ? "" : providerCode.trim().toLowerCase(Locale.ROOT);
        String type = providerType == null ? "" : providerType.trim().toLowerCase(Locale.ROOT);
        return GENERIC_PROVIDER_ERRORS.contains(code) && GENERIC_PROVIDER_ERRORS.contains(type);
    }

    /** 原因层面是否可重试（需求 §6.2 / §6.3）。 */
    public static boolean isRetryableCause(StreamFailure.Kind kind) {
        return switch (kind) {
            case TRANSPORT, UPSTREAM_TRANSIENT, INCOMPLETE, RATE_LIMIT, SERVER_ERROR, TIMEOUT -> true;
            case AUTHENTICATION, AUTHORIZATION, INVALID_REQUEST, CONTEXT_LIMIT, CONTENT_POLICY,
                 PARSE_ERROR, TOOL_AMBIGUOUS, CANCELLED, UNKNOWN -> false;
        };
    }

    /** 根据异常类型沿原因链判断，环路不导致诊断线程挂死。 */
    static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable current = error; current != null && seen.add(current); current = current.getCause()) {
            if (type.isInstance(current)) return true;
        }
        return false;
    }

    private static String describeTransport(IOException e) {
        String name = e.getClass().getSimpleName();
        String message = e.getMessage() == null ? "" : e.getMessage();
        // 保留 HTTP/2 语义用于传输回退判定，但不回灌完整响应体
        return ProviderLogSanitizer.safeExcerpt(name + ": " + message, 200);
    }
}
