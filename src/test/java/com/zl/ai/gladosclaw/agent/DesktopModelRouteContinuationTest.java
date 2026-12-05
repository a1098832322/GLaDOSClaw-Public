package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.DesktopModelRoutingConfig;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.LLMException;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DesktopModelRouteContinuationTest {

    @TempDir Path workspace;

    @Test
    void partialTextIsContinuedWithoutDuplicatingTheKnownPrefix() throws Exception {
        String prefix = "这是已经输出的前文内容。";
        String completed = prefix + "接着完成任务。";
        List<String> contentEvents = new ArrayList<>();
        List<String> secondMessages = new ArrayList<>();
        List<String> attempts = new ArrayList<>();

        LLMProvider provider = provider((model, messages, callback) -> {
            attempts.add(model);
            if ("first".equals(model)) {
                callback.onChunk(prefix);
                throw new LLMException("stream reset", "LLM_STREAM_INTERRUPTED");
            }
            secondMessages.addAll(messages.stream()
                    .map(message -> message.getRole() + ":" + message.getContent())
                    .toList());
            callback.onChunk(completed);
            return new LLMResponse(completed);
        });

        List<StreamEvent> events = new ArrayList<>();
        AgentRuntime runtime = newRuntime(provider, routing());
        try {
            String answer = runtime.processDirectStream("继续任务", List.of(), List.of(), "web:route-text",
                    (LLMProvider.EnhancedStreamCallback) event -> {
                        events.add(event);
                        if (event.getType() == StreamEvent.EventType.CONTENT) {
                            contentEvents.add(event.getContent());
                        }
                    }, null, null, null,
                    new ModelSelection(null, null, routing()));

            assertEquals(List.of("first", "second"), attempts);
            assertEquals(completed, answer);
            assertEquals(completed, String.join("", contentEvents));
            assertTrue(secondMessages.stream().anyMatch(value -> value.equals("assistant:" + prefix)));
            assertTrue(secondMessages.stream().anyMatch(value -> value.contains(AgentRuntime.CONTINUATION_INSTRUCTION)));
            assertEquals("CONTINUE_TEXT", events.stream()
                    .filter(event -> event.getType() == StreamEvent.EventType.MODEL_ROUTE)
                    .findFirst().orElseThrow().getMeta("recoveryMode"));
            assertTrue(events.stream().noneMatch(event -> event.getType() == StreamEvent.EventType.STREAM_INTERRUPTED));
        } finally {
            runtime.stop();
            runtime.getSessionManager().close();
        }
    }

    @Test
    void unknownToolResultIsPassedAsReplayableContext() throws Exception {
        List<String> secondMessages = new ArrayList<>();
        List<StreamEvent> events = new ArrayList<>();
        LLMProvider provider = provider((model, messages, callback) -> {
            if ("first".equals(model)) {
                ((LLMProvider.EnhancedStreamCallback) callback).onEvent(
                        StreamEvent.toolStart("exec", Map.of("command", "echo hi"), "act-1"));
                throw new LLMException("stream reset", "LLM_STREAM_INTERRUPTED");
            }
            secondMessages.addAll(messages.stream()
                    .map(message -> message.getRole() + ":" + message.getContent())
                    .toList());
            callback.onChunk("已根据恢复上下文完成。");
            return new LLMResponse("已根据恢复上下文完成。");
        });

        AgentRuntime runtime = newRuntime(provider, routing());
        try {
            String answer = runtime.processDirectStream("执行命令", List.of(), List.of(), "web:route-tool",
                    (LLMProvider.EnhancedStreamCallback) events::add, null, null, null,
                    new ModelSelection(null, null, routing()));

            assertEquals("已根据恢复上下文完成。", answer);
            assertTrue(secondMessages.stream().anyMatch(value -> value.contains("工具调用过程中中断")));
            StreamEvent route = events.stream()
                    .filter(event -> event.getType() == StreamEvent.EventType.MODEL_ROUTE)
                    .findFirst().orElseThrow();
            assertEquals("RETRY_TOOL_CONTEXT", route.getMeta("recoveryMode"));
            assertTrue(Boolean.TRUE.equals(route.getMeta("toolReplayPossible")));
            assertTrue(events.stream().noneMatch(event -> event.getType() == StreamEvent.EventType.STREAM_INTERRUPTED));
        } finally {
            runtime.stop();
            runtime.getSessionManager().close();
        }
    }

    @Test
    void finalFailureStillReportsInterruption() {
        List<StreamEvent> events = new ArrayList<>();
        LLMProvider provider = provider((model, messages, callback) -> {
            throw new LLMException("stream reset", "LLM_STREAM_INTERRUPTED");
        });
        AgentRuntime runtime = newRuntime(provider, routing());
        try {
            assertThrows(Exception.class, () -> runtime.processDirectStream("任务", List.of(), List.of(), "web:route-fail",
                    (LLMProvider.EnhancedStreamCallback) events::add, null, null, null,
                    new ModelSelection(null, null, routing())));
            assertEquals(1, events.stream().filter(event -> event.getType() == StreamEvent.EventType.STREAM_INTERRUPTED).count());
        } finally {
            runtime.stop();
            runtime.getSessionManager().close();
        }
    }

    @Test
    void invalidToolCallsExhaustLocalRepairThenSwitchModelsWithoutLeavingFailedPlaceholders() throws Exception {
        List<String> attempts = new ArrayList<>();
        List<StreamEvent> events = new ArrayList<>();
        LLMProvider provider = provider((model, messages, callback) -> {
            attempts.add(model);
            if ("first".equals(model)) {
                var malformed = new com.zl.ai.gladosclaw.providers.LLMStreamException(
                        com.zl.ai.gladosclaw.providers.LLMStreamException.Kind.INVALID_TOOL_CALLS,
                        "missing function name", null, null, null,
                        new com.zl.ai.gladosclaw.providers.StreamProgressSnapshot(1, 0, 0, true, false,
                                com.zl.ai.gladosclaw.providers.StreamProgressSnapshot.ORIGIN_LOCAL_PARSE, 0), null);
                throw new LLMException("invalid tool calls", malformed, "LLM_INVALID_TOOL_CALLS");
            }
            callback.onChunk("已切换模型完成任务。");
            return new LLMResponse("已切换模型完成任务。");
        });
        AgentRuntime runtime = newRuntime(provider, routing());
        try {
            assertEquals("已切换模型完成任务。", runtime.processDirectStream("继续任务", List.of(), List.of(),
                    "web:route-invalid-tools", (LLMProvider.EnhancedStreamCallback) events::add,
                    null, null, null, new ModelSelection(null, null, routing())));
            assertTrue(attempts.contains("second"));
            assertTrue(events.stream().anyMatch(event -> event.getType() == StreamEvent.EventType.MODEL_ROUTE
                    && "LLM_INVALID_TOOL_CALLS".equals(event.getMeta("reason"))));
            assertFalse(events.stream().anyMatch(event -> event.getType() == StreamEvent.EventType.STREAM_INTERRUPTED));
            assertTrue(runtime.getSessionManager().getHistory("web:route-invalid-tools").stream()
                    .noneMatch(m -> "failed".equals(m.getStreamStatus())
                            || Message.STREAM_STATUS_TOOL_AMBIGUOUS.equals(m.getStreamStatus())));
        } finally {
            runtime.stop();
            runtime.getSessionManager().close();
        }
    }

    private AgentRuntime newRuntime(LLMProvider provider, DesktopModelRoutingConfig routing) {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        config.getAgent().setModel("first");
        config.getAgent().setCompressionEnabled(false);
        for (String name : List.of("first", "second")) {
            ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition();
            definition.setProvider("test-provider");
            definition.setModel(name);
            config.getModels().getDefinitions().put(name, definition);
        }
        ProvidersConfig.ProviderConfig providerConfig = new ProvidersConfig.ProviderConfig();
        providerConfig.setApiKey("test-key");
        providerConfig.setApiBase("http://127.0.0.1:1");
        config.getProviders().addProvider("test-provider", providerConfig);
        AgentRuntime runtime = new AgentRuntime(config, new MessageBus(), null);
        runtime.setProvider(provider);
        return runtime;
    }

    private LLMProvider provider(StreamBehavior behavior) {
        return new LLMProvider() {
            @Override public String getDefaultModel() { return "first"; }
            @Override public String getName() { return "test-provider"; }
            @Override public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                              String model, Map<String, Object> options) {
                return new LLMResponse("ok");
            }
            @Override public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                                    String model, Map<String, Object> options,
                                                    StreamCallback callback) {
                try {
                    return behavior.call(model, messages, callback);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };
    }

    private DesktopModelRoutingConfig routing() {
        DesktopModelRoutingConfig routing = new DesktopModelRoutingConfig();
        routing.setPrimaryModel("first");
        routing.setFallbackModels(List.of("second"));
        routing.setPerModelTimeoutSeconds(300);
        return routing;
    }

    @FunctionalInterface
    private interface StreamBehavior {
        LLMResponse call(String model, List<Message> messages, LLMProvider.StreamCallback callback) throws Exception;
    }
}
