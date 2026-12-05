package com.zl.ai.gladosclaw.memory;

/** Session class used to decide whether derived memory may be promoted. */
public enum MemorySessionKind {
    INTERACTIVE,
    CRON,
    HEARTBEAT,
    SUBAGENT,
    UNKNOWN;

    public static MemorySessionKind fromSessionKey(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) return UNKNOWN;
        String key = sessionKey.toLowerCase(java.util.Locale.ROOT);
        if (key.startsWith("cron-") || key.startsWith("cron:")) return CRON;
        if (key.startsWith("heartbeat:") || key.startsWith("heartbeat-")) return HEARTBEAT;
        if (key.startsWith("subagent:") || key.startsWith("subagent-")) return SUBAGENT;
        if (key.startsWith("web:") || key.startsWith("cli:") || key.startsWith("telegram:")
                || key.startsWith("discord:") || key.startsWith("channel:")) return INTERACTIVE;
        return UNKNOWN;
    }
}
