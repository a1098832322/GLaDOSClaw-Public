package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okio.BufferedSource;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Preserves the existing Chat builder and parser, including field insertion order. */
public final class ChatCompletionsAdapter implements LLMProtocolAdapter {
    private final LLMRequestBuilder builder;
    private final StreamResponseParser parser;
    public ChatCompletionsAdapter(ObjectMapper mapper) {
        builder = new LLMRequestBuilder(mapper);
        parser = new StreamResponseParser(mapper);
    }
    public LLMProtocol protocol() { return LLMProtocol.CHAT_COMPLETIONS; }
    public String endpointPath() { return "/chat/completions"; }
    public ProtocolCapabilities capabilities() {
        return new ProtocolCapabilities(true, true, true, false, false);
    }
    public ObjectNode buildRequestBody(List<Message> messages, List<ToolDefinition> tools,
            String model, Map<String, Object> options, boolean stream) throws Exception {
        ObjectNode body = builder.buildRequestBody(messages, tools, model, options);
        if (stream) {
            body.put("stream", true);
            body.putObject("stream_options").put("include_usage", true);
        }
        return body;
    }
    public LLMResponse parseResponse(String body) throws IOException {
        LLMResponse result = parser.parseResponse(body);
        result.setProtocol(protocol());
        return result;
    }
    public LLMResponse parseStreamResponse(BufferedSource source, LLMProvider.StreamCallback callback,
            String requestId, String physicalAttemptId) throws IOException {
        LLMResponse result = parser.parseStreamResponse(source, callback, requestId, physicalAttemptId);
        result.setProtocol(protocol());
        return result;
    }
}
