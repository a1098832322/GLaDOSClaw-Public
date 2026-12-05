package com.zl.ai.gladosclaw.runtime;

/** Thread-bound workspace selected for the current engineering attempt. */
public final class WorkspaceContext {
    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private WorkspaceContext() {}
    public static void set(String workspace) { if (workspace == null || workspace.isBlank()) CURRENT.remove(); else CURRENT.set(workspace); }
    public static String current() { return CURRENT.get(); }
    public static void clear() { CURRENT.remove(); }
}
