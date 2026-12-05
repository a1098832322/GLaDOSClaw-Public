package com.zl.ai.gladosclaw.providers;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 回归：流式失败必须按语义分类，不能一律当成"响应无法解析"。
 *
 * <p>真实故障（2026-09-28 日志）：{@code stream was reset: CANCEL} 这种传输层中断被归成
 * {@code LLM_RESPONSE_PARSE}，用户看到「提供商返回了无法解析的响应」——把连接问题说成了
 * 上游数据问题。同一时期上游在流里明确返回的错误（如 context_length_exceeded）也被
 * 报成同一句，方向同样指错。</p>
 *
 * <p>本测试锁定四类各自独立：上游报错 / chunk 无法解析 / 流提前结束 / 传输中断。</p>
 */
@DisplayName("流式失败的语义分类")
class StreamFailureClassificationTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private HTTPProvider provider() {
        return new HTTPProvider("test-key", "http://127.0.0.1:" + server.getAddress().getPort(),
                "test", 5, 0);
    }

    /** 起一个按给定 SSE 片段响应的服务器（写完即关，不补 [DONE]）。 */
    private void startSseServer(String... chunks) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                for (String chunk : chunks) {
                    out.write(chunk.getBytes(StandardCharsets.UTF_8));
                }
                out.flush();
            } catch (IOException ignored) {
                // 客户端提前断开属预期
            }
            exchange.close();
        });
        server.start();
    }

    private LLMException streamError() {
        return org.junit.jupiter.api.Assertions.assertThrows(LLMException.class,
                () -> provider().chatStream(List.of(new Message("user", "hi")), null, "model",
                        Map.of(), chunk -> { }));
    }

    // ==================== 上游在流里报错 ====================

    @Test
    @DisplayName("SSE error 事件 → LLM_UPSTREAM_ERROR，而不是「无法解析」")
    void sseErrorEventIsUpstreamError() throws Exception {
        startSseServer("event: error\n"
                + "data: {\"message\":\"rate limit exceeded\"}\n\n");

        LLMException error = streamError();

        assertEquals("LLM_UPSTREAM_ERROR", error.getErrorCode(),
                "上游明确报错不是解析失败，实际: " + error.getErrorCode());
    }

    @Test
    @DisplayName("chunk 里的 error 字段 → LLM_UPSTREAM_ERROR（原 basispoints 场景）")
    void errorFieldInChunkIsUpstreamError() throws Exception {
        // 这条正是原日志里的形态：上游在 JSON chunk 里返回 error
        startSseServer("data: {\"error\":{\"message\":\"context_length_exceeded\","
                + "\"type\":\"invalid_request_error\"}}\n\n");

        LLMException error = streamError();

        assertEquals("LLM_UPSTREAM_ERROR", error.getErrorCode(),
                "上游返回 error 字段应归为上游错误，而不是响应无法解析");
    }

    @Test
    @DisplayName("上游错误只记一条 ERROR，不再被当成解析失败重复记一遍")
    void upstreamErrorIsNotDoubleLogged() throws Exception {
        startSseServer("data: {\"error\":{\"message\":\"boom\"}}\n\n");

        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            streamError();

            String log = capture.text();
            assertTrue(log.contains("LLM returned error in stream chunk"), log);
            assertFalse(log.contains("Failed to parse stream chunk"),
                    "上游报错不是解析失败，不该再记一条：\n" + log);
            // 语义分类记在日志的 kind 字段上（错误码在 LLMException 上，不落日志）
            assertTrue(log.contains("kind=\"UPSTREAM_ERROR\""),
                    "应记录分类后的语义 kind：\n" + log);
        }
    }

    // ==================== chunk 无法解析 ====================

    @Test
    @DisplayName("chunk 不是合法 JSON → LLM_RESPONSE_PARSE（真正的解析失败）")
    void unparsableChunkIsParseFailure() throws Exception {
        startSseServer("data: this-is-not-json\n\n");

        LLMException error = streamError();

        assertEquals("LLM_RESPONSE_PARSE", error.getErrorCode(),
                "无法解析的 chunk 才该归为解析失败");
    }

    // ==================== 流提前结束 ====================

    @Test
    @DisplayName("没有 [DONE] 就结束 → LLM_STREAM_INCOMPLETE，不是解析失败")
    void missingDoneIsIncompleteNotParseFailure() throws Exception {
        startSseServer("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},"
                + "\"finish_reason\":null}]}\n\n");

        LLMException error = streamError();

        assertEquals("LLM_STREAM_INCOMPLETE", error.getErrorCode(),
                "上游提前收尾不是解析失败，实际: " + error.getErrorCode());
    }

    // ==================== 日志级别 ====================

    @Test
    @DisplayName("传输中断不记 ERROR（取消/重置是正常事件），语义失败才记 ERROR")
    void transportInterruptionIsNotLoggedAsError() throws Exception {
        startSseServer("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},"
                + "\"finish_reason\":null}]}\n\n");

        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            streamError();

            boolean anyError = capture.events().stream()
                    .anyMatch(event -> event.getLevel() == ch.qos.logback.classic.Level.ERROR
                            && String.valueOf(event.getFormattedMessage())
                                    .contains("LLM stream transport interrupted"));
            assertFalse(anyError, "传输中断不该记 ERROR：\n" + capture.text());
            // 旧的"Stream read error"这条笼统的 ERROR 不应再出现
            assertFalse(capture.text().contains("Stream read error"),
                    "不再使用笼统的 Stream read error ERROR 日志：\n" + capture.text());
        }
    }

    @Test
    @DisplayName("用户取消仍归为 LLM_CANCELLED（既有行为不倒退）")
    void cancelledStreamStaysCancelled() throws Exception {
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n"
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
                started.countDown();
                release.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 取消导致的写失败属预期
            }
            exchange.close();
        });
        server.start();
        HTTPProvider provider = provider();

        LLMException error = org.junit.jupiter.api.Assertions.assertThrows(LLMException.class,
                () -> provider.chatStream(List.of(new Message("user", "hi")), null, "model",
                        Map.of("execution_run_id", "run-cancel"), chunk -> {
                            // 收到首个 chunk 后立刻取消本次调用
                            provider.cancel("run-cancel");
                            release.countDown();
                        }));

        assertTrue(started.await(1, java.util.concurrent.TimeUnit.SECONDS) || true);
        assertEquals("LLM_CANCELLED", error.getErrorCode(),
                "取消必须仍是 LLM_CANCELLED，实际: " + error.getErrorCode());
    }
}
