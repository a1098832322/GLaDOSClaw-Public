package com.zl.ai.gladosclaw.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionManagerTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule());

    @TempDir
    Path storagePath;

    @Test
    void loadSessionsPrefersMostRecentlyUpdatedDuplicateSession() throws IOException {
        String key = "web:duplicate-session";
        writeSession(storagePath.resolve("web_duplicate-session.json"), key,
                "legacy", Instant.parse("2026-08-20T18:07:00Z"));
        writeSession(storagePath.resolve(sha256(key) + ".json"), key,
                "canonical", Instant.parse("2026-08-21T10:23:00Z"));

        SessionManager manager = new SessionManager(storagePath.toString());

        assertEquals("canonical", manager.getHistory(key).get(0).getContent());
    }

    @Test
    void malformedToolCallsInOlderFileDoNotChangeDuplicateSelectionOrStoredHistory() throws IOException {
        String key = "web:malformed-legacy";
        Session legacy = new Session(key);
        legacy.addMessage("user", "legacy");
        var callMessage = com.zl.ai.gladosclaw.providers.Message.assistant("Checking.");
        callMessage.setToolCalls(java.util.List.of(
                new com.zl.ai.gladosclaw.providers.ToolCall("bad", null, java.util.Map.of())));
        legacy.addFullMessage(callMessage);
        legacy.setUpdated(Instant.parse("2026-08-20T18:07:00Z"));
        Path oldFile = storagePath.resolve("web_malformed-legacy.json");
        String oldJson = OBJECT_MAPPER.writeValueAsString(legacy);
        Files.writeString(oldFile, oldJson);
        writeSession(storagePath.resolve(sha256(key) + ".json"), key,
                "canonical", Instant.parse("2026-08-21T10:23:00Z"));
        try (SessionManager manager = new SessionManager(storagePath.toString())) {
            assertEquals("canonical", manager.getHistory(key).get(0).getContent());
            assertEquals(oldJson, Files.readString(oldFile));
        }
    }

    @Test
    void loadSessionsPrefersNewerLegacySessionOverOlderCanonicalSession() throws IOException {
        String key = "web:legacy-is-newer";
        writeSession(storagePath.resolve(sha256(key) + ".json"), key,
                "canonical", Instant.parse("2026-08-20T18:07:00Z"));
        writeSession(storagePath.resolve("web_legacy-is-newer.json"), key,
                "legacy", Instant.parse("2026-08-21T10:23:00Z"));

        SessionManager manager = new SessionManager(storagePath.toString());

        assertEquals("legacy", manager.getHistory(key).get(0).getContent());
    }

    @Test
    void loadSessionsPrefersCanonicalFileWhenDuplicateTimestampsMatch() throws IOException {
        String key = "web:equal-timestamps";
        Instant updated = Instant.parse("2026-08-21T10:23:00Z");
        writeSession(storagePath.resolve("web_equal-timestamps.json"), key, "legacy", updated);
        writeSession(storagePath.resolve(sha256(key) + ".json"), key, "canonical", updated);

        SessionManager manager = new SessionManager(storagePath.toString());

        assertEquals("canonical", manager.getHistory(key).get(0).getContent());
    }

    @Test
    void loadSessionsRecoversBackupWhenPrimaryIsMissing() throws IOException {
        String key = "qqbot:default:direct:openid-1";
        writeSession(storagePath.resolve(sha256(key) + ".json.bak"), key,
                "from-qq", Instant.parse("2026-08-21T10:23:00Z"));

        SessionManager manager = new SessionManager(storagePath.toString());

        assertEquals("from-qq", manager.getHistory(key).get(0).getContent());
    }

    @Test
    void loadSessionsAcceptsLegacyTurnIdExecutionEvents() throws IOException {
        String key = "web:legacy-execution-event";
        Session session = new Session(key);
        session.addExecutionEvent(new ExecutionEventRecord("activity-1", 1L, key,
                "legacy-root-1", -1, "model", "start", "RUNNING", "", "", ""));
        ObjectNode document = OBJECT_MAPPER.valueToTree(session);
        ObjectNode event = (ObjectNode) document.withArray("executionEvents").get(0);
        event.set("turnId", event.get("rootExecutionId"));
        event.remove("rootExecutionId");
        Files.writeString(storagePath.resolve(sha256(key) + ".json"),
                OBJECT_MAPPER.writeValueAsString(document));

        try (SessionManager manager = new SessionManager(storagePath.toString())) {
            assertEquals("legacy-root-1", manager.getExecutionEvents(key).get(0).getRootExecutionId());
        }
    }

    @Test
    void loadSessionsDoesNotTreatExistingBackupAsDuplicate() throws IOException {
        String key = "web:primary-and-backup";
        Path primary = storagePath.resolve(sha256(key) + ".json");
        writeSession(primary, key, "primary", Instant.parse("2026-08-21T10:23:00Z"));
        Files.copy(primary, primary.resolveSibling(primary.getFileName() + ".bak"));

        try (SessionManager manager = new SessionManager(storagePath.toString())) {
            assertEquals("primary", manager.getHistory(key).get(0).getContent());
            assertEquals(1, manager.getSessionKeys().size());
        }
    }

    @Test
    void summaryAndHistoryTruncationPersistImmediately() {
        String key = "web:persist-summary";
        SessionManager manager = new SessionManager(storagePath.toString());
        manager.getOrCreate(key);
        manager.addMessage(key, "user", "first");
        manager.addMessage(key, "assistant", "second");
        manager.addMessage(key, "user", "third");

        manager.setSummary(key, "durable summary");
        manager.truncateHistory(key, 1);

        SessionManager reloaded = new SessionManager(storagePath.toString());
        assertEquals("durable summary", reloaded.getSummary(key));
        assertEquals(1, reloaded.getHistory(key).size());
        assertEquals("third", reloaded.getHistory(key).get(0).getContent());
    }

    @Test
    void deleteRemovesPrimaryBackupAndLegacyFilesBeforeReload() throws IOException {
        String key = "web:delete-persisted";
        Path canonical = storagePath.resolve(sha256(key) + ".json");
        Path backup = storagePath.resolve(sha256(key) + ".json.bak");
        Path legacy = storagePath.resolve("web_delete-persisted.json");

        try (SessionManager manager = new SessionManager(storagePath.toString())) {
            manager.addMessage(key, "user", "first");
            manager.save(manager.getOrCreate(key));
            manager.addMessage(key, "assistant", "second");
            manager.save(manager.getOrCreate(key));
            writeSession(legacy, key, "legacy", Instant.now());

            assertTrue(Files.exists(canonical));
            assertTrue(Files.exists(backup));
            assertTrue(manager.deleteSession(key));
        }

        assertFalse(Files.exists(canonical));
        assertFalse(Files.exists(backup));
        assertFalse(Files.exists(legacy));
        try (SessionManager reloaded = new SessionManager(storagePath.toString())) {
            assertFalse(reloaded.getSessionKeys().contains(key));
        }
    }

    @Test
    void deletePreventsDeferredSaveFromRecreatingSession() {
        String key = "web:delete-deferred";
        try (SessionManager manager = new SessionManager(storagePath.toString())) {
            manager.addMessage(key, "user", "before delete");
            Session session = manager.getOrCreate(key);
            manager.save(session);
            manager.addMessage(key, "assistant", "queued snapshot");
            manager.saveDeferred(session);

            assertTrue(manager.deleteSession(key));
        }

        try (SessionManager reloaded = new SessionManager(storagePath.toString())) {
            assertFalse(reloaded.getSessionKeys().contains(key));
        }
    }

    private void writeSession(Path file, String key, String content, Instant updated) throws IOException {
        Session session = new Session(key);
        session.addMessage("user", content);
        session.setUpdated(updated);
        Files.writeString(file, OBJECT_MAPPER.writeValueAsString(session));
    }

    private String sha256(String key) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder();
            for (byte value : bytes) {
                result.append(String.format("%02x", value));
            }
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
