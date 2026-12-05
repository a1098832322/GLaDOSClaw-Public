package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.team.TeamPresenceStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PresenceRouteTest {
    @TempDir Path tempDir;

    @Test
    void dynamicPresencePathIsHandledBySessionsRoute() throws Exception {
        Config config = new Config();
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        when(security.currentUsername(any())).thenReturn("owner");
        HttpExchange exchange = exchange("POST", "/api/sessions/web:shared/presence", "{\"status\":\"typing\"}");
        SessionsHandler handler = new SessionsHandler(config,
                new SessionManager(tempDir.resolve("sessions").toString()), security, tempDir.toString(),
                mock(AgentRuntime.class), null, null, new TeamPresenceStore());

        handler.handle(exchange);

        assertTrue(((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8)
                .contains("\"typing\":true"));
    }

    private HttpExchange exchange(String method, String path, String body) {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        return exchange;
    }
}
