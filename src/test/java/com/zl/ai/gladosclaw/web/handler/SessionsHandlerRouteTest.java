package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.agent.SessionSummarizer;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.GatewayConfig;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link SessionsHandler} 路由优先级（P0-01）：
 * - POST /api/sessions/{key}/summarize 必须走压缩分支，绝不能误删会话；
 * - DELETE /api/sessions/{key} 正常删除会话。
 */
class SessionsHandlerRouteTest {

    @TempDir
    Path tempDir;

    private HttpExchange mockExchange(String method, String path) {
        HttpExchange ex = mock(HttpExchange.class);
        when(ex.getRequestMethod()).thenReturn(method);
        when(ex.getRequestURI()).thenReturn(URI.create(path));
        when(ex.getResponseHeaders()).thenReturn(new Headers());
        when(ex.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        return ex;
    }

    private SessionsHandler newHandler(SessionManager sm, AgentRuntime runtime) throws java.io.IOException {
        return newHandler(sm, runtime, null);
    }

    private SessionsHandler newHandler(SessionManager sm, AgentRuntime runtime,
                                       ChannelManager channelManager) throws java.io.IOException {
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        Config config = mock(Config.class);
        GatewayConfig gateway = mock(GatewayConfig.class);
        when(gateway.getCorsOrigin()).thenReturn("*");
        when(config.getGateway()).thenReturn(gateway);
        return new SessionsHandler(config, sm, security, tempDir.toString(), runtime, channelManager);
    }

    private SessionManager newSessionManager() {
        return new SessionManager(tempDir.resolve("sessions").toString());
    }

    @Test
    void postSummarizeDoesNotDeleteSession() throws Exception {
        SessionManager sm = newSessionManager();
        sm.getOrCreate("web:test"); // 先让会话存在

        SessionSummarizer summarizer = mock(SessionSummarizer.class);
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.getSummarizer()).thenReturn(summarizer);

        SessionsHandler handler = newHandler(sm, runtime);
        handler.handle(mockExchange("POST", "/api/sessions/web:test/summarize"));

        // 关键断言：压缩不能删除会话
        assertTrue(sm.getSessionKeys().contains("web:test"), "summarize 不应删除会话");
        verify(summarizer).startAsyncSummarize("web:test");
    }

    @Test
    void deleteRemovesSession() throws Exception {
        SessionManager sm = newSessionManager();
        sm.getOrCreate("web:test");

        SessionsHandler handler = newHandler(sm, mock(AgentRuntime.class));
        handler.handle(mockExchange("DELETE", "/api/sessions/web:test"));

        assertFalse(sm.getSessionKeys().contains("web:test"), "DELETE 应删除会话");
    }

    @Test
    void postWithoutSummarizeDoesNotDelete() throws Exception {
        // POST 不能绕过 DELETE 语义删除会话。
        SessionManager sm = newSessionManager();
        sm.getOrCreate("web:test");

        SessionsHandler handler = newHandler(sm, mock(AgentRuntime.class));
        handler.handle(mockExchange("POST", "/api/sessions/web:test"));

        assertTrue(sm.getSessionKeys().contains("web:test"), "POST 不应删除会话");
    }
    @Test
    void internalAgentSessionsAreNotClassifiedAsBotChannels() throws Exception {
        ChannelManager channels = mock(ChannelManager.class);
        when(channels.getStatus()).thenReturn(Map.of("qqbot", Map.of()));
        SessionsHandler handler = newHandler(newSessionManager(), mock(AgentRuntime.class), channels);

        assertFalse(handler.isProtectedBotSession("agent:researcher"));
        assertFalse(handler.isProtectedBotSession("collab:run-1"));
        assertFalse(handler.isProtectedBotSession("subagent:task-1"));
        assertFalse(handler.isProtectedBotSession("harness:run-1"));
        assertTrue(handler.isProtectedBotSession("qqbot:conversation-1"));
        assertTrue(handler.isProtectedBotSession("bot:qqbot"));
    }

    @Test
    void qualifiedQqSessionIsProtectedAndExposesExternalTarget() throws Exception {
        ChannelManager channels = mock(ChannelManager.class);
        when(channels.getStatus()).thenReturn(Map.of("qqbot", Map.of("enabled", true)));
        SessionManager sm = newSessionManager();
        sm.getOrCreate("qqbot:default:direct:openid-1");
        SessionsHandler handler = newHandler(sm, mock(AgentRuntime.class), channels);

        HttpExchange exchange = mockExchange("GET", "/api/sessions");
        handler.handle(exchange);

        String response = ((ByteArrayOutputStream) exchange.getResponseBody())
                .toString(StandardCharsets.UTF_8);
        assertTrue(response.contains("\"key\":\"qqbot:default:direct:openid-1\""));
        assertTrue(response.contains("\"chatId\":\"openid-1\""));
        assertTrue(response.contains("\"protected\":true"));
    }
}
