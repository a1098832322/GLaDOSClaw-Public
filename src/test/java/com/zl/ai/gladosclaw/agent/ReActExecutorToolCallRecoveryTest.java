package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import com.zl.ai.gladosclaw.providers.*;
import com.zl.ai.gladosclaw.runtime.ExecutionStageBudget;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.Tool;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ReActExecutorToolCallRecoveryTest {
    @TempDir Path workspace;
    private final List<Integer> executedSteps = new ArrayList<>();
    private final List<StreamEvent> events = new ArrayList<>();

    @FunctionalInterface
    interface Behavior {
        LLMResponse call(boolean stream, int attempt, List<Message> messages,
                         Map<String, Object> options, LLMProvider.StreamCallback callback);
    }

    private LLMProvider provider(Behavior behavior) {
        return new LLMProvider() {
            private int attempts;
            @Override public String getName() { return "fixture"; }
            @Override public String getDefaultModel() { return "qwen-fixture"; }
            @Override public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                              String model, Map<String, Object> options) {
                return behavior.call(false, ++attempts, messages, options, null);
            }
            @Override public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                                    String model, Map<String, Object> options, StreamCallback callback) {
                return behavior.call(true, ++attempts, messages, options, callback);
            }
        };
    }

    private ReActExecutor executor(LLMProvider provider, SessionManager sessions) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool() {
            @Override public String name() { return "read_file"; }
            @Override public String description() { return "test fixture"; }
            @Override public Map<String, Object> parameters() { return Map.of("type", "object"); }
            @Override public String execute(Map<String, Object> args) {
                int step = ((Number) args.get("step")).intValue();
                executedSteps.add(step);
                return "step-" + step + "-done";
            }
        });
        return new ReActExecutor(provider, registry, sessions, "qwen-fixture", "fixture", 8, 1024);
    }

    private static LLMResponse tool(int step, String text, LLMProvider.StreamCallback callback) {
        if (callback != null && !text.isEmpty()) callback.onChunk(text);
        LLMResponse response = new LLMResponse(text);
        response.setToolCalls(List.of(new ToolCall("call_" + step, "read_file", Map.of("step", step))));
        return response;
    }

    private static LLMResponse malformed(LLMProvider.StreamCallback callback, String text) {
        if (callback != null && !text.isEmpty()) callback.onChunk(text);
        String stream = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"bad","function":{"arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """;
        try {
            return new StreamResponseParser().parseStreamResponse(new Buffer().writeUtf8(stream), callback);
        } catch (java.io.IOException failure) {
            throw new LLMException("invalid tool calls", failure, "LLM_INVALID_TOOL_CALLS");
        }
    }

    private LLMProvider.EnhancedStreamCallback callback() { return events::add; }

    @Test
    void repairsCurrentRequestWithoutReplayingCompletedToolsOrDuplicatingVisibleText() throws Exception {
        String progress = "现在继续完成下一步。";
        LLMProvider provider = provider((stream, attempt, messages, options, callback) -> {
            assertEquals(false, options.get("parallel_tool_calls"));
            if (attempt == 1) return tool(1, "", callback);
            if (attempt == 2) return malformed(callback, progress);
            if (attempt == 3) {
                assertTrue(messages.stream().anyMatch(m -> "step-1-done".equals(m.getContent())));
                assertTrue(messages.stream().anyMatch(m -> m.getContent() != null && m.getContent().contains("工具调用格式恢复")));
                assertTrue(messages.stream().filter(m -> m.getToolCalls() != null)
                        .flatMap(m -> m.getToolCalls().stream()).allMatch(c -> c.getName() != null));
                return tool(2, progress, callback);
            }
            callback.onChunk("任务完成。");
            return new LLMResponse("任务完成。");
        });
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            String answer = executor(provider, sessions).executeStream(
                    new ArrayList<>(List.of(Message.user("complete two steps"))), "web:repair", callback());
            assertEquals("任务完成。", answer);
            assertEquals(List.of(1, 2), executedSteps);
            assertEquals(progress + "任务完成。", events.stream().filter(e -> e.getType() == StreamEvent.EventType.CONTENT)
                    .map(StreamEvent::getContent).reduce("", String::concat));
            assertEquals(1, events.stream().filter(e -> e.getType() == StreamEvent.EventType.STREAM_RETRY).count());
            assertFalse(events.stream().anyMatch(e -> e.getType() == StreamEvent.EventType.STREAM_INTERRUPTED));
            assertTrue(sessions.getHistory("web:repair").stream().allMatch(m -> m.getStreamStatus() == null));
        }
    }

    @Test
    void fallsBackToNonStreamingOnSecondRepairAndNeverPublishesFailedRepairOutput() throws Exception {
        AtomicInteger nonStreaming = new AtomicInteger();
        LLMProvider provider = provider((stream, attempt, messages, options, callback) -> {
            if (attempt <= 2) return malformed(callback, attempt == 1 ? "继续处理。" : "should-not-leak");
            if (attempt == 3) {
                assertFalse(stream);
                nonStreaming.incrementAndGet();
                return tool(2, "", callback);
            }
            callback.onChunk("完成。");
            return new LLMResponse("完成。");
        });
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            assertEquals("完成。", executor(provider, sessions).executeStream(
                    new ArrayList<>(List.of(Message.user("work"))), "web:nonstream-repair", callback()));
            assertEquals(1, nonStreaming.get());
            assertEquals(List.of(2), executedSteps);
            assertTrue(events.stream().noneMatch(e -> e.getContent().contains("should-not-leak")));
            assertFalse(events.stream().anyMatch(e -> e.getType() == StreamEvent.EventType.STREAM_INTERRUPTED));
        }
    }

    @Test
    void thinkingModeKeepsStreamingAndUserThinkingSettingsDuringRepair() throws Exception {
        LLMProvider provider = provider((stream, attempt, messages, options, callback) -> {
            assertTrue(stream);
            assertEquals(true, options.get("enable_thinking"));
            if (attempt <= 2) return malformed(callback, "");
            if (attempt == 3) return tool(2, "", callback);
            return new LLMResponse("完成。");
        });
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            ReActExecutor executor = executor(provider, sessions);
            executor.setThinkingEnabled(true);
            executor.setReasoningProtocol(ReasoningProtocol.ENABLE_THINKING);
            assertEquals("完成。", executor.executeStream(new ArrayList<>(List.of(Message.user("work"))),
                    "web:thinking-repair", callback()));
            assertEquals(List.of(2), executedSteps);
        }
    }

    @Test
    void nonStreamingAgentAlsoRepairsInvalidCallsBeforeContinuing() throws Exception {
        LLMProvider provider = provider((stream, attempt, messages, options, callback) -> {
            assertFalse(stream);
            if (attempt == 1) return malformed(null, "");
            if (attempt == 2) return tool(2, "", null);
            return new LLMResponse("完成。");
        });
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            assertEquals("完成。", executor(provider, sessions).execute(
                    new ArrayList<>(List.of(Message.user("work"))), "web:sync-repair"));
            assertEquals(List.of(2), executedSteps);
        }
    }

    @Test
    void repairIsBoundedAndDoesNotPoisonNextTurn() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        LLMProvider provider = provider((stream, attempt, messages, options, callback) -> {
            requests.incrementAndGet();
            if (attempt <= 3) return malformed(callback, "");
            if (callback != null) callback.onChunk("下一轮恢复正常。");
            return new LLMResponse("下一轮恢复正常。");
        });
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            ReActExecutor executor = executor(provider, sessions);
            assertThrows(Exception.class, () -> executor.executeStream(
                    new ArrayList<>(List.of(Message.user("work"))), "web:exhausted", callback()));
            assertEquals(3, requests.get());
            assertTrue(executedSteps.isEmpty());
            assertTrue(events.stream().filter(e -> e.getType() == StreamEvent.EventType.STREAM_INTERRUPTED)
                    .noneMatch(e -> Boolean.TRUE.equals(e.getMeta("toolAmbiguous"))));
            List<Message> nextContext = new ArrayList<>(sessions.getHistory("web:exhausted"));
            nextContext.add(Message.user("continue"));
            assertEquals("下一轮恢复正常。", executor.executeStream(nextContext, "web:exhausted", callback()));
            assertTrue(sessions.getHistory("web:exhausted").stream()
                    .allMatch(m -> m.getToolCalls() == null || m.getToolCalls().isEmpty()));
        }
    }

    @Test
    void cancellationFromRetryNotificationStopsBeforeAnotherRequest() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        LLMProvider provider = provider((stream, attempt, messages, options, callback) -> {
            requests.incrementAndGet();
            return malformed(callback, "");
        });
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            ReActExecutor executor = executor(provider, sessions);
            assertThrows(Exception.class, () -> executor.executeStream(new ArrayList<>(List.of(Message.user("work"))),
                    "web:cancel-repair", (LLMProvider.EnhancedStreamCallback) event -> {
                        if (event.getType() == StreamEvent.EventType.STREAM_RETRY) executor.abort();
                    }));
            assertEquals(1, requests.get());
            assertTrue(executedSteps.isEmpty());
        }
    }

    @Test
    void modelRequestBudgetIsHonoredDuringRepair() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        LLMProvider provider = provider((stream, attempt, messages, options, callback) -> {
            requests.incrementAndGet();
            return malformed(callback, "");
        });
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            ReActExecutor executor = executor(provider, sessions);
            executor.setStageBudget(new ExecutionStageBudget(new ExecutionStageBudget.Limits(1, 0, 0, 0, 5)));
            assertThrows(Exception.class, () -> executor.executeStream(new ArrayList<>(List.of(Message.user("work"))),
                    "web:repair-budget", callback()));
            assertEquals(1, requests.get());
        }
    }

    @Test
    void planningTextAloneCannotSilentlyCompleteTheRepair() throws Exception {
        LLMProvider provider = provider((stream, attempt, messages, options, callback) -> {
            if (attempt == 1) return malformed(callback, "");
            if (attempt == 2) {
                callback.onChunk("Only a plan, no work performed.");
                return new LLMResponse("Only a plan, no work performed.");
            }
            if (attempt == 3) return tool(2, "", callback);
            if (callback != null) callback.onChunk("完成。");
            return new LLMResponse("完成。");
        });
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            assertEquals("完成。", executor(provider, sessions).executeStream(
                    new ArrayList<>(List.of(Message.user("work"))), "web:plan-repair", callback()));
            assertEquals(List.of(2), executedSteps);
            assertTrue(events.stream().noneMatch(e -> e.getContent().contains("Only a plan")));
        }
    }

    @Test
    void unsupportedNonStreamingFallbackStillAllowsConfiguredModelFailover() throws Exception {
        LLMProvider provider = provider((stream, attempt, messages, options, callback) -> {
            if (stream) return malformed(callback, "");
            throw new LLMException("non-streaming unsupported", "LLM_HTTP_400");
        });
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            Exception failure = assertThrows(Exception.class, () -> executor(provider, sessions).executeStream(
                    new ArrayList<>(List.of(Message.user("work"))), "web:fallback-unsupported", callback()));
            assertTrue(LLMFailureMessages.hasErrorCode(failure, "LLM_INVALID_TOOL_CALLS"));
            assertTrue(AgentRuntime.isDesktopRouteRetryableFailure(failure));
            assertTrue(executedSteps.isEmpty());
        }
    }

    @Test
    void realHttpStreamWithMissingNameIsRegeneratedAndExecutesToolOnce() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        AtomicInteger requests = new AtomicInteger();
        List<Boolean> parallel = new ArrayList<>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            var request = mapper.readTree(exchange.getRequestBody());
            parallel.add(request.path("parallel_tool_calls").asBoolean(true));
            int attempt = requests.incrementAndGet();
            String payload = attempt == 1 ? """
                    {"delta":{"tool_calls":[{"index":0,"id":"bad","function":{"arguments":"{}"}}]},"finish_reason":"tool_calls"}
                    """ : attempt == 2 ? """
                    {"delta":{"tool_calls":[{"index":0,"id":"good","function":{"name":"read_file","arguments":"{\\\"step\\\":2}"}}]},"finish_reason":"tool_calls"}
                    """ : "{\"delta\":{\"content\":\"完成。\"},\"finish_reason\":\"stop\"}";
            byte[] bytes = ("data: {\"choices\":[" + payload.strip() + "]}\n\ndata: [DONE]\n\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        try (HTTPProvider provider = new HTTPProvider("test", base, "fixture", 5, 5, 0, StreamRecoveryConfig.disabled());
             SessionManager sessions = new SessionManager(workspace.toString())) {
            assertEquals("完成。", executor(provider, sessions).executeStream(
                    new ArrayList<>(List.of(Message.user("work"))), "web:http-repair", callback()));
            assertEquals(3, requests.get());
            assertEquals(List.of(false, false, false), parallel);
            assertEquals(List.of(2), executedSteps);
            assertFalse(events.stream().anyMatch(e -> e.getType() == StreamEvent.EventType.STREAM_INTERRUPTED));
        } finally {
            server.stop(0);
        }
    }
}
