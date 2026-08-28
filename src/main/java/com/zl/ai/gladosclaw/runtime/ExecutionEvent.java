package com.zl.ai.gladosclaw.runtime;

import java.util.Map;

public record ExecutionEvent(String eventId, String executionId, long sequence,
                             long timestamp, ExecutionEventType type,
                             Map<String, Object> payload) {
    public ExecutionEvent {
        payload = payload == null ? Map.of() : Map.copyOf(payload);
    }
}
