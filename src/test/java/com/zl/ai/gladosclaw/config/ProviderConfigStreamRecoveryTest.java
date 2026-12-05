package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.providers.StreamRecoveryConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Provider 级流式恢复配置（需求 §9.2 / §9.4）。
 *
 * <p>缺省即默认策略；数值一律收口到服务端硬上限（配置只能收紧）；
 * 未知枚举值必须显式报错，不允许静默降级成另一种模式。</p>
 */
@DisplayName("Provider 流式恢复配置")
class ProviderConfigStreamRecoveryTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static ProvidersConfig.ProviderConfig config() {
        ProvidersConfig.ProviderConfig config = new ProvidersConfig.ProviderConfig();
        config.setApiKey("k");
        config.setApiBase("http://127.0.0.1:1/v1");
        return config;
    }

    // ==================== 默认值 ====================

    @Test
    @DisplayName("默认配置：safe / 3 次重试 / 500ms 基准 / 10s 上限 / 抖动 / auto / 续写关闭")
    void defaultsAreConservative() {
        StreamRecoveryConfig resolved = config().resolveStreamRecovery();

        assertEquals(StreamRecoveryConfig.Mode.SAFE, resolved.mode());
        assertEquals(5, resolved.maxRetries());
        assertEquals(500L, resolved.baseDelayMs());
        assertEquals(10_000L, resolved.maxDelayMs());
        assertTrue(resolved.jitter());
        assertEquals(60_000L, resolved.maxDurationMs());
        assertEquals(StreamRecoveryConfig.Transport.AUTO, resolved.transport());
        assertEquals(300_000L, resolved.idleTimeoutMs());
        assertFalse(resolved.allowTextContinuation(), "自动续写默认关闭（副作用保守）");
        assertEquals(1, resolved.continuationMaxAttempts());
        assertTrue(resolved.retriesEnabled());
        assertFalse(resolved.textContinuationEnabled(), "非 continuation 模式不得开启续写");
    }

    @Test
    @DisplayName("defaults() 与 ProviderConfig 的缺省值一致（两处默认不能漂移）")
    void defaultsMatchProviderConfigFields() {
        StreamRecoveryConfig defaults = StreamRecoveryConfig.defaults();
        StreamRecoveryConfig resolved = config().resolveStreamRecovery();

        assertEquals(defaults.mode(), resolved.mode());
        assertEquals(defaults.maxRetries(), resolved.maxRetries());
        assertEquals(defaults.baseDelayMs(), resolved.baseDelayMs());
        assertEquals(defaults.maxDelayMs(), resolved.maxDelayMs());
        assertEquals(defaults.jitter(), resolved.jitter());
        assertEquals(defaults.maxDurationMs(), resolved.maxDurationMs());
        assertEquals(defaults.transport(), resolved.transport());
        assertEquals(defaults.idleTimeoutMs(), resolved.idleTimeoutMs());
    }

    // ==================== 钳制 ====================

    @Test
    @DisplayName("越界的重试次数被收口到 [0, 5]")
    void maxRetriesIsClamped() {
        ProvidersConfig.ProviderConfig tooMany = config();
        tooMany.setStreamMaxRetries(99);
        assertEquals(5, tooMany.resolveStreamRecovery().maxRetries());

        ProvidersConfig.ProviderConfig negative = config();
        negative.setStreamMaxRetries(-4);
        assertEquals(0, negative.resolveStreamRecovery().maxRetries());
        assertFalse(negative.resolveStreamRecovery().retriesEnabled(), "0 次重试等于关闭");
    }

    @Test
    @DisplayName("越界的退避与时限被收口到各自区间")
    void delaysAndDurationsAreClamped() {
        ProvidersConfig.ProviderConfig low = config();
        low.setStreamRetryBaseDelayMs(1L);
        low.setStreamRetryMaxDelayMs(1L);
        low.setStreamRecoveryMaxDurationMs(1L);
        low.setStreamIdleTimeoutMs(1L);
        low.setContinuationMaxAttempts(-3);
        StreamRecoveryConfig lowResolved = low.resolveStreamRecovery();
        assertEquals(100L, lowResolved.baseDelayMs());
        assertEquals(500L, lowResolved.maxDelayMs());
        assertEquals(1_000L, lowResolved.maxDurationMs());
        assertEquals(1_000L, lowResolved.idleTimeoutMs());
        assertEquals(0, lowResolved.continuationMaxAttempts());

        ProvidersConfig.ProviderConfig high = config();
        high.setStreamRetryBaseDelayMs(9_999_999L);
        high.setStreamRetryMaxDelayMs(9_999_999L);
        high.setStreamRecoveryMaxDurationMs(9_999_999L);
        high.setStreamIdleTimeoutMs(9_999_999L);
        high.setContinuationMaxAttempts(99);
        StreamRecoveryConfig highResolved = high.resolveStreamRecovery();
        assertEquals(10_000L, highResolved.baseDelayMs());
        assertEquals(30_000L, highResolved.maxDelayMs());
        assertEquals(300_000L, highResolved.maxDurationMs());
        assertEquals(3_600_000L, highResolved.idleTimeoutMs());
        assertEquals(2, highResolved.continuationMaxAttempts());
    }

    @Test
    @DisplayName("null 数值回落到默认值，而不是 0")
    void nullNumbersFallBackToDefaults() {
        ProvidersConfig.ProviderConfig config = config();
        config.setStreamMaxRetries(null);
        config.setStreamRetryBaseDelayMs(null);
        config.setStreamRetryMaxDelayMs(null);
        config.setStreamRetryJitter(null);
        config.setStreamRecoveryMaxDurationMs(null);
        config.setStreamIdleTimeoutMs(null);
        config.setAllowTextContinuation(null);
        config.setContinuationMaxAttempts(null);

        StreamRecoveryConfig resolved = config.resolveStreamRecovery();

        assertEquals(5, resolved.maxRetries());
        assertEquals(500L, resolved.baseDelayMs());
        assertEquals(10_000L, resolved.maxDelayMs());
        assertTrue(resolved.jitter());
        assertEquals(60_000L, resolved.maxDurationMs());
        assertEquals(300_000L, resolved.idleTimeoutMs());
        assertFalse(resolved.allowTextContinuation());
        assertEquals(1, resolved.continuationMaxAttempts());
    }

    // ==================== 模式与传输解析 ====================

    @Test
    @DisplayName("mode=disabled 解析为禁用；continuation + 开关才开启续写")
    void modeAndContinuationSwitch() {
        ProvidersConfig.ProviderConfig disabled = config();
        disabled.setStreamRecoveryMode("disabled");
        assertFalse(disabled.resolveStreamRecovery().retriesEnabled());

        ProvidersConfig.ProviderConfig continuation = config();
        continuation.setStreamRecoveryMode("continuation");
        continuation.setAllowTextContinuation(true);
        continuation.setContinuationMaxAttempts(2);
        StreamRecoveryConfig resolved = continuation.resolveStreamRecovery();
        assertEquals(StreamRecoveryConfig.Mode.CONTINUATION, resolved.mode());
        assertTrue(resolved.textContinuationEnabled());

        continuation.setAllowTextContinuation(false);
        assertFalse(continuation.resolveStreamRecovery().textContinuationEnabled(),
                "开关关闭时续写不得生效");
    }

    @Test
    @DisplayName("传输偏好解析：auto / http1 / http2，大小写与空白容忍")
    void transportParsing() {
        ProvidersConfig.ProviderConfig config = config();

        config.setStreamTransport("http1");
        assertEquals(StreamRecoveryConfig.Transport.HTTP1, config.resolveStreamRecovery().transport());

        config.setStreamTransport("HTTP2");
        assertEquals(StreamRecoveryConfig.Transport.HTTP2, config.resolveStreamRecovery().transport());

        config.setStreamTransport(" auto ");
        assertEquals(StreamRecoveryConfig.Transport.AUTO, config.resolveStreamRecovery().transport());

        config.setStreamTransport(null);
        assertEquals(StreamRecoveryConfig.Transport.AUTO, config.resolveStreamRecovery().transport());
    }

    // ==================== 校验错误（中文可展示） ====================

    @Test
    @DisplayName("未知 mode → 中文错误，且不静默降级")
    void unknownModeIsRejected() {
        ProvidersConfig.ProviderConfig config = config();
        config.setStreamRecoveryMode("sometimes");

        String violation = config.streamRecoveryViolation().orElseThrow();

        assertTrue(violation.contains("streamRecoveryMode"), violation);
        assertTrue(violation.contains("sometimes"), violation);
        assertTrue(violation.contains("disabled") && violation.contains("continuation"),
                "错误信息要列出合法取值：" + violation);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                config::resolveStreamRecovery, "resolve 也必须拒绝，不能静默降级");
    }

    @Test
    @DisplayName("未知 transport → 中文错误，且不静默降级")
    void unknownTransportIsRejected() {
        ProvidersConfig.ProviderConfig config = config();
        config.setStreamTransport("quic");

        String violation = config.streamRecoveryViolation().orElseThrow();

        assertTrue(violation.contains("streamTransport"), violation);
        assertTrue(violation.contains("quic"), violation);
        assertTrue(violation.contains("auto") && violation.contains("http1")
                && violation.contains("http2"), "错误信息要列出合法取值：" + violation);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                config::resolveStreamRecovery);
    }

    @Test
    @DisplayName("越界数值 → 中文错误指出字段名、区间与当前值")
    void outOfRangeNumbersAreRejected() {
        ProvidersConfig.ProviderConfig config = config();
        config.setStreamMaxRetries(9);

        String violation = config.streamRecoveryViolation().orElseThrow();

        assertTrue(violation.contains("streamMaxRetries"), violation);
        assertTrue(violation.contains("0~5"), violation);
        assertTrue(violation.contains("9"), violation);
    }

    @Test
    @DisplayName("数值区间逐项校验：基准/上限/总时限/空闲时间/续写次数")
    void eachRangeIsValidated() {
        ProvidersConfig.ProviderConfig base = config();
        base.setStreamRetryBaseDelayMs(99L);
        assertTrue(base.streamRecoveryViolation().orElseThrow().contains("streamRetryBaseDelayMs"));

        ProvidersConfig.ProviderConfig max = config();
        max.setStreamRetryMaxDelayMs(499L);
        assertTrue(max.streamRecoveryViolation().orElseThrow().contains("streamRetryMaxDelayMs"));

        ProvidersConfig.ProviderConfig duration = config();
        duration.setStreamRecoveryMaxDurationMs(999L);
        assertTrue(duration.streamRecoveryViolation().orElseThrow()
                .contains("streamRecoveryMaxDurationMs"));

        ProvidersConfig.ProviderConfig idle = config();
        idle.setStreamIdleTimeoutMs(999L);
        assertTrue(idle.streamRecoveryViolation().orElseThrow().contains("streamIdleTimeoutMs"));

        ProvidersConfig.ProviderConfig continuation = config();
        continuation.setContinuationMaxAttempts(3);
        assertTrue(continuation.streamRecoveryViolation().orElseThrow()
                .contains("continuationMaxAttempts"));
    }

    @Test
    @DisplayName("合法配置无校验错误；null 数值不视为越界")
    void validConfigHasNoViolation() {
        ProvidersConfig.ProviderConfig config = config();
        assertTrue(config.streamRecoveryViolation().isEmpty(), "缺省值必须零校验错误");

        config.setStreamMaxRetries(null);
        config.setStreamRetryBaseDelayMs(null);
        config.setContinuationMaxAttempts(null);
        assertTrue(config.streamRecoveryViolation().isEmpty(), "null 表示未配置，不算越界");
    }

    @Test
    @DisplayName("模式错误优先于数值错误（先报更根本的问题）")
    void modeViolationComesFirst() {
        ProvidersConfig.ProviderConfig config = config();
        config.setStreamRecoveryMode("bogus");
        config.setStreamMaxRetries(99);

        String violation = config.streamRecoveryViolation().orElseThrow();

        assertTrue(violation.contains("streamRecoveryMode"), violation);
    }

    // ==================== copy / equals / hashCode ====================

    @Test
    @DisplayName("copy() 保留全部流式恢复字段（深拷贝，互不影响）")
    void copyPreservesNewFields() {
        ProvidersConfig.ProviderConfig source = config();
        source.setStreamRecoveryMode("continuation");
        source.setStreamMaxRetries(4);
        source.setStreamRetryBaseDelayMs(250L);
        source.setStreamRetryMaxDelayMs(5_000L);
        source.setStreamRetryJitter(false);
        source.setStreamRecoveryMaxDurationMs(30_000L);
        source.setStreamTransport("http1");
        source.setStreamIdleTimeoutMs(120_000L);
        source.setAllowTextContinuation(true);
        source.setContinuationMaxAttempts(2);

        ProvidersConfig.ProviderConfig copy = source.copy();

        assertEquals(source, copy);
        assertEquals(source.hashCode(), copy.hashCode());
        assertEquals(StreamRecoveryConfig.Mode.CONTINUATION, copy.resolveStreamRecovery().mode());
        assertEquals(4, copy.resolveStreamRecovery().maxRetries());
        assertEquals(StreamRecoveryConfig.Transport.HTTP1, copy.resolveStreamRecovery().transport());
        assertTrue(copy.resolveStreamRecovery().allowTextContinuation());

        copy.setStreamMaxRetries(1);
        assertEquals(4, source.getStreamMaxRetries(), "拷贝后修改不得回写源对象");
    }

    @Test
    @DisplayName("equals/hashCode 覆盖每个新字段（改任一项都不相等）")
    void equalsAndHashCodeCoverNewFields() {
        ProvidersConfig.ProviderConfig base = config();
        assertEquals(base, config());
        assertEquals(base.hashCode(), config().hashCode());

        assertNotEquals(base, withMode());
        assertNotEquals(base, withMaxRetries());
        assertNotEquals(base, withBaseDelay());
        assertNotEquals(base, withMaxDelay());
        assertNotEquals(base, withJitter());
        assertNotEquals(base, withMaxDuration());
        assertNotEquals(base, withTransport());
        assertNotEquals(base, withIdleTimeout());
        assertNotEquals(base, withAllowContinuation());
        assertNotEquals(base, withContinuationAttempts());
    }

    private static ProvidersConfig.ProviderConfig withMode() {
        ProvidersConfig.ProviderConfig c = config();
        c.setStreamRecoveryMode("continuation");
        return c;
    }

    private static ProvidersConfig.ProviderConfig withMaxRetries() {
        ProvidersConfig.ProviderConfig c = config();
        c.setStreamMaxRetries(1);
        return c;
    }

    private static ProvidersConfig.ProviderConfig withBaseDelay() {
        ProvidersConfig.ProviderConfig c = config();
        c.setStreamRetryBaseDelayMs(1_000L);
        return c;
    }

    private static ProvidersConfig.ProviderConfig withMaxDelay() {
        ProvidersConfig.ProviderConfig c = config();
        c.setStreamRetryMaxDelayMs(20_000L);
        return c;
    }

    private static ProvidersConfig.ProviderConfig withJitter() {
        ProvidersConfig.ProviderConfig c = config();
        c.setStreamRetryJitter(false);
        return c;
    }

    private static ProvidersConfig.ProviderConfig withMaxDuration() {
        ProvidersConfig.ProviderConfig c = config();
        c.setStreamRecoveryMaxDurationMs(90_000L);
        return c;
    }

    private static ProvidersConfig.ProviderConfig withTransport() {
        ProvidersConfig.ProviderConfig c = config();
        c.setStreamTransport("http2");
        return c;
    }

    private static ProvidersConfig.ProviderConfig withIdleTimeout() {
        ProvidersConfig.ProviderConfig c = config();
        c.setStreamIdleTimeoutMs(60_000L);
        return c;
    }

    private static ProvidersConfig.ProviderConfig withAllowContinuation() {
        ProvidersConfig.ProviderConfig c = config();
        c.setAllowTextContinuation(true);
        return c;
    }

    private static ProvidersConfig.ProviderConfig withContinuationAttempts() {
        ProvidersConfig.ProviderConfig c = config();
        c.setContinuationMaxAttempts(2);
        return c;
    }

    // ==================== JSON 兼容 ====================

    @Test
    @DisplayName("旧 JSON（无新字段）反序列化后仍是默认值")
    void legacyJsonKeepsDefaults() throws Exception {
        ProvidersConfig.ProviderConfig parsed = mapper.readValue("""
                {"apiKey":"legacy-key","apiBase":"http://127.0.0.1:1/v1"}""",
                ProvidersConfig.ProviderConfig.class);

        assertEquals("legacy-key", parsed.getApiKey());
        StreamRecoveryConfig resolved = parsed.resolveStreamRecovery();
        assertEquals(StreamRecoveryConfig.defaults().mode(), resolved.mode());
        assertEquals(StreamRecoveryConfig.defaults().maxRetries(), resolved.maxRetries());
        assertEquals(StreamRecoveryConfig.defaults().baseDelayMs(), resolved.baseDelayMs());
        assertEquals(StreamRecoveryConfig.defaults().transport(), resolved.transport());
        assertTrue(parsed.streamRecoveryViolation().isEmpty(), "旧配置零校验错误");
    }

    @Test
    @DisplayName("新字段可经 JSON 往返（camelCase）并生效")
    void newFieldsRoundTripThroughJson() throws Exception {
        ProvidersConfig.ProviderConfig source = config();
        source.setStreamRecoveryMode("continuation");
        source.setStreamMaxRetries(5);
        source.setStreamRetryBaseDelayMs(150L);
        source.setStreamRetryMaxDelayMs(1_500L);
        source.setStreamRetryJitter(false);
        source.setStreamRecoveryMaxDurationMs(45_000L);
        source.setStreamTransport("http1");
        source.setStreamIdleTimeoutMs(90_000L);
        source.setAllowTextContinuation(true);
        source.setContinuationMaxAttempts(2);

        String json = mapper.writeValueAsString(source);
        ProvidersConfig.ProviderConfig parsed = mapper.readValue(json,
                ProvidersConfig.ProviderConfig.class);

        assertEquals(source, parsed);
        StreamRecoveryConfig resolved = parsed.resolveStreamRecovery();
        assertEquals(StreamRecoveryConfig.Mode.CONTINUATION, resolved.mode());
        assertEquals(5, resolved.maxRetries());
        assertEquals(150L, resolved.baseDelayMs());
        assertEquals(1_500L, resolved.maxDelayMs());
        assertFalse(resolved.jitter());
        assertEquals(45_000L, resolved.maxDurationMs());
        assertEquals(StreamRecoveryConfig.Transport.HTTP1, resolved.transport());
        assertEquals(90_000L, resolved.idleTimeoutMs());
        assertTrue(resolved.textContinuationEnabled());
    }

    @Test
    @DisplayName("resolveStreamRecovery / streamRecoveryViolation 不参与 JSON（@JsonIgnore）")
    void computedAccessorsAreNotSerialized() throws Exception {
        String json = mapper.writeValueAsString(config());

        assertFalse(json.contains("resolveStreamRecovery"), "计算属性不该落盘：" + json);
        assertFalse(json.contains("streamRecoveryViolation"), "校验方法不该落盘：" + json);
        assertTrue(json.contains("streamRecoveryMode"), "普通配置字段照常落盘：" + json);
        assertTrue(json.contains("apiKey"));
    }
}
