package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.testsupport.LogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises real HTTP/SSE parsing and the formatted provider logs against a local server. */
class HTTPProviderResponsesErrorTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FAKE_KEY = "sk-abcdefgh12345678";
    private static final String USER_CONTENT = "private-user-body-do-not-log";
    private HttpServer server;
    private final AtomicInteger attempts = new AtomicInteger();
    private final List<String> requests = new CopyOnWriteArrayList<>();

    @AfterEach void stopServer() {
        if (server != null) server.stop(0);
    }

    private HTTPProvider provider(IntFunction<String> payload, StreamRecoveryConfig.Mode mode, int retries) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = payload.apply(attempts.incrementAndGet()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        var route = new ModelsConfig.ModelDefinition("error-test", "m", 8192);
        route.setChatProtocol(LLMProtocol.RESPONSES);
        var config = new StreamRecoveryConfig(mode, retries, 1, 1, false, 5_000,
                StreamRecoveryConfig.Transport.HTTP1, 5_000, false, 0, 0, 1, 1);
        return new HTTPProvider(FAKE_KEY, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                "error-test", 5, config, route);
    }

    private static String event(String type, Map<String, Object> fields) {
        var node = MAPPER.valueToTree(fields);
        ((com.fasterxml.jackson.databind.node.ObjectNode) node).put("type", type);
        return "event: " + type + "\ndata: " + node + "\n\n";
    }

    @Test void uncodedUpstreamFailureAppearsInActualFormattedLogsWithSafeBoundedSummary() throws Exception {
        String payload = event("error", Map.of("message", "gateway failed " + FAKE_KEY
                + " at /Users/alice/private.txt " + "x".repeat(350)));
        try (LogCapture capture = LogCapture.attach("gladosclaw.provider");
             var provider = provider(attempt -> payload, StreamRecoveryConfig.Mode.DISABLED, 0)) {
            assertThrows(LLMException.class, () -> provider.chatStream(List.of(Message.user(USER_CONTENT)),
                    null, "m", Map.of(), null));
            assertEquals(1, attempts.get());
            String line = capture.events().stream().map(e -> e.getFormattedMessage())
                    .filter(message -> message.contains("LLM stream attempt failed")).findFirst().orElseThrow();
            assertTrue(line.contains("error_kind=\"UPSTREAM_ERROR\""), line);
            assertTrue(line.contains("provider_type=\"error\""), line);
            assertFalse(line.contains("provider_code="), "Absent codes must not create null Map.of values");
            assertTrue(line.contains("physical_attempt_id="), line);
            var summary = Pattern.compile("error_summary=\"([^\"]*)\"").matcher(line);
            assertTrue(summary.find(), line);
            assertTrue(summary.group(1).contains("gateway failed"), line);
            assertTrue(summary.group(1).contains("<redacted:path>"), line);
            assertTrue(summary.group(1).length() <= 200, line);
            assertFalse(capture.text().contains(FAKE_KEY));
            assertFalse(capture.text().contains("/Users/alice/private.txt"));
            assertFalse(capture.text().contains(USER_CONTENT));
        }
    }

    @Test void nestedProviderCodeAndTypeAppearAlongsideTheErrorSummary() throws Exception {
        String payload = event("error", Map.of("error", Map.of("code", "invalid_api_key",
                "type", "authentication_error", "message", "gateway authentication rejected")));
        try (LogCapture capture = LogCapture.attach("gladosclaw.provider");
             var provider = provider(attempt -> payload, StreamRecoveryConfig.Mode.DISABLED, 0)) {
            assertThrows(LLMException.class, () -> provider.chatStream(List.of(Message.user(USER_CONTENT)),
                    null, "m", Map.of(), null));
            String line = capture.events().stream().map(e -> e.getFormattedMessage())
                    .filter(message -> message.contains("LLM stream attempt failed")).findFirst().orElseThrow();
            assertTrue(line.contains("provider_code=\"invalid_api_key\""), line);
            assertTrue(line.contains("provider_type=\"authentication_error\""), line);
            assertTrue(line.contains("error_summary=\"gateway authentication rejected\""), line);
        }
    }

    private static String success() {
        return event("response.completed", Map.of("response", Map.of("id", "resp_ok", "status", "completed",
                "output", List.of(Map.of("type", "message", "content",
                        List.of(Map.of("type", "output_text", "text", "OK")))))));
    }

    @Test void cacheLogAndMetricsContainEvidenceWithoutSensitiveResponseContent() throws Exception {
        String payload = event("response.completed", Map.of("response", Map.of("id", "resp_cache", "status", "completed",
                "usage", Map.of("input_tokens", 100, "output_tokens", 3,
                        "input_tokens_details", Map.of("cached_tokens", 80)),
                "output", List.of(Map.of("type", "message", "content",
                        List.of(Map.of("type", "output_text", "text", "private-response-do-not-log")))))));
        try (LogCapture capture = LogCapture.attach("gladosclaw.provider");
             var provider = provider(attempt -> payload, StreamRecoveryConfig.Mode.DISABLED, 0)) {
            provider.chatStream(List.of(Message.user(USER_CONTENT)), null, "m", Map.of(), null);
            String line = capture.events().stream().map(e -> e.getFormattedMessage())
                    .filter(message -> message.contains("LLM cache usage")).findFirst().orElseThrow();
            assertTrue(line.contains("cache_status=\"HIT\""), line);
            assertTrue(line.contains("usage.input_tokens_details.cached_tokens"), line);
            assertTrue(line.contains("physical_attempt_id="), line);
            assertFalse(line.contains(USER_CONTENT));
            assertFalse(line.contains(FAKE_KEY));
            assertFalse(line.contains("private-response-do-not-log"));
            assertFalse(line.contains("Authorization"));
            assertFalse(line.contains("Cookie"));
            var metrics = StreamRecoveryMetrics.snapshotFor("error-test");
            assertTrue(metrics.keySet().stream().anyMatch(k -> k.contains("llm_cache_hit_requests_total")
                    && k.contains("model=m") && k.contains("provider=error-test") && k.contains("RESPONSES")));
            assertTrue(metrics.keySet().stream().noneMatch(k -> k.contains("physical_attempt_id") || k.contains("request_id")));
        }
    }

    @Test void sixEventsWithoutOutputThenUncodedErrorCanRecoverWithIdenticalRequest() throws Exception {
        StringBuilder failed = new StringBuilder(event("response.created", Map.of("response", Map.of("id", "resp_failed"))));
        for (int i = 0; i < 4; i++) {
            failed.append(event("response.in_progress", Map.of("response", Map.of("id", "resp_failed"))));
        }
        failed.append(event("error", Map.of("message", "gateway failed")));
        try (LogCapture capture = LogCapture.attach("gladosclaw.provider");
             var provider = provider(attempt -> attempt == 1 ? failed.toString() : success(),
                     StreamRecoveryConfig.Mode.SAFE, 2)) {
            var response = provider.chatStream(List.of(Message.user(USER_CONTENT)), null, "m",
                    Map.of("prompt_cache_key", "stable-cache-key"), null);
            assertEquals("OK", response.getContent());
            assertEquals(2, attempts.get());
            assertEquals(requests.get(0), requests.get(1));
            assertTrue(capture.text().contains("LLM stream retry scheduled"));
            assertTrue(capture.text().contains("failure_kind=\"UPSTREAM_TRANSIENT\""));
            assertTrue(capture.text().contains("failure_origin=\"provider_payload\""));
            assertTrue(capture.text().contains("chunk_count=6"));
            assertFalse(capture.text().contains("LLM stream transport fallback"));
        }
    }

    @Test void repeatedUncodedErrorsStopAtTheConfiguredBusinessRetryBudget() throws Exception {
        String payload = event("error", Map.of("message", "gateway failed"));
        try (var provider = provider(attempt -> payload, StreamRecoveryConfig.Mode.SAFE, 2)) {
            var failure = assertThrows(LLMException.class, () -> provider.chatStream(List.of(Message.user(USER_CONTENT)),
                    null, "m", Map.of(), null));
            assertEquals("LLM_UPSTREAM_ERROR", failure.getErrorCode());
            assertEquals(3, attempts.get(), "Two business retries allow three attempts; network budget is zero");
            assertEquals(1, new java.util.HashSet<>(requests).size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid_api_key", "permission_error", "insufficient_quota",
            "context_length_exceeded", "content_filter", "something_brand_new"})
    void explicitPermanentOrUnknownCodesStillStopAfterOneAttempt(String code) throws Exception {
        String payload = event("response.failed", Map.of("response", Map.of("error",
                Map.of("code", code, "type", "error", "message", "gateway rejected request"))));
        try (var provider = provider(attempt -> payload, StreamRecoveryConfig.Mode.SAFE, 2)) {
            assertThrows(LLMException.class, () -> provider.chatStream(List.of(Message.user(USER_CONTENT)),
                    null, "m", Map.of(), null));
            assertEquals(1, attempts.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"text", "thinking", "tool"})
    void uncodedFailureAfterAnyOutputOrToolSignalNeverReplays(String signal) throws Exception {
        String prefix = switch (signal) {
            case "text" -> event("response.output_text.delta", Map.of("delta", "visible"));
            case "thinking" -> event("response.reasoning_summary_text.delta", Map.of("delta", "thinking"));
            default -> event("response.output_item.added", Map.of("item",
                    Map.of("type", "function_call", "id", "fc_1", "call_id", "call_1", "name", "read_file")));
        };
        String payload = prefix + event("error", Map.of("message", "gateway failed"));
        try (var provider = provider(attempt -> payload, StreamRecoveryConfig.Mode.SAFE, 2)) {
            var events = new java.util.ArrayList<StreamEvent>();
            LLMProvider.EnhancedStreamCallback callback = events::add;
            var failure = assertThrows(LLMException.class, () -> provider.chatStream(List.of(Message.user(USER_CONTENT)),
                    null, "m", Map.of(), callback));
            assertEquals(1, attempts.get());
            var typed = assertInstanceOf(LLMStreamException.class, failure.getCause());
            assertFalse(typed.safeToReplay());
            if ("tool".equals(signal)) assertTrue(typed.toolCallStarted());
            else {
                assertTrue(typed.afterOutput());
                assertFalse(events.isEmpty());
            }
        }
    }

    @Test void malformedEventIsNotReclassifiedAsRetryableUpstreamError() throws Exception {
        try (var provider = provider(attempt -> "event: error\ndata: {invalid-json}\n\n",
                StreamRecoveryConfig.Mode.SAFE, 2)) {
            var failure = assertThrows(LLMException.class, () -> provider.chatStream(List.of(Message.user(USER_CONTENT)),
                    null, "m", Map.of(), null));
            assertEquals("LLM_RESPONSE_PARSE", failure.getErrorCode());
            assertEquals(1, attempts.get());
        }
    }

}
