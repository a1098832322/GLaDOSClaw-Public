package com.zl.ai.gladosclaw.execution;

import java.util.concurrent.TimeUnit;

/** 30-second capability cache; refresh is explicit and safe for Desktop's retry button. */
public final class ExecutionEnvironmentRegistry {
    private static final long CACHE_NANOS = TimeUnit.SECONDS.toNanos(30);
    private volatile ExecutionEnvironmentSnapshot cached;
    private volatile long cachedAt;
    private volatile String cachedWorkspace = "";
    private volatile boolean cachedProbeDistroCapabilities;

    public ExecutionEnvironmentSnapshot get(String workspace) {
        return get(workspace, false, false);
    }

    public synchronized ExecutionEnvironmentSnapshot get(String workspace, boolean refresh,
                                                          boolean probeDistroCapabilities) {
        boolean sameRequest = java.util.Objects.equals(cachedWorkspace, workspace == null ? "" : workspace)
                && cachedProbeDistroCapabilities == probeDistroCapabilities;
        if (!refresh && sameRequest && cached != null && System.nanoTime() - cachedAt < CACHE_NANOS) return cached;
        cached = ExecutionEnvironmentDetector.detect(workspace, probeDistroCapabilities);
        cachedAt = System.nanoTime();
        cachedWorkspace = workspace == null ? "" : workspace;
        cachedProbeDistroCapabilities = probeDistroCapabilities;
        return cached;
    }

    public ExecutionEnvironmentSnapshot refresh(String workspace, boolean probeDistroCapabilities) {
        return get(workspace, true, probeDistroCapabilities);
    }
}
