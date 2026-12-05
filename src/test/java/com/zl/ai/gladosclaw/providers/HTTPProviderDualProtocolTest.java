package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import org.junit.jupiter.api.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class HTTPProviderDualProtocolTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;
    private volatile String retryAfter = "0";
    private final CountDownLatch sent = new CountDownLatch(1);
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private static final String OK = "{\"id\":\"resp_1\",\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"OK\"}]}]}";
    @AfterEach void close() { if (server != null) server.stop(0); }
    private String serve(int failures, int status, boolean stream) throws Exception {
        AtomicInteger count = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            paths.add(exchange.getRequestURI().getPath());
            int code = count.incrementAndGet() <= failures ? status : 200;
            if (code == 429) exchange.getResponseHeaders().set("Retry-After", retryAfter);
            String payload = code != 200 ? "{\"error\":\"denied\"}" : stream
                    ? "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":" + OK + "}\n\n" : OK;
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, bytes.length);
            exchange.getResponseBody().write(bytes); exchange.close(); sent.countDown();
        });
        server.start(); return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/";
    }
    private ModelsConfig.ModelDefinition route() {
        ModelsConfig.ModelDefinition route = new ModelsConfig.ModelDefinition("p", "m", 8192);
        route.setChatProtocol(LLMProtocol.RESPONSES);
        route.setUnsupportedParams(List.of("temperature")); return route;
    }
    private StreamRecoveryConfig recovery() {
        return new StreamRecoveryConfig(StreamRecoveryConfig.Mode.SAFE, 5, 1, 1, false,
                5_000, StreamRecoveryConfig.Transport.HTTP1, 5_000, false, 0, 5, 1, 1);
    }
    @Test void selectsResponsesEndpointAndStripsConfiguredParameters() throws Exception {
        try (var provider = new HTTPProvider("k", serve(0, 200, false), "p", 5, recovery(), route())) {
            assertEquals("OK", provider.chat(List.of(Message.user("hi")), null, "m", Map.of("temperature", 0.7)).getContent());
            assertEquals(List.of("/v1/responses"), paths);
            assertFalse(mapper.readTree(requests.get(0)).has("temperature"));
            assertFalse(provider.supportsNativeResume());
        }
    }
    @Test void configuredReasoningOmissionIsReportedAsDegraded() throws Exception {
        var definition = route(); definition.setSupportsThinking(true);
        definition.setUnsupportedParams(List.of("reasoning_effort"));
        try (var provider = new HTTPProvider("k", serve(0, 200, false), "p", 5, recovery(), definition)) {
            var response = provider.chat(List.of(Message.user("hi")), null, "m", Map.of("reasoning_effort", "high"));
            assertEquals("degraded", response.getReasoningStatus());
            assertFalse(mapper.readTree(requests.get(0)).has("reasoning"));
        }
    }

    @Test void retriesKeepByteIdenticalBodiesIncludingCacheAndReasoning() throws Exception {
        try (var provider = new HTTPProvider("k", serve(2, 429, true), "p", 5, recovery(), route())) {
            assertEquals("OK", provider.chatStream(List.of(Message.user("hi")), null, "m",
                    Map.of("prompt_cache_key", "tenant:alice:session", "max_tokens", 128), null).getContent());
            assertEquals(3, requests.size()); assertEquals(1, new HashSet<>(requests).size());
            assertEquals("tenant:alice:session", mapper.readTree(requests.get(0)).path("prompt_cache_key").asText());
        }
    }

    @Test void everyPhysicalRetryIsRecordedOnceAsUnknownWhenUsageIsAbsent(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var store = new com.zl.ai.gladosclaw.tools.TokenUsageStore(dir.toString());
        try (var provider = new HTTPProvider("k", serve(2, 429, true), "retry-test", 5, recovery(), route())) {
            provider.setTokenUsageStore(store);
            provider.chatStream(List.of(Message.user("private prompt")), null, "m", Map.of(), null);
        }
        String today = java.time.LocalDate.now().toString();
        var stats = store.query(today, today);
        assertEquals(3, stats.totalCalls);
        assertEquals(1, stats.cache.size());
        assertEquals(3, stats.cache.get(0).unknownCalls);
        assertEquals(1, stats.cacheRequests.size());
        assertEquals(3, stats.cacheRequests.get(0).attempts);
        assertEquals("RESPONSES", stats.cache.get(0).protocol);
        String saved = java.nio.file.Files.readString(dir.resolve("token-usage").resolve(today.substring(0, 7) + ".jsonl"));
        assertFalse(saved.contains("private prompt"));
        assertFalse(saved.contains("Authorization"));
        assertEquals(3, saved.lines().map(line -> {
            try { return mapper.readTree(line).path("physicalAttemptId").asText(); }
            catch (Exception e) { throw new RuntimeException(e); }
        }).distinct().count());
    }
    @Test void forbiddenAndOriginTimeoutNeverRetryForEitherCallMode() throws Exception {
        for (int status : List.of(403, 524)) {
            for (boolean stream : List.of(false, true)) {
                requests.clear(); paths.clear();
                try (var provider = new HTTPProvider("k", serve(100, status, stream), "p", 5, recovery(), route())) {
                    var error = assertThrows(LLMException.class, () -> {
                        if (stream) provider.chatStream(List.of(Message.user("hi")), null, "m", Map.of(), null);
                        else provider.chat(List.of(Message.user("hi")), null, "m", Map.of());
                    });
                    assertEquals("LLM_HTTP_" + status, error.getErrorCode());
                    assertEquals(1, requests.size());
                }
                server.stop(0);
            }
        }
    }
    @Test void fiveBusinessRetriesAllowSixIdenticalAttempts() throws Exception {
        try (var provider = new HTTPProvider("k", serve(5, 503, true), "p", 5, recovery(), route())) {
            assertEquals("OK", provider.chatStream(List.of(Message.user("hi")), null, "m", Map.of(), null).getContent());
            assertEquals(6, requests.size()); assertEquals(1, new HashSet<>(requests).size());
        }
    }
    @Test void cancellingNonStreamingBackoffReturnsPromptly() throws Exception {
        retryAfter = "30";
        try (var provider = new HTTPProvider("k", serve(100, 429, false), "p", 5,
                new StreamRecoveryConfig(StreamRecoveryConfig.Mode.SAFE, 5, 1, 1, false,
                        60_000, StreamRecoveryConfig.Transport.HTTP1, 5_000, false, 0), route())) {
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                Future<?> future = executor.submit(() -> provider.chat(List.of(Message.user("hi")), null, "m",
                        Map.of("execution_run_id", "run")));
                assertTrue(sent.await(2, TimeUnit.SECONDS));
                Thread.sleep(50);
                assertFalse(future.isDone());
                provider.cancel("run");
                var failure = assertThrows(ExecutionException.class, () -> future.get(2, TimeUnit.SECONDS));
                assertEquals("LLM_CANCELLED", ((LLMException) failure.getCause()).getErrorCode());
                assertEquals(1, requests.size());
            } finally { executor.shutdownNow(); }
        }
    }
    @Test void explicitlyStoredResponsesChainOnlyEquivalentLocalHistory() throws Exception {
        var definition = route(); definition.setResponsesStateful(true);
        try (var provider = new HTTPProvider("k", serve(0, 200, false), "p", 5, recovery(), definition)) {
            Map<String, Object> options = Map.of("prompt_cache_key", "stateful-" + UUID.randomUUID());
            provider.chat(List.of(Message.user("hello")), null, "m", options);
            provider.chat(List.of(Message.user("hello"), new Message("assistant", "OK"), Message.user("next")), null, "m", options);
            JsonNode first = mapper.readTree(requests.get(0)); JsonNode second = mapper.readTree(requests.get(1));
            assertTrue(first.path("store").asBoolean()); assertFalse(first.has("previous_response_id"));
            assertEquals("resp_1", second.path("previous_response_id").asText());
            assertEquals(1, second.path("input").size());
            assertEquals("next", second.path("input").get(0).path("content").asText());
            provider.chat(List.of(Message.user("edited"), new Message("assistant", "OK"), Message.user("next")), null, "m", options);
            assertFalse(mapper.readTree(requests.get(2)).has("previous_response_id"));
        }
    }

    @Test void networkAndBusinessBudgetsAreIndependentAndBounded() {
        var config = StreamRecoveryConfig.defaults();
        assertEquals(5, config.maxRetries());
        assertEquals(List.of(5_000L,10_000L,20_000L,40_000L,60_000L,60_000L),
                java.util.stream.IntStream.rangeClosed(1,6).mapToObj(i -> config.networkBackoff().delayFor(i, null)).toList());
        var policy = new StreamRecoveryPolicy(config);
        var state = new StreamRecoveryState();
        for (int i = 0; i < 5; i++) state.recordRetry(0);
        var network = StreamFailureClassifier.fromTransport(new java.net.SocketException("reset"), StreamProgressSnapshot.empty(), 1, "r");
        assertEquals(StreamRecoveryPolicy.Action.RETRY, policy.decide(network, state, 0));
        state.recordNetworkRetry(0);
        assertEquals(5, state.retriesDone()); assertEquals(1, state.networkRetriesDone());
        var partial = StreamFailureClassifier.fromTransport(new java.net.SocketException("reset"),
                new StreamProgressSnapshot(1, 2, 0, false, false, "", 0), 1, "r");
        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_PARTIAL, policy.decide(partial, state, 0));
        assertEquals(StreamRecoveryPolicy.Action.GIVE_UP_SAFE, policy.decide(network, state, config.maxDurationMs() + 1));
    }
    @Test void chatAdapterPreservesGoldenWireBody() throws Exception {
        var chat = new ChatCompletionsAdapter(mapper);
        assertEquals("{\"model\":\"m\",\"messages\":[{\"role\":\"system\",\"content\":\"rules\"},{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":12,\"temperature\":0.7,\"stream\":true,\"stream_options\":{\"include_usage\":true}}",
                mapper.writeValueAsString(chat.buildRequestBody(List.of(Message.system("rules"), Message.user("hi")), null,
                        "m", Map.of("max_tokens",12,"temperature",0.7), true)));
    }
}
