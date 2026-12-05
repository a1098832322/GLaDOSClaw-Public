package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Optional context chaining, never a stream cursor. Local input must prove exact prefix equivalence.
 * Stores only hashes and opaque IDs; tools and failed responses invalidate the chain.
 */
final class ResponsesConversationState {
    private static final int MAX_ENTRIES = 256;
    private static final long TTL_MS = 10 * 60_000L;
    private record Route(String identity, String generation, long at) { }
    private record Completed(String generation, String responseId, List<String> prefix,
                             String properties, long at) { }
    record Context(String session, String generation, ObjectNode fullRequest, String previousResponseId) { }
    // Shared route generations invalidate saved IDs even when switching back to a cached Provider.
    private static final Map<String, Route> ROUTES = new LinkedHashMap<>();
    private final Map<String, Completed> completed = new LinkedHashMap<>();

    static synchronized String activate(String session, String route) {
        long now = System.currentTimeMillis();
        ROUTES.values().removeIf(value -> now - value.at() > TTL_MS);
        Route prior = ROUTES.get(session);
        if (prior == null || !prior.identity().equals(route)) {
            prior = new Route(route, UUID.randomUUID().toString(), now);
        } else prior = new Route(route, prior.generation(), now);
        ROUTES.put(session, prior);
        while (ROUTES.size() > MAX_ENTRIES) ROUTES.remove(ROUTES.keySet().iterator().next());
        return prior.generation();
    }
    synchronized Context prepare(ObjectNode body, String session, String generation, boolean enabled) {
        if (session == null) return null;
        long now = System.currentTimeMillis();
        completed.values().removeIf(value -> now - value.at() > TTL_MS);
        ObjectNode full = body.deepCopy();
        Completed prior = completed.get(session);
        if (!enabled || hasTools(body.path("input"))) {
            completed.remove(session);
            return new Context(session, generation, full, null);
        }
        if (prior == null || !prior.generation().equals(generation)
                || !prior.properties().equals(properties(body))) {
            completed.remove(session);
            return new Context(session, generation, full, null);
        }
        List<String> input = hashes(body.path("input"));
        if (input.size() <= prior.prefix().size()
                || !input.subList(0, prior.prefix().size()).equals(prior.prefix())) {
            completed.remove(session);
            return new Context(session, generation, full, null);
        }
        ArrayNode delta = body.arrayNode();
        for (int i = prior.prefix().size(); i < body.path("input").size(); i++) delta.add(body.path("input").get(i));
        body.set("input", delta);
        body.put("previous_response_id", prior.responseId());
        return new Context(session, generation, full, prior.responseId());
    }
    synchronized void commit(Context context, LLMResponse response, boolean enabled) {
        if (context == null) return;
        if (!enabled || response == null || response.hasToolCalls()
                || response.getResponseId() == null || !response.getResponseId().matches("[A-Za-z0-9_-]{1,160}")
                || hasTools(context.fullRequest().path("input"))) {
            completed.remove(context.session()); return;
        }
        List<String> prefix = new ArrayList<>(hashes(context.fullRequest().path("input")));
        ObjectNode assistant = context.fullRequest().objectNode().put("type", "message").put("role", "assistant")
                .put("content", response.getContent() == null ? "" : response.getContent());
        prefix.add(hash(assistant.toString()));
        completed.put(context.session(), new Completed(context.generation(), response.getResponseId(), prefix,
                properties(context.fullRequest()), System.currentTimeMillis()));
        while (completed.size() > MAX_ENTRIES) completed.remove(completed.keySet().iterator().next());
    }
    synchronized void invalidate(String session) { if (session != null) completed.remove(session); }
    synchronized void clear() { completed.clear(); }
    private static boolean hasTools(JsonNode input) {
        for (JsonNode item : input) if (Set.of("function_call", "function_call_output").contains(item.path("type").asText())) return true;
        return false;
    }
    private static List<String> hashes(JsonNode input) {
        List<String> values = new ArrayList<>();
        for (JsonNode item : input) values.add(hash(item.toString()));
        return values;
    }
    private static String properties(ObjectNode body) {
        ObjectNode properties = body.deepCopy();
        properties.remove(List.of("input", "previous_response_id", "stream"));
        return hash(properties.toString());
    }
    static String hash(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
