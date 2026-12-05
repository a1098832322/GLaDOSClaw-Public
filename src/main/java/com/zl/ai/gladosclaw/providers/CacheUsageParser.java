package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/** Shared cache evidence parser. Paths are allowlisted and never contain response data. */
public final class CacheUsageParser {
    public enum Format { CHAT_COMPLETIONS, RESPONSES, ANTHROPIC, GEMINI, GEMINI_SDK }
    private CacheUsageParser() {}

    public static CacheUsage parse(JsonNode usage, Format format, Integer inputTokens) {
        if (usage == null || usage.isNull() || usage.isMissingNode()) return CacheUsage.unknown();
        if (!usage.isObject()) return new CacheUsage(CacheUsage.Status.UNKNOWN, null, null, null, null,
                List.of(format == Format.GEMINI ? "usageMetadata" : "usage"), CacheUsage.SourceType.PROVIDER_USAGE, true);
        var p = new Reader(usage, format == Format.GEMINI ? "usageMetadata" : "usage");
        String inputField = switch (format) {
            case CHAT_COMPLETIONS -> "prompt_tokens";
            case RESPONSES, ANTHROPIC -> "input_tokens";
            case GEMINI -> "promptTokenCount";
            case GEMINI_SDK -> "input_tokens";
        };
        JsonNode inputNode = usage.get(inputField);
        if (inputNode != null && (!inputNode.isIntegralNumber() || !inputNode.canConvertToInt() || inputNode.intValue() < 0)) {
            p.paths.add(p.prefix + "." + inputField);
            p.error = true;
        }
        Integer hit;
        Integer miss = null;
        Integer creation = null;
        boolean deepSeek = false;
        switch (format) {
            case RESPONSES -> hit = p.value("input_tokens_details.cached_tokens");
            case CHAT_COMPLETIONS -> {
                Integer standard = p.value("prompt_tokens_details.cached_tokens");
                Integer deep = p.value("prompt_cache_hit_tokens");
                miss = p.value("prompt_cache_miss_tokens");
                creation = p.value("prompt_tokens_details.cache_creation_input_tokens");
                Integer topCreation = p.value("cache_creation_input_tokens");
                if (creation != null && topCreation != null && !creation.equals(topCreation)) p.error = true;
                if (creation == null) creation = topCreation;
                if (standard != null && deep != null && !standard.equals(deep)) p.error = true;
                hit = standard != null ? standard : deep;
                deepSeek = standard == null && (deep != null || miss != null);
            }
            case ANTHROPIC -> {
                hit = p.value("cache_read_input_tokens");
                creation = p.value("cache_creation_input_tokens");
            }
            case GEMINI -> hit = p.value("cachedContentTokenCount");
            case GEMINI_SDK -> hit = p.value("total_cached_tokens");
            default -> throw new IllegalArgumentException("Unknown cache format");
        }
        if (inputTokens != null && inputTokens >= 0) {
            if (hit != null && hit > inputTokens || miss != null && miss > inputTokens
                    || hit != null && miss != null && (long) hit + miss > inputTokens) p.error = true;
        }
        CacheUsage.SourceType source = p.paths.isEmpty() ? CacheUsage.SourceType.NONE
                : format == Format.GEMINI_SDK ? CacheUsage.SourceType.SDK_USAGE : CacheUsage.SourceType.PROVIDER_USAGE;
        if (p.error) return new CacheUsage(CacheUsage.Status.UNKNOWN, null, null, null, null, p.paths, source, true);
        CacheUsage.Status status = hit == null ? CacheUsage.Status.UNKNOWN : hit > 0 ? CacheUsage.Status.HIT
                : deepSeek && miss == null ? CacheUsage.Status.UNKNOWN : CacheUsage.Status.MISS;
        return new CacheUsage(status, hit, miss, creation, null, p.paths, source, false);
    }

    private static final class Reader {
        final JsonNode root;
        final String prefix;
        final List<String> paths = new ArrayList<>();
        boolean error;
        Reader(JsonNode root, String prefix) { this.root = root; this.prefix = prefix; }
        Integer value(String path) {
            JsonNode current = root;
            for (String part : path.split("\\.")) {
                if (current == null || current.isMissingNode() || current.isNull()) return null;
                if (!current.isObject()) { paths.add(prefix + "." + path); error = true; return null; }
                current = current.get(part);
            }
            if (current == null) return null;
            paths.add(prefix + "." + path);
            if (!current.isIntegralNumber() || !current.canConvertToInt() || current.intValue() < 0) {
                error = true;
                return null;
            }
            return current.intValue();
        }
    }
}
