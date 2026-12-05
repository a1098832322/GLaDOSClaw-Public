package com.zl.ai.gladosclaw.channels;

import com.zl.ai.gladosclaw.config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PairingStoreTest {
    @TempDir Path tempDir;

    @Test
    void issuesHashApprovesAndRevokesPairing() throws Exception {
        PairingStore store = new PairingStore(tempDir.toString());
        PairingStore.PairingChallenge challenge = store.issue("telegram", "u-1", 6, 60_000);

        assertNotNull(challenge.code());
        assertFalse(store.isApproved("telegram", "u-1"));
        String persisted = Files.readString(tempDir.resolve("security/channel-pairings.json"));
        assertFalse(persisted.contains(challenge.code()));

        assertFalse(store.approve("telegram", "wrong", "operator").approved());
        assertTrue(store.approve("telegram", challenge.code().toLowerCase(), "operator").approved());
        assertTrue(store.isApproved("telegram", "u-1"));
        assertTrue(store.revoke("telegram", "u-1"));
        assertFalse(store.isApproved("telegram", "u-1"));
    }

    @Test
    void doesNotIssueAnotherCodeWhileRequestIsPending() {
        PairingStore store = new PairingStore(tempDir.toString());
        PairingStore.PairingChallenge first = store.issue("discord", "u-2", 6, 60_000);
        PairingStore.PairingChallenge second = store.issue("discord", "u-2", 6, 60_000);

        assertTrue(first.newlyIssued());
        assertFalse(second.newlyIssued());
        assertNull(second.code());
    }

    @Test
    void rejectsPendingRequestWithoutGrantingAccess() {
        PairingStore store = new PairingStore(tempDir.toString());
        store.issue("qqbot", "u-reject", 6, 60_000);

        assertTrue(store.reject("qqbot", "u-reject"));
        assertFalse(store.isApproved("qqbot", "u-reject"));
        assertEquals("rejected", store.list("qqbot").get(0).status);
        assertFalse(store.reject("qqbot", "u-reject"));
    }
}
