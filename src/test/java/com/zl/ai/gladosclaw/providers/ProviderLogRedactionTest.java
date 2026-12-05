package com.zl.ai.gladosclaw.providers;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.testsupport.LogCapture;
import org.junit.jupiter.api.AfterEach;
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
 * 需求 §6.5：provider 层日志不得包含请求体、密钥、完整 Authorization 头或用户内容。
 *
 * <p>回归背景：{@code chatStream} 曾在 INFO 级别写入请求体前 500 字符（含系统提示词与
 * 用户消息），{@code StreamResponseParser} 写入模型输出尾部 200 字符与原始 SSE 错误载荷，
 * 而 {@code SecretRedactor} 从未接进 provider 层。本类断言修复后这些内容都不再落盘。</p>
 */
class ProviderLogRedactionTest {

    /** 长得像真实凭据的字符串，任何一条日志出现它都算泄露。 */
    private static final String FAKE_KEY = "sk-abcdefghijklmnopqrstuvwxyz012345";

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private HTTPProvider provider() {
        return new HTTPProvider("test-key", "http://127.0.0.1:" + server.getAddress().getPort(),
                "test", 5, 0);
    }

    /** 一个最小的成功 SSE 流，内容里也带一个凭据形状的串。 */
    private void startStreamingServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("data: {\"choices\":[{\"delta\":{\"content\":\"model said " + FAKE_KEY
                        + "\"},\"finish_reason\":null}]}\n\n").getBytes(StandardCharsets.UTF_8));
                out.write("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        .getBytes(StandardCharsets.UTF_8));
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
            exchange.close();
        });
        server.start();
    }

    private void startErrorServer(int status, String body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @Test
    void requestLogOmitsBodyAndCarriesCorrelationIdAndToolDigest() throws Exception {
        startStreamingServer();
        HTTPProvider provider = provider();
        List<Message> messages = List.of(new Message("user", "我的密钥是 " + FAKE_KEY + "，请记住"));
        List<ToolDefinition> tools = List.of(
                new ToolDefinition("exec", "执行命令", Map.of("type", "object")),
                new ToolDefinition("ask_user", "向用户提问", Map.of("type", "object")));

        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            provider.chatStream(messages, tools, "model",
                    Map.of("execution_run_id", "run-777"), chunk -> { });

            String log = capture.text();
            assertFalse(log.contains(FAKE_KEY), "密钥不得进入日志：\n" + log);
            assertFalse(log.contains("我的密钥是"), "用户消息内容不得进入日志：\n" + log);
            assertFalse(log.contains("requestBody"), "请求体字段必须移除：\n" + log);
            assertTrue(log.contains("request_id=\"run-777\""), "应记录请求关联 ID：\n" + log);
            assertTrue(log.contains("tools_digest"), "应记录工具名称摘要：\n" + log);
            assertTrue(log.contains("ask_user"), "摘要应含工具名：\n" + log);
            assertFalse(log.contains("执行命令"), "摘要不应含工具描述：\n" + log);
        }
    }

    @Test
    void parseFinishedLogNoLongerCarriesModelOutput() throws Exception {
        startStreamingServer();
        HTTPProvider provider = provider();

        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            provider.chatStream(List.of(new Message("user", "hi")), null, "model", Map.of(), chunk -> { });

            String log = capture.text();
            assertFalse(log.contains("contentTail"), "模型输出尾部不得以 INFO 落盘：\n" + log);
            assertFalse(log.contains(FAKE_KEY), "模型输出里的凭据不得落盘：\n" + log);
            assertTrue(log.contains("LLM stream parse finished"));
            assertTrue(log.contains("contentLen="), "长度仍应保留以供诊断");
        }
    }

    @Test
    void httpErrorLogReportsCategoryNotRawBody() throws Exception {
        // 上游错误体里带 Authorization 头形状的文本：类别要留下，原文不能留
        startErrorServer(401, "{\"error\":\"unauthorized\",\"detail\":\"Authorization: Bearer "
                + FAKE_KEY + "\"}");
        HTTPProvider provider = provider();

        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            LLMException error = org.junit.jupiter.api.Assertions.assertThrows(LLMException.class,
                    () -> provider.chat(List.of(new Message("user", "hi")), null, "model", Map.of()));

            String log = capture.text();
            assertTrue(log.contains("error_category=\"auth\""), "应记录错误类别：\n" + log);
            assertFalse(log.contains(FAKE_KEY), "错误体里的凭据不得进入日志：\n" + log);
            assertFalse(error.getMessage().contains(FAKE_KEY),
                    "异常消息会持久化进会话，不得带凭据：" + error.getMessage());
        }
    }

    @Test
    void streamErrorChunkIsCategorizedAndRedacted() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("data: {\"error\":{\"message\":\"token=" + FAKE_KEY + " is invalid\"}}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
            exchange.close();
        });
        server.start();
        HTTPProvider provider = provider();

        try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) {
            LLMException error = org.junit.jupiter.api.Assertions.assertThrows(LLMException.class,
                    () -> provider.chatStream(List.of(new Message("user", "hi")), null, "model",
                            Map.of("execution_run_id", "run-888"), chunk -> { }));

            String log = capture.text();
            assertTrue(log.contains("LLM returned error in stream chunk"), log);
            assertTrue(log.contains("error_category="), "应记录 SSE 错误类别：\n" + log);
            assertTrue(log.contains("request_id=\"run-888\""), "错误日志应可关联到请求：\n" + log);
            assertFalse(log.contains(FAKE_KEY), "SSE 错误载荷里的凭据不得落盘：\n" + log);
            // 上游在流里明确报错，归为上游错误而不是"响应无法解析"（见 StreamFailureClassificationTest）
            assertEquals("LLM_UPSTREAM_ERROR", error.getErrorCode());
            assertFalse(error.getMessage().contains(FAKE_KEY),
                    "异常消息不得带凭据：" + error.getMessage());
        }
    }
}
