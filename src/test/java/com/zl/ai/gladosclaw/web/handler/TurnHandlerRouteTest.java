package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.agent.TurnRegistry;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 会话轮次查询接口的契约测试。
 *
 * <p>状态栏依赖“空轮次 != 查询失败”这一区分：没有轮次必须返回 200 与 hasTurn=false，
 * 只有真实的请求错误才用错误码。</p>
 */
class TurnHandlerRouteTest {

    @TempDir Path workspace;

    @Test
    void rejectsRequestWithoutSessionId() throws Exception {
        RecordingExchange exchangeRec = mockExchange("GET", "/api/turns/current", null);

        handler(new TurnRegistry(workspace.resolve("turns.json"))).handle(exchangeRec.exchange);

        assertEquals(400, exchangeRec.status());
        assertTrue(body(exchangeRec.exchange).contains("sessionId"));
    }

    @Test
    void reportsNoTurnAsEmptyResultNotError() throws Exception {
        RecordingExchange exchangeRec = mockExchange("GET", "/api/turns/current?sessionId=web:empty", null);

        handler(new TurnRegistry(workspace.resolve("turns.json"))).handle(exchangeRec.exchange);

        assertEquals(200, exchangeRec.status());
        JsonNode payload = WebUtils.MAPPER.readTree(body(exchangeRec.exchange));
        assertFalse(payload.path("hasTurn").asBoolean());
        assertEquals("NONE", payload.path("state").asText());
    }

    @Test
    void returnsTurnAttributionForStatusBar() throws Exception {
        TurnRegistry registry = new TurnRegistry(workspace.resolve("turns.json"));
        TurnRegistry.TurnSnapshot turn = registry.begin("web:active", "turn-root-active");
        RecordingExchange exchangeRec = mockExchange("GET", "/api/turns/current?sessionId=web:active", null);

        handler(registry).handle(exchangeRec.exchange);

        assertEquals(200, exchangeRec.status());
        JsonNode payload = WebUtils.MAPPER.readTree(body(exchangeRec.exchange));
        assertTrue(payload.path("hasTurn").asBoolean());
        assertEquals(turn.turnId(), payload.path("turnId").asText());
        assertEquals("turn-root-active", payload.path("rootExecutionId").asText());
        assertEquals(TurnRegistry.STATE_RUNNING, payload.path("state").asText());
        assertTrue(payload.path("running").asBoolean());
    }

    @Test
    void terminalTurnIsNotReportedAsRunning() throws Exception {
        TurnRegistry registry = new TurnRegistry(workspace.resolve("turns.json"));
        registry.begin("web:done", "turn-root-done");
        registry.complete("web:done", "turn-root-done", TurnRegistry.STATE_CANCELLED);
        RecordingExchange exchangeRec = mockExchange("GET", "/api/turns/current?sessionId=web:done", null);

        handler(registry).handle(exchangeRec.exchange);

        JsonNode payload = WebUtils.MAPPER.readTree(body(exchangeRec.exchange));
        assertEquals(TurnRegistry.STATE_CANCELLED, payload.path("state").asText());
        assertFalse(payload.path("running").asBoolean());
        assertTrue(payload.path("terminal").asBoolean());
    }

    @Test
    void rejectsUnsupportedMethodAndPath() throws Exception {
        RecordingExchange postRec = mockExchange("POST", "/api/turns/current?sessionId=web:1", "{}");
        handler(new TurnRegistry(workspace.resolve("turns.json"))).handle(postRec.exchange);
        assertEquals(405, postRec.status());

        RecordingExchange unknownRec = mockExchange("GET", "/api/turns/unknown", null);
        handler(new TurnRegistry(workspace.resolve("turns.json"))).handle(unknownRec.exchange);
        assertEquals(404, unknownRec.status());
    }

    private TurnHandler handler(TurnRegistry registry) throws Exception {
        Config config = Config.defaultConfig();
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        when(security.currentUsername(any())).thenReturn("alice");
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.getTurnRegistry()).thenReturn(registry);
        return new TurnHandler(config, runtime, security, null);
    }

    private RecordingExchange mockExchange(String method, String uri, String requestBody) throws Exception {
        HttpExchange exchange = mock(HttpExchange.class);
        AtomicInteger status = new AtomicInteger();
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(uri));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        doAnswer(invocation -> {
            status.set(invocation.getArgument(0));
            return null;
        }).when(exchange).sendResponseHeaders(anyInt(), anyLong());
        if (requestBody != null) {
            when(exchange.getRequestBody()).thenReturn(
                    new java.io.ByteArrayInputStream(requestBody.getBytes(StandardCharsets.UTF_8)));
        }
        return new RecordingExchange(exchange, status);
    }

    /** 记录响应状态码的 mock HttpExchange（sendResponseHeaders 在 mock 上是空操作）。 */
    private record RecordingExchange(HttpExchange exchange, AtomicInteger statusCode) {
        int status() {
            return statusCode.get();
        }
    }

    private String body(HttpExchange exchange) throws Exception {
        return ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
    }
}
