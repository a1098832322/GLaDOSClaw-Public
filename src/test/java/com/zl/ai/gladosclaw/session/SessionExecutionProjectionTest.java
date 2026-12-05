package com.zl.ai.gladosclaw.session;

import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ModelInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionExecutionProjectionTest {
    @TempDir
    Path storage;

    @Test
    void persistsTrustedModelSnapshotAndExecutionProjection() {
        String key = "web:test";
        SessionManager manager = new SessionManager(storage.toString());
        try {
            Message reply = Message.assistant("answer");
            ModelInfo model = new ModelInfo("provider-a", "model-effective", "execution_context");
            model.setProviderDisplayName("Provider A");
            reply.setModelInfo(model);
            manager.addFullMessage(key, reply);
            manager.addExecutionEvent(key, new ExecutionEventRecord("tool-call-1", 1, key, "turn-1", 0,
                    "tool", "end", "SUCCEEDED", "read_file", "path=/tmp/a", "ok"));
            manager.save(manager.getOrCreate(key));
        } finally {
            manager.close();
        }

        SessionManager restored = new SessionManager(storage.toString());
        try {
            Message reply = restored.getHistory(key).get(0);
            assertEquals("provider-a", reply.getModelInfo().getProviderId());
            assertEquals("model-effective", reply.getModelInfo().getEffectiveModelId());
            ExecutionEventRecord event = restored.getExecutionEvents(key).get(0);
            assertEquals("turn-1", event.getRootExecutionId());
            assertEquals(reply.getMessageId(), event.getMessageId());
            assertTrue(event.getSequence() > 0);
        } finally {
            restored.close();
        }
    }

    @Test
    void executionSummariesAreTruncatedAndRedacted() {
        String safe = ExecutionEventRecord.sanitize("Bearer secret api_key=abc123", 500);
        assertTrue(safe.contains("[REDACTED]"));
        assertTrue(!safe.contains("abc123"));
    }

    @Test
    void assignsMonotonicSequencesAndDeduplicatesReplay() {
        Session session = new Session("web:sequence");
        ExecutionEventRecord first = new ExecutionEventRecord("a", 0, "web:sequence", "turn", 0,
                "tool", "start", "RUNNING", "read", "", "");
        ExecutionEventRecord replay = new ExecutionEventRecord("b", 0, "web:sequence", "turn", 0,
                "tool", "end", "SUCCEEDED", "read", "", "ok");
        replay.setEventId(first.getEventId());
        session.addExecutionEvent(first);
        session.addExecutionEvent(replay);

        assertEquals(1, session.getExecutionEvents().size());
        assertEquals(1, session.getExecutionEvents().get(0).getSequence());
    }
}
