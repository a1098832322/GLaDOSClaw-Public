package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Maps local history without uploading files or granting upstream tools any capabilities. */
public final class ResponsesRequestBuilder {
    private final ObjectMapper mapper;
    private final LLMRequestBuilder contentBuilder;
    private final boolean supportsReasoning;
    private final boolean stateful;
    public ResponsesRequestBuilder(ObjectMapper mapper, boolean supportsReasoning) {
        this(mapper, supportsReasoning, false);
    }
    public ResponsesRequestBuilder(ObjectMapper mapper, boolean supportsReasoning, boolean stateful) {
        this.stateful = stateful;
        this.mapper = mapper;
        this.contentBuilder = new LLMRequestBuilder(mapper);
        this.supportsReasoning = supportsReasoning;
    }
    public ObjectNode build(List<Message> messages, List<ToolDefinition> tools, String model,
                            Map<String, Object> originalOptions, boolean stream) throws Exception {
        messages = com.zl.ai.gladosclaw.agent.ToolCallPairing.repair(messages);
        Map<String, Object> options = RequestParameterFilter.options(originalOptions);
        if (options == null) options = Map.of();
        ObjectNode body = mapper.createObjectNode().put("model", model).put("stream", stream).put("store", stateful);
        ArrayNode input = body.putArray("input");
        List<String> instructions = new ArrayList<>();
        Map<String, String> callIds = new HashMap<>();
        for (Message message : messages) {
            if (message.getToolCalls() != null) for (ToolCall call : message.getToolCalls()) {
                callIds.put(call.getId(), call.getCallId());
            }
        }
        for (Message message : messages) {
            String role = message.getRole();
            if ("system".equals(role)) {
                if (message.getContent() != null) instructions.add(message.getContent());
                continue;
            }
            if ("tool".equals(role)) {
                String id = message.getToolCallId();
                if (id == null || id.isBlank()) throw new IllegalArgumentException("工具结果缺少调用 ID");
                input.addObject().put("type", "function_call_output")
                        .put("call_id", callIds.getOrDefault(id, id))
                        .put("output", message.getContent() == null ? "" : message.getContent());
                continue;
            }
            if (!Set.of("user", "assistant", "developer").contains(role)) {
                throw new IllegalArgumentException("Responses 不支持该消息角色");
            }
            // Reuse the established attachment reader and validation; only translate content blocks.
            ObjectNode chatMessage = contentBuilder.buildMessageNode(message);
            JsonNode content = chatMessage.path("content");
            if (!content.isMissingNode() && !content.isNull() && !(content.isTextual() && content.asText().isEmpty())) {
                ObjectNode item = input.addObject().put("type", "message").put("role", role);
                if (content.isTextual()) item.put("content", content.asText());
                else {
                    ArrayNode parts = item.putArray("content");
                    for (JsonNode part : content) {
                        switch (part.path("type").asText()) {
                            case "text" -> parts.addObject().put("type", "input_text").put("text", part.path("text").asText());
                            case "image_url" -> {
                                ObjectNode image = parts.addObject().put("type", "input_image")
                                        .put("image_url", part.path("image_url").path("url").asText());
                                if (part.path("image_url").has("detail")) image.set("detail", part.path("image_url").get("detail"));
                            }
                            default -> throw new IllegalArgumentException("Responses 不支持该附件类型");
                        }
                    }
                }
            }
            if (message.getToolCalls() != null) for (ToolCall call : message.getToolCalls()) {
                input.addObject().put("type", "function_call").put("call_id", call.getCallId())
                        .put("name", call.getName()).put("arguments", mapper.writeValueAsString(
                                call.getArguments() == null ? Map.of() : call.getArguments()));
            }
        }
        if (!instructions.isEmpty()) body.put("instructions", String.join("\n\n", instructions));
        if (tools != null && !tools.isEmpty()) {
            ArrayNode target = body.putArray("tools");
            for (ToolDefinition tool : tools) {
                if (!"function".equals(tool.getType()) || tool.getFunction() == null) {
                    throw new IllegalArgumentException("Responses 仅允许本地注册的 function 工具");
                }
                target.addObject().put("type", "function").put("name", tool.getFunction().getName())
                        .put("description", tool.getFunction().getDescription())
                        // Preserve existing optional schemas; do not let Responses impose strict schemas by default.
                        .put("strict", false).set("parameters", mapper.valueToTree(tool.getFunction().getParameters()));
            }
            body.put("tool_choice", "auto");
        }
        Object max = options.getOrDefault("max_output_tokens", options.get("max_tokens"));
        if (max instanceof Number number) body.put("max_output_tokens", number.intValue());
        if (options.get("temperature") instanceof Number number) body.put("temperature", number.doubleValue());
        if (options.get("parallel_tool_calls") instanceof Boolean parallel) body.put("parallel_tool_calls", parallel);
        if (options.get("prompt_cache_key") instanceof String key && !key.isBlank()) body.put("prompt_cache_key", key);
        if (supportsReasoning && options.get("reasoning_effort") instanceof String effort && !effort.isBlank()) {
            body.putObject("reasoning").put("effort", effort);
        }
        RequestParameterFilter.apply(body, originalOptions);
        return body;
    }
}
