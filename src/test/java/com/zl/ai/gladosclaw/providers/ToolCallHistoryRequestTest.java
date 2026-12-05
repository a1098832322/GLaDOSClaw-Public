package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.session.Session;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ToolCallHistoryRequestTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void serialToolCallOptionIsWrittenAndUnsupportedParameterConfigurationIsHonored() throws Exception {
        for (boolean responses : List.of(false, true)) {
            for (boolean blocked : List.of(false, true)) {
                Map<String, Object> options = blocked
                        ? Map.of("parallel_tool_calls", false, "unsupported_params", List.of("parallel_tool_calls"))
                        : Map.of("parallel_tool_calls", false);
                ObjectNode body = responses
                        ? new ResponsesRequestBuilder(mapper, true).build(List.of(Message.user("work")), null, "test", options, false)
                        : new LLMRequestBuilder(mapper).buildRequestBody(List.of(Message.user("work")), null, "test", options);
                assertEquals(!blocked, body.has("parallel_tool_calls"));
                if (!blocked) assertFalse(body.path("parallel_tool_calls").asBoolean());
            }
        }
    }

    private ObjectNode build(Session session, boolean responses) throws Exception {
        return responses
                ? new ResponsesRequestBuilder(mapper, true).build(session.getMessages(), null, "test", Map.of(), false)
                : new LLMRequestBuilder(mapper).buildRequestBody(session.getMessages(), null, "test", Map.of());
    }

    @Test
    void repairsLegacyHistoryAsPairsForBothProtocolsWithoutChangingStoredMessages() throws Exception {
        for (boolean responses : List.of(false, true)) {
            Session session = new Session("test");
            session.addFullMessage(Message.user("check"));
            Message assistant = Message.assistant("Checking.");
            ToolCall good = new ToolCall("good", "read_file", Map.of("path", "README.md"));
            good.setCallId("call_good");
            assistant.setToolCalls(List.of(new ToolCall("bad", null, Map.of()), good));
            session.addFullMessage(assistant);
            session.addFullMessage(Message.tool("bad", "invalid-output"));
            session.addFullMessage(Message.tool("good", "real-output"));
            Instant updated = session.getUpdated();
            long revision = session.getRevision();

            ObjectNode request = build(session, responses);
            String json = request.toString();
            assertFalse(json.contains("invalid-output"), json);
            assertTrue(json.contains("real-output"), json);
            assertFalse(json.contains("\"name\":null"), json);
            if (responses) {
                assertEquals("call_good", request.path("input").get(2).path("call_id").asText());
                assertEquals("call_good", request.path("input").get(3).path("call_id").asText());
            } else {
                assertEquals(1, request.path("messages").get(1).path("tool_calls").size());
                assertEquals("good", request.path("messages").get(2).path("tool_call_id").asText());
            }
            assertEquals(2, session.getMessages().get(1).getToolCalls().size());
            assertEquals(4, session.getMessages().size());
            assertEquals(updated, session.getUpdated());
            assertEquals(revision, session.getRevision());
        }
    }

    @Test
    void missingIdsAreRepairedRatherThanDeletingNamedHistoryCalls() throws Exception {
        for (boolean responses : List.of(false, true)) {
            Session session = new Session("test");
            Message assistant = Message.assistant("");
            assistant.setToolCalls(List.of(new ToolCall(null, "exec", Map.of())));
            session.addFullMessage(assistant);
            ObjectNode request = build(session, responses);
            var items = request.path(responses ? "input" : "messages");
            assertEquals(2, items.size());
            String id = responses ? items.get(0).path("call_id").asText()
                    : items.get(0).path("tool_calls").get(0).path("id").asText();
            assertFalse(id.isBlank());
            assertEquals(id, items.get(1).path(responses ? "call_id" : "tool_call_id").asText());
            assertTrue(items.get(1).path(responses ? "output" : "content").asText().contains("工具结果不可用"));
            assertNull(session.getMessages().get(0).getToolCalls().get(0).getId());
        }
    }

    @Test
    void allNamelessCallsWithTextDoNotLeaveOrphanResultsInEitherProtocol() throws Exception {
        for (boolean responses : List.of(false, true)) {
            Session session = new Session("test");
            Message assistant = Message.assistant("Checking.");
            assistant.setToolCalls(List.of(new ToolCall("bad", null, Map.of())));
            session.addFullMessage(assistant);
            session.addFullMessage(Message.tool("bad", "invalid-output"));
            var request = build(session, responses);
            var items = request.path(responses ? "input" : "messages");
            assertEquals(1, items.size());
            assertEquals("Checking.", items.get(0).path("content").asText());
            assertFalse(items.get(0).has("tool_calls"));
        }
    }
}
