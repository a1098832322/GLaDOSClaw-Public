package com.zl.ai.gladosclaw.providers;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HTTPProviderDiagnosticsTest {

    private HttpServer server;
    private ExecutorService executor;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow();
    }

    @Test
    void includesRetryAfterInRateLimitDiagnostic() throws Exception {
        startServer(429, "{\"error\":\"rate limited\"}", "12");
        HTTPProvider provider = provider();

        LLMException error = assertThrows(LLMException.class, () -> provider.chat(
                List.of(new Message("user", "test")), null, "model", Map.of()));

        assertEquals("LLM_HTTP_429", error.getErrorCode());
        assertTrue(error.getMessage().contains("retry_after=12"));
    }

    @Test
    void classifiesInvalidSuccessfulPayloadAsParseFailure() throws Exception {
        startServer(200, "not-json", null);
        HTTPProvider provider = provider();

        LLMException error = assertThrows(LLMException.class, () -> provider.chat(
                List.of(new Message("user", "test")), null, "model", Map.of()));

        assertEquals("LLM_RESPONSE_PARSE", error.getErrorCode());
    }

    @Test
    void learnsProviderConfirmedContextWindowFromResponseHeader() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("x-model-context-window", "131072");
            byte[] bytes = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        HTTPProvider provider = provider();

        provider.chat(List.of(new Message("user", "test")), null, "model", Map.of());

        assertEquals(131072, provider.getKnownContextWindow("model").orElseThrow());
    }

    @Test
    void classifiesCancellationWhileReadingStream() throws Exception {
        CountDownLatch streamStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try (OutputStream output = exchange.getResponseBody()) {
                exchange.sendResponseHeaders(200, 0);
                output.write(("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                output.flush();
                streamStarted.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
        HTTPProvider provider = provider();
        executor = Executors.newSingleThreadExecutor();

        var request = executor.submit(() -> provider.chatStream(
                List.of(new Message("user", "test")), null, "model",
                Map.of("execution_run_id", "cancel-run"), content -> {
                }));

        assertTrue(streamStarted.await(5, TimeUnit.SECONDS));
        assertTrue(provider.cancel("cancel-run"));
        try {
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> request.get(5, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof LLMException);
            assertEquals("LLM_CANCELLED", ((LLMException) failure.getCause()).getErrorCode());
        } finally {
            release.countDown();
        }
    }

    private HTTPProvider provider() {
        return new HTTPProvider("test-key", "http://127.0.0.1:" + server.getAddress().getPort(), "test", 5);
    }

    private void startServer(int status, String body, String retryAfter) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            if (retryAfter != null) exchange.getResponseHeaders().add("Retry-After", retryAfter);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }
}
