package com.zl.ai.gladosclaw.providers;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流式失败分类器（需求 §6.1–§6.4 / §13.1）。
 *
 * <p>分类必须基于结构化字段（HTTP 状态、Provider 错误码、异常类型）与流进度，
 * 而不是模糊的字符串包含；Provider 错误码只在明确白名单内才算瞬态可重试。</p>
 */
@DisplayName("流式失败分类器")
class StreamFailureClassifierTest {

    private static final String REQUEST_ID = "req-1";

    private static StreamProgressSnapshot progress(long textLen, long thinkingLen,
                                                   boolean toolCallStarted, String origin) {
        return new StreamProgressSnapshot(3, textLen, thinkingLen, toolCallStarted, false, origin, 0L);
    }

    private static LLMStreamException upstreamError(String code, String type, String message,
                                                    StreamProgressSnapshot progress) {
        return new LLMStreamException(LLMStreamException.Kind.UPSTREAM_ERROR, message, null,
                code, type, progress, null);
    }

    // ==================== §13.1 第 1 条：upstream_http2_stream_error ====================

    @Test
    @DisplayName("Provider 返回 upstream_http2_stream_error → UPSTREAM_TRANSIENT 且原因可重试")
    void upstreamHttp2StreamErrorIsTransientAndRetryable() {
        StreamFailure failure = StreamFailureClassifier.fromStreamException(
                upstreamError("upstream_http2_stream_error", "upstream_error", "stream reset by upstream",
                        progress(0, 0, false, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD)),
                1, REQUEST_ID);

        assertEquals(StreamFailure.Kind.UPSTREAM_TRANSIENT, failure.kind(),
                "该错误码在瞬态白名单内，实际: " + failure.kind());
        assertTrue(failure.retryableCause(), "原因层面必须可重试");
        assertTrue(StreamFailureClassifier.isRetryableCause(StreamFailure.Kind.UPSTREAM_TRANSIENT));
        assertEquals("upstream_http2_stream_error", failure.providerCode(), "原始错误码必须保留");
        assertEquals(REQUEST_ID, failure.requestId());
        assertEquals(1, failure.attempt());
    }

    @Test
    @DisplayName("瞬态白名单逐个生效：server_error / temporarily_unavailable / overloaded_error 等")
    void transientProviderCodeWhitelist() {
        for (String code : new String[]{"server_error", "temporarily_unavailable", "internal_error",
                "service_unavailable", "overloaded_error", "server_is_overloaded",
                "server_overloaded", "overloaded", "rate_limit_exceeded"}) {
            assertEquals(StreamFailure.Kind.UPSTREAM_TRANSIENT,
                    StreamFailureClassifier.classifyProviderCode(code, null),
                    code + " 应属于瞬态可重试");
        }
    }

    @Test
    @DisplayName("server_is_overloaded payload 归类为可重试的上游瞬态错误")
    void serverIsOverloadedPayloadIsRetryable() {
        StreamFailure failure = StreamFailureClassifier.fromStreamException(
                upstreamError("server_is_overloaded", "error", "upstream overloaded",
                        StreamProgressSnapshot.empty()), 1, REQUEST_ID);
        assertEquals(StreamFailure.Kind.UPSTREAM_TRANSIENT, failure.kind());
        assertTrue(failure.retryableCause());
    }

    // ==================== §13.1 第 2 条：failureOrigin 区分 ====================

