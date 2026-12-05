package com.zl.ai.gladosclaw.providers;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HTTPProvider 的安全重试与关闭语义（ARCH-P1-05 / ARCH-P2-03）。
 *
 * <p>覆盖：429/5xx/网络错误按有限次数重试、遵循 Retry-After、2xx 不重试、
 * close() 幂等且关闭后拒绝新请求。</p>
 */
class HTTPProviderRetryTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private String startServer(Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            byte[] requestBody = exchange.getRequestBody().readAllBytes();
            handler.handle(exchange, requestBody);
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private interface Handler {
        void handle(com.sun.net.httpserver.HttpExchange exchange, byte[] requestBody) throws IOException;
    }

    private void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body,
                         Map<String, String> headers) throws IOException {
        headers.forEach((k, v) -> exchange.getResponseHeaders().set(k, v));
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.getResponseBody().close();
    }

    private static final String OK_BODY = """
            {"id":"1","object":"chat.completion","model":"m",
             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""";

    private LLMResponse chat(HTTPProvider provider) {
        return provider.chat(List.of(new Message("user", "test")), null, "model", Map.of());
    }

    // ---------- 重试 ----------

    @Test
    void retriesOn429ThenSucceeds() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        String base = startServer((exchange, body) -> {
            if (attempts.incrementAndGet() == 1) {
                // Retry-After: 0 让退避立即返回，保持测试快速
                respond(exchange, 429, "{\"error\":\"rate limited\"}", Map.of("Retry-After", "0"));
            } else {
                respond(exchange, 200, OK_BODY, Map.of());
            }
        });

        LLMResponse response = chat(new HTTPProvider("k", base, "test", 5, 2));

        assertEquals("hi", response.getContent());
        assertEquals(2, attempts.get(), "应在 429 后重试一次");
    }

    @Test
    void retriesOn5xxThenSucceeds() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        String base = startServer((exchange, body) -> {
            if (attempts.incrementAndGet() <= 2) {
                respond(exchange, 503, "{\"error\":\"unavailable\"}", Map.of());
            } else {
                respond(exchange, 200, OK_BODY, Map.of());
            }
        });

        LLMResponse response = chat(new HTTPProvider("k", base, "test", 5, 2));

        assertEquals("hi", response.getContent());
        assertEquals(3, attempts.get(), "应重试两次后成功");
    }

    @Test
    void givesUpAfterMaxRetriesAndReportsFinalStatus() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        String base = startServer((exchange, body) -> {
            attempts.incrementAndGet();
            respond(exchange, 500, "{\"error\":\"boom\"}", Map.of());
        });

        LLMException error = assertThrows(LLMException.class,
                () -> chat(new HTTPProvider("k", base, "test", 5, 2)));

        assertEquals("LLM_HTTP_500", error.getErrorCode());
        assertEquals(3, attempts.get(), "首次 + 2 次重试 = 3 次请求");
    }

    @Test
    void doesNotRetryClientErrors() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        String base = startServer((exchange, body) -> {
            attempts.incrementAndGet();
            respond(exchange, 401, "{\"error\":\"unauthorized\"}", Map.of());
        });

        LLMException error = assertThrows(LLMException.class,
                () -> chat(new HTTPProvider("k", base, "test", 5, 2)));

        assertEquals("LLM_HTTP_401", error.getErrorCode());
        assertEquals(1, attempts.get(), "401 属确定性失败，不应重试");
    }

    @Test
    void doesNotRetrySuccess() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        String base = startServer((exchange, body) -> {
            attempts.incrementAndGet();
            respond(exchange, 200, OK_BODY, Map.of());
        });

        chat(new HTTPProvider("k", base, "test", 5, 2));

        assertEquals(1, attempts.get());
    }

    @Test
    void retriesOnNetworkFailure() throws Exception {
        int port;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            port = socket.getLocalPort();
        } // 关闭后端口不可达
        // 连接失败应重试到上限，最终抛网络类错误码
        LLMException error = assertThrows(LLMException.class,
                () -> chat(new HTTPProvider("k", "http://127.0.0.1:" + port, "test", 1, 1)));

        assertNotNull(error.getErrorCode());
    }

    // ---------- 关闭语义 ----------

    @Test
    void closeIsIdempotent() {
        HTTPProvider provider = new HTTPProvider("k", "http://127.0.0.1:1", "test", 5, 0);

        assertDoesNotThrow(provider::close);
        assertDoesNotThrow(provider::close);
        assertDoesNotThrow(provider::close);
    }

    @Test
    void rejectsRequestsAfterClose() {
        HTTPProvider provider = new HTTPProvider("k", "http://127.0.0.1:1", "test", 5, 0);
        provider.close();

        LLMException error = assertThrows(LLMException.class, () -> chat(provider));

        assertEquals("LLM_PROVIDER_CLOSED", error.getErrorCode());
    }

    @Test
    void rejectsStreamRequestsAfterClose() {
        HTTPProvider provider = new HTTPProvider("k", "http://127.0.0.1:1", "test", 5, 0);
        provider.close();

        LLMException error = assertThrows(LLMException.class,
                () -> provider.chatStream(List.of(new Message("user", "test")), null, "model",
                        Map.of(), chunk -> { }));

        assertEquals("LLM_PROVIDER_CLOSED", error.getErrorCode());
    }

    @Test
    void cancelReturnsFalseForUnknownRunId() {
        HTTPProvider provider = new HTTPProvider("k", "http://127.0.0.1:1", "test", 5, 0);

        assertFalse(provider.cancel("missing"));
        assertFalse(provider.cancel(null));
    }

    // ---------- Retry-After 解析 ----------

    @Test
    void parsesRetryAfterSecondsAndDates() {
        assertEquals(12000L, HTTPProvider.parseRetryAfterMs("12"));
        assertEquals(0L, HTTPProvider.parseRetryAfterMs("0"));
        assertNull(HTTPProvider.parseRetryAfterMs(null));
        assertNull(HTTPProvider.parseRetryAfterMs(""));
        assertNull(HTTPProvider.parseRetryAfterMs("not-a-date"));
        assertNull(HTTPProvider.parseRetryAfterMs("-5"));

        // HTTP-date 形式（过去时间应回落到 0）
        assertNotNull(HTTPProvider.parseRetryAfterMs("Wed, 21 Oct 2099 07:28:00 GMT"));
        assertEquals(0L, HTTPProvider.parseRetryAfterMs("Wed, 21 Oct 2015 07:28:00 GMT"));
    }

    @Test
    void retryDelayGrowsAndRespectsCap() {
        long first = HTTPProvider.retryDelayMs(null, 0);
        long later = HTTPProvider.retryDelayMs(null, 5);

        assertTrue(first >= HTTPProvider.RETRY_BASE_DELAY_MS, "首次退避应不低于基准");
        assertTrue(later > first, "退避应随次数增长");
        assertTrue(later <= HTTPProvider.RETRY_MAX_DELAY_MS, "退避不得超过上限");
    }

    @Test
    void retryableStatusClassification() {
        assertTrue(HTTPProvider.shouldRetry(429));
        assertTrue(HTTPProvider.shouldRetry(500));
        assertTrue(HTTPProvider.shouldRetry(503));
        assertFalse(HTTPProvider.shouldRetry(400));
        assertFalse(HTTPProvider.shouldRetry(401));
        assertFalse(HTTPProvider.shouldRetry(404));
        assertFalse(HTTPProvider.shouldRetry(200));
        assertFalse(HTTPProvider.shouldRetry(302));
    }
}
