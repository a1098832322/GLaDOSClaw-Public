package com.zl.ai.gladosclaw.providers;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.testsupport.LogCapture;
import okhttp3.Protocol;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * "LLM stream response protocol" 诊断日志回归（Bug 修复交接文档 §8.3）。
 *
 * <p>响应头一到就记录实际协商协议：200 SSE 正常完成、400 非 2xx、以及响应头后
 * 正文截断的流中断场景，都必须保留协议证据；日志不得泄露 API Key 或用户正文。</p>
 */
class HTTPProviderProtocolDiagnosticsTest {

    private static final String FAKE_KEY = "sk-secret-diagnostic-key-DO-NOT-LOG";
    private static final String SENSITIVE_BODY = "用户正文敏感内容-diagnostic-secret";

    /** DISABLED + 0 重试：一次上游请求，无退避等待。显式 http1 传输。 */
    private static HTTPProvider provider(int port) {
        StreamRecoveryConfig config = new StreamRecoveryConfig(
                StreamRecoveryConfig.Mode.DISABLED, 0, 500L, 10000L, false, 60000L,
                StreamRecoveryConfig.Transport.HTTP1, 300000L, false, 0);
        return new HTTPProvider(FAKE_KEY, "http://127.0.0.1:" + port + "/v1",
                "diag-test", 5, config);
    }

    @SuppressWarnings("unchecked")
    private static List<Protocol> clientProtocols(HTTPProvider provider) throws Exception {
        Field field = HTTPProvider.class.getDeclaredField("httpClient");
        field.setAccessible(true);
        okhttp3.OkHttpClient client = (okhttp3.OkHttpClient) field.get(provider);
        return client.protocols();
    }

    private static void assertProtocolLog(String log, String expectedStatus) {
        assertTrue(log.contains("LLM stream response protocol"), "协议日志必须出现：\n" + log);
        assertTrue(log.contains("protocol=\"http/1.1\""), "实际协议应为 http/1.1：\n" + log);
        assertTrue(log.contains("configured_transport=\"http1\""), "配置偏好应记录：\n" + log);
        assertTrue(log.contains("transport=\"http1\""), "实际传输应记录：\n" + log);
        assertTrue(log.contains("status_code=" + expectedStatus), "状态码应记录：\n" + log);
        assertTrue(log.contains("attempt=1"), "attempt 应记录：\n" + log);
    }

    private static void assertNoLeak(String log) {
        assertFalse(log.contains(FAKE_KEY), "API Key 不得进入日志：\n" + log);
        assertFalse(log.contains(SENSITIVE_BODY), "用户正文不得进入日志：\n" + log);
    }

    // ==================== 用例 A：200 SSE 正常完成 ====================

    @Test
    void recordsProtocolOnSuccessfulSseStream() throws Exception {
        AtomicReference<String> serverProtocol = new AtomicReference<>("");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            serverProtocol.set(exchange.getProtocol());
            sseResponse(exchange,
                    "data: {\"choices\":[{\"delta\":{\"content\":\"" + SENSITIVE_BODY + "\"}}]}\n\n"
                            + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                            + "data: [DONE]\n\n");
        });
        server.start();
        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            HTTPProvider provider = provider(server.getAddress().getPort());
            try {
                // 客户端协议白名单必须排除 HTTP/2
                assertFalse(clientProtocols(provider).contains(Protocol.HTTP_2),
                        "显式 http1 的客户端白名单不得含 HTTP_2");

                LLMResponse response = provider.chatStream(
                        List.of(new Message("user", SENSITIVE_BODY)), null, "diag-model",
                        Map.of(), content -> { });
                assertEquals(SENSITIVE_BODY, response.getContent());

                assertEquals("HTTP/1.1", serverProtocol.get(), "服务端收到的请求协议应为 HTTP/1.1");
                assertEquals(List.of(Protocol.HTTP_1_1), clientProtocols(provider),
                        "白名单应严格只含 HTTP_1_1");

                String log = capture.text();
                assertProtocolLog(log, "200");
                assertNoLeak(log);
            } finally {
                provider.close();
            }
        } finally {
            server.stop(0);
        }
    }

    // ==================== 用例 B：400 非 2xx ====================

    @Test
    void recordsProtocolOnHttp400Failure() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] bytes = "{\"error\":{\"message\":\"bad request\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            HTTPProvider provider = provider(server.getAddress().getPort());
            try {
                LLMException error = assertThrows(LLMException.class, () -> provider.chatStream(
                        List.of(new Message("user", SENSITIVE_BODY)), null, "diag-model",
                        Map.of(), content -> { }));
                assertEquals("LLM_HTTP_400", error.getErrorCode());

                String log = capture.text();
                assertProtocolLog(log, "400");
                assertNoLeak(log);
            } finally {
                provider.close();
            }
        } finally {
            server.stop(0);
        }
    }

    // ==================== 用例 C：响应头后正文截断 ====================

    @Test
    void keepsProtocolEvidenceWhenStreamIsTruncatedAfterHeaders() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            // 只写半条 SSE 后直接关连接：客户端在读正文阶段遭遇传输中断
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write("data: {\"choices\":[{\"delta\":{\"content\":\"pa".getBytes(StandardCharsets.UTF_8));
                output.flush();
            }
            exchange.close();
        });
        server.start();
        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            HTTPProvider provider = provider(server.getAddress().getPort());
            try {
                // DISABLED 模式不重试：流中断必须直接抛出。
                // 错误码不固定：半条 SSE 会被解析器判为 CHUNK_PARSE（LLM_RESPONSE_PARSE），
                // 完全无正文则判为 INCOMPLETE；这里只要求抛 LLMException 且不重试。
                assertThrows(LLMException.class, () -> provider.chatStream(
                        List.of(new Message("user", SENSITIVE_BODY)), null, "diag-model",
                        Map.of(), content -> { }));

                String log = capture.text();
                assertProtocolLog(log, "200");
                assertNoLeak(log);
            } finally {
                provider.close();
            }
        } finally {
            server.stop(0);
        }
    }

    // ==================== helpers ====================

    private static void sseResponse(HttpExchange exchange, String body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
            output.flush();
        }
    }
}