    @Test
    @DisplayName("Provider 载荷错误与本地传输错误的 failureOrigin 必须区分")
    void failureOriginDistinguishesProviderPayloadFromLocalTransport() {
        // Provider 通过 SSE 报的错：来源是载荷，不是本地传输
        StreamFailure payload = StreamFailureClassifier.fromStreamException(
                upstreamError("upstream_http2_stream_error", null, "upstream said no",
                        progress(0, 0, false, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD)),
                1, REQUEST_ID);
        assertEquals(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD, payload.failureOrigin());
        assertFalse(payload.localTransportHttp2(),
                "Provider 载荷里的 http2 字样不是本地传输失败，不得触发 HTTP/1.1 回退（需求 §8.3）");

        // 本地传输层失败：来源是 local_transport
        StreamFailure transport = StreamFailureClassifier.fromTransport(
                new IOException("stream was reset: CANCEL"), progress(0, 0, false, null),
                1, REQUEST_ID);
        assertEquals(StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT, transport.failureOrigin());
        assertTrue(transport.localTransportHttp2(), "本地 stream reset 才允许传输回退");
        assertNotEquals(payload.failureOrigin(), transport.failureOrigin());
    }

    @Test
    @DisplayName("HTTP 状态失败一律标记为 provider_payload 来源")
    void httpStatusFailureIsProviderPayload() {
        StreamFailure failure = StreamFailureClassifier.fromHttpStatus(503, "boom",
                StreamProgressSnapshot.empty(), 2, REQUEST_ID, null);

        assertEquals(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD, failure.failureOrigin());
        assertEquals(2, failure.attempt());
    }

    // ==================== §13.1 第 3 条：确定性 4xx 不可重试 ====================

    @Test
    @DisplayName("401 → AUTHENTICATION，403 → AUTHORIZATION，400 → INVALID_REQUEST，均不可重试")
    void deterministicClientErrorsAreNotRetryable() {
        StreamFailure unauthorized = StreamFailureClassifier.fromHttpStatus(401, "bad key",
                StreamProgressSnapshot.empty(), 1, REQUEST_ID, null);
        assertEquals(StreamFailure.Kind.AUTHENTICATION, unauthorized.kind());
        assertFalse(unauthorized.retryableCause());

        StreamFailure forbidden = StreamFailureClassifier.fromHttpStatus(403, "no permission",
                StreamProgressSnapshot.empty(), 1, REQUEST_ID, null);
        assertEquals(StreamFailure.Kind.AUTHORIZATION, forbidden.kind());
        assertFalse(forbidden.retryableCause());

        StreamFailure badRequest = StreamFailureClassifier.fromHttpStatus(400, "malformed",
                StreamProgressSnapshot.empty(), 1, REQUEST_ID, null);
        assertEquals(StreamFailure.Kind.INVALID_REQUEST, badRequest.kind());
        assertFalse(badRequest.retryableCause());
    }

    @Test
    @DisplayName("Provider 错误码 invalid_api_key / permission_error / insufficient_quota 归类正确且不可重试")
    void permanentProviderCodesAreClassified() {
        assertEquals(StreamFailure.Kind.AUTHENTICATION,
                StreamFailureClassifier.classifyProviderCode("invalid_api_key", null));
        assertEquals(StreamFailure.Kind.AUTHORIZATION,
                StreamFailureClassifier.classifyProviderCode("permission_error", null));
        assertEquals(StreamFailure.Kind.AUTHORIZATION,
                StreamFailureClassifier.classifyProviderCode("insufficient_quota", null));
        assertEquals(StreamFailure.Kind.INVALID_REQUEST,
                StreamFailureClassifier.classifyProviderCode("unsupported_parameter", null));
        for (StreamFailure.Kind kind : new StreamFailure.Kind[]{StreamFailure.Kind.AUTHENTICATION,
                StreamFailure.Kind.AUTHORIZATION, StreamFailure.Kind.INVALID_REQUEST}) {
            assertFalse(StreamFailureClassifier.isRetryableCause(kind), kind + " 不可重试");
        }
    }

    // ==================== §13.1 第 4 条：429 / 5xx 可重试 ====================

