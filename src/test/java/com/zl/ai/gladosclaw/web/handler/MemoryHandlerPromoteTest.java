package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.memory.MemoryEvolver;
import com.zl.ai.gladosclaw.memory.MemoryOrigin;
import com.zl.ai.gladosclaw.memory.MemorySessionKind;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * N-06：/api/memory/promote 的响应映射——applied 只在真实落库时为 true，
 * 忙碌/指纹失配是业务态而非成功，写入失败显式 FAILED。
 */
class MemoryHandlerPromoteTest {

    private static MemoryEntry entry(String content) {
        return new MemoryEntry(content, 0.8, List.of("t"), "session_summary",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
    }

    private HttpExchange promoteExchange(String body) {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn("POST");
        when(exchange.getRequestURI()).thenReturn(URI.create("/api/memory/promote"));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        return exchange;
    }

    private String handle(Config config, AgentRuntime runtime, HttpExchange exchange) throws Exception {
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        // 处理器入口要求 runtime.getMemoryStore()/getMemoryEvolver() 非空才进入 promote 分支。
        when(runtime.getMemoryStore()).thenReturn(mock(com.zl.ai.gladosclaw.memory.MemoryStore.class));
        when(runtime.getMemoryEvolver()).thenReturn(mock(MemoryEvolver.class));
        new MemoryHandler(config, security, runtime).handle(exchange);
        return ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
    }

    @Test
    void appliedResultMapsToTrueAppliedField() throws Exception {
        Config config = new Config();
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.promoteMemoryCandidates(anyInt(), anyBoolean(), anyString()))
                .thenReturn(new MemoryEvolver.PromotionResult(
                        MemoryEvolver.PromotionStatus.APPLIED, List.of(entry("已写入"))));

        String response = handle(config, runtime, promoteExchange(
                "{\"limit\":20,\"apply\":true,\"expectedFingerprint\":\"abc\"}"));
        assertTrue(response.contains("\"status\":\"APPLIED\""), response);
        assertTrue(response.contains("\"applied\":true"), response);
        assertTrue(response.contains("\"count\":1"), response);
    }

    @Test
    void busyResultIsBusinessStateWithFalseApplied() throws Exception {
        Config config = new Config();
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.promoteMemoryCandidates(anyInt(), anyBoolean(), anyString()))
                .thenReturn(new MemoryEvolver.PromotionResult(
                        MemoryEvolver.PromotionStatus.SKIPPED_BUSY, List.of(entry("仅预览"))));

        String response = handle(config, runtime, promoteExchange("{\"limit\":20,\"apply\":true}"));
        assertTrue(response.contains("\"status\":\"SKIPPED_BUSY\""), response);
        // N-06 关键断言：忙碌不是已写入，applied 不得回显请求参数。
        assertTrue(response.contains("\"applied\":false"), response);
    }

    @Test
    void fingerprintMismatchReportsCandidatesChanged() throws Exception {
        Config config = new Config();
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.promoteMemoryCandidates(anyInt(), anyBoolean(), anyString()))
                .thenReturn(new MemoryEvolver.PromotionResult(
                        MemoryEvolver.PromotionStatus.CANDIDATES_CHANGED, List.of(entry("变化后"))));

        String response = handle(config, runtime, promoteExchange(
                "{\"limit\":20,\"apply\":true,\"expectedFingerprint\":\"stale\"}"));
        assertTrue(response.contains("\"status\":\"CANDIDATES_CHANGED\""), response);
        assertTrue(response.contains("\"applied\":false"), response);
    }

    @Test
    void writeFailureReturnsFailedStatusAndServerError() throws Exception {
        Config config = new Config();
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.promoteMemoryCandidates(anyInt(), anyBoolean(), anyString()))
                .thenThrow(new IllegalStateException("disk exploded"));

        String response = handle(config, runtime, promoteExchange("{\"limit\":20,\"apply\":true}"));
        assertTrue(response.contains("\"status\":\"FAILED\""), response);
        assertTrue(response.contains("disk exploded"), response);
    }
}
