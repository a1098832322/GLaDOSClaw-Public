package com.zl.ai.gladosclaw.providers;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HTTPProviderDiagnosticsTest {

    private HttpServer server;
    private ExecutorService executor;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow();
    }

    @Test
    void includesRetryAfterInRateLimitDiagnostic() throws Exception {
        startServer(429, "{\"error\":\"rate limited\"}", "12");
        HTTPProvider provider = provider();

        LLMException error = assertThrows(LLMException.class, () -> provider.chat(
                List.of(new Message("user", "test")), null, "model", Map.of()));

        assertEquals("LLM_HTTP_429", error.getErrorCode());
        assertTrue(error.getMessage().contains("retry_after=12"));
    }

    @Test
    void surfacesShortErrorBodyInDiagnostic() throws Exception {
        // 服务端错误体通常不足 501 字节；此前 readErrorPreview 用 readUtf8(501)
        // 固定读 501 字节，体更短即抛 EOFException，导致真实错误信息被吞掉（response=""）。
        // 该用例回归验证：短错误体必须原样出现在异常消息与诊断中。
        startServer(400, "{\"error\":{\"message\":\"thinking is not supported\",\"code\":\"unsupported_parameter\"}}", null);
        HTTPProvider provider = provider();

        LLMException error = assertThrows(LLMException.class, () -> provider.chat(
                List.of(new Message("user", "test")), null, "model", Map.of()));

        assertEquals("LLM_HTTP_400", error.getErrorCode());
        assertTrue(error.getMessage().contains("thinking is not supported"),
                "应能读到短错误体, 实际: " + error.getMessage());
    }

    @Test
    void fallsBackAndCachesUnsupportedReasoningEffort() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        String[] requestBodies = new String[3];
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            int attempt = attempts.incrementAndGet();
            requestBodies[attempt - 1] = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (attempt == 1) {
                writeResponse(exchange, 400,
                        "{\"error\":{\"message\":\"reasoning_effort is not supported\",\"code\":\"unsupported_parameter\"}}",
                        "application/json");
            } else {
                writeResponse(exchange, 200, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}",
                        "application/json");
            }
        });
        server.start();
        HTTPProvider provider = provider();
        Map<String, Object> options = Map.of("reasoning_effort", "high");

        assertEquals("ok", provider.chat(List.of(new Message("user", "test")), null, "model", options).getContent());
        assertEquals("ok", provider.chat(List.of(new Message("user", "test")), null, "model", options).getContent());

        assertEquals(3, attempts.get(), "首次失败后降级一次，后续请求应直接省略参数");
        assertTrue(requestBodies[0].contains("\"reasoning_effort\":\"high\""));
        assertFalse(requestBodies[1].contains("reasoning_effort"));
        assertFalse(requestBodies[2].contains("reasoning_effort"));
    }

    @Test
    void fallsBackForUnsupportedReasoningEffortInStream() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        String[] requestBodies = new String[2];
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            int attempt = attempts.incrementAndGet();
            requestBodies[attempt - 1] = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (attempt == 1) {
                writeResponse(exchange, 400, "{\"error\":{\"message\":\"thinking is not supported\"}}", "application/json");
            } else {
                writeResponse(exchange, 200,
                        "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                                + "data: [DONE]\n\n",
                        "text/event-stream");
            }
        });
        server.start();
        HTTPProvider provider = provider();

        LLMResponse response = provider.chatStream(List.of(new Message("user", "test")), null, "model",
                Map.of("reasoning_effort", "low"), content -> { });

        assertEquals("ok", response.getContent());
        assertEquals(2, attempts.get());
        assertTrue(requestBodies[0].contains("reasoning_effort"));
        assertFalse(requestBodies[1].contains("reasoning_effort"));
    }

    /**
     * THINK-01/03：显式关闭同样是需要被网关接受或剔除的思考参数。
     *
     * <p>回归背景：降级判断此前只认 {@code reasoning_effort}，{@code enable_thinking=false}
     * 被网关拒绝时不会剔除参数，请求直接失败；剔除成功时也没有任何降级标记，
     * 页面会把"无参数成功"显示成"已按选择关闭"。</p>
     */
    @Test
    void fallsBackForUnsupportedEnableThinkingAndReportsDegraded() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        String[] requestBodies = new String[2];
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            int attempt = attempts.incrementAndGet();
            requestBodies[attempt - 1] = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (attempt == 1) {
                writeResponse(exchange, 400,
                        "{\"error\":{\"message\":\"enable_thinking is not supported\",\"code\":\"unsupported_parameter\"}}",
                        "application/json");
            } else {
                writeResponse(exchange, 200, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}",
                        "application/json");
            }
        });
        server.start();
        HTTPProvider provider = provider();

        LLMResponse response = provider.chat(List.of(new Message("user", "test")), null, "model",
                Map.of("enable_thinking", Boolean.FALSE));

        assertEquals("ok", response.getContent());
        assertEquals(2, attempts.get());
        assertTrue(requestBodies[0].contains("\"enable_thinking\":false"),
                "显式关闭必须真的写进请求体, 实际: " + requestBodies[0]);
        assertFalse(requestBodies[1].contains("enable_thinking"));
        assertEquals("degraded", response.getReasoningStatus(),
                "无参数成功不得被标成按选择关闭");
    }

    @Test
    void classifiesInvalidSuccessfulPayloadAsParseFailure() throws Exception {
        startServer(200, "not-json", null);
        HTTPProvider provider = provider();

        LLMException error = assertThrows(LLMException.class, () -> provider.chat(
                List.of(new Message("user", "test")), null, "model", Map.of()));

        assertEquals("LLM_RESPONSE_PARSE", error.getErrorCode());
    }

    @Test
    void learnsProviderConfirmedContextWindowFromResponseHeader() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("x-model-context-window", "131072");
            byte[] bytes = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        HTTPProvider provider = provider();

        provider.chat(List.of(new Message("user", "test")), null, "model", Map.of());

        assertEquals(131072, provider.getKnownContextWindow("model").orElseThrow());
    }

    @Test
    void classifiesCancellationWhileReadingStream() throws Exception {
        CountDownLatch streamStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try (OutputStream output = exchange.getResponseBody()) {
                exchange.sendResponseHeaders(200, 0);
                output.write(("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                output.flush();
                streamStarted.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
        HTTPProvider provider = provider();
        executor = Executors.newSingleThreadExecutor();

        var request = executor.submit(() -> provider.chatStream(
                List.of(new Message("user", "test")), null, "model",
                Map.of("execution_run_id", "cancel-run"), content -> {
                }));

        assertTrue(streamStarted.await(5, TimeUnit.SECONDS));
        assertTrue(provider.cancel("cancel-run"));
        try {
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> request.get(5, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof LLMException);
            assertEquals("LLM_CANCELLED", ((LLMException) failure.getCause()).getErrorCode());
        } finally {
            release.countDown();
        }
    }

    /**
     * 关闭重试：本类断言的是"最终错误诊断内容"，重试会让 429 + Retry-After 的用例
     * 额外睡眠十几秒。重试行为本身由 {@code HTTPProviderRetryTest} 覆盖。
     */
    private HTTPProvider provider() {
        return new HTTPProvider("test-key", "http://127.0.0.1:" + server.getAddress().getPort(),
                "test", 5, 0);
    }

    private void startServer(int status, String body, String retryAfter) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            if (retryAfter != null) exchange.getResponseHeaders().add("Retry-After", retryAfter);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    private static void writeResponse(com.sun.net.httpserver.HttpExchange exchange, int status,
                                      String body, String contentType) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
