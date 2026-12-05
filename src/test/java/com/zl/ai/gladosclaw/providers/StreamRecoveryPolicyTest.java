package com.zl.ai.gladosclaw.providers;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流式恢复决策矩阵（需求 §7.1 / §7.4 / §7.8 / §8.2 / §8.3）。
 *
 * <p>判定顺序体现"副作用优先"：工具调用 &gt; 已输出内容 &gt; 原因可重试性 &gt; 预算 &gt; 传输回退资格。
 * 本测试逐条锁定顺序，避免后续调整把保护边界调低。</p>
 */
@DisplayName("流式恢复决策矩阵")
class StreamRecoveryPolicyTest {

    private static StreamProgressSnapshot snapshot(long textLen, long thinkingLen,
                                                   boolean toolCallStarted, String origin) {
        return new StreamProgressSnapshot(1, textLen, thinkingLen, toolCallStarted, false, origin, 0L);
    }

    private static StreamFailure failure(StreamFailure.Kind kind, boolean retryable,
                                          StreamProgressSnapshot progress) {
        return new StreamFailure(kind, null, null, "boom", retryable, progress, "req-1", 1, null);
    }

    private static StreamFailure serverError(StreamProgressSnapshot progress) {
        return failure(StreamFailure.Kind.SERVER_ERROR, true, progress);
    }

    private static StreamRecoveryConfig safeConfig(int maxRetries, long maxDurationMs,
                                                   StreamRecoveryConfig.Transport transport) {
        return new StreamRecoveryConfig(StreamRecoveryConfig.Mode.SAFE, maxRetries, 10L, 20L,
                false, maxDurationMs, transport, 300_000L, false, 1);
    }

    // ==================== disabled ====================

    @Test
    @DisplayName("mode=disabled → GIVE_UP_DISABLED（探测类调用一次点击只允许一次上游请求）")
    void disabledModeNeverRetries() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(StreamRecoveryConfig.disabled());

