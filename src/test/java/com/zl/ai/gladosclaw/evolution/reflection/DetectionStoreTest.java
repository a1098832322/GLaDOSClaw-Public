package com.zl.ai.gladosclaw.evolution.reflection;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DetectionStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void restoresPendingDetection() {
        DetectionStore store = new DetectionStore(tempDir);
        FailureDetector.DetectionResult detection = new FailureDetector.DetectionResult(
                FailureDetector.DetectionResult.Type.BURST, "tool", "failure burst", Map.of("count", 3));
        store.save(List.of(detection));

        List<FailureDetector.DetectionResult> restored = new DetectionStore(tempDir).load();

        assertEquals(1, restored.size());
        assertEquals(FailureDetector.DetectionResult.Type.BURST, restored.get(0).getType());
        assertEquals("tool", restored.get(0).getToolName());
        assertEquals(3, restored.get(0).getEvidence().get("count"));
    }

    @Test
    void restoresDetectorQueueAfterRestart() throws Exception {
        ReflectionConfig config = new ReflectionConfig();
        config.setTailFailureCount(1);
        ToolHealthAggregator aggregator = new ToolHealthAggregator();
        try (FailureDetector detector = new FailureDetector(config, aggregator, tempDir)) {
            ToolCallEvent event = ToolCallEvent.begin("tool", Map.of("path", "a"), "trace");
            event.setArgsFingerprint("path:*" );
            event.markFailure(ToolCallEvent.ErrorType.NOT_FOUND, new IllegalStateException("missing"), 1);
            detector.onEvent(event);

            DetectionStore store = new DetectionStore(tempDir);
            List<FailureDetector.DetectionResult> persisted = List.of();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
            while (persisted.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
                persisted = store.load();
            }
        }
        List<FailureDetector.DetectionResult> restored;
        try (FailureDetector restarted = new FailureDetector(config, aggregator, tempDir)) {
            restored = restarted.drainDetections();
        }

        assertEquals(1, restored.size());
        assertEquals(FailureDetector.DetectionResult.Type.TAIL, restored.get(0).getType());
    }
}
