package com.zl.ai.gladosclaw.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
