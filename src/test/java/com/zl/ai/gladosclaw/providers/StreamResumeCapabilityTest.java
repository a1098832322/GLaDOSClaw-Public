package com.zl.ai.gladosclaw.providers;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Provider 原生续传能力（需求 §14.3）与流式恢复指标（需求 §12.4）。
 */
@DisplayName("原生续传能力与恢复指标")
class StreamResumeCapabilityTest {

    @Test
    @DisplayName("未声明能力的 Provider 一律按不支持处理，绝不猜测")
    void providersWithoutCapabilityReportUnsupported() {
        LLMProvider plain = new LLMProvider() {
            @Override
            public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                    String model, Map<String, Object> options) {
                return new LLMResponse("ok");
            }

            @Override
            public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                          String model, Map<String, Object> options, StreamCallback callback) {
                return new LLMResponse("ok");
            }

            @Override
            public String getDefaultModel() {
                return "m";
            }

            @Override
            public String getName() {
                return "plain";
            }
        };

        StreamResumeCapability capability = StreamResumeCapability.of(plain);
        assertFalse(capability.supportsNativeResume());
        assertTrue(capability.resumeCursor().isEmpty(), "不支持时不得返回游标");
        assertEquals("none", capability.capabilityName());
        assertThrows(UnsupportedOperationException.class,
                () -> capability.resumeStream("cursor", chunk -> { }),
                "不支持时调用续传必须明确失败，而不是静默重发");
    }

    @Test
    @DisplayName("HTTPProvider 如实声明不支持游标续传")
    void httpProviderDeclaresNoNativeResume() {
        try (HTTPProvider provider = new HTTPProvider("k", "https://api.example.com", "p")) {
            assertFalse(provider.supportsNativeResume());
            assertEquals("openai_chat_completions_no_cursor", provider.capabilityName());
            assertSame(provider, StreamResumeCapability.of(provider));
        }
    }

    @Test
    @DisplayName("指标按 Provider 名跨实例累积，快照含计数与平均恢复耗时")
    void metricsAccumulatePerProvider() {
        StreamRecoveryMetrics metrics = StreamRecoveryMetrics.forProvider("metrics-provider");
        assertSame(metrics, StreamRecoveryMetrics.forProvider("metrics-provider"),
                "同名 Provider 必须拿到同一份指标（热重载后仍能累积）");

        metrics.recordRetry("UPSTREAM_TRANSIENT");
        metrics.recordRetry("UPSTREAM_TRANSIENT");
        metrics.recordRetrySuccess(2);
        metrics.recordRetryExhausted("SERVER_ERROR");
        metrics.recordPartialInterrupted();
        metrics.recordToolAmbiguous();
        metrics.recordTransportFallback("http2", "http1");
        metrics.recordTransportOutcome("http1", true);
        metrics.recordTransportOutcome("http2", false);
        metrics.recordRecoveryLatency(1_200L);
        metrics.recordRecoveryLatency(800L);

        Map<String, Object> snapshot = metrics.snapshot();
        assertEquals(2L, snapshot.get("llm_stream_retry_total{reason=UPSTREAM_TRANSIENT}"));
        assertEquals(1L, snapshot.get("llm_stream_retry_success_total{attempt=2}"));
        assertEquals(1L, snapshot.get("llm_stream_retry_exhausted_total{reason=SERVER_ERROR}"));
        assertEquals(1L, snapshot.get("llm_stream_partial_interrupted_total"));
        assertEquals(1L, snapshot.get("llm_stream_tool_ambiguous_total"));
        assertEquals(1L, snapshot.get("llm_stream_transport_fallback_total{from=http2,to=http1}"));
        assertEquals(1L, snapshot.get("llm_stream_transport_success_total{transport=http1}"));
        assertEquals(1L, snapshot.get("llm_stream_transport_failure_total{transport=http2}"));
        assertEquals(1_000L, snapshot.get("llm_stream_recovery_latency_ms_avg"));

        // 通过静态入口读取同一份快照；未知 Provider 返回空
        assertEquals(snapshot, StreamRecoveryMetrics.snapshotFor("metrics-provider"));
        assertTrue(StreamRecoveryMetrics.snapshotFor("never-used-provider").isEmpty());
    }

    @Test
    @DisplayName("指标标签不包含用户内容或凭据（只允许受控枚举值）")
    void metricsLabelsAreControlled() {
        StreamRecoveryMetrics metrics = StreamRecoveryMetrics.forProvider("label-provider");
        metrics.recordRetry(null);
        metrics.recordTransportFallback(null, null);
        Map<String, Object> snapshot = metrics.snapshot();
        assertTrue(snapshot.containsKey("llm_stream_retry_total{reason=unknown}"),
                "空原因归一为 unknown：" + snapshot.keySet());
        assertTrue(snapshot.containsKey("llm_stream_transport_fallback_total{from=unknown,to=unknown}"),
                snapshot.keySet().toString());
    }
}
