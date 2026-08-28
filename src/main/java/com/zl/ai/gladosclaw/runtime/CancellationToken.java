package com.zl.ai.gladosclaw.runtime;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Cooperative cancellation shared by an execution and all of its children. */
public final class CancellationToken {
    private final AtomicBoolean cancelled = new AtomicBoolean();

    public boolean cancel() {
        return cancelled.compareAndSet(false, true);
    }

    public boolean isCancelled() {
        return cancelled.get();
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
