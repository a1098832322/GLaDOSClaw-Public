package com.zl.ai.gladosclaw.agent;

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/** Executes different sessions concurrently while preserving FIFO execution per session. */
final class SessionExecutionScheduler implements AutoCloseable {
    private static final int MIN_WORKERS = 4;
    private static final int MAX_WORKERS = 32;

    private final ConcurrentHashMap<String, CompletableFuture<Void>> tails = new ConcurrentHashMap<>();
    private final ExecutorService workers;

    SessionExecutionScheduler() {
        int count = Math.max(MIN_WORKERS,
                Math.min(MAX_WORKERS, Runtime.getRuntime().availableProcessors() * 2));
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory factory = task -> {
            Thread thread = new Thread(task, "agent-session-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        workers = Executors.newFixedThreadPool(count, factory);
    }

    <T> CompletableFuture<T> submit(String sessionKey, Callable<T> task) {
        String key = Objects.requireNonNullElse(sessionKey, "default");
        CompletableFuture<T> result = new CompletableFuture<>();
        tails.compute(key, (ignored, previous) -> {
            CompletableFuture<Void> start = previous == null
                    ? CompletableFuture.completedFuture(null)
                    : previous.handle((unused, error) -> null);
            CompletableFuture<Void> tail = start.thenRunAsync(() -> {
                try {
                    result.complete(task.call());
                } catch (Throwable error) {
                    result.completeExceptionally(error);
                }
            }, workers);
            tail.whenComplete((unused, error) -> tails.remove(key, tail));
            return tail;
        });
        return result;
    }

    @Override
    public void close() {
        workers.shutdownNow();
        tails.clear();
    }
}
