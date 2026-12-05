package com.zl.ai.gladosclaw.web.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionPreferencesStoreTest {
    @TempDir
    Path tempDir;

    @Test
    void preferencesSurviveStoreReloadAndRemainUserScoped() {
        SessionPreferencesStore store = new SessionPreferencesStore(tempDir.toString());
        store.update("alice", "web:1", true, false);
        store.update("alice", "web:2", null, true);

        SessionPreferencesStore reloaded = new SessionPreferencesStore(tempDir.toString());
        SessionPreferencesStore.Preference first = reloaded.get("alice", "web:1");
        assertNotNull(first);
        assertTrue(first.starred);
        assertFalse(first.pinned);
        assertTrue(reloaded.get("alice", "web:2").pinned);
        assertNull(reloaded.get("bob", "web:1"));
    }

    @Test
    void explicitFalseIsDurableAndDeleteRemovesAllUsersEntries() {
        SessionPreferencesStore store = new SessionPreferencesStore(tempDir.toString());
        store.update("alice", "web:1", true, true);
        store.update("alice", "web:1", false, false);

        SessionPreferencesStore reloaded = new SessionPreferencesStore(tempDir.toString());
        SessionPreferencesStore.Preference cleared = reloaded.get("alice", "web:1");
        assertNotNull(cleared);
        assertFalse(cleared.starred);
        assertFalse(cleared.pinned);

        store.update("alice", "web:1", true, null);
        store.update("bob", "web:1", null, true);
        store.deleteSession("web:1");
        assertNull(store.get("alice", "web:1"));
        assertNull(store.get("bob", "web:1"));
    }

    @Test
    void recoversPreferencesFromBackupWhenPrimaryFileIsMissing() throws IOException {
        SessionPreferencesStore store = new SessionPreferencesStore(tempDir.toString());
        store.update("alice", "web:1", true, false);
        store.update("alice", "web:2", false, true);
        store.update("alice", "web:3", true, true);

        Path primary = tempDir.resolve("web/session-preferences.json");
        assertTrue(Files.exists(primary.resolveSibling(primary.getFileName() + ".bak")));
        Files.delete(primary);

        SessionPreferencesStore recovered = new SessionPreferencesStore(tempDir.toString());
        assertTrue(recovered.get("alice", "web:1").starred);
        assertTrue(recovered.get("alice", "web:2").pinned);
        assertNull(recovered.get("alice", "web:3"),
                "The newest record is not part of the previous backup and must not be fabricated");
    }
}
