package com.zl.ai.gladosclaw.agent;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import com.zl.ai.gladosclaw.providers.HTTPProvider;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * THINK-01/03 端到端：本地 HTTP 夹具捕获实际发出的请求体，
 * 并断言前端收到的思考结果回报（含 Provider 降级）。
 */
class ReActExecutorReasoningReportTest {

    @TempDir Path tempDir;

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private HTTPProvider provider() {
        return new HTTPProvider("test-key", "http://127.0.0.1:" + server.getAddress().getPort(), "test", 0);
    }

    private ReActExecutor executor(LLMProvider provider) {
        return new ReActExecutor(provider, new ToolRegistry(),
                new SessionManager(Paths.get(tempDir.toString(), "sessions").toString()),
                "test-model", "test", 2, 1024);
    }

    /** 单轮成功响应；无工具调用，避免二次请求干扰请求体捕获。 */
    private void respondOk() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            writeResponse(exchange, 200,
                    "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                            + "data: [DONE]\n\n",
                    "text/event-stream");
        });
        server.start();
    }

    @Test
    void explicitSelectionIsCapturedInTheFinalRequestBodyAndReportedAsApplied() throws Exception {
        respondOk();
        ReActExecutor executor = executor(provider());
        executor.setThinkingEnabled(false);
        executor.setReasoningProtocol(ReasoningProtocol.REASONING_EFFORT);
        executor.setReasoningLevel("low");
        executor.setReasoningLevels(List.of("low", "medium", "high"));
        executor.setReasoningDisableValue("none");

        List<StreamEvent> events = new ArrayList<>();
        executor.withReasoningSelection(new ReasoningSelection(true, "high"), () -> {
            executor.executeStream(List.of(new Message("user", "hi")), "web:report",
                    (LLMProvider.EnhancedStreamCallback) events::add);
            return null;
        });

        StreamEvent reported = events.stream()
                .filter(event -> event.getType() == StreamEvent.EventType.REASONING_INFO)
                .findFirst().orElse(null);
        assertNotNull(reported, "必须回报本轮思考结果，否则页面选择会冒充实际效果");
        assertEquals("applied", reported.getMeta("status"));
        assertEquals("high", reported.getMeta("effectiveLevel"));
        assertEquals("reasoning_effort", reported.getMeta("protocol"));
    }

    @Test
    void explicitDisableIsReportedWithTheDisableStatus() throws Exception {
        respondOk();
        ReActExecutor executor = executor(provider());
        executor.setThinkingEnabled(false);
        executor.setReasoningProtocol(ReasoningProtocol.REASONING_EFFORT);
        executor.setReasoningLevels(List.of("low", "medium", "high"));
        executor.setReasoningDisableValue("none");

        List<StreamEvent> events = new ArrayList<>();
        executor.withReasoningSelection(new ReasoningSelection(false, ""), () -> {
            executor.executeStream(List.of(new Message("user", "hi")), "web:report",
                    (LLMProvider.EnhancedStreamCallback) events::add);
            return null;
        });

        StreamEvent reported = events.stream()
                .filter(event -> event.getType() == StreamEvent.EventType.REASONING_INFO)
                .findFirst().orElse(null);
        assertNotNull(reported);
        assertEquals("disabled", reported.getMeta("status"));
    }

    @Test
    void fixedThinkingModelReportsCannotDisableInsteadOfFakingSuccess() throws Exception {
        respondOk();
        ReActExecutor executor = executor(provider());
        executor.setThinkingEnabled(false);
        executor.setReasoningProtocol(ReasoningProtocol.THINKING_OBJECT);
        executor.setReasoningLevels(List.of("default"));
        // 固定思考模型：没有可发送的关闭值。
        executor.setReasoningDisableValue(null);

        List<StreamEvent> events = new ArrayList<>();
        executor.withReasoningSelection(new ReasoningSelection(false, ""), () -> {
            executor.executeStream(List.of(new Message("user", "hi")), "web:report",
                    (LLMProvider.EnhancedStreamCallback) events::add);
            return null;
        });

        StreamEvent reported = events.stream()
                .filter(event -> event.getType() == StreamEvent.EventType.REASONING_INFO)
                .findFirst().orElse(null);
        assertNotNull(reported);
        assertEquals("cannot_disable", reported.getMeta("status"));
    }

    @Test
    void providerSideFallbackIsReportedAsDegraded() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        String[] requestBodies = new String[2];
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            int attempt = attempts.incrementAndGet();
            requestBodies[attempt - 1] = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (attempt == 1) {
                writeResponse(exchange, 400,
                        "{\"error\":{\"message\":\"reasoning_effort is not supported\",\"code\":\"unsupported_parameter\"}}",
                        "application/json");
            } else {
                writeResponse(exchange, 200,
                        "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                                + "data: [DONE]\n\n",
                        "text/event-stream");
            }
        });
        server.start();

        ReActExecutor executor = executor(provider());
        executor.setThinkingEnabled(false);
        executor.setReasoningProtocol(ReasoningProtocol.REASONING_EFFORT);
        executor.setReasoningLevel("low");
        executor.setReasoningLevels(List.of("low", "medium", "high"));
        executor.setReasoningDisableValue("none");

        List<StreamEvent> events = new ArrayList<>();
        executor.withReasoningSelection(new ReasoningSelection(true, "high"), () -> {
            executor.executeStream(List.of(new Message("user", "hi")), "web:report",
                    (LLMProvider.EnhancedStreamCallback) events::add);
            return null;
        });

        assertTrue(requestBodies[0].contains("\"reasoning_effort\":\"high\""),
                "首次请求必须带上所选档位, 实际: " + requestBodies[0]);
        assertFalse(requestBodies[1].contains("reasoning_effort"),
                "兼容重试必须剔除不被支持的参数, 实际: " + requestBodies[1]);

        StreamEvent reported = events.stream()
                .filter(event -> event.getType() == StreamEvent.EventType.REASONING_INFO)
                .findFirst().orElse(null);
        assertNotNull(reported);
        assertEquals("degraded", reported.getMeta("status"),
                "无参数成功不得被标成指定档位成功");
    }

    @Test
    void reasoningInfoEventSerializesToJsonForSse() {
        String json = StreamEvent.reasoningInfo(true, "high", "high", "reasoning_effort",
                "applied", "test-model", "test").toJson();

        assertTrue(json.contains("\"type\":\"REASONING_INFO\""), json);
        assertTrue(json.contains("\"status\":\"applied\""), json);
        assertTrue(json.contains("\"effectiveLevel\":\"high\""), json);
    }

    private static void writeResponse(com.sun.net.httpserver.HttpExchange exchange, int status,
                                      String body, String contentType) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
