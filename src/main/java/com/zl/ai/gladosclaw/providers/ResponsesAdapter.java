package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okio.BufferedSource;
import java.io.IOException;
import java.util.*;

public final class ResponsesAdapter implements LLMProtocolAdapter {
    private final ResponsesRequestBuilder builder;
    private final ResponsesResponseParser parser;
    private final ResponsesStreamParser streamParser;
    public ResponsesAdapter(ObjectMapper mapper, boolean reasoning) {
        this(mapper, reasoning, false);
    }
    public ResponsesAdapter(ObjectMapper mapper, boolean reasoning, boolean stateful) {
        builder = new ResponsesRequestBuilder(mapper, reasoning, stateful);
        parser = new ResponsesResponseParser(mapper);
        streamParser = new ResponsesStreamParser(mapper);
    }
    public LLMProtocol protocol() { return LLMProtocol.RESPONSES; }
    public String endpointPath() { return "/responses"; }
    public ProtocolCapabilities capabilities() {
        return new ProtocolCapabilities(true, true, true, true, false);
    }
    public ObjectNode buildRequestBody(List<Message> messages, List<ToolDefinition> tools, String model,
            Map<String, Object> options, boolean stream) throws Exception {
        return builder.build(messages, tools, model, options, stream);
    }
    public LLMResponse parseResponse(String body) throws IOException { return parser.parse(body); }
    public LLMResponse parseStreamResponse(BufferedSource source, LLMProvider.StreamCallback callback,
            String requestId, String physicalAttemptId) throws IOException { return streamParser.parse(source, callback); }
}
