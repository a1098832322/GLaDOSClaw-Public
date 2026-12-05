package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.tools.FairTaskDispatcher;

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Executes different sessions concurrently while preserving FIFO execution per session. */
final class SessionExecutionScheduler implements AutoCloseable {
    private static final int MIN_WORKERS = 4;
    private static final int MAX_WORKERS = 32;
    private static final int DEFAULT_MAX_IN_FLIGHT = 16;

    private final ExecutorService workers;
    private final FairTaskDispatcher dispatcher;
    private final boolean ownsDispatcher;
    private final AtomicLong taskSequence = new AtomicLong();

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
        int maxInFlight = Math.max(1, Integer.getInteger(
                "glados.dispatcher.max.in.flight", DEFAULT_MAX_IN_FLIGHT));
        dispatcher = new FairTaskDispatcher(workers, maxInFlight, true);
        ownsDispatcher = true;
    }

    /** Uses the runtime-wide dispatcher so all ingress actors share one fair queue. */
    SessionExecutionScheduler(FairTaskDispatcher dispatcher) {
        workers = null;
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
        ownsDispatcher = false;
    }

    <T> CompletableFuture<T> submit(String sessionKey, Callable<T> task) {
        String key = Objects.requireNonNullElse(sessionKey, "default");
        CompletableFuture<T> result = new CompletableFuture<>();
        String taskId = "session-" + taskSequence.incrementAndGet();
        try {
            dispatcher.enqueue(taskId, key, () -> {
                try {
                    result.complete(task.call());
                } catch (Throwable error) {
                    result.completeExceptionally(error);
                }
            });
        } catch (Throwable error) {
            result.completeExceptionally(error);
        }
        return result;
    }

    FairTaskDispatcher dispatcher() {
        return dispatcher;
    }

    @Override
    public void close() {
        if (ownsDispatcher) {
            dispatcher.shutdown();
            workers.shutdownNow();
        }
    }
}
