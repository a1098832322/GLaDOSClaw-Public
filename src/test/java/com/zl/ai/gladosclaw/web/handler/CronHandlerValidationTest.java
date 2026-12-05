package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.cron.CronJob;
import com.zl.ai.gladosclaw.cron.CronSchedule;
import com.zl.ai.gladosclaw.cron.CronService;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CronHandlerValidationTest {

    @ParameterizedTest
    @ValueSource(strings = {"-1", "0", "31536001", "1.5", "\"60\""})
    void rejectsInvalidEverySecondsWithoutCreatingJob(String everySeconds) throws Exception {
        Config config = Config.defaultConfig();
        CronService cronService = mock(CronService.class);
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        CronHandler handler = new CronHandler(config, cronService, security);
        HttpExchange exchange = mockExchange("{\"name\":\"test\",\"message\":\"run\",\"everySeconds\":"
                + everySeconds + "}");

        handler.handle(exchange);

        assertTrue(((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8)
                .contains("everySeconds"));
        verify(cronService, never()).addJob(any(), any(), any(), any(), any());
    }

    @Test
    void updateWithRevisionMismatchReturnsConflict() throws Exception {
        Config config = Config.defaultConfig();
        CronService cronService = mock(CronService.class);
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        CronHandler handler = new CronHandler(config, cronService, security);

        // 既有任务：独立 job revision = 3
        CronJob existing = new CronJob();
        existing.setId("j1");
        existing.setName("old");
        existing.setSchedule(CronSchedule.cron("0 9 * * *"));
        existing.setRevision(3);
        when(cronService.getJob("j1")).thenReturn(existing);

        // 请求携带 revision=1（不匹配 3）→ 应抛 RevisionConflictException → 409
        HttpExchange exchange = mockExchange("{\"name\":\"new\",\"revision\":1}");
        when(exchange.getRequestMethod()).thenReturn("PUT");
        when(exchange.getRequestURI()).thenReturn(URI.create("/api/cron/j1"));

        handler.handle(exchange);

        String out = ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("revision mismatch"), out);
        verify(cronService, never()).updateJob(any(), any());
    }

    private HttpExchange mockExchange(String body) {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn("POST");
        when(exchange.getRequestURI()).thenReturn(URI.create("/api/cron"));
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        return exchange;
    }
}
