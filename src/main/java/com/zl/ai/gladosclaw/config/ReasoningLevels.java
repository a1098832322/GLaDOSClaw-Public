package com.zl.ai.gladosclaw.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Normalizes user-facing reasoning levels without assuming every model has the same set. */
public final class ReasoningLevels {
    public static final String DEFAULT = "medium";
    public static final String BINARY = "default";

    private static final Pattern VALID_LEVEL = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");

    private ReasoningLevels() {
    }

    public static String normalize(String value) {
        if (value == null || value.isBlank()) return "";
        String normalized = value.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        return VALID_LEVEL.matcher(normalized).matches() ? normalized : "";
    }

    public static List<String> normalize(Collection<String> values) {
        if (values == null || values.isEmpty()) return List.of();
        Set<String> normalized = new LinkedHashSet<>();
        for (String value : values) {
            String level = normalize(value);
            if (!level.isBlank()) normalized.add(level);
        }
        return List.copyOf(normalized);
    }

    /** Returns conservative protocol defaults; model configuration may override them explicitly. */
    public static List<String> defaults(ReasoningProtocol protocol) {
        if (protocol == null) return List.of();
        return switch (protocol) {
            case REASONING_EFFORT -> List.of("low", "medium", "high");
            case ENABLE_THINKING, THINKING_OBJECT -> List.of(BINARY);
            case NONE -> List.of();
        };
    }

    public static String choose(List<String> supported, String requested, String configuredDefault) {
        if (supported == null || supported.isEmpty()) return "";
        String requestedLevel = normalize(requested);
        if (supported.contains(requestedLevel)) return requestedLevel;
        String defaultLevel = normalize(configuredDefault);
        if (supported.contains(defaultLevel)) return defaultLevel;
        return supported.get(0);
    }

    public static ArrayList<String> mutableCopy(Collection<String> values) {
        return new ArrayList<>(normalize(values));
    }
}
