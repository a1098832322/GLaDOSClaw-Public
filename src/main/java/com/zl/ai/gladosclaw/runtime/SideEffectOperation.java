package com.zl.ai.gladosclaw.runtime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lifecycle record for an operation which may have an observable effect outside
 * the agent.  Cancellation of the agent is intentionally separate from
 * confirmation that the operation was cancelled or compensated.
 */
public final class SideEffectOperation {
    public enum State {
        NOT_STARTED, RUNNING, COMMITTING, COMMITTED,
        CANCEL_REQUESTED, CANCELLED_BEFORE_COMMIT, CANCELLED,
        ROLLED_BACK, UNKNOWN, ROLLBACK_REQUIRED, FAILED_BEFORE_COMMIT
    }

    private final String operationId = UUID.randomUUID().toString();
    private final String idempotencyKey;
    private final String actor;
    private final String rootExecutionId;
    private final String targetSystem;
    private final String action;
    private final boolean reversible;
    private final AtomicReference<State> state = new AtomicReference<>(State.NOT_STARTED);

    private volatile boolean commitStarted;

    private SideEffectOperation(String idempotencyKey, String actor, String rootExecutionId,
                                String targetSystem, String action, boolean reversible) {
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        this.actor = valueOrEmpty(actor);
        this.rootExecutionId = valueOrEmpty(rootExecutionId);
        this.targetSystem = valueOrEmpty(targetSystem);
        this.action = valueOrEmpty(action);
        this.reversible = reversible;
    }

    public static SideEffectOperation create(String toolId, String actor, String rootExecutionId,
                                             String targetSystem, String action, boolean reversible) {
        return new SideEffectOperation(stableIdempotencyKey(toolId, actor, rootExecutionId,
                targetSystem, action), actor, rootExecutionId, targetSystem, action, reversible);
    }

    public static String stableIdempotencyKey(String toolId, String actor, String rootExecutionId,
                                              String targetSystem, String action) {
        String material = String.join("\u001f", valueOrEmpty(toolId), valueOrEmpty(actor),
                valueOrEmpty(rootExecutionId), valueOrEmpty(targetSystem), valueOrEmpty(action));
        try {
            return "op_" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    public String operationId() { return operationId; }
    public String idempotencyKey() { return idempotencyKey; }
    public String actor() { return actor; }
    public String rootExecutionId() { return rootExecutionId; }
    public String targetSystem() { return targetSystem; }
    public String action() { return action; }
    public boolean reversible() { return reversible; }
    public State state() { return state.get(); }
    public boolean commitStarted() { return commitStarted; }

    public Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("operationId", operationId);
        result.put("idempotencyKey", idempotencyKey);
        result.put("actor", actor);
        result.put("rootExecutionId", rootExecutionId);
        result.put("targetSystem", targetSystem);
        result.put("action", action);
        result.put("reversible", reversible);
        result.put("commitStarted", commitStarted);
        result.put("state", state().name());
        return Map.copyOf(result);
    }

    public boolean start() {
        return state.compareAndSet(State.NOT_STARTED, State.RUNNING);
    }

    /** Marks the point after which cancellation cannot prove no external effect occurred. */
    public boolean beginCommit() {
        boolean changed = state.compareAndSet(State.RUNNING, State.COMMITTING);
        if (changed) commitStarted = true;
        return changed;
    }

    public boolean commit() {
        State current = state.get();
        if (current == State.RUNNING) beginCommit();
        return state.compareAndSet(State.COMMITTING, State.COMMITTED);
    }

    /** Returns false for a terminal operation; the caller must still stop its worker. */
    public boolean requestCancel() {
        while (true) {
            State current = state.get();
            if (current == State.NOT_STARTED
                    && state.compareAndSet(current, State.CANCELLED_BEFORE_COMMIT)) return true;
            if ((current == State.RUNNING || current == State.COMMITTING)
                    && state.compareAndSet(current, State.CANCEL_REQUESTED)) return true;
            return current == State.CANCEL_REQUESTED;
        }
    }

    /** Records a confirmed local/remote cancellation without claiming rollback. */
    public boolean confirmCancellation() {
        State current = state.get();
        if (current != State.CANCEL_REQUESTED) return current == State.CANCELLED_BEFORE_COMMIT;
        return state.compareAndSet(current, commitStarted ? State.ROLLED_BACK : State.CANCELLED_BEFORE_COMMIT);
    }

    /** No cancellation receipt means the external system remains ambiguous. */
    public boolean markCancellationUnconfirmed() {
        State current = state.get();
        if (current != State.CANCEL_REQUESTED) return current == State.UNKNOWN || current == State.ROLLBACK_REQUIRED;
        return state.compareAndSet(current, commitStarted ? State.ROLLBACK_REQUIRED : State.UNKNOWN);
    }

    public boolean failBeforeCommit() {
        return state.compareAndSet(State.RUNNING, State.FAILED_BEFORE_COMMIT)
                || state.compareAndSet(State.NOT_STARTED, State.FAILED_BEFORE_COMMIT);
    }

    public boolean markUnknown() {
        return state.getAndSet(State.UNKNOWN) != State.UNKNOWN;
    }

    private static String valueOrEmpty(String value) { return value == null ? "" : value; }
}
