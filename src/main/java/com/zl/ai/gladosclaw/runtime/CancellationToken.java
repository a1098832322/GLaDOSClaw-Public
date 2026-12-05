package com.zl.ai.gladosclaw.runtime;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CopyOnWriteArrayList;

/** Cooperative cancellation shared by an execution and all of its children. */
public final class CancellationToken {
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();

    public boolean cancel() {
        if (!cancelled.compareAndSet(false, true)) return false;
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException ignored) {
                // Cancellation must reach the remaining listeners.
            }
        }
        return true;
    }

    /** Register a callback that runs when this token is cancelled. */
    public Registration onCancel(Runnable listener) {
        if (listener == null) return () -> { };
        AtomicBoolean invoked = new AtomicBoolean();
        Runnable guardedListener = () -> {
            if (invoked.compareAndSet(false, true)) {
                listener.run();
            }
        };
        if (cancelled.get()) {
            guardedListener.run();
            return () -> { };
        }
        listeners.add(guardedListener);
        if (cancelled.get() && listeners.remove(guardedListener)) {
            guardedListener.run();
        }
        return () -> listeners.remove(guardedListener);
    }

    @FunctionalInterface
    public interface Registration extends AutoCloseable {
        @Override
        void close();
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    /**
     * Creates a branch token. Cancelling the parent still cancels the branch,
     * while cancelling the branch does not affect sibling executions.
     */
    public CancellationToken child() {
        CancellationToken child = new CancellationToken();
        onCancel(child::cancel);
        return child;
    }

    public void throwIfCancelled() {
        if (isCancelled()) {
            throw new CancellationException("Execution cancelled");
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Execution interrupted");
        }
    }
}
