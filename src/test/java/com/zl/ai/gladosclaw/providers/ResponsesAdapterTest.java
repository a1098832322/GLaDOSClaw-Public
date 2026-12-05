package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ResponsesAdapterTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ResponsesAdapter adapter = new ResponsesAdapter(mapper, true);
    private final String textResponse = """
            {"id":"resp_1","status":"completed","output":[{"type":"message","role":"assistant",
            "content":[{"type":"output_text","text":"你好"}]}],
            "usage":{"input_tokens":100,"output_tokens":10,"total_tokens":110,"input_tokens_details":{"cached_tokens":80}}}
            """;
    private ObjectNode call(String id, String callId, String name, String args) {
        return mapper.createObjectNode().put("type", "function_call").put("id", id)
                .put("call_id", callId).put("name", name).put("arguments", args);
    }
    private ObjectNode completed(JsonNode... output) {
        ObjectNode node = mapper.createObjectNode().put("id", "resp_1").put("status", "completed");
        ArrayNode items = node.putArray("output");
        for (JsonNode item : output) items.add(item);
        return node;
    }
    private String event(String type, JsonNode payload) {
        ObjectNode node = ((ObjectNode) payload).deepCopy().put("type", type);
        return "event: " + type + "\ndata: " + node + "\n\n";
    }
    private ObjectNode eventNode() { return mapper.createObjectNode(); }
    private LLMResponse stream(String data, LLMProvider.StreamCallback callback) throws IOException {
        return adapter.parseStreamResponse(new Buffer().writeUtf8(data), callback, "r", "a");
    }
    @Test void mapsInstructionsIncludingLateSystemAndNoRemoteStorage() throws Exception {
        var body = adapter.buildRequestBody(List.of(Message.system("first"), Message.user("hi"), Message.system("late")),
                null, "m", Map.of("max_tokens", 42, "reasoning_effort", "high", "prompt_cache_key", "session"), true);
        assertEquals("first\n\nlate", body.path("instructions").asText());
        assertEquals("hi", body.path("input").get(0).path("content").asText());
        assertEquals(1, body.path("input").size());
        assertEquals(42, body.path("max_output_tokens").asInt());
        assertEquals("high", body.path("reasoning").path("effort").asText());
        assertFalse(body.path("store").asBoolean());
        for (String field : List.of("messages", "stream_options", "enable_thinking", "thinking", "previous_response_id", "conversation", "background")) {
            assertFalse(body.has(field), field);
        }
    }
    @Test void reasoningRequiresDeclaredCapabilityAndNeverLeaksChatFields() throws Exception {
        var body = new ResponsesAdapter(mapper, false).buildRequestBody(List.of(Message.user("hi")), null,
                "m", Map.of("reasoning_effort", "high", "enable_thinking", true, "thinking", Map.of("type", "enabled")), false);
        assertFalse(body.has("reasoning")); assertFalse(body.has("enable_thinking")); assertFalse(body.has("thinking"));
    }
    @Test void preservesCallIdentityThroughLocalHistoryAndJsonRoundTrip() throws Exception {
        var response = adapter.parseResponse(completed(call("fc_1", "call_1", "read_file", "{\"path\":\"README.md\"}")).toString());
        ToolCall call = response.getToolCalls().get(0);
        assertEquals("fc_1", call.getId()); assertEquals("call_1", call.getCallId());
        ToolCall reloaded = mapper.readValue(mapper.writeValueAsString(call), ToolCall.class);
        assertEquals("call_1", reloaded.getCallId());
        Message assistant = new Message("assistant", ""); assistant.setToolCalls(List.of(reloaded));
        Message output = new Message("tool", "{\"success\":false,\"error\":\"denied\"}"); output.setToolCallId("fc_1");
        var request = adapter.buildRequestBody(List.of(assistant, output), null, "m", Map.of(), false);
        assertEquals("function_call", request.path("input").get(0).path("type").asText());
        assertEquals("call_1", request.path("input").get(1).path("call_id").asText());
        assertEquals(output.getContent(), request.path("input").get(1).path("output").asText());
    }
    @Test void oldToolCallsKeepFallbackAndNoNewStoredField() throws Exception {
        ToolCall old = new ToolCall("call_old", "read_file", Map.of());
        assertEquals("call_old", old.getCallId());
        assertFalse(mapper.readTree(mapper.writeValueAsString(old)).has("callId"));
    }
    @Test void normalizesUsageAndMetadata() throws Exception {
        var result = adapter.parseResponse(textResponse);
        assertEquals("你好", result.getContent()); assertEquals(LLMProtocol.RESPONSES, result.getProtocol());
        assertEquals("resp_1", result.getResponseId()); assertEquals("completed", result.getStatus());
        assertEquals(100, result.getUsage().getPromptTokens()); assertEquals(10, result.getUsage().getCompletionTokens());
        assertEquals(80, result.getUsage().getCachedTokens());
    }
    @Test void missingUsageRemainsUnknown() throws Exception {
        assertNull(adapter.parseResponse(completed(call("f", "c", "f", "{}")).toString()).getUsage());
    }
    @Test void malformedResponsesFailClosed() {
        for (String body : List.of("{}", "{\"status\":\"completed\",\"output\":[]}",
                "{\"status\":\"failed\",\"output\":[]}", "{\"choices\":[{}]}")) {
            assertThrows(IOException.class, () -> adapter.parseResponse(body), body);
        }
        assertThrows(IOException.class, () -> new ChatCompletionsAdapter(mapper).parseResponse(textResponse));
    }
    @Test void malformedOrDuplicateCallsFailClosed() {
        assertThrows(IOException.class, () -> adapter.parseResponse(completed(call("f", "c", "f", "{broken")).toString()));
        assertThrows(IOException.class, () -> adapter.parseResponse(completed(call("f", "c", "f", "[]")).toString()));
        assertThrows(IOException.class, () -> adapter.parseResponse(completed(call("f", "", "f", "{}")).toString()));
        assertThrows(IOException.class, () -> adapter.parseResponse(completed(call("f", "c", "f", "{}"), call("f2", "c", "f", "{}")).toString()));
    }
    @Test void normalStreamNeedsNoDoneAndEmitsFinalSuffixOnce() throws Exception {
        String sse = event("response.created", eventNode().set("response", mapper.readTree(textResponse)))
                + event("response.output_text.delta", eventNode().put("delta", "你"))
                + event("response.completed", eventNode().set("response", mapper.readTree(textResponse)));
        StringBuilder text = new StringBuilder();
        var response = stream(sse, text::append);
        assertEquals("你好", text.toString()); assertEquals("你好", response.getContent());
    }
    @Test void parallelCallDeltasAreMatchedByItemAndFinalArgumentsNotDuplicated() throws Exception {
        ObjectNode first = call("f1", "c1", "read_file", "");
        ObjectNode second = call("f2", "c2", "read_file", "");
        String sse = event("response.output_item.added", eventNode().put("output_index", 0).set("item", first))
                + event("response.output_item.added", eventNode().put("output_index", 1).set("item", second))
                + event("response.function_call_arguments.delta", eventNode().put("item_id", "f2").put("delta", "{\"path\":"))
                + event("response.function_call_arguments.delta", eventNode().put("item_id", "f1").put("delta", "{\"path\":\"a\"}"))
                + event("response.function_call_arguments.delta", eventNode().put("item_id", "f2").put("delta", "\"b\"}"))
                + event("response.function_call_arguments.done", eventNode().put("item_id", "f1").put("arguments", "{\"path\":\"a\"}"))
                + event("response.completed", eventNode().set("response", completed(call("f1", "c1", "read_file", "{\"path\":\"a\"}"), call("f2", "c2", "read_file", "{\"path\":\"b\"}"))));
        var response = stream(sse, null);
        assertEquals(List.of("c1", "c2"), response.getToolCalls().stream().map(ToolCall::getCallId).toList());
        assertEquals("a", response.getToolCalls().get(0).getArguments().get("path"));
        assertEquals("b", response.getToolCalls().get(1).getArguments().get("path"));
    }
    @Test void everyToolSignalBlocksReplayEvenIfArgumentsOrIdentityIncomplete() {
        for (String type : List.of("response.output_item.added", "response.function_call_arguments.delta", "response.function_call_arguments.done")) {
            ObjectNode payload = type.equals("response.output_item.added")
                    ? eventNode().set("item", call("f", "c", "f", ""))
                    : eventNode().put("item_id", "f").put("delta", "{").put("arguments", "{");
            var error = assertThrows(LLMStreamException.class, () -> stream(event(type, payload), null));
            assertTrue(error.toolCallStarted(), type); assertFalse(error.safeToReplay(), type);
        }
    }
    @Test void truncatedTextHasProgressAndDoneCannotSubstituteCompleted() {
        var error = assertThrows(LLMStreamException.class, () -> stream(
                event("response.output_text.delta", eventNode().put("delta", "partial")) + "data: [DONE]\n\n", null));
        assertTrue(error.afterOutput()); assertEquals(7, error.progress().emittedTextLength());
        assertEquals(LLMStreamException.Kind.INCOMPLETE, error.kind());
    }
    @Test void explicitFailedIncompleteAndInvalidJsonAreDistinct() {
        var failed = assertThrows(LLMStreamException.class, () -> stream(event("response.failed", eventNode().set("response",
                eventNode().set("error", eventNode().put("code", "rate_limit_exceeded")))), null));
        assertEquals(LLMStreamException.Kind.UPSTREAM_ERROR, failed.kind());
        assertEquals("rate_limit_exceeded", failed.providerCode());
        var incomplete = assertThrows(LLMStreamException.class, () -> stream(event("response.incomplete", eventNode()), null));
        assertEquals(LLMStreamException.Kind.INCOMPLETE, incomplete.kind());
        var invalid = assertThrows(LLMStreamException.class, () -> stream("data: {invalid\n\n", null));
        assertEquals(LLMStreamException.Kind.CHUNK_PARSE, invalid.kind());
    }
    @Test void completedCannotDropOrChangeToolArguments() {
        String start = event("response.output_item.added", eventNode().put("output_index", 0).set("item", call("f", "c", "f", "")))
                + event("response.function_call_arguments.delta", eventNode().put("item_id", "f").put("delta", "{\"x\":1}"));
        var error = assertThrows(LLMStreamException.class, () -> stream(start + event("response.completed", eventNode().set("response", completed(call("f", "c", "f", "{\"x\":2}")))), null));
        assertTrue(error.toolCallStarted());
    }
    @Test void unsupportedFilteringPrecedesAliasesAndToolChoiceDefaults() throws Exception {
        var options = Map.<String, Object>of("max_tokens", 99, "temperature", 0.7, "reasoning_effort", "high",
                "unsupported_params", List.of("temperature", "max_tokens", "reasoning_effort"));
        var body = adapter.buildRequestBody(List.of(Message.user("hi")), null, "o1", options, false);
        for (String key : List.of("temperature", "max_output_tokens", "reasoning")) assertFalse(body.has(key));
        var chat = new LLMRequestBuilder(mapper).buildRequestBody(List.of(Message.user("hi")), null, "o1", options);
        assertFalse(chat.has("max_completion_tokens")); assertFalse(chat.has("temperature"));
        assertTrue(options.containsKey("temperature"));
    }
    @Test void attachmentUsesResponsesImageBlocks() throws Exception {
        Message user = Message.user("describe"); user.setImages(List.of("data:image/png;base64,aGVsbG8="));
        var body = adapter.buildRequestBody(List.of(user), null, "m", Map.of(), false);
        var blocks = body.path("input").get(0).path("content");
        assertTrue(blocks.toString().contains("input_image")); assertTrue(blocks.toString().contains("input_text"));
        assertFalse(blocks.toString().contains("image_url\":{\"url"));
    }
    @Test void opaqueReasoningNeverBecomesVisibleOutput() throws Exception {
        var reasoning = eventNode().put("type", "reasoning").put("encrypted_content", "opaque-secret");
        var message = mapper.readTree(textResponse).path("output").get(0);
        var response = adapter.parseResponse(completed(reasoning, message).toString());
        assertEquals("你好", response.getContent());
        assertFalse(mapper.writeValueAsString(response).contains("opaque-secret"));
    }
    @Test void invalidArgumentsDoneCannotBeRepairedByACompletedEvent() throws Exception {
        String data = event("response.function_call_arguments.done", eventNode().put("item_id", "f").put("arguments", "{"))
                + event("response.completed", eventNode().set("response", completed(call("f", "c", "read_file", "{}"))));
        var error = assertThrows(LLMStreamException.class, () -> stream(data, null));
        assertEquals(LLMStreamException.Kind.CHUNK_PARSE, error.kind()); assertTrue(error.toolCallStarted());
    }

    @Test void summaryDeltasAndDoneProduceOneThinkingSequence() throws Exception {
        List<StreamEvent> events = new ArrayList<>();
        LLMProvider.EnhancedStreamCallback callback = events::add;
        String data = event("response.reasoning_summary_text.delta", eventNode().put("output_index", 0)
                .put("summary_index", 0).put("delta", "safe"))
                + event("response.reasoning_summary_text.done", eventNode().put("output_index", 0)
                .put("summary_index", 0).put("text", "safe summary"))
                + event("response.completed", eventNode().set("response", mapper.readTree(textResponse)));
        stream(data, callback);
        assertEquals("safe summary", events.stream().filter(e -> e.getType() == StreamEvent.EventType.THINKING)
                .map(StreamEvent::getContent).collect(java.util.stream.Collectors.joining()));
    }
    @Test void transportFailurePreservesProgressButCompletedNeverReadsAgain() throws Exception {
        for (boolean terminal : List.of(false, true)) {
            String data = event("response.output_text.delta", eventNode().put("delta", "你好"));
            if (terminal) data += event("response.completed", eventNode().set("response", mapper.readTree(textResponse)));
            Buffer dataBuffer = new Buffer().writeUtf8(data);
            okio.Source source = new okio.Source() {
                public long read(Buffer sink, long bytes) throws IOException {
                    if (!dataBuffer.exhausted()) return dataBuffer.read(sink, bytes);
                    throw new java.net.SocketException("connection reset");
                }
                public okio.Timeout timeout() { return okio.Timeout.NONE; }
                public void close() { }
            };
            if (terminal) assertEquals("你好", adapter.parseStreamResponse(okio.Okio.buffer(source), null, "r", "a").getContent());
            else {
                var error = assertThrows(LLMStreamException.class, () -> adapter.parseStreamResponse(okio.Okio.buffer(source), null, "r", "a"));
                assertEquals(LLMStreamException.Kind.TRANSPORT, error.kind()); assertTrue(error.afterOutput());
            }
        }
    }

    @Test void upstreamErrorsResolveAllSupportedNestingShapes() throws Exception {
        String[] payloads = {
                "{\"response\":{\"error\":{\"code\":\"server_error\",\"message\":\"nested response failure\"}}}",
                "{\"error\":{\"code\":\"server_error\",\"message\":\"nested event failure\"}}",
                "{\"response\":{\"code\":\"server_error\",\"message\":\"direct response failure\"}}",
                "{\"code\":\"server_error\",\"message\":\"top-level failure\"}"
        };
        for (String type : List.of("response.failed", "error")) {
            for (String payload : payloads) {
                var error = assertThrows(LLMStreamException.class,
                        () -> stream(event(type, mapper.readTree(payload)), null), payload);
                assertEquals(LLMStreamException.Kind.UPSTREAM_ERROR, error.kind());
                assertEquals("server_error", error.providerCode(), payload);
                assertTrue(error.errorSummary().contains("failure"), payload);
                assertEquals(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD, error.progress().failureOrigin());
            }
        }
    }

    @Test void upstreamErrorResolutionSkipsNullAndNonObjectCandidatesAndPreservesPriority() throws Exception {
        String[] payloads = {
                "{\"response\":{\"error\":null},\"error\":{\"code\":\"invalid_api_key\"}}",
                "{\"response\":{\"error\":\"invalid\"},\"error\":{\"code\":\"invalid_api_key\"}}",
                "{\"response\":{\"error\":{\"code\":\"invalid_api_key\"}},\"error\":{\"code\":\"server_error\"}}"
        };
        for (String payload : payloads) {
            var error = assertThrows(LLMStreamException.class,
                    () -> stream(event("response.failed", mapper.readTree(payload)), null));
            assertEquals("invalid_api_key", error.providerCode(), payload);
        }
    }

    @Test void upstreamErrorWithoutCodeRetainsSafeMessageAndProgressCopy() throws Exception {
        ObjectNode payload = eventNode().put("message", "gateway failed sk-abcdefgh12345678 at /Users/alice/private.txt "
                + "x".repeat(300));
        String data = event("response.created", eventNode().set("response", eventNode().put("id", "resp_error")))
                + event("error", payload);
        var error = assertThrows(LLMStreamException.class, () -> stream(data, null));
        assertEquals(LLMStreamException.Kind.UPSTREAM_ERROR, error.kind());
        assertNull(error.providerCode());
        assertEquals("error", error.providerType());
        assertTrue(error.errorSummary().contains("gateway failed"));
        assertFalse(error.errorSummary().contains("sk-abcdefgh12345678"));
        assertFalse(error.errorSummary().contains("/Users/alice/private.txt"));
        assertTrue(error.errorSummary().length() <= 200);
        var copy = error.withProgress(StreamProgressSnapshot.empty());
        assertEquals(error.errorSummary(), copy.errorSummary());
        assertEquals("resp_error", copy.responseId());
    }

    @Test void emptyUpstreamErrorObjectsRemainStructuredFailures() throws Exception {
        for (String payload : List.of("{}", "{\"error\":{}}", "{\"response\":{\"error\":{}}}",
                "{\"response\":null,\"error\":null}")) {
            var error = assertThrows(LLMStreamException.class,
                    () -> stream(event("error", mapper.readTree(payload)), null));
            assertEquals(LLMStreamException.Kind.UPSTREAM_ERROR, error.kind());
            assertNull(error.providerCode());
            assertNotNull(error.errorSummary());
        }
        assertNull(new LLMStreamException(LLMStreamException.Kind.UPSTREAM_ERROR, "legacy").errorSummary());
    }

    @Test void factoryDefaultsToChatAndDoesNotClaimCursorResume() {
        assertEquals(LLMProtocol.CHAT_COMPLETIONS, LLMProtocolAdapterFactory.create(mapper, new ModelsConfig.ModelDefinition()).protocol());
        assertFalse(adapter.capabilities().streamCursorResume());
    }
}