        StreamRecoveryPolicy.Action action = policy.decide(
                serverError(StreamProgressSnapshot.empty()), new StreamRecoveryState(), 10L);

        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_DISABLED, action);
    }

    @Test
    @DisplayName("maxRetries=0 同样视为禁用重试")
    void zeroMaxRetriesDisablesRetry() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(
                safeConfig(0, 60_000L, StreamRecoveryConfig.Transport.AUTO));

        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_DISABLED,
                policy.decide(serverError(StreamProgressSnapshot.empty()), new StreamRecoveryState(), 10L));
    }

    // ==================== 已输出 / 工具调用 ====================

    @Test
    @DisplayName("已输出文本 → GIVE_UP_PARTIAL（不从头重放，保留部分结果）")
    void textOutputBlocksReplay() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(StreamRecoveryConfig.defaults());
        StreamFailure failure = serverError(
                snapshot(42, 0, false, StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT));

        StreamRecoveryPolicy.Action action = policy.decide(failure, new StreamRecoveryState(), 10L);

        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_PARTIAL, action);
        assertTrue(StreamRecoveryPolicy.isPartialInterruption(action));
        assertFalse(failure.safeToReplay());
    }

    @Test
    @DisplayName("仅 thinking 输出允许安全重试，仍受错误类型和预算约束")
    void thinkingOnlyAllowsReplay() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(StreamRecoveryConfig.defaults());
        StreamFailure failure = serverError(
                snapshot(0, 15, false, StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT));

        assertTrue(failure.afterOutput(), "thinking 视为已输出");
        assertTrue(failure.thinkingEmittedOnly());
        assertTrue(failure.safeToReplay());
        assertEquals(StreamRecoveryPolicy.Action.RETRY,
                policy.decide(failure, new StreamRecoveryState(), 10L));
    }

    @Test
    void thinkingStillRespectsCauseCancellationAndToolSafety() {
        var policy = new StreamRecoveryPolicy(StreamRecoveryConfig.defaults());
        var progress = snapshot(0, 588, false, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD);
        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_SAFE, policy.decide(
                failure(StreamFailure.Kind.AUTHENTICATION, false, progress), new StreamRecoveryState(), 10));
        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_SAFE, policy.decide(
                failure(StreamFailure.Kind.CANCELLED, true, progress), new StreamRecoveryState(), 10));
        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_TOOL_AMBIGUOUS, policy.decide(
                serverError(snapshot(0, 588, true, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD)), new StreamRecoveryState(), 10));
        var exhausted = new StreamRecoveryState();
        for (int i = 0; i < 5; i++) exhausted.recordRetry(0);
        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_SAFE, policy.decide(serverError(progress), exhausted, 0));
    }

    @Test
    void longInitialThinkingDoesNotConsumeRecoveryBudget() throws Exception {
        var state = new StreamRecoveryState();
        var field = StreamRecoveryState.class.getDeclaredField("recoveryStartedAtMs");
        field.setAccessible(true); field.setLong(state, System.currentTimeMillis() - 244_457L);
        var policy = new StreamRecoveryPolicy(StreamRecoveryConfig.defaults());
        assertEquals(StreamRecoveryPolicy.Action.RETRY, policy.decide(serverError(
                snapshot(0, 588, false, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD)), state, 500));
    }

    @Test
    @DisplayName("工具调用优先级高于已输出：同时命中时判 GIVE_UP_TOOL_AMBIGUOUS")
    void toolCallOutranksPartialOutput() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(StreamRecoveryConfig.defaults());
        StreamFailure failure = serverError(
                snapshot(10, 10, true, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD));

        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_TOOL_AMBIGUOUS,
                policy.decide(failure, new StreamRecoveryState(), 10L));
    }

    // ==================== 原因不可重试 / 取消 ====================

    @Test
    @DisplayName("原因不可重试（如 400/AUTHENTICATION）→ GIVE_UP_SAFE，不消耗预算")
    void nonRetryableCauseGivesUpSafely() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(StreamRecoveryConfig.defaults());
        StreamFailure failure = failure(StreamFailure.Kind.AUTHENTICATION, false,
                StreamProgressSnapshot.empty());

        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_SAFE,
                policy.decide(failure, new StreamRecoveryState(), 10L));
    }

    @Test
    @DisplayName("CANCELLED → GIVE_UP_SAFE（即使被标为可重试也不得自动重发）")
    void cancelledGivesUpSafely() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(StreamRecoveryConfig.defaults());
        StreamFailure failure = failure(StreamFailure.Kind.CANCELLED, true,
                StreamProgressSnapshot.empty());

        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_SAFE,
                policy.decide(failure, new StreamRecoveryState(), 10L));
    }

    @Test
    @DisplayName("failure 为 null → GIVE_UP_SAFE（保守兜底）")
    void nullFailureGivesUpSafely() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(StreamRecoveryConfig.defaults());

        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_SAFE,
                policy.decide(null, new StreamRecoveryState(), 10L));
    }

    // ==================== 预算 ====================

    @Test
    @DisplayName("重试次数耗尽 → GIVE_UP_SAFE")
    void retriesExhaustedGivesUpSafely() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(
                safeConfig(2, 60_000L, StreamRecoveryConfig.Transport.AUTO));
        StreamRecoveryState state = new StreamRecoveryState();
        state.recordAttempt();
        state.recordRetry(10L);
        state.recordRetry(10L);

        assertEquals(2, state.retriesDone());
        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_SAFE,
                policy.decide(serverError(StreamProgressSnapshot.empty()), state, 10L));
    }

    @Test
    @DisplayName("未耗尽前允许 RETRY，且计数与等待时间被记录")
    void retriesAvailableAllowsRetry() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(
                safeConfig(2, 60_000L, StreamRecoveryConfig.Transport.AUTO));
        StreamRecoveryState state = new StreamRecoveryState();
        state.recordAttempt();
        state.recordRetry(120L);

        assertEquals(1, state.retriesDone());
        assertEquals(120L, state.waitedMs());
        assertEquals(1, state.attempts());
        assertEquals(StreamRecoveryPolicy.Action.RETRY,
                policy.decide(serverError(StreamProgressSnapshot.empty()), state, 10L));
    }

    @Test
    @DisplayName("预计等待将超过总恢复时限 → GIVE_UP_SAFE（不让请求线程无限阻塞）")
    void durationBudgetExceededGivesUpSafely() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(
                safeConfig(5, 1_000L, StreamRecoveryConfig.Transport.AUTO));
        StreamRecoveryState state = new StreamRecoveryState();

        assertTrue(state.exceedsDurationBudget(1_000L, 2_000L), "前置条件：1s 预算装不下 2s 等待");
        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_SAFE,
                policy.decide(serverError(StreamProgressSnapshot.empty()), state, 2_000L));
    }

    @Test
    @DisplayName("预算充裕时按 RETRY（边界：刚好装得下）")
    void durationBudgetBoundaryAllowsRetry() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(
                safeConfig(5, 60_000L, StreamRecoveryConfig.Transport.AUTO));
        StreamRecoveryState state = new StreamRecoveryState();

        assertFalse(state.exceedsDurationBudget(60_000L, 10L));
        assertEquals(StreamRecoveryPolicy.Action.RETRY,
                policy.decide(serverError(StreamProgressSnapshot.empty()), state, 10L));
    }

    @Test
    void delayEqualToRemainingBudgetDoesNotRetry() {
        var now = new java.util.concurrent.atomic.AtomicLong(1_000L);
        StreamRecoveryState state = new StreamRecoveryState(now::get);
        assertTrue(state.exceedsDurationBudget(60_000L, 60_000L));
        assertTrue(state.exceedsDurationBudget(60_000L, Long.MAX_VALUE));
    }

    @Test
    @DisplayName("正常思考 244 秒后首次故障仍有完整重连预算，后续请求超时使用同一预算")
    void longThinkingDoesNotConsumeRecoveryBudget() {
        var now = new java.util.concurrent.atomic.AtomicLong(1_000L);
        StreamRecoveryState state = new StreamRecoveryState(now::get);
        now.addAndGet(244_000L);
        assertEquals(244_000L, state.elapsedMs());
        assertFalse(state.exceedsDurationBudget(60_000L, 500L));
        assertEquals(60_000L, state.remainingDurationMs(60_000L));
        now.addAndGet(10_000L);
        assertEquals(50_000L, state.remainingDurationMs(60_000L));
        assertTrue(state.exceedsDurationBudget(60_000L, 50_001L));
    }

    // ==================== 传输回退 ====================

    @Test
    @DisplayName("本地 HTTP/2 失败 + auto + 未回退过 → FALLBACK_TRANSPORT")
    void localHttp2FailureTriggersTransportFallback() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(
                safeConfig(3, 60_000L, StreamRecoveryConfig.Transport.AUTO));
        StreamFailure failure = StreamFailureClassifier.fromTransport(
                new java.io.IOException("stream was reset: CANCEL"),
                StreamProgressSnapshot.empty(), 1, "req-1");

        assertEquals(StreamRecoveryPolicy.Action.FALLBACK_TRANSPORT,
                policy.decide(failure, new StreamRecoveryState(), 10L));
    }

    @Test
    @DisplayName("已经回退过传输 → 不再回退，改为普通 RETRY")
    void transportFallbackOnlyOnce() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(
                safeConfig(3, 60_000L, StreamRecoveryConfig.Transport.AUTO));
        StreamRecoveryState state = new StreamRecoveryState();
        state.recordAttempt();
        state.recordTransportFallback();
        StreamFailure failure = StreamFailureClassifier.fromTransport(
                new java.io.IOException("stream was reset: CANCEL"),
                StreamProgressSnapshot.empty(), 2, "req-1");

        assertTrue(state.transportFallbackUsed());
        assertEquals(StreamRecoveryPolicy.Action.RETRY,
                policy.decide(failure, state, 10L));
    }

    @Test
    @DisplayName("transport=http1 时本地 HTTP/2 错误 → RETRY（显式配置不被改写）")
    void explicitHttp1NeverFallsBack() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(
                safeConfig(3, 60_000L, StreamRecoveryConfig.Transport.HTTP1));
        StreamFailure failure = StreamFailureClassifier.fromTransport(
                new java.io.IOException("stream was reset: CANCEL"),
                StreamProgressSnapshot.empty(), 1, "req-1");

        assertEquals(StreamRecoveryPolicy.Action.RETRY,
                policy.decide(failure, new StreamRecoveryState(), 10L));
    }

    @Test
    @DisplayName("Provider 载荷里的 http2 错误 → RETRY 而非 FALLBACK_TRANSPORT（需求 §8.3）")
    void providerPayloadHttp2ErrorDoesNotTriggerFallback() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(
                safeConfig(3, 60_000L, StreamRecoveryConfig.Transport.AUTO));
        // Provider 在 SSE 里报 upstream_http2_stream_error：来源是 provider_payload
        StreamFailure failure = StreamFailureClassifier.fromStreamException(
                new LLMStreamException(LLMStreamException.Kind.UPSTREAM_ERROR, "upstream reset",
                        null, "upstream_http2_stream_error", null,
                        snapshot(0, 0, false, StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD), null),
                1, "req-1");

        assertTrue(failure.retryableCause(), "仍是可重试的瞬态错误");
        assertFalse(failure.localTransportHttp2(), "载荷错误不能断言本地传输有问题");
        assertEquals(StreamRecoveryPolicy.Action.RETRY,
                policy.decide(failure, new StreamRecoveryState(), 10L),
                "不能因为 Provider 提了 http2 就切到 HTTP/1.1");
    }

    @Test
    @DisplayName("本地非 HTTP/2 传输错误（如连接被拒）→ RETRY，不做传输回退")
    void localNonHttp2TransportErrorRetriesWithoutFallback() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(
                safeConfig(3, 60_000L, StreamRecoveryConfig.Transport.AUTO));
        StreamFailure failure = StreamFailureClassifier.fromTransport(
                new java.net.ConnectException("Connection refused"),
                StreamProgressSnapshot.empty(), 1, "req-1");

        assertFalse(failure.localTransportHttp2(), "连接被拒不是 HTTP/2 特有问题");
        assertEquals(StreamRecoveryPolicy.Action.RETRY,
                policy.decide(failure, new StreamRecoveryState(), 10L));
    }

    @Test
    @DisplayName("INCOMPLETE 与 PARSE_ERROR 的决策分叉：前者可重试，后者不可")
    void incompleteRetriesButParseErrorDoesNot() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(StreamRecoveryConfig.defaults());

        StreamFailure incomplete = failure(StreamFailure.Kind.INCOMPLETE, true,
                StreamProgressSnapshot.empty());
        assertEquals(StreamRecoveryPolicy.Action.RETRY,
                policy.decide(incomplete, new StreamRecoveryState(), 10L));

        StreamFailure parseError = failure(StreamFailure.Kind.PARSE_ERROR, false,
                StreamProgressSnapshot.empty());
        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_SAFE,
                policy.decide(parseError, new StreamRecoveryState(), 10L));
    }

    // ==================== 构造与辅助 ====================

    @Test
    @DisplayName("null 配置回落到默认配置（不是 disabled）")
    void nullConfigFallsBackToDefaults() {
        StreamRecoveryPolicy policy = new StreamRecoveryPolicy(null);

        assertEquals(StreamRecoveryConfig.Mode.SAFE, policy.config().mode());
        assertEquals(StreamRecoveryPolicy.Action.RETRY,
                policy.decide(serverError(StreamProgressSnapshot.empty()), new StreamRecoveryState(), 10L));
    }

    @Test
    @DisplayName("isPartialInterruption / isToolAmbiguous 只认对应动作")
    void helperPredicates() {
        assertTrue(StreamRecoveryPolicy.isPartialInterruption(StreamRecoveryPolicy.Action.GIVE_UP_PARTIAL));
        assertFalse(StreamRecoveryPolicy.isPartialInterruption(StreamRecoveryPolicy.Action.RETRY));
        assertTrue(StreamRecoveryPolicy.isToolAmbiguous(StreamRecoveryPolicy.Action.GIVE_UP_TOOL_AMBIGUOUS));
        assertFalse(StreamRecoveryPolicy.isToolAmbiguous(StreamRecoveryPolicy.Action.GIVE_UP_PARTIAL));
    }
}
