package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.agent.TurnRegistry;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatRecoveryRouteTest {
    @TempDir Path workspace;

    private Config config() {
        var config = Config.defaultConfig();
        config.getAgent().setWorkspace(workspace.toString());
        return config;
    }

    private SecurityMiddleware security() throws java.io.IOException {
        var security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        when(security.currentUsername(any())).thenReturn("alice");
        return security;
    }

    @Test void statusRequiresExplicitSession() throws Exception {
        var runtime = mock(AgentRuntime.class);
        var request = request("GET", "/api/chat/status", "");
        new ChatHandler(config(), runtime, security()).handle(request.exchange());
        assertEquals(400, request.status().get());
        verify(runtime, never()).isTaskRunning(anyString());
    }

    @Test void statusIncludesTurnIdentityAfterSnapshotHasBeenRemoved() throws Exception {
        var runtime = mock(AgentRuntime.class);
        var turns = new TurnRegistry(workspace.resolve("turns.json"));
        var turn = turns.begin("web:done", "root");
        turns.complete("web:done", "root", TurnRegistry.STATE_COMPLETED);
        when(runtime.getTurnRegistry()).thenReturn(turns);
        var request = request("GET", "/api/chat/status?sessionId=web:done", "");
        new ChatHandler(config(), runtime, security()).handle(request.exchange());
        assertEquals(200, request.status().get());
        var result = WebUtils.MAPPER.readTree(request.body());
        assertFalse(result.path("running").asBoolean());
        assertEquals(turn.turnId(), result.path("turnId").asText());
        assertEquals(TurnRegistry.STATE_COMPLETED, result.path("state").asText());
        assertEquals(turn.startedAt(), result.path("startedAt").asLong());
        assertTrue(request.exchange().getResponseHeaders().getFirst("Cache-Control").contains("no-store"));
    }

    @Test void statusChecksTeamAuthorizationEvenWithoutSnapshot() throws Exception {
        var config = config(); config.getTeam().setEnabled(true);
        var runtime = mock(AgentRuntime.class);
        var request = request("GET", "/api/chat/status?sessionId=web:private", "");
        new ChatHandler(config, runtime, security(), null, mock(TeamSessionStore.class)).handle(request.exchange());
        assertEquals(403, request.status().get());
        verify(runtime, never()).getTurnRegistry();
    }

    @Test void retryRequiresMessageIdAndMapsUnsafeRetryToConflict() throws Exception {
        var runtime = mock(AgentRuntime.class);
        var handler = new ChatHandler(config(), runtime, security());
        var missing = request("POST", "/api/chat/retry", "{\"sessionId\":\"web:r\"}");
        handler.handle(missing.exchange());
        assertEquals(400, missing.status().get());
        doThrow(new IllegalStateException("本轮已发生工具调用")).when(runtime).validateRetry("web:r", "a1");
        var unsafe = request("POST", "/api/chat/retry", "{\"sessionId\":\"web:r\",\"messageId\":\"a1\"}");
        handler.handle(unsafe.exchange());
        assertEquals(409, unsafe.status().get());
        assertTrue(unsafe.body().contains("工具调用"));
    }

    @Test void retryDispatchesToSameTurnRuntimeAndReturnsSse() throws Exception {
        var runtime = mock(AgentRuntime.class);
        when(runtime.processDirectStreamRetry(eq("web:r"), eq("a1"), any(), eq("alice"), any(), any(), any()))
                .thenAnswer(invocation -> {
                    LLMProvider.EnhancedStreamCallback callback = invocation.getArgument(2);
                    callback.onEvent(StreamEvent.content("恢复后的正文"));
                    return "恢复后的正文";
                });
        var request = request("POST", "/api/chat/retry", "{\"sessionId\":\"web:r\",\"messageId\":\"a1\"}");
        new ChatHandler(config(), runtime, security()).handle(request.exchange());
        assertEquals(200, request.status().get());
        assertTrue(request.body().contains("恢复后的正文"));
        assertTrue(request.body().contains("[DONE]"));
        verify(runtime).validateRetry("web:r", "a1");
        verify(runtime).processDirectStreamRetry(eq("web:r"), eq("a1"), any(), eq("alice"), any(), any(), any());
    }

    @Test void statusExposesOnlyBoundSessionActivityDuringStream() throws Exception {
        var runtime = mock(AgentRuntime.class);
        var handler = new ChatHandler(config(), runtime, security());
        when(runtime.processDirectStreamRetry(eq("web:r"), eq("a1"), any(), eq("alice"), any(), any(), any()))
                .thenAnswer(invocation -> {
                    LLMProvider.EnhancedStreamCallback callback = invocation.getArgument(2);
                    callback.onEvent(StreamEvent.toolStart("private-tool", java.util.Map.of("secret", "private-argument")));
                    var current = request("GET", "/api/chat/status?sessionId=web:r", "");
                    handler.handle(current.exchange());
                    var json = WebUtils.MAPPER.readTree(current.body());
                    assertEquals("tool", json.path("petActivity").asText());
                    assertFalse(json.toString().contains("private-argument"));
                    var other = request("GET", "/api/chat/status?sessionId=web:other", "");
                    handler.handle(other.exchange());
                    assertFalse(WebUtils.MAPPER.readTree(other.body()).has("petActivity"));
                    return "done";
                });
        var stream = request("POST", "/api/chat/retry", "{\"sessionId\":\"web:r\",\"messageId\":\"a1\"}");
        handler.handle(stream.exchange());
        assertEquals(200, stream.status().get());
    }

    private Request request(String method, String uri, String body) throws Exception {
        var exchange = mock(HttpExchange.class);
        var status = new AtomicInteger();
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(uri));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        doAnswer(invocation -> { status.set(invocation.getArgument(0)); return null; })
                .when(exchange).sendResponseHeaders(anyInt(), anyLong());
        return new Request(exchange, status);
    }

    private record Request(HttpExchange exchange, AtomicInteger status) {
        String body() throws Exception {
            return ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
        }
    }
}
