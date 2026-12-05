package com.zl.ai.gladosclaw.providers;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.testsupport.LogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流式断连重连与恢复的端到端矩阵（需求 §13.3）。
 *
 * <p>用本地 {@link HttpServer} 模拟上游：首输出前的失败必须自动恢复，
 * 已产生输出或工具调用后的失败必须停止重放，退避等待必须可取消。
 * 所有用例都把退避延迟压到 10–20ms，避免测试被退避拖慢。</p>
 *
 * <p>「没有重复回调」是每个恢复用例的硬断言：恢复最危险的后果就是用户看到两遍同一段回答。</p>
 */
@DisplayName("流式断连重连与恢复（集成）")
class HTTPProviderStreamRetryTest {

    private static final String SSE_HELLO =
            "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\n";
    private static final String SSE_DONE = "data: [DONE]\n\n";
    private static final String SSE_PARTIAL =
            "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n";
    private static final String SSE_THINKING =
            "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"pondering\"}}]}\n\n";
    private static final String SSE_TOOL_CALL =
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
                    + "\"type\":\"function\",\"function\":{\"name\":\"get_weather\","
                    + "\"arguments\":\"{}\"}}]}}]}\n\n";
    /** Provider 在 SSE 载荷里报 HTTP/2 传输错误（来源是 provider_payload，不是本地传输）。 */
    private static final String SSE_HTTP2_ERROR =
            "data: {\"error\":{\"code\":\"upstream_http2_stream_error\","
                    + "\"type\":\"upstream_error\",\"message\":\"stream was reset\"}}\n\n";

