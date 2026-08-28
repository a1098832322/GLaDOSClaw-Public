package com.zl.ai.gladosclaw.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SessionCrossProcessCasTest {

    @TempDir
    Path tempDir;

    @Test
    void staleSummaryWriterCannotOverwriteNewerPersistedRevision() {
        SessionManager first = new SessionManager(tempDir.toString());
        Session firstSession = first.getOrCreate("web:cas");
        firstSession.addMessage("user", "hello");
        first.save(firstSession);

        SessionManager second = new SessionManager(tempDir.toString());
        long expectedRevision = second.getRevision("web:cas");
        assertEquals(expectedRevision, first.getRevision("web:cas"));

        assertTrue(first.applySummaryIfUnchanged("web:cas", expectedRevision, "first", 10));
        assertFalse(second.applySummaryIfUnchanged("web:cas", expectedRevision, "stale", 10));

        SessionManager reloaded = new SessionManager(tempDir.toString());
        assertEquals("first", reloaded.getSummary("web:cas"));
    }
}
