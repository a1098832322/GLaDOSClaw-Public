package com.zl.ai.gladosclaw.runtime;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.Map;

/** Per-request state shared by orchestration layers. */
public final class ExecutionRun {
    /** A terminal state cannot be overwritten by a late provider or tool result. */
    public enum State { RUNNING, CANCELLING, ABORTED, COMPLETED, FAILED }

    private final String runId;
    private final String parentRunId;
    private final CancellationToken cancellation;
    private final long deadlineMillis;
    private final long tokenBudget;
    private final AtomicLong reservedTokens = new AtomicLong();
    private final AtomicLong eventSequence = new AtomicLong();
    private final Consumer<ExecutionEvent> eventSink;
    private final AtomicReference<State> state = new AtomicReference<>(State.RUNNING);

    public ExecutionRun(String parentRunId, long deadlineMillis, long tokenBudget) {
        this(parentRunId, deadlineMillis, tokenBudget, new CancellationToken());
    }

    public ExecutionRun(String parentRunId, long deadlineMillis, long tokenBudget,
                        CancellationToken cancellation) {
        this(parentRunId, deadlineMillis, tokenBudget, cancellation, ignored -> { });
    }

    public ExecutionRun(String parentRunId, long deadlineMillis, long tokenBudget,
                        CancellationToken cancellation, Consumer<ExecutionEvent> eventSink) {
        this(UUID.randomUUID().toString(), parentRunId, deadlineMillis, tokenBudget, cancellation, eventSink);
    }

    public ExecutionRun(String runId, String parentRunId, long deadlineMillis, long tokenBudget,
                        CancellationToken cancellation, Consumer<ExecutionEvent> eventSink) {
        this.runId = runId == null || runId.isBlank() ? UUID.randomUUID().toString() : runId;
        this.parentRunId = parentRunId;
        this.deadlineMillis = deadlineMillis;
        this.tokenBudget = Math.max(0, tokenBudget);
        this.cancellation = cancellation == null ? new CancellationToken() : cancellation;
        this.eventSink = eventSink == null ? ignored -> { } : eventSink;
        emit(ExecutionEventType.EXECUTION_STARTED, parentRunId == null
                ? Map.of() : Map.of("parentExecutionId", parentRunId));
    }

    public static ExecutionRun create(long tokenBudget) {
        return new ExecutionRun(null, 0, tokenBudget);
    }

    public String getRunId() { return runId; }
    public String getParentRunId() { return parentRunId; }
    public CancellationToken getCancellation() { return cancellation; }
    public boolean isCancelled() { return cancellation.isCancelled(); }
    public boolean isExpired() { return deadlineMillis > 0 && System.currentTimeMillis() >= deadlineMillis; }
    public long getReservedTokens() { return reservedTokens.get(); }
    public State getState() { return state.get(); }
    public boolean isTerminal() {
        State current = state.get();
        return current == State.ABORTED || current == State.COMPLETED || current == State.FAILED;
    }

    /** Request cooperative cancellation before propagating it to providers/tools. */
    public boolean requestCancel() {
        state.compareAndSet(State.RUNNING, State.CANCELLING);
        boolean changed = cancellation.cancel();
        if (changed) emit(ExecutionEventType.EXECUTION_CANCEL_REQUESTED, Map.of());
        return changed;
    }

    /** Mark a cancellation as terminal. Late completions are rejected. */
    public void markAborted() {
        State before = state.getAndUpdate(current -> current == State.COMPLETED || current == State.FAILED
                ? current : State.ABORTED);
        if (before != State.COMPLETED && before != State.FAILED && before != State.ABORTED) {
            emit(ExecutionEventType.EXECUTION_CANCELLED, Map.of());
        }
    }

    public boolean complete() {
        boolean completed = state.compareAndSet(State.RUNNING, State.COMPLETED);
        if (completed) emit(ExecutionEventType.EXECUTION_COMPLETED, Map.of());
        return completed;
    }
    public boolean fail() {
        boolean failed = state.compareAndSet(State.RUNNING, State.FAILED);
        if (failed) emit(ExecutionEventType.EXECUTION_FAILED, Map.of());
        if (!failed && state.compareAndSet(State.CANCELLING, State.ABORTED)) {
            emit(ExecutionEventType.EXECUTION_CANCELLED, Map.of());
            failed = true;
        }
        return failed;
    }

    public void emit(ExecutionEventType type, Map<String, Object> payload) {
        try {
            eventSink.accept(new ExecutionEvent(java.util.UUID.randomUUID().toString(), runId,
                    eventSequence.incrementAndGet(), System.currentTimeMillis(), type, payload));
        } catch (RuntimeException ignored) {
            // Observability must not turn a successful execution into a failure.
        }
    }

    public boolean reserveTokens(long tokens) {
        if (tokens <= 0 || tokenBudget == 0) return true;
        while (true) {
            long used = reservedTokens.get();
            if (used > tokenBudget - tokens) return false;
            if (reservedTokens.compareAndSet(used, used + tokens)) return true;
        }
    }
}