    private HttpServer server;
    private AtomicInteger requests;
    private CountDownLatch firstRequestServed;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    // ==================== 夹具 ====================

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange exchange, int attempt) throws IOException;
    }

    private String startServer(Handler handler) throws IOException {
        requests = new AtomicInteger();
        firstRequestServed = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            int attempt = requests.incrementAndGet();
            try {
                exchange.getRequestBody().readAllBytes();
                handler.handle(exchange, attempt);
            } catch (IOException ignored) {
                // 客户端提前断开属预期
            } finally {
                firstRequestServed.countDown();
                exchange.close();
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 写一段 chunked SSE（写完即结束响应体，不自动补 [DONE]）。 */
    private static void sse(HttpExchange exchange, String... payloads) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            for (String payload : payloads) {
                out.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            out.flush();
        }
    }

    /** 非 2xx 响应。 */
    private static void httpStatus(HttpExchange exchange, int status, String body,
                                   Map<String, String> headers) throws IOException {
        headers.forEach((key, value) -> exchange.getResponseHeaders().set(key, value));
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
            out.flush();
        }
    }

    private static void httpStatus(HttpExchange exchange, int status, String body) throws IOException {
        httpStatus(exchange, status, body, Map.of());
    }

    private static StreamRecoveryConfig fastConfig(int maxRetries) {
        return new StreamRecoveryConfig(StreamRecoveryConfig.Mode.SAFE, maxRetries, 10L, 20L,
                false, 60_000L, StreamRecoveryConfig.Transport.AUTO, 300_000L, false, 1);
    }

    private static HTTPProvider provider(String base, StreamRecoveryConfig config) {
        return new HTTPProvider("test-key", base, "test", 5, 5, config.maxRetries(), config);
    }

    private static List<Message> messages() {
        return List.of(new Message("user", "hi"));
    }

    /** 记录回调与事件，用于断言"没有重复回调"。 */
    private static final class Recorder implements LLMProvider.EnhancedStreamCallback {
        final List<String> chunks = new CopyOnWriteArrayList<>();
        final List<String> thinking = new CopyOnWriteArrayList<>();
        final List<StreamEvent> events = new CopyOnWriteArrayList<>();

        @Override
        public void onChunk(String content) {
            chunks.add(content);
        }

        @Override
        public void onThinking(String thinkingChunk) {
            thinking.add(thinkingChunk);
        }

        @Override
        public void onEvent(StreamEvent event) {
            events.add(event);
        }

        List<StreamEvent> retryEvents() {
            return events.stream()
                    .filter(event -> event.getType() == StreamEvent.EventType.STREAM_RETRY)
                    .toList();
        }

        String retryReason() {
            List<StreamEvent> retries = retryEvents();
            return retries.isEmpty() ? null : retries.get(0).getMeta("reason");
        }
    }

    private static LLMException streamError(HTTPProvider provider, Map<String, Object> options,
                                            LLMProvider.StreamCallback callback) {
        return assertThrows(LLMException.class,
                () -> provider.chatStream(messages(), null, "model", options, callback));
    }

    // ==================== 首输出前：自动恢复 ====================

    @Test
    void malformedToolCallsFailExplicitlyWithoutReplayEvenAfterDone() throws Exception {
        String missingName = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_bad\","
                + "\"function\":{\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n";
        String base = startServer((exchange, attempt) -> sse(exchange, SSE_PARTIAL, missingName, SSE_DONE));
        Recorder recorder = new Recorder();
        try (HTTPProvider provider = provider(base, fastConfig(2))) {
            LLMException error = streamError(provider, Map.of(), recorder);
            assertEquals("LLM_INVALID_TOOL_CALLS", error.getErrorCode());
            assertEquals("模型返回的工具调用不完整，本轮未执行这批工具，请重试或切换模型",
                    LLMFailureMessages.friendlyMessage(error));
            assertEquals(1, requests.get());
            assertTrue(recorder.retryEvents().isEmpty());
            assertEquals(List.of("partial"), recorder.chunks);
            assertTrue(((LLMStreamException) error.getCause()).progress().doneReceived());
        }
    }

    @Test
    void nonStreamingMalformedToolCallsExposeTheSameFailure() throws Exception {
        String base = startServer((exchange, attempt) -> httpStatus(exchange, 200, """
                {"choices":[{"finish_reason":"tool_calls","message":{"content":"Working.",
                "tool_calls":[{"id":"bad","function":{"arguments":"{}"}}]}}]}
                """));
        try (HTTPProvider provider = provider(base, fastConfig(2))) {
            LLMException error = assertThrows(LLMException.class,
                    () -> provider.chat(messages(), null, "model", Map.of()));
            assertEquals("LLM_INVALID_TOOL_CALLS", error.getErrorCode());
            assertEquals(1, requests.get());
        }
    }

    @Test
    @DisplayName("首次连接被上游直接关闭（无响应字节）→ 自动恢复，回调不重复")
    void recoversAfterConnectionDroppedBeforeFirstOutput() throws Exception {
        String base = startServer((exchange, attempt) -> {
            if (attempt == 1) {
                // 不发送任何响应字节，直接关闭连接
                return;
            }
            sse(exchange, SSE_HELLO, SSE_DONE);
        });
        Recorder recorder = new Recorder();

        LLMResponse response = provider(base, fastConfig(2))
                .chatStream(messages(), null, "model", Map.of(), recorder);

        assertEquals("hello", response.getContent());
        assertEquals(List.of("hello"), recorder.chunks, "恢复后不得重复回调已发送内容");
        assertEquals(2, requests.get(), "首次失败 + 一次恢复");
        // 连接在响应头之前就被关闭：必须由本地传输层分类并重试，而不是靠 okhttp 的内部重试
        assertEquals("transport", recorder.retryReason(),
                "应记录一次本地传输层失败后的自动重试");
    }

    @Test
    @DisplayName("首输出前 SSE 直接收尾（无 [DONE]、无内容）→ 按退避重试，第二次补 [DONE] 后成功")
    void retriesWhenStreamEndsWithoutDoneAndNoOutput() throws Exception {
        String base = startServer((exchange, attempt) -> {
            if (attempt == 1) {
                sse(exchange);          // 200 + 立即结束，一个字都没输出
            } else {
                sse(exchange, SSE_HELLO, SSE_DONE);
            }
        });
        Recorder recorder = new Recorder();

        LLMResponse response = provider(base, fastConfig(2))
                .chatStream(messages(), null, "model", Map.of(), recorder);

        assertEquals("hello", response.getContent());
        assertEquals(List.of("hello"), recorder.chunks);
        assertEquals(2, requests.get(), "无输出才允许重试");
        assertEquals("incomplete", recorder.retryReason(), "重试原因应是流提前结束");
        assertNotNull(recorder.retryEvents().get(0).getMeta("delayMs"));
    }

    @Test
    @DisplayName("首输出前 Provider 报 upstream_http2_stream_error → 自动恢复，且不做传输回退")
    void recoversFromProviderHttp2StreamErrorPayload() throws Exception {
        String base = startServer((exchange, attempt) -> {
            if (attempt == 1) {
                sse(exchange, SSE_HTTP2_ERROR);
            } else {
                sse(exchange, SSE_HELLO, SSE_DONE);
            }
        });
        Recorder recorder = new Recorder();
        HTTPProvider provider = provider(base, fastConfig(2));

        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            LLMResponse response = provider.chatStream(messages(), null, "model", Map.of(), recorder);

            assertEquals("hello", response.getContent());
            assertEquals(List.of("hello"), recorder.chunks, "不得重复回调");
            assertEquals(2, requests.get());
            assertEquals("upstream_transient", recorder.retryReason());
            assertFalse(capture.text().contains("LLM stream transport fallback"),
                    "Provider 载荷错误不得触发 HTTP/1.1 回退（需求 §8.3）：\n" + capture.text());
        }
    }

    @Test
    @DisplayName("首输出前 503 → 按退避重试一次（请求计数=2）并成功")
    void retriesAfter503AndSucceeds() throws Exception {
        String base = startServer((exchange, attempt) -> {
            if (attempt == 1) {
                httpStatus(exchange, 503, "{\"error\":\"unavailable\"}");
            } else {
                sse(exchange, SSE_HELLO, SSE_DONE);
            }
        });
        Recorder recorder = new Recorder();
        HTTPProvider provider = provider(base, fastConfig(2));

        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            LLMResponse response = provider.chatStream(messages(), null, "model", Map.of(), recorder);

            assertEquals("hello", response.getContent());
            assertEquals(2, requests.get(), "503 属服务端瞬时状态，应重试一次");
            assertEquals(List.of("hello"), recorder.chunks);
            assertEquals("server_error", recorder.retryReason());
            assertTrue(capture.text().contains("LLM stream retry scheduled"),
                    "应记录重试调度日志：\n" + capture.text());
            assertTrue(capture.text().contains("failure_kind=\"SERVER_ERROR\""),
                    "日志必须带结构化失败类别：\n" + capture.text());
        }
    }

    @Test
    @DisplayName("429 + Retry-After: 0 → 遵循服务端建议立即重试并成功")
    void honorsRetryAfterZeroOn429() throws Exception {
        String base = startServer((exchange, attempt) -> {
            if (attempt == 1) {
                httpStatus(exchange, 429, "{\"error\":\"slow down\"}", Map.of("Retry-After", "0"));
            } else {
                sse(exchange, SSE_HELLO, SSE_DONE);
            }
        });
        Recorder recorder = new Recorder();

        LLMResponse response = provider(base, fastConfig(2))
                .chatStream(messages(), null, "model", Map.of(), recorder);

        assertEquals("hello", response.getContent());
        assertEquals(2, requests.get());
        assertEquals(0L, (long) recorder.retryEvents().get(0).getMeta("delayMs"),
                "Retry-After: 0 必须被遵循（不再叠加本地退避）");
    }

    @Test
    void retryAfterExhaustingBudgetReturns429WithoutAnotherRequest() throws Exception {
        String base = startServer((exchange, attempt) ->
                httpStatus(exchange, 429, "slow down", Map.of("Retry-After", "60")));
        StreamRecoveryConfig config = new StreamRecoveryConfig(StreamRecoveryConfig.Mode.SAFE, 3,
                10L, 60_000L, false, 60_000L, StreamRecoveryConfig.Transport.AUTO, 300_000L, false, 1);
        try (HTTPProvider provider = provider(base, config)) {
            LLMException error = streamError(provider, Map.of(), new Recorder());
            assertEquals("LLM_HTTP_429", error.getErrorCode());
            assertEquals(1, requests.get());
        }
    }

    @Test
    void retryCallTimeoutIsNotReportedAsUserCancellation() throws Exception {
        String base = startServer((exchange, attempt) -> {
            if (attempt == 1) {
                httpStatus(exchange, 503, "unavailable");
            } else {
                try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                sse(exchange, SSE_HELLO, SSE_DONE);
            }
        });
        StreamRecoveryConfig config = new StreamRecoveryConfig(StreamRecoveryConfig.Mode.SAFE, 1,
                10L, 10L, false, 100L, StreamRecoveryConfig.Transport.AUTO, 300_000L, false, 1);
        try (HTTPProvider provider = provider(base, config)) {
            LLMException error = streamError(provider, Map.of(), new Recorder());
            assertFalse("LLM_CANCELLED".equals(error.getErrorCode()));
            assertEquals(2, requests.get());
        }
    }

    @Test
    @DisplayName("连续失败达到重试上限 → 抛出最终错误，请求次数 = 1 + maxRetries")
    void givesUpAfterMaxRetriesAndStopsRequesting() throws Exception {
        String base = startServer((exchange, attempt) ->
                httpStatus(exchange, 503, "{\"error\":\"still broken\"}"));
        HTTPProvider provider = provider(base, fastConfig(2));

        LLMException error = streamError(provider, Map.of(), chunk -> { });

        assertEquals("LLM_HTTP_503", error.getErrorCode());
        assertEquals(3, requests.get(), "首次 + 2 次重试 = 3 次请求（maxRetries=2）");
    }

    @Test
    @DisplayName("重试次数上限为 0 时不重试（配置 disabled 等价语义）")
    void zeroRetriesMeansSingleRequest() throws Exception {
        String base = startServer((exchange, attempt) ->
                httpStatus(exchange, 503, "{\"error\":\"broken\"}"));
        HTTPProvider provider = provider(base, fastConfig(0));

        LLMException error = streamError(provider, Map.of(), chunk -> { });

        assertEquals("LLM_HTTP_503", error.getErrorCode());
        assertEquals(1, requests.get(), "maxRetries=0 只允许一次上游请求");
    }

    /** 用同步观察点验证发布顺序，不依赖线程调度或 sleep 碰运气。 */
    @org.junit.jupiter.api.RepeatedTest(20)
    void cancellationIsVisibleBeforeWaiterIsReleased() throws Exception {
        try (HTTPProvider provider = provider("http://127.0.0.1:1", fastConfig(1))) {
            okhttp3.Call call = org.mockito.Mockito.mock(okhttp3.Call.class);
            java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
            org.mockito.Mockito.doAnswer(invocation -> {
                cancelled.set(true);
                return null;
            }).when(call).cancel();
            CountDownLatch waiter = new CountDownLatch(1) {
                @Override public void countDown() {
                    assertTrue(cancelled.get(), "唤醒退避线程前必须发布 Call 取消状态");
                    super.countDown();
                }
            };
            java.lang.reflect.Field callsField = HTTPProvider.class.getDeclaredField("activeCalls");
            callsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, okhttp3.Call> calls = (Map<String, okhttp3.Call>) callsField.get(provider);
            java.lang.reflect.Field waitsField = HTTPProvider.class.getDeclaredField("pendingWaits");
            waitsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, CountDownLatch> waits = (Map<String, CountDownLatch>) waitsField.get(provider);
            calls.put("ordered-cancel", call);
            waits.put("ordered-cancel", waiter);
            assertTrue(provider.cancel("ordered-cancel"));
            assertEquals(0, waiter.getCount());
        }
    }

    /** STREAM_RETRY 回调发生在闩锁登记前，此时取消也必须立即停止。 */
    @org.junit.jupiter.api.RepeatedTest(10)
    void cancellationBeforeWaitRegistrationDoesNotWaitOrReplay() throws Exception {
        String base = startServer((exchange, attempt) -> httpStatus(exchange, 503, "busy"));
        StreamRecoveryConfig config = new StreamRecoveryConfig(StreamRecoveryConfig.Mode.SAFE, 3,
                5000, 5000, false, 60000, StreamRecoveryConfig.Transport.AUTO, 300000, false, 1);
        try (HTTPProvider provider = provider(base, config)) {
            LLMProvider.EnhancedStreamCallback callback = event -> {
                if (event.getType() == StreamEvent.EventType.STREAM_RETRY) {
                    assertTrue(provider.cancel("before-wait"));
                }
            };
            LLMException error = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                    java.time.Duration.ofSeconds(3), () -> streamError(provider,
                            Map.of("execution_run_id", "before-wait"), callback));
            assertEquals("LLM_CANCELLED", error.getErrorCode());
            assertEquals(1, requests.get());
        }
    }

    // ==================== 退避中取消 ====================

    @Test
    @DisplayName("退避等待中取消 → 立即结束、错误码 LLM_CANCELLED、不再发起第二次请求")
    void cancelDuringBackoffStopsImmediately() throws Exception {
        String base = startServer((exchange, attempt) ->
                httpStatus(exchange, 503, "{\"error\":\"busy\"}"));
        // 退避 5 秒：正常跑完会明显拖慢测试，也留出取消窗口
        StreamRecoveryConfig config = new StreamRecoveryConfig(StreamRecoveryConfig.Mode.SAFE, 3,
                5_000L, 5_000L, false, 60_000L, StreamRecoveryConfig.Transport.AUTO,
                300_000L, false, 1);
        HTTPProvider provider = provider(base, config);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<LLMException> future = executor.submit(() -> streamError(provider,
                    Map.of("execution_run_id", "run-cancel"), chunk -> { }));

            assertTrue(firstRequestServed.await(5, TimeUnit.SECONDS), "首次请求必须已被处理");
            Thread.sleep(200);   // 确认已进入退避等待
            long cancelledAt = System.currentTimeMillis();
            assertTrue(provider.cancel("run-cancel"), "cancel 必须命中正在等待的退避");

            LLMException error = future.get(3, TimeUnit.SECONDS);

            assertEquals("LLM_CANCELLED", error.getErrorCode(),
                    "用户停止后应报取消，而不是一个无关的上游状态码");
            assertTrue(System.currentTimeMillis() - cancelledAt < 3_000L,
                    "取消必须立即结束退避等待，而不是等满 5 秒");
            assertEquals(1, requests.get(), "取消后不得再发起第二次请求");
        } finally {
            executor.shutdownNow();
            provider.close();
        }
    }

    // ==================== 已输出后禁止重放 ====================

    @Test
    @DisplayName("已输出文本后断流 → 不自动重放：请求计数=1，错误仍为 LLM_STREAM_INCOMPLETE")
    void doesNotReplayAfterTextOutput() throws Exception {
        String base = startServer((exchange, attempt) -> sse(exchange, SSE_PARTIAL));
        Recorder recorder = new Recorder();
        HTTPProvider provider = provider(base, fastConfig(2));

        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            LLMException error = streamError(provider, Map.of(), recorder);

            assertEquals("LLM_STREAM_INCOMPLETE", error.getErrorCode());
            assertEquals(1, requests.get(), "已经输出过文本，绝不自动重放");
            assertEquals(List.of("partial"), recorder.chunks, "不得重复回调");
            assertTrue(recorder.retryEvents().isEmpty(), "不应发出重试事件");
            assertTrue(capture.text().contains("LLM stream recovery blocked after output"),
                    "应记录「已输出后不再重放」：\n" + capture.text());
        }
    }

    @Test
    @DisplayName("仅 thinking 后断流允许重试，并通知前端清空旧思考")
    void retriesAfterThinkingOnly() throws Exception {
        String base = startServer((exchange, attempt) -> {
            if (attempt == 1) sse(exchange, SSE_THINKING);
            else sse(exchange, SSE_HELLO, SSE_DONE);
        });
        Recorder recorder = new Recorder();
        HTTPProvider provider = provider(base, fastConfig(2));
        provider.chatStream(List.of(Message.user("hello")), List.of(), "test-model", Map.of(), recorder);
        assertEquals(2, requests.get());
        assertEquals(List.of("hello"), recorder.chunks);
        assertEquals(1, recorder.retryEvents().size());
        assertEquals(Boolean.TRUE, recorder.retryEvents().get(0).getMeta("resetThinking"));
    }

    @Test
    @DisplayName("已收到 tool_calls delta 后断流 → 工具状态不确定，不自动重放（请求计数=1）")
    void doesNotReplayAfterToolCallStarted() throws Exception {
        String base = startServer((exchange, attempt) -> sse(exchange, SSE_TOOL_CALL));
        Recorder recorder = new Recorder();
        HTTPProvider provider = provider(base, fastConfig(2));

        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            LLMException error = streamError(provider, Map.of(), recorder);

            assertEquals("LLM_STREAM_INCOMPLETE", error.getErrorCode());
            assertEquals(1, requests.get(), "工具调用可能已产生副作用，禁止自动重放");
            assertTrue(recorder.retryEvents().isEmpty());
            assertTrue(capture.text().contains("LLM stream recovery blocked by tool call"),
                    "应记录「工具调用阻断重放」：\n" + capture.text());
        }
    }

    // ==================== Provider 载荷的 http2 错误不得触发传输回退 ====================

    @Test
    @DisplayName("auto 模式下 Provider 载荷的 http2 错误：请求仍打到同一端点，无回退证据")
    void providerPayloadHttp2ErrorKeepsSameTransport() throws Exception {
        String base = startServer((exchange, attempt) -> {
            if (attempt == 1) {
                sse(exchange, SSE_HTTP2_ERROR);
            } else {
                sse(exchange, SSE_HELLO, SSE_DONE);
            }
        });
        Recorder recorder = new Recorder();
        HTTPProvider provider = provider(base, fastConfig(2));

        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            LLMResponse response = provider.chatStream(messages(), null, "model", Map.of(), recorder);

            assertEquals("hello", response.getContent());
            assertEquals(2, requests.get(), "两次请求都打在同一端点上");
            assertEquals(1, recorder.retryEvents().size());
            assertEquals("upstream_transient", recorder.retryEvents().get(0).getMeta("reason"),
                    "回退路径的 reason 是 transport_fallback，这里必须是普通瞬态重试");
            assertFalse(capture.text().contains("LLM stream transport fallback"),
                    "不得出现回退日志：\n" + capture.text());
        }
    }

    // ==================== 取消语义不倒退 ====================

    @Test
    @DisplayName("成功路径不产生重试事件，且 close() 后拒绝新请求")
    void successDoesNotEmitRetryEvents() throws Exception {
        String base = startServer((exchange, attempt) -> sse(exchange, SSE_HELLO, SSE_DONE));
        Recorder recorder = new Recorder();
        HTTPProvider provider = provider(base, fastConfig(2));

        LLMResponse response = provider.chatStream(messages(), null, "model", Map.of(), recorder);

        assertEquals("hello", response.getContent());
        assertEquals(1, requests.get());
        assertTrue(recorder.retryEvents().isEmpty(), "一次成功不该产生重试事件");

        provider.close();
        LLMException error = streamError(provider, Map.of(), chunk -> { });
        assertEquals("LLM_PROVIDER_CLOSED", error.getErrorCode());
    }

    @Test
    @DisplayName("退避等待中 close() 也会立即结束等待，不再重试")
    void closeDuringBackoffStopsRetrying() throws Exception {
        String base = startServer((exchange, attempt) ->
                httpStatus(exchange, 503, "{\"error\":\"busy\"}"));
        StreamRecoveryConfig config = new StreamRecoveryConfig(StreamRecoveryConfig.Mode.SAFE, 3,
                5_000L, 5_000L, false, 60_000L, StreamRecoveryConfig.Transport.AUTO,
                300_000L, false, 1);
        HTTPProvider provider = provider(base, config);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<LLMException> future = executor.submit(() -> streamError(provider,
                    Map.of("execution_run_id", "run-close"), chunk -> { }));

            assertTrue(firstRequestServed.await(5, TimeUnit.SECONDS));
            Thread.sleep(200);   // 确认已进入退避等待
            long closedAt = System.currentTimeMillis();
            provider.close();

            LLMException error = future.get(3, TimeUnit.SECONDS);

            assertNotNull(error.getErrorCode());
            assertTrue(System.currentTimeMillis() - closedAt < 3_000L,
                    "close() 必须立即结束退避等待，而不是等满 5 秒");
            assertEquals(1, requests.get(), "close() 后不得继续重试");
        } finally {
            executor.shutdownNow();
        }
    }
}
