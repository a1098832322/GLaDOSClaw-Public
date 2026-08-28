package com.zl.ai.gladosclaw.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Collections;

/** Thread-safe event store used as the first projection during migration. */
public final class InMemoryExecutionEventStore implements ExecutionEventStore {
    private final Map<String, List<ExecutionEvent>> events = new ConcurrentHashMap<>();

    @Override
    public void append(ExecutionEvent event) {
        events.computeIfAbsent(event.executionId(), ignored ->
                        Collections.synchronizedList(new ArrayList<>()))
                .add(event);
    }

    @Override
    public List<ExecutionEvent> events(String executionId) {
        List<ExecutionEvent> result = events.get(executionId);
        if (result == null) return List.of();
        synchronized (result) {
            return List.copyOf(result);
        }
    }
}