    @Test
    @DisplayName("429 → RATE_LIMIT，500/502/503/504 → SERVER_ERROR，均可重试")
    void rateLimitAndServerErrorsAreRetryable() {
        StreamFailure rateLimited = StreamFailureClassifier.fromHttpStatus(429, "slow down",
                StreamProgressSnapshot.empty(), 1, REQUEST_ID, 1500L);
        assertEquals(StreamFailure.Kind.RATE_LIMIT, rateLimited.kind());
        assertTrue(rateLimited.retryableCause());
        assertEquals(1500L, rateLimited.retryAfterMs(), "Retry-After 必须原样带出");

        for (int status : new int[]{500, 502, 503, 504}) {
            StreamFailure failure = StreamFailureClassifier.fromHttpStatus(status, "server broke",
                    StreamProgressSnapshot.empty(), 1, REQUEST_ID, null);
            assertEquals(StreamFailure.Kind.SERVER_ERROR, failure.kind(), "status=" + status);
            assertTrue(failure.retryableCause(), "status=" + status + " 应可重试");
        }
    }

    @Test
    @DisplayName("408 → TIMEOUT 且可重试（区别于本地 SocketTimeout 的 TIMEOUT）")
    void requestTimeoutIsRetryable() {
        StreamFailure failure = StreamFailureClassifier.fromHttpStatus(408, "", StreamProgressSnapshot.empty(),
                1, REQUEST_ID, null);

        assertEquals(StreamFailure.Kind.TIMEOUT, failure.kind());
        assertTrue(failure.retryableCause());
    }

    // ==================== §13.1 第 5 条：上下文超限 ====================

    @Test
    @DisplayName("HTTP 400 + preview 含 context_length → CONTEXT_LIMIT 不可重试")
    void contextLengthFromHttpPreview() {
        StreamFailure failure = StreamFailureClassifier.fromHttpStatus(400,
                "{\"error\":{\"message\":\"This model's maximum context length is 8192 tokens\"}}",
                StreamProgressSnapshot.empty(), 1, REQUEST_ID, null);

        assertEquals(StreamFailure.Kind.CONTEXT_LIMIT, failure.kind(), "实际: " + failure.kind());
        assertFalse(failure.retryableCause(), "上下文超限重试必然再失败");
    }

    @Test
    @DisplayName("Provider code=context_length_exceeded → CONTEXT_LIMIT 不可重试")
    void contextLengthFromProviderCode() {
        assertEquals(StreamFailure.Kind.CONTEXT_LIMIT,
                StreamFailureClassifier.classifyProviderCode("context_length_exceeded", null));

        StreamFailure failure = StreamFailureClassifier.fromStreamException(
                upstreamError("context_length_exceeded", "invalid_request_error",
                        "context length exceeded", progress(0, 0, false,
                                StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD)),
                1, REQUEST_ID);
        assertEquals(StreamFailure.Kind.CONTEXT_LIMIT, failure.kind());
        assertFalse(failure.retryableCause());
    }

    // ==================== §13.1 第 6 条：内容策略 ====================

    @Test
    @DisplayName("preview 含 content_filter 或 code=content_policy_violation → CONTENT_POLICY 不可重试")
    void contentPolicyIsNotRetryable() {
        StreamFailure fromPreview = StreamFailureClassifier.fromHttpStatus(400,
                "{\"error\":{\"code\":\"content_filter\",\"message\":\"blocked\"}}",
                StreamProgressSnapshot.empty(), 1, REQUEST_ID, null);
        assertEquals(StreamFailure.Kind.CONTENT_POLICY, fromPreview.kind());
        assertFalse(fromPreview.retryableCause());

        assertEquals(StreamFailure.Kind.CONTENT_POLICY,
                StreamFailureClassifier.classifyProviderCode("content_policy_violation", null));

        StreamFailure fromCode = StreamFailureClassifier.fromStreamException(
                upstreamError("content_policy_violation", null, "blocked",
                        progress(0, 0, false, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD)),
                1, REQUEST_ID);
        assertEquals(StreamFailure.Kind.CONTENT_POLICY, fromCode.kind());
        assertFalse(fromCode.retryableCause());
    }

    // ==================== §13.1 第 7 条：工具调用优先保护 ====================

