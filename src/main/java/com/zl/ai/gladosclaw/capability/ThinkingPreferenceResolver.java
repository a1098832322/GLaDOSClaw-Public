package com.zl.ai.gladosclaw.capability;

import com.zl.ai.gladosclaw.config.ReasoningLevels;
import com.zl.ai.gladosclaw.config.ReasoningProtocol;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Applies pack reasoning suggestions without changing the selected model/provider. */
public final class ThinkingPreferenceResolver {
    private static final List<String> ORDER = List.of("minimal", "low", "medium", "high", "xhigh", "max");

    private ThinkingPreferenceResolver() {}

    public record Suggestion(boolean enabled, String level, String source) {
        public Suggestion {
            level = ReasoningLevels.normalize(level);
            source = source == null ? "" : source;
        }
    }

    /** Highest requested level wins. Ties use pack id to keep the result deterministic. */
    public static Suggestion highest(List<CapabilityPack.Loaded> packs) {
        if (packs == null) return null;
        return packs.stream()
                .filter(pack -> pack.manifest().getPreferences() != null
                        && pack.manifest().getPreferences().getThinking() != null)
                .map(pack -> new Candidate(rank(pack.manifest().getPreferences().getThinking().getLevel()),
                        pack.manifest().getId(), ReasoningLevels.normalize(
                        pack.manifest().getPreferences().getThinking().getLevel())))
                .filter(candidate -> candidate.rank >= 0)
                .max(Comparator.comparingInt(Candidate::rank).thenComparing(Candidate::id))
                .map(candidate -> new Suggestion(candidate.rank >= rank("medium"),
                        candidate.level, "pack:" + candidate.id))
                .orElse(null);
    }

    /** Returns a model-compatible selection, or null when the active model cannot honor it. */
    public static Suggestion forModel(Suggestion suggestion, ReasoningProtocol protocol, List<String> supportedLevels) {
        if (suggestion == null || protocol == null || protocol == ReasoningProtocol.NONE) return null;
        if (protocol == ReasoningProtocol.ENABLE_THINKING || protocol == ReasoningProtocol.THINKING_OBJECT) {
            return suggestion.enabled() ? new Suggestion(true, "", suggestion.source()) : null;
        }
        if (protocol != ReasoningProtocol.REASONING_EFFORT) return null;
        List<String> levels = ReasoningLevels.normalize(supportedLevels);
        if (levels.isEmpty() || levels.stream().anyMatch(level -> rank(level) < 0)) return null;
        String effective = levels.stream().filter(level -> rank(level) <= rank(suggestion.level()))
                .max(Comparator.comparingInt(ThinkingPreferenceResolver::rank)).orElse(null);
        return effective == null ? null : new Suggestion(true, effective, suggestion.source());
    }

    public static Suggestion forModel(Suggestion suggestion, Map<String, Object> model) {
        if (model == null) return null;
        String protocol = String.valueOf(model.getOrDefault("thinkingProtocol", "none"));
        return forModel(suggestion, ReasoningProtocol.fromJson(protocol),
                model.get("thinkingLevels") instanceof List<?> values
                        ? values.stream().map(String::valueOf).toList() : List.of());
    }

    public static int rank(String level) { return ORDER.indexOf(ReasoningLevels.normalize(level)); }

    private record Candidate(int rank, String id, String level) {}
}
