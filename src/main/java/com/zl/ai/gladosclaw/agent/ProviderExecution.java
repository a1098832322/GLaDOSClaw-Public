package com.zl.ai.gladosclaw.agent;

import java.util.concurrent.atomic.AtomicBoolean;

/** A top-level turn bound to one immutable provider generation. */
final class ProviderExecution implements AutoCloseable {
    private final ProviderComponents components;
    private final ReActExecutor executor;
    private final AtomicBoolean closed = new AtomicBoolean();

    ProviderExecution(ProviderComponents components, ReActExecutor executor) {
        this.components = components;
        this.executor = executor;
    }

    ReActExecutor executor() {
        return executor;
    }

    ProviderComponents components() {
        return components;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) components.releaseExecution();
    }
}
