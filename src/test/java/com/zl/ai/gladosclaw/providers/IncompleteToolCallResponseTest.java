package com.zl.ai.gladosclaw.providers;

import okio.Buffer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class IncompleteToolCallResponseTest {
    private final StreamResponseParser parser = new StreamResponseParser();

    private static String data(String json) {
        return "data: " + json + "\n\n";
    }

    private static String delta(String calls) {
        return data("{\"choices\":[{\"delta\":{\"tool_calls\":" + calls + "}}]}");
    }

    private static String end() {
        return data("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
                + "data: [DONE]\n\n";
    }

    @Test
    void rejectsMissingNamesEvenWithTextAndDone() {
        for (String name : List.of("", "\"name\":null,", "\"name\":\"\",", "\"name\":\"  \",")) {
            String stream = data("{\"choices\":[{\"delta\":{\"content\":\"Let me check.\"}}]}")
                    + delta("[{\"index\":0,\"id\":\"bad\",\"function\":{" + name + "\"arguments\":\"{}\"}}]")
                    + end();
            StringBuilder visible = new StringBuilder();
            var error = assertThrows(LLMStreamException.class,
                    () -> parser.parseStreamResponse(new Buffer().writeUtf8(stream), visible::append));
            assertEquals(LLMStreamException.Kind.INVALID_TOOL_CALLS, error.kind());
            assertTrue(error.progress().doneReceived());
            assertTrue(error.toolCallStarted());
            assertFalse(error.safeToReplay());
            assertEquals("Let me check.", visible.toString());
        }
    }

    @Test
    void rejectsEntireBatchWhenOnlyOneCallIsIncomplete() {
        String stream = delta("[{\"index\":0,\"id\":\"good\",\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}},"
                + "{\"index\":1,\"id\":\"bad\",\"function\":{\"arguments\":\"{}\"}}]") + end();
        var error = assertThrows(LLMStreamException.class,
                () -> parser.parseStreamResponse(new Buffer().writeUtf8(stream), null));
        assertEquals(LLMStreamException.Kind.INVALID_TOOL_CALLS, error.kind());
    }

    @Test
    void toolCallsFinishReasonRequiresActualCallsInBothModes() {
        var streamError = assertThrows(LLMStreamException.class,
                () -> parser.parseStreamResponse(new Buffer().writeUtf8(end()), null));
        assertEquals(LLMStreamException.Kind.INVALID_TOOL_CALLS, streamError.kind());
        assertTrue(streamError.toolCallStarted());
        var error = assertThrows(LLMStreamException.class, () -> parser.parseResponse("""
                {"choices":[{"finish_reason":"tool_calls","message":{"content":"Working on it."}}]}
                """));
        assertEquals(LLMStreamException.Kind.INVALID_TOOL_CALLS, error.kind());
    }

    @Test
    void nonStreamingAlsoRejectsIncompleteCallsInsteadOfDroppingThem() {
        for (String calls : List.of(
                "[{\"id\":\"bad\",\"function\":{\"arguments\":\"{}\"}}]",
                "[{\"id\":\"bad\",\"function\":{\"name\":null,\"arguments\":\"{}\"}}]",
                "[{\"id\":\"good\",\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}},"
                        + "{\"id\":\"bad\",\"function\":{\"name\":\" \",\"arguments\":\"{}\"}}]")) {
            var error = assertThrows(LLMStreamException.class, () -> parser.parseResponse(
                    "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"content\":\"Working.\",\"tool_calls\":"
                            + calls + "}}]}"));
            assertEquals(LLMStreamException.Kind.INVALID_TOOL_CALLS, error.kind());
        }
    }

    @Test
    void assemblesInterleavedSparseIndicesAndIncrementalNamesWithoutPhantomCalls() throws Exception {
        String stream = delta("[{\"index\":3,\"id\":\"b\",\"function\":{\"name\":\"read_\",\"arguments\":\"{\\\"path\\\":\"}}]")
                + delta("[{\"index\":1,\"id\":\"a\",\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}}]")
                + delta("[{\"index\":3,\"id\":null,\"function\":{\"name\":\"file\",\"arguments\":\"\\\"README.md\\\"}\"}}]")
                + end();
        var response = parser.parseStreamResponse(new Buffer().writeUtf8(stream), null);
        assertEquals(List.of("a", "b"), response.getToolCalls().stream().map(ToolCall::getId).toList());
        assertEquals("read_file", response.getToolCalls().get(1).getName());
        assertEquals("README.md", response.getToolCalls().get(1).getArguments().get("path"));
    }

    @Test
    void missingIdWithValidNameGetsLocalPairingIdInBothModes() throws Exception {
        String stream = delta("[{\"index\":0,\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}}]") + end();
        var streamed = parser.parseStreamResponse(new Buffer().writeUtf8(stream), null);
        var complete = parser.parseResponse("""
                {"choices":[{"finish_reason":"tool_calls","message":{"content":"",
                "tool_calls":[{"id":null,"function":{"name":"exec","arguments":"{}"}}]}}]}
                """);
        for (LLMResponse response : List.of(streamed, complete)) {
            assertEquals(1, response.getToolCalls().size());
            assertFalse(response.getToolCalls().get(0).getId().isBlank());
            assertEquals("exec", response.getToolCalls().get(0).getName());
        }
    }
}