    @Test
    @DisplayName("工具调用已开始 → 即使错误本身可重试，恢复策略也必须给出 GIVE_UP_TOOL_AMBIGUOUS")
    void toolCallStartedBlocksRetryEvenWhenCauseIsRetryable() {
        StreamFailure failure = StreamFailureClassifier.fromStreamException(
                upstreamError("server_error", null, "boom",
                        progress(0, 0, true, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD)),
                1, REQUEST_ID);

        assertTrue(failure.toolCallStarted());
        assertTrue(failure.retryableCause(), "原因层面仍可重试——只是不允许重放");
        assertFalse(failure.safeToReplay());

        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(StreamRecoveryConfig.defaults());
        StreamRecoveryPolicy.Action action = policy.decide(failure, new StreamRecoveryState(), 10L);

        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_TOOL_AMBIGUOUS, action,
                "工具调用副作用不确定，必须人工确认（需求 §7.8）");
        assertTrue(StreamRecoveryPolicy.isToolAmbiguous(action));
    }

    // ==================== §13.1 第 8 条：解析失败不得被判成瞬态 ====================

    @Test
    @DisplayName("chunk 不是合法 JSON → PARSE_ERROR 不可重试，且不得被当成瞬态")
    void malformedJsonIsParseErrorNotTransient() {
        StreamFailure failure = StreamFailureClassifier.fromStreamException(
                new LLMStreamException(LLMStreamException.Kind.CHUNK_PARSE,
                        "LLM stream chunk parse failed",
                        new com.fasterxml.jackson.core.JsonParseException(null, "bad json"),
                        null, null,
                        progress(0, 0, false, StreamProgressSnapshot.ORIGIN_LOCAL_PARSE), null),
                1, REQUEST_ID);

        assertEquals(StreamFailure.Kind.PARSE_ERROR, failure.kind());
        assertFalse(failure.retryableCause(), "本地解析失败重试同样会失败");
        assertNotEquals(StreamFailure.Kind.UPSTREAM_TRANSIENT, failure.kind());
        assertFalse(StreamFailureClassifier.isRetryableCause(StreamFailure.Kind.PARSE_ERROR));
        assertEquals(StreamProgressSnapshot.ORIGIN_LOCAL_PARSE, failure.failureOrigin());
        assertFalse(failure.localTransportHttp2(), "解析失败不是传输失败，不得触发回退");
    }

    @Test
    @DisplayName("未识别的错误码 → UNKNOWN，保守地不重试")
    void unknownCodeIsNotRetryable() {
        assertEquals(StreamFailure.Kind.UNKNOWN,
                StreamFailureClassifier.classifyProviderCode("something_brand_new", null));
        assertFalse(StreamFailureClassifier.isRetryableCause(StreamFailure.Kind.UNKNOWN));
        StreamFailure failure = StreamFailureClassifier.fromStreamException(
                upstreamError("something_brand_new", "error", "opaque failure", StreamProgressSnapshot.empty()),
                1, REQUEST_ID);
        assertEquals(StreamFailure.Kind.UNKNOWN, failure.kind());
        assertFalse(failure.retryableCause());
        assertFalse(StreamFailureClassifier.isUnidentifiedUpstreamError("something_brand_new", "error"));
    }

    @Test
    @DisplayName("仅泛化 code/type 的上游错误可重试，公开 UNKNOWN 分类语义不变")
    void unidentifiedUpstreamErrorsAreTransientOnlyThroughStreamException() {
        String[] values = {null, "", "  ", "error", " UNKNOWN ", "Internal"};
        for (String code : values) for (String type : values) {
            assertTrue(StreamFailureClassifier.isUnidentifiedUpstreamError(code, type));
            assertEquals(StreamFailure.Kind.UNKNOWN, StreamFailureClassifier.classifyProviderCode(code, type));
            StreamFailure failure = StreamFailureClassifier.fromStreamException(
                    upstreamError(code, type, "opaque failure",
                            progress(0, 0, false, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD)),
                    1, REQUEST_ID);
            assertEquals(StreamFailure.Kind.UPSTREAM_TRANSIENT, failure.kind());
            assertTrue(failure.retryableCause());
            assertTrue(failure.safeToReplay());
            assertFalse(failure.localTransportHttp2());
            assertEquals(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD, failure.failureOrigin());
        }
    }

    @Test
    @DisplayName("泛化值不得覆盖明确错误码或明确错误类型")
    void explicitCodesAndTypesAreNotTreatedAsUnidentified() {
        for (String value : new String[]{"invalid_api_key", "permission_error", "insufficient_quota",
                "context_length_exceeded", "content_filter", "something_brand_new"}) {
            assertFalse(StreamFailureClassifier.isUnidentifiedUpstreamError(value, "error"));
            assertFalse(StreamFailureClassifier.isUnidentifiedUpstreamError(null, value));
            for (String[] fields : new String[][]{{value, "error"}, {null, value}, {"error", value}}) {
                StreamFailure failure = StreamFailureClassifier.fromStreamException(
                        upstreamError(fields[0], fields[1], "opaque failure", StreamProgressSnapshot.empty()),
                        1, REQUEST_ID);
                assertFalse(failure.retryableCause(), java.util.Arrays.toString(fields));
            }
        }
    }

    @Test
    @DisplayName("本地解析失败不会因为泛化 code/type 被提升为上游瞬态")
    void genericErrorFieldsDoNotChangeLocalParseFailure() {
        StreamFailure failure = StreamFailureClassifier.fromStreamException(
                new LLMStreamException(LLMStreamException.Kind.CHUNK_PARSE, "bad JSON", null,
                        null, "error", StreamProgressSnapshot.empty(), null), 1, REQUEST_ID);
        assertEquals(StreamFailure.Kind.PARSE_ERROR, failure.kind());
        assertFalse(failure.retryableCause());
    }

    @Test
    @DisplayName("泛化上游错误允许仅思考重连，正文和工具仍阻止重放")
    void unidentifiedUpstreamErrorRespectsReplayBoundaries() {
        var policy = new StreamRecoveryPolicy(StreamRecoveryConfig.defaults());
        for (StreamProgressSnapshot snapshot : new StreamProgressSnapshot[]{
                progress(10, 0, false, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD),
                progress(0, 10, false, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD),
                progress(0, 0, true, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD)}) {
            StreamFailure failure = StreamFailureClassifier.fromStreamException(
                    upstreamError(null, "error", "opaque failure", snapshot), 1, REQUEST_ID);
            assertTrue(failure.retryableCause());
            assertEquals(snapshot.thinkingEmittedOnly(), failure.safeToReplay());
            assertEquals(snapshot.toolCallStarted() ? StreamRecoveryPolicy.Action.GIVE_UP_TOOL_AMBIGUOUS
                            : snapshot.thinkingEmittedOnly() ? StreamRecoveryPolicy.Action.RETRY
                            : StreamRecoveryPolicy.Action.GIVE_UP_PARTIAL,
                    policy.decide(failure, new StreamRecoveryState(), 1));
        }
    }

    // ==================== §13.1 第 9 条：脱敏 ====================

    @Test
    @DisplayName("错误消息里的凭据必须脱敏，safeMessage 不含原始 sk- 串")
    void credentialInProviderMessageIsRedacted() {
        String secret = "sk-abcdefgh12345678";
        StreamFailure failure = StreamFailureClassifier.fromStreamException(
                upstreamError(null, null, "Invalid API key: " + secret + " (request blocked)",
                        progress(0, 0, false, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD)),
                1, REQUEST_ID);

        assertFalse(failure.safeMessage().contains(secret),
                "凭据不得进入可展示消息：" + failure.safeMessage());
        assertTrue(failure.safeMessage().contains("<redacted"),
                "应替换为脱敏占位符：" + failure.safeMessage());
    }

    @Test
    @DisplayName("HTTP 错误体里的凭据同样脱敏（fromHttpStatus 路径）")
    void credentialInHttpPreviewIsRedacted() {
        String secret = "sk-abcdefgh12345678";
        StreamFailure failure = StreamFailureClassifier.fromHttpStatus(401,
                "{\"error\":{\"message\":\"Invalid API key: " + secret + "\"}}",
                StreamProgressSnapshot.empty(), 1, REQUEST_ID, null);

        assertFalse(failure.safeMessage().contains(secret), "实际: " + failure.safeMessage());
    }

    // ==================== 传输异常细分 ====================

    @Test
    @DisplayName("本地传输异常按类型细分：超时 → TIMEOUT，连接重置 → TRANSPORT，均可重试")
    void transportExceptionKinds() {
        StreamFailure timeout = StreamFailureClassifier.fromTransport(
                new SocketTimeoutException("read timed out"),
                progress(0, 0, false, null), 1, REQUEST_ID);
        assertEquals(StreamFailure.Kind.TIMEOUT, timeout.kind());
        assertTrue(timeout.retryableCause());

        StreamFailure reset = StreamFailureClassifier.fromTransport(
                new SocketException("Connection reset"),
                progress(0, 0, false, null), 1, REQUEST_ID);
        assertEquals(StreamFailure.Kind.TRANSPORT, reset.kind());
        assertTrue(reset.retryableCause());
        assertEquals(StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT, reset.failureOrigin());
    }

    // ==================== 诊断字段 ====================

    @Test
    @DisplayName("诊断字段只含安全字段：类别、来源、计数、attempt，不含正文")
    void diagnosticFieldsAreSafe() {
        StreamFailure failure = StreamFailureClassifier.fromStreamException(
                upstreamError("server_error", "upstream_error", "boom",
                        progress(120, 0, false, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD)),
                2, REQUEST_ID);

        var fields = failure.diagnosticFields();
        assertEquals("UPSTREAM_TRANSIENT", fields.get("failure_kind"));
        assertEquals("server_error", fields.get("provider_error_code"));
        assertEquals(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD, fields.get("failure_origin"));
        assertEquals(3, fields.get("chunk_count"));
        assertEquals(120L, fields.get("emitted_text_length"));
        assertEquals(2, fields.get("attempt"));
        assertFalse(fields.containsKey("message"), "诊断字段不得携带错误正文");
    }

    // ==================== 空输入健壮性 ====================

    @Test
    @DisplayName("null 错误码/类型不抛异常，上游未提供分类信息时允许安全重试")
    void nullCodeAndTypeAreHandled() {
        StreamFailure failure = StreamFailureClassifier.fromStreamException(
                new LLMStreamException(LLMStreamException.Kind.UPSTREAM_ERROR, "opaque failure"),
                1, REQUEST_ID);

        assertEquals(StreamFailure.Kind.UPSTREAM_TRANSIENT, failure.kind());
        assertTrue(failure.retryableCause());
        assertNull(failure.providerCode());
        assertNotNull(failure.progress(), "进度快照缺失时回落到空快照");
        assertEquals(0, failure.progress().chunkCount());
    }
    @Test void wrappedTimeoutPreservesProgressAndType() {
        LLMStreamException wrapped = new LLMStreamException(LLMStreamException.Kind.TRANSPORT,
                "local", new SocketTimeoutException(), null, null,
                new StreamProgressSnapshot(2, 3, 0, true, false, "local_transport", 1), null);
        StreamFailure classified = StreamFailureClassifier.fromStreamException(wrapped, 1, REQUEST_ID);
        assertEquals(StreamFailure.Kind.TIMEOUT, classified.kind());
        assertTrue(classified.toolCallStarted());
        assertTrue(classified.afterOutput());
        assertTrue(StreamFailureClassifier.hasCause(wrapped, SocketTimeoutException.class));
    }

}
