package com.zl.ai.gladosclaw.harness;

/** How team tasks behave when they request an already-held resource. */
public enum ResourceConflictPolicy {
    /** Reject the new task immediately. */
    REJECT,
    /** Keep the task queued until the resource is released. */
    QUEUE,
    /** Serialize all resource-bearing tasks in the same team. */
    SERIAL;

    public static ResourceConflictPolicy from(Object value) {
        if (value instanceof ResourceConflictPolicy policy) return policy;
        if (value == null) return REJECT;
        try {
            return valueOf(String.valueOf(value).trim().toUpperCase());
        } catch (IllegalArgumentException ignored) {
            return REJECT;
        }
    }
}
