package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Only optional generation parameters may be omitted; routing and security fields are protected. */
public final class RequestParameterFilter {
    private static final Set<String> ALLOWED = Set.of("temperature", "top_p", "max_tokens",
            "max_completion_tokens", "max_output_tokens", "reasoning_effort", "reasoning",
            "enable_thinking", "thinking", "tool_choice", "parallel_tool_calls", "prompt_cache_key");
    private RequestParameterFilter() { }
    public static boolean isSupported(String name) { return name != null && ALLOWED.contains(name); }
    public static Map<String, Object> options(Map<String, Object> options) {
        if (options == null || !(options.get("unsupported_params") instanceof Collection<?> blocked)
                || blocked.isEmpty()) return options;
        Map<String, Object> result = new LinkedHashMap<>(options);
        for (Object name : blocked) if (name instanceof String key && isSupported(key)) {
            result.remove(key);
            if (key.equals("reasoning") || key.equals("reasoning_effort")) {
                result.remove("reasoning_effort"); result.remove("reasoning");
            }
        }
        return result;
    }
    public static void apply(ObjectNode body, Map<String, Object> options) {
        if (options == null || !(options.get("unsupported_params") instanceof Collection<?> blocked)) return;
        for (Object name : blocked) if (name instanceof String key && isSupported(key)) {
            body.remove(key);
            if (key.equals("max_tokens")) {
                body.remove("max_completion_tokens"); body.remove("max_output_tokens");
            }
            if (key.equals("reasoning_effort")) body.remove("reasoning");
        }
    }
}
