package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.tools.SubagentManager;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Local adversarial contract for owner filtering; browser identity tests remain controlled acceptance. */
class SubagentHandlerOwnershipTest {
    @Test
    void listNeverProjectsAnotherUsersTask() throws Exception {
        Config config = new Config();
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        when(security.currentUsername(any())).thenReturn("alice");

        SubagentManager manager = mock(SubagentManager.class);
        SubagentManager.SubagentTask alice = task("task-alice", "alice");
        SubagentManager.SubagentTask bob = task("task-bob", "bob");
        when(manager.listTasks()).thenReturn(List.of(alice, bob));
        when(manager.taskNode(alice, false)).thenReturn(node("task-alice"));

        HttpExchange exchange = exchange("GET", "/api/subagents");
        new SubagentHandler(config, security, manager).handle(exchange);

        String body = ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
        assertTrue(body.contains("task-alice"), body);
        assertFalse(body.contains("task-bob"), body);
    }

    @Test
    void anotherUserCannotReadCancelOrRetryTask() throws Exception {
        Config config = new Config();
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        when(security.currentUsername(any())).thenReturn("alice");

        SubagentManager manager = mock(SubagentManager.class);
        SubagentManager.SubagentTask bob = task("task-bob", "bob");
        when(manager.getTask("task-bob")).thenReturn(bob);
        SubagentHandler handler = new SubagentHandler(config, security, manager);

        for (String path : List.of("/api/subagents/task-bob", "/api/subagents/task-bob/events",
                "/api/subagents/task-bob/cancel", "/api/subagents/task-bob/retry")) {
            String method = path.endsWith("/cancel") || path.endsWith("/retry") ? "POST" : "GET";
            HttpExchange exchange = exchange(method, path);
            handler.handle(exchange);
            String body = ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
            assertFalse(body.contains("task-bob"), "forbidden task leaked from " + path);
        }
        verify(manager, never()).cancel("task-bob");
        verify(manager, never()).retry("task-bob", "alice", "key", false);
    }

    @Test
    void ownerCanUseExistingCancelAndRetryControls() throws Exception {
        Config config = new Config();
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        when(security.currentUsername(any())).thenReturn("alice");

        SubagentManager manager = mock(SubagentManager.class);
        SubagentManager.SubagentTask alice = task("task-alice", "alice");
        when(manager.getTask("task-alice")).thenReturn(alice);
        when(manager.cancel("task-alice")).thenReturn(true);
        when(manager.taskNode(alice, true)).thenReturn(node("task-alice"));
        when(manager.retry("task-alice", "alice", "key", false))
                .thenReturn("{\"taskId\":\"task-retry\"}");
        SubagentHandler handler = new SubagentHandler(config, security, manager);

        HttpExchange cancel = exchange("POST", "/api/subagents/task-alice/cancel");
        handler.handle(cancel);
        assertTrue(((ByteArrayOutputStream) cancel.getResponseBody()).toString(StandardCharsets.UTF_8)
                .contains("\"accepted\":true"));

        HttpExchange retry = exchange("POST", "/api/subagents/task-alice/retry");
        when(retry.getRequestBody()).thenReturn(new ByteArrayInputStream(
                "{\"idempotencyKey\":\"key\"}".getBytes(StandardCharsets.UTF_8)));
        handler.handle(retry);
        assertTrue(((ByteArrayOutputStream) retry.getResponseBody()).toString(StandardCharsets.UTF_8)
                .contains("task-retry"));
    }

    private static SubagentManager.SubagentTask task(String id, String owner) {
        SubagentManager.SubagentTask task = mock(SubagentManager.SubagentTask.class);
        when(task.getId()).thenReturn(id);
        when(task.getOwnerActor()).thenReturn(owner);
        return task;
    }

    private static ObjectNode node(String id) {
        ObjectNode node = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.createObjectNode();
        node.put("taskId", id);
        return node;
    }

    private static HttpExchange exchange(String method, String path) throws Exception {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        doAnswer(invocation -> null).when(exchange).sendResponseHeaders(any(Integer.class), any(Long.class));
        return exchange;
    }
}
