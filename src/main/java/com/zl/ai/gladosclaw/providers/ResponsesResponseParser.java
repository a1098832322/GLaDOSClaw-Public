package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.util.*;

public final class ResponsesResponseParser {
    private final ObjectMapper mapper;
    public ResponsesResponseParser(ObjectMapper mapper) { this.mapper = mapper; }
    public LLMResponse parse(String body) throws IOException { return parse(mapper.readTree(body)); }
    public LLMResponse parse(JsonNode root) throws IOException {
        if (root == null || !root.isObject()) throw new IOException("Expected Responses object");
        String status = root.path("status").asText();
        if (!"completed".equals(status)) {
            if (Set.of("failed", "incomplete", "cancelled").contains(status)) {
                JsonNode error = root.path("error");
                String reason = root.path("incomplete_details").path("reason").asText(null);
                if (reason != null && !Set.of("max_output_tokens", "content_filter").contains(reason)) reason = "unknown";
                throw new LLMStreamException("incomplete".equals(status) ? LLMStreamException.Kind.INCOMPLETE
                        : LLMStreamException.Kind.UPSTREAM_ERROR, "Responses did not complete", null,
                        error.path("code").asText(null), error.path("type").asText(null),
                        StreamProgressSnapshot.empty(), null)
                        .withResponseMetadata(root.path("id").asText(null), status, reason);
            }
            throw new IOException("Responses response is not completed");
        }
        if (!root.path("output").isArray() || root.path("output").isEmpty()) {
            throw new IOException("Responses output missing or empty");
        }
        LLMResponse result = new LLMResponse();
        result.setProtocol(LLMProtocol.RESPONSES);
        result.setResponseId(root.path("id").asText(null));
        result.setStatus(status);
        result.setUsage(usage(root.get("usage")));
        StringBuilder text = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        boolean recognized = false;
        for (JsonNode item : root.path("output")) {
            switch (item.path("type").asText()) {
                case "message" -> {
                    if (!item.path("content").isArray()) throw new IOException("Responses message content missing");
                    for (JsonNode part : item.path("content")) {
                        if ("output_text".equals(part.path("type").asText())) {
                            text.append(part.path("text").asText()); recognized = true;
                        } else if ("refusal".equals(part.path("type").asText())) {
                            text.append(part.path("refusal").asText()); recognized = true;
                        }
                    }
                }
                case "function_call" -> {
                    ToolCall call = toolCall(item);
                    if (!ids.add(call.getCallId())) throw new IOException("Duplicate Responses call_id");
                    calls.add(call); recognized = true;
                }
                case "reasoning" -> { /* Opaque reasoning is never exposed or persisted. */ }
                default -> throw new IOException("Unsupported Responses output item");
            }
        }
        if (!recognized) throw new IOException("Responses has no supported output");
        result.setContent(text.toString());
        if (!calls.isEmpty()) result.setToolCalls(calls);
        result.setFinishReason(calls.isEmpty() ? "stop" : "tool_calls");
        return result;
    }
    ToolCall toolCall(JsonNode item) throws IOException {
        if (item.has("status") && !"completed".equals(item.path("status").asText())) {
            throw new IOException("Responses function call is incomplete");
        }
        String callId = item.path("call_id").asText();
        String name = item.path("name").asText();
        if (callId.isBlank() || name.isBlank()) throw new IOException("Responses function call missing identity");
        JsonNode args = mapper.readTree(item.path("arguments").asText());
        if (args == null || !args.isObject()) throw new IOException("Responses function arguments must be a JSON object");
        ToolCall call = new ToolCall(item.path("id").asText(callId), name,
                mapper.convertValue(args, new TypeReference<Map<String, Object>>() { }));
        call.setCallId(callId);
        return call;
    }
    static LLMResponse.UsageInfo usage(JsonNode usage) {
        if (usage == null || usage.isNull()) return null;
        int input = nonNegativeInt(usage.path("input_tokens"));
        int output = nonNegativeInt(usage.path("output_tokens"));
        JsonNode totalNode = usage.path("total_tokens");
        int total = totalNode.isIntegralNumber() && totalNode.canConvertToInt() && totalNode.intValue() >= 0
                ? totalNode.intValue() : (int) Math.min(Integer.MAX_VALUE, (long) input + output);
        LLMResponse.UsageInfo result = new LLMResponse.UsageInfo(input, output, total);
        result.setPromptTokensReported(usage.path("input_tokens").isIntegralNumber() && usage.path("input_tokens").canConvertToInt() && usage.path("input_tokens").intValue() >= 0);
        result.setCompletionTokensReported(usage.path("output_tokens").isIntegralNumber() && usage.path("output_tokens").canConvertToInt() && usage.path("output_tokens").intValue() >= 0);
        var cache = CacheUsageParser.parse(usage, CacheUsageParser.Format.RESPONSES,
                usage.path("input_tokens").isIntegralNumber() ? input : null);
        result.setCacheUsage(cache);
        result.setCachedTokens(cache.cacheStatus() == CacheUsage.Status.UNKNOWN ? null : cache.cachedInputTokens());
        return result;
    }
    private static int nonNegativeInt(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0 ? value.intValue() : 0;
    }
}
