package com.zl.ai.gladosclaw.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExecutionEventStoreTest {
    @TempDir Path tempDir;

    @Test
    void jsonlStoreAppendsAndReplaysEvents() {
        JsonlExecutionEventStore store = new JsonlExecutionEventStore(tempDir.resolve("events.jsonl"));
        store.append(new ExecutionEvent("e1", "run-1", 1, 1,
                ExecutionEventType.EXECUTION_STARTED, Map.of("kind", "test")));
        store.append(new ExecutionEvent("e2", "run-1", 2, 2,
                ExecutionEventType.EXECUTION_COMPLETED, Map.of()));

        assertEquals(2, store.events("run-1").size());
        assertEquals(0, store.events("other").size());
    }
}
