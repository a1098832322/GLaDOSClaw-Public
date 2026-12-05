package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.node.ObjectNode;
import okio.BufferedSource;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Pure wire mapping. Adapters neither execute tools nor retry HTTP requests. */
public interface LLMProtocolAdapter {
    LLMProtocol protocol();
    String endpointPath();
    ObjectNode buildRequestBody(List<Message> messages, List<ToolDefinition> tools, String model,
                                Map<String, Object> options, boolean stream) throws Exception;
    LLMResponse parseResponse(String body) throws IOException;
    LLMResponse parseStreamResponse(BufferedSource source, LLMProvider.StreamCallback callback,
                                    String requestId, String physicalAttemptId) throws IOException;
    ProtocolCapabilities capabilities();
}
