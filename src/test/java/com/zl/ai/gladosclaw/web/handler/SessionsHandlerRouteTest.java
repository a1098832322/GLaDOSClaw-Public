package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.agent.SessionSummarizer;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.GatewayConfig;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.Session;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        when(ex.getRequestHeaders()).thenReturn(new Headers());
        when(ex.getResponseHeaders()).thenReturn(new Headers());
        when(ex.getRequestBody()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(ex.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        return ex;
    }

    private HttpExchange mockExchange(String method, String path, String body) {
        HttpExchange ex = mockExchange(method, path);
        when(ex.getRequestBody()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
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
        when(config.getTeam()).thenReturn(new com.zl.ai.gladosclaw.config.TeamConfig());
        return new SessionsHandler(config, sm, security, tempDir.toString(), runtime, channelManager);
    }

    private SessionManager newSessionManager() {
        return new SessionManager(tempDir.resolve("sessions").toString());
    }

    @Test
    void petSessionCannotBeDeletedAndClearRemovesPersistedHistory() throws Exception {
        String key = "pet-0123456789abcdefabcd";
        try (SessionManager sm = newSessionManager()) {
            Session session = sm.getOrCreate(key);
            session.addMessage("user", "hello");
            session.setSummary("old context");
            sm.save(session);
            AgentRuntime runtime = mock(AgentRuntime.class);
            SessionsHandler handler = newHandler(sm, runtime);
            HttpExchange delete = mockExchange("DELETE", "/api/sessions/" + key);
            handler.handle(delete);
            verify(delete).sendResponseHeaders(org.mockito.ArgumentMatchers.eq(403), org.mockito.ArgumentMatchers.anyLong());
            assertTrue(sm.getSessionKeys().contains(key));
            when(runtime.isTaskRunning(key)).thenReturn(true);
            HttpExchange busy = mockExchange("DELETE", "/api/sessions/" + key + "/history");
            handler.handle(busy);
            verify(busy).sendResponseHeaders(org.mockito.ArgumentMatchers.eq(409), org.mockito.ArgumentMatchers.anyLong());
            assertFalse(session.getMessages().isEmpty());
            when(runtime.isTaskRunning(key)).thenReturn(false);
            HttpExchange clear = mockExchange("DELETE", "/api/sessions/" + key + "/history");
            handler.handle(clear);
            verify(clear).sendResponseHeaders(org.mockito.ArgumentMatchers.eq(200), org.mockito.ArgumentMatchers.anyLong());
            assertTrue(session.getMessages().isEmpty());
            assertEquals(null, session.getSummary());
        }
        try (SessionManager reloaded = newSessionManager()) {
            assertTrue(reloaded.getSessionKeys().contains(key));
            assertTrue(reloaded.getOrCreate(key).getMessages().isEmpty());
            assertEquals(null, reloaded.getOrCreate(key).getSummary());
        }
    }

    @Test
    void legacyToolResultAssociationsRecoverBothTerminalEventAndFileArguments() throws Exception {
        try (SessionManager sm = newSessionManager()) {
            sm.addFullMessage("web:test", Message.user("修改文件"));
            Message assistant = Message.assistant("");
            assistant.setToolCalls(java.util.List.of(new com.zl.ai.gladosclaw.providers.ToolCall("old-file", "edit_file",
                    Map.of("path", "src/legacy.js", "old_text", "old", "new_text", "new"))));
            sm.addFullMessage("web:test", assistant);
            sm.addFullMessage("web:test", Message.tool("previous-tool", "previous result"));
            var event = new com.zl.ai.gladosclaw.session.ExecutionEventRecord("old-file", 0, "web:test", "r1", 2,
                    "tool", "end", "SUCCEEDED", "edit_file", "truncated", "ok");
            sm.addExecutionEvent("web:test", event);
            HttpExchange read = mockExchange("GET", "/api/sessions/web:test");
            newHandler(sm, mock(AgentRuntime.class)).handle(read);
            var messages = new com.fasterxml.jackson.databind.ObjectMapper().readTree(read.getResponseBody().toString());
            var events = messages.get(1).path("executionEvents");
            assertEquals(1, events.size());
            assertEquals("SUCCEEDED", events.get(0).path("status").asText());
            assertEquals("src/legacy.js", events.get(0).path("fileChange").path("path").asText());
        }
    }

    @Test
    void historyProjectsStructuredFileChangesAlongsideToolEvents() throws Exception {
        try (SessionManager sm = newSessionManager()) {
            sm.addFullMessage("web:test", Message.user("修改文件"));
            sm.addFullMessage("web:test", Message.assistant("完成"));
            var event = new com.zl.ai.gladosclaw.session.ExecutionEventRecord("f1", 0, "web:test", "r1", 1,
                    "tool", "end", "SUCCEEDED", "edit_file", "", "ok");
            event.setFileChange(com.zl.ai.gladosclaw.session.FileChangeRecord.from("edit_file",
                    Map.of("path", "src/a.js", "old_text", "old", "new_text", "new")));
            event.setWorkspaceDeletions(new com.zl.ai.gladosclaw.tools.WorkspaceDeletionTracker.Result(java.util.List.of("gone.txt"), true));
            sm.addExecutionEvent("web:test", event);
            HttpExchange read = mockExchange("GET", "/api/sessions/web:test");
            newHandler(sm, mock(AgentRuntime.class)).handle(read);
            String json = read.getResponseBody().toString();
            assertTrue(json.contains("\"fileChange\""));
            assertTrue(json.contains("\"before\":\"old\""));
            assertTrue(json.contains("src/a.js"));
            assertTrue(json.contains("\"deletedPaths\":[\"gone.txt\"]"));
            assertTrue(json.contains("\"incomplete\":true"));
        }
    }

    @Test
    void postSummarizeDoesNotDeleteSession() throws Exception {
        SessionManager sm = newSessionManager();
        sm.getOrCreate("web:test"); // 先让会话存在

        SessionSummarizer summarizer = mock(SessionSummarizer.class);
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.getSummarizer()).thenReturn(summarizer);
        // 手动压缩已同步化：请求在摘要写回之后才返回，不再是 fire-and-forget。
        when(summarizer.compactBlocking("web:test", SessionSummarizer.Trigger.MANUAL, null))
                .thenReturn(new SessionSummarizer.CompactionResult(
                        true, "APPLIED", 80_000, 14_000, 60, 40, 123L, null));

        SessionsHandler handler = newHandler(sm, runtime);
        HttpExchange exchange = mockExchange("POST", "/api/sessions/web:test/summarize");
        handler.handle(exchange);

        // 关键断言：压缩不能删除会话
        assertTrue(sm.getSessionKeys().contains("web:test"), "summarize 不应删除会话");
        verify(summarizer).compactBlocking("web:test", SessionSummarizer.Trigger.MANUAL, null);
        String json = exchange.getResponseBody().toString();
        assertTrue(json.contains("\"applied\":true"), "响应应返回结构化压缩结果");
        assertTrue(json.contains("\"afterTokens\":14000"), "响应应包含压缩后的 token 数");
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
    void deleteMessagesRemovesOnlyRequestedHistoryMessage() throws Exception {
        SessionManager sm = newSessionManager();
        Session session = sm.getOrCreate("web:test");
        Message user = new Message("user", "保留的问题");
        Message assistant = new Message("assistant", "要删除的回答");
        session.addFullMessage(user);
        session.addFullMessage(assistant);
        sm.save(session);

        SessionsHandler handler = newHandler(sm, mock(AgentRuntime.class));
        HttpExchange exchange = mockExchange("DELETE", "/api/sessions/web:test/messages",
                "{\"messageIds\":[\"" + assistant.getMessageId() + "\"]}");
        handler.handle(exchange);

        assertEquals(1, sm.getHistory("web:test").size());
        assertEquals(user.getMessageId(), sm.getHistory("web:test").get(0).getMessageId());
        assertTrue(((ByteArrayOutputStream) exchange.getResponseBody())
                .toString(StandardCharsets.UTF_8).contains("\"deletedMessages\":1"));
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
    void sessionPreferencesAreReturnedAfterReloadingHandler() throws Exception {
        SessionManager sm = newSessionManager();
        sm.getOrCreate("web:test");
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        when(security.currentUsername(any())).thenReturn("alice");
        Config config = new Config();
        SessionsHandler handler = new SessionsHandler(config, sm, security, tempDir.toString(),
                mock(AgentRuntime.class), null);

        handler.handle(mockExchange("PUT", "/api/sessions/web:test/preferences", "{\"starred\":true}"));

        SessionsHandler reloadedHandler = new SessionsHandler(config, sm, security, tempDir.toString(),
                mock(AgentRuntime.class), null);
        HttpExchange list = mockExchange("GET", "/api/sessions");
        reloadedHandler.handle(list);
        String response = ((ByteArrayOutputStream) list.getResponseBody())
                .toString(StandardCharsets.UTF_8);
        assertTrue(response.contains("\"starred\":true"));
        assertTrue(response.contains("\"preferenceConfigured\":true"));
    }
    @Test
    void emptyWebSessionCanChangeWorkspaceAfterCapabilityPackBinding() throws Exception {
        try (SessionManager sm = newSessionManager()) {
            AgentRuntime runtime = mock(AgentRuntime.class);
            SessionsHandler handler = newHandler(sm, runtime);
            Path workspace = java.nio.file.Files.createTempDirectory(
                    com.zl.ai.gladosclaw.testsupport.HomeSandbox.ensure(), "project");

            handler.handle(mockExchange("POST", "/api/sessions", "{\"sessionKey\":\"web:empty\"}"));
            sm.getOrCreate("web:empty").metadata().setCapabilityPacks(java.util.List.of(
                    new com.zl.ai.gladosclaw.session.SessionMetadata.CapabilityPackBinding(
                            "research", "1.0.0", "hash", "user", null)));
            HttpExchange update = mockExchange("POST", "/api/sessions",
                    "{\"sessionKey\":\"web:empty\",\"workspacePath\":\"" + workspace + "\"}");
            handler.handle(update);
            String updateResponse = ((ByteArrayOutputStream) update.getResponseBody()).toString(StandardCharsets.UTF_8);
            assertTrue(updateResponse.contains("\"workspacePath\""), updateResponse);

            verify(update).sendResponseHeaders(org.mockito.ArgumentMatchers.eq(200), org.mockito.ArgumentMatchers.anyLong());
            assertEquals("{\"key\":\"web:empty\",\"messageCount\":0,\"workspacePath\":\"" + workspace.toRealPath() + "\"}",
                    updateResponse);
            assertEquals(workspace.toRealPath().toString(),
                    sm.getOrCreate("web:empty").getMetadata().getWorkspacePath());
            assertEquals("research", sm.getOrCreate("web:empty").getMetadata()
                    .getCapabilityPacks().get(0).getId());
        }
    }

    @Test
    void workspaceCannotChangeAfterMessagesOrWhileRunning() throws Exception {
        try (SessionManager sm = newSessionManager()) {
            AgentRuntime runtime = mock(AgentRuntime.class);
            SessionsHandler handler = newHandler(sm, runtime);
            Path workspace = java.nio.file.Files.createTempDirectory(
                    com.zl.ai.gladosclaw.testsupport.HomeSandbox.ensure(), "project");
            String body = "{\"sessionKey\":\"web:started\",\"workspacePath\":\"" + workspace + "\"}";
            sm.getOrCreate("web:started").addMessage("user", "首条消息");

            HttpExchange started = mockExchange("POST", "/api/sessions", body);
            handler.handle(started);
            verify(started).sendResponseHeaders(org.mockito.ArgumentMatchers.eq(409), org.mockito.ArgumentMatchers.anyLong());
            assertTrue(sm.getOrCreate("web:started").getMetadata() == null
                    || sm.getOrCreate("web:started").getMetadata().getWorkspacePath() == null);

            sm.getOrCreate("web:running");
            when(runtime.isTaskRunning("web:running")).thenReturn(true);
            HttpExchange running = mockExchange("POST", "/api/sessions",
                    body.replace("web:started", "web:running"));
            handler.handle(running);
            verify(running).sendResponseHeaders(org.mockito.ArgumentMatchers.eq(409), org.mockito.ArgumentMatchers.anyLong());
            assertTrue(sm.getOrCreate("web:running").getMetadata() == null
                    || sm.getOrCreate("web:running").getMetadata().getWorkspacePath() == null);
        }
    }

    @Test
    void promptOptimizeMetadataIsProjectedIntoHistory() throws Exception {
        // PPO-06：确认过 AI 优化的用户消息，必须把原文与优化标记回传给前端，
        // 刷新后才有「已优化」徽标与可核对的原文。
        SessionManager sm = newSessionManager();
        sm.getOrCreate("web:test");
        Message optimized = new Message("user", "优化后的文案");
        optimized.setPromptOriginal("原话");
        optimized.setPromptOptimized(true);
        sm.addFullMessage("web:test", optimized);
        // 未优化的普通消息（含旧记录：两字段为 null）不得凭空补出字段。
        sm.addMessage("web:test", "user", "普通消息");

        SessionsHandler handler = newHandler(sm, mock(AgentRuntime.class));
        HttpExchange exchange = mockExchange("GET", "/api/sessions/web:test");
        handler.handle(exchange);

        String response = ((ByteArrayOutputStream) exchange.getResponseBody())
                .toString(StandardCharsets.UTF_8);
        assertTrue(response.contains("\"promptOriginal\":\"原话\""), response);
        assertTrue(response.contains("\"promptOptimized\":true"), response);
        // 两条消息里只有一条带优化字段，另一条必须保持干净（不加徽标、不回归）。
        assertEquals(1, countOccurrences(response, "promptOptimized"), response);
        assertEquals(1, countOccurrences(response, "promptOriginal"), response);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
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
