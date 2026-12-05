package com.zl.ai.gladosclaw.tools;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Equal-weight, per-actor FIFO dispatcher.  Fairness is applied at the task
 * dispatch boundary; a running provider call is deliberately not preempted.
 */
public final class FairTaskDispatcher {
    private final ExecutorService executor;
    private final int maxInFlight;
    private final boolean serializeActors;
    private final Map<String, Deque<Entry>> queues = new LinkedHashMap<>();
    private final Deque<String> readyActors = new ArrayDeque<>();
    private final Set<String> activeActors = new HashSet<>();
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final AtomicLong dispatched = new AtomicLong();
    private final AtomicLong cancelled = new AtomicLong();
    private long inFlight;
    private long queueWaitTotalMs;
    private long queueWaitSamples;
    private boolean closed;

    public FairTaskDispatcher(ExecutorService executor, int maxInFlight) {
        this(executor, maxInFlight, false);
    }

    /**
     * @param serializeActors when true, one actor has at most one dispatched
     *                        task at a time; used by the runtime-wide ingress queue
     */
    public FairTaskDispatcher(ExecutorService executor, int maxInFlight, boolean serializeActors) {
        this.executor = executor;
        this.maxInFlight = Math.max(1, maxInFlight);
        this.serializeActors = serializeActors;
    }

    public Future<?> enqueue(String taskId, String actor, Runnable action) {
        String safeActor = actor == null || actor.isBlank() ? "anonymous" : actor;
        Entry entry = new Entry(taskId, safeActor, action);
        synchronized (this) {
            if (closed) throw new RejectedExecutionException("fair dispatcher is closed");
            queues.computeIfAbsent(safeActor, ignored -> {
                readyActors.addLast(safeActor);
                return new ArrayDeque<>();
            }).addLast(entry);
            entries.put(taskId, entry);
            pumpLocked();
        }
        return entry.handle;
    }

    public boolean cancel(String taskId) {
        synchronized (this) {
            Entry entry = entries.get(taskId);
            if (entry == null) return false;
            if (!entry.dispatched) {
                Deque<Entry> queue = queues.get(entry.actor);
                if (queue != null) queue.remove(entry);
                entries.remove(taskId);
                cancelled.incrementAndGet();
                pruneActorLocked(entry.actor);
                pumpLocked();
                return true;
            }
            boolean cancelledNow = entry.handle.cancel(false);
            if (cancelledNow) completed(entry);
            return cancelledNow;
        }
    }

    public synchronized Map<String, Object> metrics() {
        long waiting = queues.values().stream().mapToLong(Deque::size).sum();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("fairWaiting", waiting);
        result.put("fairInFlight", inFlight);
        result.put("fairActiveActors", readyActors.size());
        result.put("fairDispatched", dispatched.get());
        result.put("fairCancelled", cancelled.get());
        result.put("fairAverageQueueWaitMs", queueWaitSamples == 0 ? 0 : queueWaitTotalMs / queueWaitSamples);
        return result;
    }

    public synchronized void shutdown() {
        closed = true;
        queues.clear();
        readyActors.clear();
        activeActors.clear();
        entries.clear();
    }

    private void pumpLocked() {
        while (!closed && inFlight < maxInFlight && !readyActors.isEmpty()) {
            String actor = readyActors.removeFirst();
            if (serializeActors && activeActors.contains(actor)) {
                // The actor remains eligible after its current task completes,
                // but another task from it must not run concurrently.
                readyActors.addLast(actor);
                if (readyActors.size() == 1) break;
                continue;
            }
            Deque<Entry> queue = queues.get(actor);
            if (queue == null || queue.isEmpty()) {
                queues.remove(actor);
                continue;
            }
            Entry entry = queue.removeFirst();
            if (!queue.isEmpty()) readyActors.addLast(actor);
            else queues.remove(actor);
            if (serializeActors) activeActors.add(actor);
            entry.dispatched = true;
            inFlight++;
            entry.dispatchedAt = System.currentTimeMillis();
            queueWaitTotalMs += Math.max(0, entry.dispatchedAt - entry.enqueuedAt);
            queueWaitSamples++;
            try {
                entry.handle.future = executor.submit(() -> {
                    try {
                        if (!entry.handle.cancelled) entry.action.run();
                    } finally {
                        completed(entry);
                    }
                });
                dispatched.incrementAndGet();
            } catch (RejectedExecutionException rejected) {
                completed(entry);
                throw rejected;
            }
        }
    }

    private void completed(Entry entry) {
        if (!entry.completed.compareAndSet(false, true)) return;
        synchronized (this) {
            entries.remove(entry.taskId);
            inFlight = Math.max(0, inFlight - 1);
            if (serializeActors) activeActors.remove(entry.actor);
            Deque<Entry> queue = queues.get(entry.actor);
            if (queue != null && !queue.isEmpty()) {
                readyActors.remove(entry.actor);
                readyActors.addLast(entry.actor);
            } else {
                readyActors.removeIf(entry.actor::equals);
            }
            pumpLocked();
        }
    }

    private void pruneActorLocked(String actor) {
        Deque<Entry> queue = queues.get(actor);
        if (queue == null || queue.isEmpty()) {
            queues.remove(actor);
            if (!serializeActors || !activeActors.contains(actor)) readyActors.removeIf(actor::equals);
        }
    }

    private final class Handle implements Future<Object> {
        private volatile Future<?> future;
        private volatile boolean cancelled;

        @Override public boolean cancel(boolean mayInterruptIfRunning) {
            cancelled = true;
            Future<?> current = future;
            return current == null || current.cancel(mayInterruptIfRunning);
        }
        @Override public boolean isCancelled() { return cancelled || (future != null && future.isCancelled()); }
        @Override public boolean isDone() { return future != null && future.isDone(); }
        @Override public Object get() throws InterruptedException, java.util.concurrent.ExecutionException {
            if (future != null) future.get();
            return null;
        }
        @Override public Object get(long timeout, java.util.concurrent.TimeUnit unit)
                throws InterruptedException, java.util.concurrent.ExecutionException, java.util.concurrent.TimeoutException {
            if (future != null) future.get(timeout, unit);
            return null;
        }
    }

    private final class Entry {
        private final String taskId;
        private final String actor;
        private final Runnable action;
        private final long enqueuedAt = System.currentTimeMillis();
        private final Handle handle = new Handle();
        private final AtomicBoolean completed = new AtomicBoolean();
        private volatile long dispatchedAt;
        private volatile boolean dispatched;

        private Entry(String taskId, String actor, Runnable action) {
            this.taskId = taskId;
            this.actor = actor;
            this.action = action;
        }
    }
}
