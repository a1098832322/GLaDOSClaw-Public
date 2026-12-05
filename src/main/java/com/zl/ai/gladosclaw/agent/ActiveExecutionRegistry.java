package com.zl.ai.gladosclaw.agent;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Tracks the executor currently serving each session so cancellation stays session-scoped. */
final class ActiveExecutionRegistry {
    private static final String DEFAULT_SESSION = "default";

    private final ConcurrentHashMap<String, ReActExecutor> active = new ConcurrentHashMap<>();

    Registration register(String sessionKey, ReActExecutor executor) {
        String key = normalize(sessionKey);
        active.put(key, executor);
        return () -> active.remove(key, executor);
    }

    boolean abort(String sessionKey) {
        ReActExecutor executor = active.get(normalize(sessionKey));
        if (executor == null) return false;
        executor.abort();
        return true;
    }

    boolean abortOnlyActiveExecution() {
        if (active.size() != 1) return false;
        for (ReActExecutor executor : active.values()) {
            executor.abort();
            return true;
        }
        return false;
    }

    String rootExecutionId(String sessionKey) {
        ReActExecutor executor = active.get(normalize(sessionKey));
        return executor == null ? null : executor.getExecutionId();
    }

    String rootExecutionIdOnlyActiveExecution() {
        if (active.size() != 1) return null;
        for (ReActExecutor executor : active.values()) return executor.getExecutionId();
        return null;
    }

    boolean isRunning(String sessionKey) {
        ReActExecutor executor = active.get(normalize(sessionKey));
        return executor != null && executor.isRunning();
    }

    boolean hasActiveExecution() {
        return active.values().stream().anyMatch(ReActExecutor::isRunning);
    }

    private static String normalize(String sessionKey) {
        return sessionKey == null || sessionKey.isBlank() ? DEFAULT_SESSION : sessionKey;
    }

    @FunctionalInterface
    interface Registration extends AutoCloseable {
        @Override
        void close();
    }
}
