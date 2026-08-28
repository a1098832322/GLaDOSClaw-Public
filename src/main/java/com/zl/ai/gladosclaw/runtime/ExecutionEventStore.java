package com.zl.ai.gladosclaw.runtime;

import java.util.List;

public interface ExecutionEventStore {
    void append(ExecutionEvent event);
    default List<ExecutionEvent> events(String executionId) { return List.of(); }
}
