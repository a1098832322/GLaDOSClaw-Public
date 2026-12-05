package com.zl.ai.gladosclaw.config;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Global defaults for capability packs; applies to every channel, including BOT/cron. */
public class CapabilityPacksConfig {
    private List<String> defaults = new ArrayList<>();
    private List<String> dismissed = new ArrayList<>();

    public List<String> getDefaults() {
        return defaults == null ? List.of() : List.copyOf(defaults);
    }

    public void setDefaults(List<String> values) {
        defaults = normalized(values);
    }

    /** Pack ids for which the local user selected "never recommend". */
    public List<String> getDismissed() {
        return dismissed == null ? List.of() : List.copyOf(dismissed);
    }

    public void setDismissed(List<String> values) {
        dismissed = normalized(values);
    }

    private static List<String> normalized(List<String> values) {
        if (values == null) return new ArrayList<>();
        return new ArrayList<>(new LinkedHashSet<>(values.stream()
                .filter(value -> value != null && value.matches("[a-z0-9-]{2,32}"))
                .toList()));
    }
}
