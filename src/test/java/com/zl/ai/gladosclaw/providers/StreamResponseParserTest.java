package com.zl.ai.gladosclaw.providers;

import okio.Buffer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StreamResponseParserTest {

    @Test
    void mapsChatCompletionsReasoningSummaryToThinkingCallback() throws Exception {
        String stream = "data: {\"choices\":[{\"delta\":{\"reasoning\":{\"summary\":[{\"type\":\"summary_text\",\"text\":\"Checked the input.\"}]}}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"Answer\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";

        RecordingCallback callback = new RecordingCallback();
        LLMResponse response = new StreamResponseParser().parseStreamResponse(
                new Buffer().writeUtf8(stream), callback);

        assertEquals(List.of("Checked the input."), callback.thinking);
        assertEquals("Answer", response.getContent());
    }

    @Test
    void mapsResponsesApiReasoningSummaryDeltaToThinkingCallback() throws Exception {
        String stream = "event: response.reasoning_summary_text.delta\n"
                + "data: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"Compared the options.\"}\n\n"
                + "event: response.output_text.delta\n"
                + "data: {\"type\":\"response.output_text.delta\",\"delta\":\"Answer\"}\n\n"
                + "data: [DONE]\n\n";

        RecordingCallback callback = new RecordingCallback();
        LLMResponse response = new StreamResponseParser().parseStreamResponse(
                new Buffer().writeUtf8(stream), callback);

        assertEquals(List.of("Compared the options."), callback.thinking);
        assertEquals("Answer", response.getContent());
    }

    @Test
    void acceptsDataFieldWithoutOptionalSpace() throws Exception {
        String stream = "data:{\"choices\":[{\"delta\":{\"content\":\"Answer\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data:[DONE]\n\n";

        LLMResponse response = new StreamResponseParser().parseStreamResponse(
                new Buffer().writeUtf8(stream), new RecordingCallback());

        assertEquals("Answer", response.getContent());
    }

    private static class RecordingCallback implements LLMProvider.StreamCallback {
        private final List<String> thinking = new ArrayList<>();

        @Override
        public void onChunk(String content) {
        }

        @Override
        public void onThinking(String content) {
            thinking.add(content);
        }
    }
}
