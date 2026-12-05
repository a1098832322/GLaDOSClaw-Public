package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ResponsesConversationStateTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ResponsesConversationState state = new ResponsesConversationState();
    private ObjectNode request(String... content) {
        ObjectNode body = mapper.createObjectNode().put("model", "m").put("store", true).put("instructions", "rules").put("stream", true);
        ArrayNode input = body.putArray("input");
        for (int i = 0; i < content.length; i++) input.addObject().put("type", "message")
                .put("role", i % 2 == 0 ? "user" : "assistant").put("content", content[i]);
        return body;
    }
    private String seed(String session) {
        String generation = ResponsesConversationState.activate(session, "route-a");
        var context = state.prepare(request("hello"), session, generation, true);
        LLMResponse response = new LLMResponse("OK"); response.setResponseId("resp_1");
        state.commit(context, response, true); return generation;
    }
    @Test void chainingRequiresExactLocalPrefixAndSendsOnlyDelta() {
        String session = UUID.randomUUID().toString(); String generation = seed(session);
        var body = request("hello", "OK", "next");
        var context = state.prepare(body, session, generation, true);
        assertEquals("resp_1", body.path("previous_response_id").asText());
        assertEquals(1, body.path("input").size()); assertEquals("next", body.path("input").get(0).path("content").asText());
        assertEquals(3, context.fullRequest().path("input").size());
    }
    @Test void mismatchedInstructionsParametersAndHistoryInvalidateSavedId() {
        for (String change : List.of("instructions", "max_output_tokens", "input")) {
            String session = UUID.randomUUID().toString(); String generation = seed(session);
            var body = change.equals("input") ? request("edited", "OK", "next") : request("hello", "OK", "next");
            if (!change.equals("input")) body.put(change, "changed");
            state.prepare(body, session, generation, true);
            assertFalse(body.has("previous_response_id"), change);
        }
    }
    @Test void switchingAwayAndBackInvalidatesIdAndCredentialsArePartOfRouteIdentity() {
        String session = UUID.randomUUID().toString(); seed(session);
        ResponsesConversationState.activate(session, "chat-or-different-credential");
        String generation = ResponsesConversationState.activate(session, "route-a");
        var body = request("hello", "OK", "next"); state.prepare(body, session, generation, true);
        assertFalse(body.has("previous_response_id"));
    }
    @Test void disabledModeAndOtherSessionsNeverUseSavedId() {
        String session = UUID.randomUUID().toString(); String generation = seed(session);
        var body = request("hello", "OK", "next"); state.prepare(body, session, generation, false);
        assertFalse(body.has("previous_response_id"));
        seed(session); var other = request("hello", "OK", "next"); state.prepare(other, "other", generation, true);
        assertFalse(other.has("previous_response_id"));
    }
    @Test void toolHistoryAndToolResponsesCannotExtendRemoteState() {
        String session = UUID.randomUUID().toString(); String generation = seed(session);
        var body = request("hello", "OK", "next");
        ((ArrayNode) body.path("input")).addObject().put("type", "function_call").put("call_id", "c");
        state.prepare(body, session, generation, true); assertFalse(body.has("previous_response_id"));
        var context = state.prepare(request("hello"), session, generation, true);
        LLMResponse tool = new LLMResponse(""); tool.setResponseId("resp_tool");
        tool.setToolCalls(List.of(new ToolCall("c", "f", Map.of()))); state.commit(context, tool, true);
        var next = request("hello", "OK", "next"); state.prepare(next, session, generation, true);
        assertFalse(next.has("previous_response_id"));
    }
    @Test void upstreamStorageIsOffUnlessExplicitlyEnabled() throws Exception {
        var disabled = new ResponsesAdapter(mapper, true).buildRequestBody(List.of(Message.user("hi")), null, "m", Map.of(), false);
        var enabled = new ResponsesAdapter(mapper, true, true).buildRequestBody(List.of(Message.user("hi")), null, "m", Map.of(), false);
        assertFalse(disabled.path("store").asBoolean()); assertTrue(enabled.path("store").asBoolean());
    }
}
