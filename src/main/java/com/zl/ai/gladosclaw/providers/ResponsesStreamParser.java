package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okio.BufferedSource;
import java.io.IOException;
import java.util.*;

/** Per-attempt SSE state. response.completed is the only successful terminal event. */
public final class ResponsesStreamParser {
    private final ObjectMapper mapper;
    private final ResponsesResponseParser parser;
    public ResponsesStreamParser(ObjectMapper mapper) {
        this.mapper = mapper; this.parser = new ResponsesResponseParser(mapper);
    }
    public LLMResponse parse(BufferedSource source, LLMProvider.StreamCallback callback) throws IOException {
        State state = new State(callback);
        String event = "";
        StringBuilder data = new StringBuilder();
        try {
            String line;
            while ((line = source.readUtf8Line()) != null) {
                state.bytes += line.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 1;
                state.lastActivity = System.currentTimeMillis();
                if (line.isEmpty()) {
                    if (!data.isEmpty()) {
                        LLMResponse result = state.accept(event, data.toString());
                        if (result != null) return result; // Do not read again after the official terminal event.
                    }
                    data.setLength(0); event = "";
                } else if (line.startsWith("event:")) event = line.substring(6).trim();
                else if (line.startsWith("data:")) {
                    if (!data.isEmpty()) data.append('\n');
                    String value = line.substring(5);
                    data.append(value.startsWith(" ") ? value.substring(1) : value);
                    if (data.length() > 4 * 1024 * 1024) throw state.failure(LLMStreamException.Kind.CHUNK_PARSE,
                            "Responses event exceeds size limit", null, null);
                }
            }
            if (!data.isEmpty()) {
                LLMResponse result = state.accept(event, data.toString());
                if (result != null) return result;
            }
            throw state.failure(LLMStreamException.Kind.INCOMPLETE, "Responses stream ended before response.completed", null, null);
        } catch (LLMStreamException e) { throw e; }
        catch (IOException e) {
            throw state.failure(LLMStreamException.Kind.TRANSPORT, "Responses transport interrupted", e, null);
        }
    }
    private final class State {
        final LLMProvider.StreamCallback callback;
        final StringBuilder text = new StringBuilder();
        final Map<String, ObjectNode> calls = new LinkedHashMap<>();
        final Map<String, StringBuilder> arguments = new HashMap<>();
        final Map<String, String> indexIds = new HashMap<>();
        final Map<String, String> summaries = new HashMap<>();
        String responseId;
        int chunks;
        long thinkingLength, bytes, lastActivity;
        boolean toolStarted;
        State(LLMProvider.StreamCallback callback) { this.callback = callback; }
        LLMStreamException failure(LLMStreamException.Kind kind, String message, Throwable cause, JsonNode error) {
            String origin = switch (kind) {
                case TRANSPORT -> StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT;
                case CHUNK_PARSE -> StreamProgressSnapshot.ORIGIN_LOCAL_PARSE;
                default -> StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD;
            };
            StreamProgressSnapshot snapshot = new StreamProgressSnapshot(chunks, text.length(), thinkingLength,
                    toolStarted, false, origin, lastActivity, false, bytes, lastActivity);
            if (kind == LLMStreamException.Kind.UPSTREAM_ERROR && thinkingLength > 0
                    && text.isEmpty() && !toolStarted) {
                // Responses provider errors after streamed thinking are not replay-safe: the
                // provider may already have committed a response even without visible text.
                snapshot = snapshot.withReplaySafety(false);
            }
            return new LLMStreamException(kind, message, cause,
                    error == null ? null : error.path("code").asText(null),
                    error == null ? null : error.path("type").asText(null), snapshot, null,
                    error == null ? null : error.path("message").isTextual()
                            ? error.path("message").asText() : error.toString())
                    .withResponseMetadata(responseId, null, null);
        }
        LLMResponse accept(String event, String data) throws IOException {
            chunks++;
            if ("[DONE]".equals(data)) throw failure(LLMStreamException.Kind.INCOMPLETE,
                    "Responses requires response.completed", null, null);
            JsonNode node;
            try { node = mapper.readTree(data); }
            catch (IOException e) { throw failure(LLMStreamException.Kind.CHUNK_PARSE, "Invalid Responses event JSON", e, null); }
            if (node == null || !node.isObject()) throw failure(LLMStreamException.Kind.CHUNK_PARSE,
                    "Invalid Responses event", null, null);
            String type = node.path("type").asText(event);
            if (!event.isBlank() && !type.equals(event)) throw failure(LLMStreamException.Kind.CHUNK_PARSE,
                    "Responses event type mismatch", null, null);
            if (type.startsWith("response.function_call_arguments.")) toolStarted = true;
            switch (type) {
                case "response.created", "response.in_progress" -> {
                    String id = node.path("response").path("id").asText();
                    if (!id.isBlank()) {
                        if (responseId != null && !responseId.equals(id)) throw failure(LLMStreamException.Kind.CHUNK_PARSE,
                                "Responses identity changed within stream", null, null);
                        responseId = id;
                    }
                }
                case "response.output_text.delta", "response.refusal.delta" -> emitText(node.path("delta").asText());
                case "response.output_text.done", "response.refusal.done" -> {
                    // Full text is reconciled using response.completed (multiple content parts are legal).
                }
                case "response.reasoning_summary_text.delta", "response.reasoning_summary_text.done" -> {
                    String key = node.path("output_index").asText() + ":" + node.path("summary_index").asText();
                    String prior = summaries.getOrDefault(key, "");
                    String delta = node.path(type.endsWith(".delta") ? "delta" : "text").asText();
                    if (type.endsWith(".done")) {
                        if (!delta.startsWith(prior)) throw failure(LLMStreamException.Kind.CHUNK_PARSE,
                                "Responses summary mismatch", null, null);
                        delta = delta.substring(prior.length());
                    }
                    summaries.put(key, prior + delta);
                    thinkingLength += delta.length();
                    if (!delta.isEmpty() && callback instanceof LLMProvider.EnhancedStreamCallback enhanced) {
                        enhanced.onEvent(StreamEvent.thinking(delta));
                    }
                }
                case "response.reasoning_summary_part.added", "response.reasoning_summary_part.done" -> {
                    JsonNode part = node.path("part");
                    if ("summary_text".equals(part.path("type").asText())) {
                        String key = node.path("output_index").asText() + ":" + node.path("summary_index").asText();
                        String prior = summaries.getOrDefault(key, "");
                        String full = part.path("text").asText();
                        if (full.startsWith(prior)) {
                            String delta = full.substring(prior.length());
                            summaries.put(key, full); thinkingLength += delta.length();
                            if (!delta.isEmpty() && callback instanceof LLMProvider.EnhancedStreamCallback enhanced) {
                                enhanced.onEvent(StreamEvent.thinking(delta));
                            }
                        } else if (!full.isEmpty()) throw failure(LLMStreamException.Kind.CHUNK_PARSE,
                                "Responses summary part mismatch", null, null);
                    }
                }
                case "response.output_item.added", "response.output_item.done" -> {
                    JsonNode item = node.path("item");
                    String itemType = item.path("type").asText();
                    if ("function_call".equals(itemType)) {
                        toolStarted = true;
                        String id = item.path("id").asText();
                        if (id.isBlank()) throw failure(LLMStreamException.Kind.CHUNK_PARSE,
                                "Responses tool item missing id", null, null);
                        indexIds.put(node.path("output_index").asText(), id);
                        ObjectNode call = calls.computeIfAbsent(id, ignored -> mapper.createObjectNode());
                        if (call.has("call_id") && item.has("call_id")
                                && !call.path("call_id").equals(item.path("call_id"))) {
                            throw failure(LLMStreamException.Kind.CHUNK_PARSE, "Responses call identity changed", null, null);
                        }
                        call.setAll((ObjectNode) item);
                        String full = item.path("arguments").asText();
                        if (!full.isEmpty()) reconcileArguments(id, full);
                        if (type.endsWith(".done")) validateTool(call, id);
                    } else if (!Set.of("message", "reasoning").contains(itemType)) {
                        throw failure(LLMStreamException.Kind.CHUNK_PARSE, "Unsupported Responses output item", null, null);
                    }
                }
                case "response.function_call_arguments.delta", "response.function_call_arguments.done" -> {
                    String id = node.path("item_id").asText(indexIds.get(node.path("output_index").asText()));
                    if (id == null || id.isBlank()) throw failure(LLMStreamException.Kind.CHUNK_PARSE,
                            "Responses arguments missing item identity", null, null);
                    if (type.endsWith(".delta")) arguments.computeIfAbsent(id, ignored -> new StringBuilder())
                            .append(node.path("delta").asText());
                    else {
                        String full = node.path("arguments").asText();
                        reconcileArguments(id, full);
                        try {
                            JsonNode parsed = mapper.readTree(full);
                            if (parsed == null || !parsed.isObject()) throw new IOException("Arguments must be an object");
                        } catch (IOException e) {
                            throw failure(LLMStreamException.Kind.CHUNK_PARSE, "Invalid completed function arguments", e, null);
                        }
                    }
                }
                case "response.completed" -> {
                    JsonNode response = node.path("response");
                    for (JsonNode item : response.path("output")) {
                        if ("function_call".equals(item.path("type").asText())) toolStarted = true;
                    }
                    if (responseId != null && !responseId.equals(response.path("id").asText())) {
                        throw failure(LLMStreamException.Kind.CHUNK_PARSE, "Responses completed identity mismatch", null, null);
                    }
                    LLMResponse result;
                    try {
                        result = parser.parse(response);
                        Set<String> finalItems = new HashSet<>();
                        if (result.getToolCalls() != null) for (ToolCall call : result.getToolCalls()) finalItems.add(call.getId());
                        if (!finalItems.containsAll(calls.keySet()) || !finalItems.containsAll(arguments.keySet())) {
                            throw new IOException("Responses completed omitted a started tool call");
                        }
                        for (JsonNode item : response.path("output")) if ("function_call".equals(item.path("type").asText())) {
                            String id = item.path("id").asText(item.path("call_id").asText());
                            ObjectNode started = calls.get(id);
                            if (started != null && (!started.path("call_id").equals(item.path("call_id"))
                                    || !started.path("name").equals(item.path("name")))) {
                                throw new IOException("Responses completed changed function identity");
                            }
                            reconcileArguments(id, item.path("arguments").asText());
                        }
                    } catch (LLMStreamException e) { throw e; }
                    catch (IOException e) { throw failure(LLMStreamException.Kind.CHUNK_PARSE, "Invalid completed Responses payload", e, null); }
                    if (!result.getContent().startsWith(text.toString())) throw failure(LLMStreamException.Kind.CHUNK_PARSE,
                            "Responses completed text mismatch", null, null);
                    emitText(result.getContent().substring(text.length()));
                    return result;
                }
                case "response.failed", "error" -> throw failure(LLMStreamException.Kind.UPSTREAM_ERROR,
                        "Responses upstream failure", null, resolveErrorNode(node));
                case "response.incomplete" -> throw failure(LLMStreamException.Kind.INCOMPLETE,
                        "Responses incomplete", null, null).withResponseMetadata(
                                node.path("response").path("id").asText(responseId), "incomplete",
                                safeIncompleteReason(node.path("response").path("incomplete_details").path("reason").asText()));
                default -> {
                    if (node.hasNonNull("error")) throw failure(LLMStreamException.Kind.UPSTREAM_ERROR,
                            "Responses upstream failure", null, resolveErrorNode(node));
                    if (node.has("choices")) throw failure(LLMStreamException.Kind.CHUNK_PARSE,
                            "Expected Responses events, received Chat Completions", null, null);
                    // Structural content/summary part events contain no incremental output.
                }
            }
            return null;
        }
        void emitText(String delta) {
            if (delta.isEmpty()) return;
            text.append(delta);
            if (callback != null) callback.onChunk(delta);
        }
        void reconcileArguments(String id, String full) throws LLMStreamException {
            StringBuilder partial = arguments.computeIfAbsent(id, ignored -> new StringBuilder());
            if (!full.startsWith(partial.toString())) throw failure(LLMStreamException.Kind.CHUNK_PARSE,
                    "Responses function arguments mismatch", null, null);
            partial.setLength(0); partial.append(full);
        }
        void validateTool(ObjectNode call, String id) throws LLMStreamException {
            StringBuilder args = arguments.get(id);
            if (args != null) call.put("arguments", args.toString());
            try { parser.toolCall(call); }
            catch (IOException e) { throw failure(LLMStreamException.Kind.CHUNK_PARSE,
                    "Invalid Responses function arguments", e, null); }
        }
    }
    private static JsonNode resolveErrorNode(JsonNode node) {
        for (JsonNode candidate : new JsonNode[]{node.path("response").path("error"),
                node.path("error"), node.path("response"), node}) {
            if (candidate.isObject()) return candidate;
        }
        return null;
    }

    private static String safeIncompleteReason(String reason) {
        return Set.of("max_output_tokens", "content_filter").contains(reason) ? reason : "unknown";
    }
}
