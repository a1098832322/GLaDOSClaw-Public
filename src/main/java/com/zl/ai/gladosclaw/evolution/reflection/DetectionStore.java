package com.zl.ai.gladosclaw.evolution.reflection;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Durable queue for failure detections awaiting a reflection cycle. */
final class DetectionStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("reflection.detections");

    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();

    DetectionStore(Path reflectionRoot) {
        this.file = reflectionRoot.resolve("pending-detections.json");
    }

    List<FailureDetector.DetectionResult> load() {
        List<Map<String, Object>> records = AtomicJsonStore.readJsonOrNull(file, mapper, new TypeReference<>() {});
        if (records == null) return List.of();
        return records.stream().map(FailureDetector.DetectionResult::fromMap).toList();
    }

    void save(List<FailureDetector.DetectionResult> detections) {
        try {
            AtomicJsonStore.write(file, mapper.writeValueAsString(
                    detections.stream().map(FailureDetector.DetectionResult::toMap).toList()));
        } catch (Exception e) {
            logger.error("Failed to persist pending detections", Map.of(
                    "file", file.toString(), "error", e.getMessage()));
        }
    }
}
