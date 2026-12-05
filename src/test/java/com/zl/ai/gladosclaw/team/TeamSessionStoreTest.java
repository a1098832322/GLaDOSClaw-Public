package com.zl.ai.gladosclaw.team;

import com.zl.ai.gladosclaw.config.TeamConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class TeamSessionStoreTest {
    @TempDir Path tempDir;

    @Test
    void appliesGuestViewAndMaintainerWritePermissions() {
        TeamConfig config = new TeamConfig();
        config.setEnabled(true);
        TeamConfig.TeamUser alice = new TeamConfig.TeamUser();
        alice.setRole("maintainer");
        TeamConfig.TeamUser bob = new TeamConfig.TeamUser();
        bob.setRole("guest");
        config.getUsers().put("alice", alice);
        config.getUsers().put("bob", bob);

        TeamSessionStore store = new TeamSessionStore(tempDir.toString());
        store.ensure("web:shared", "alice");

        assertTrue(store.canView("web:shared", "bob", config));
        assertFalse(store.canWrite("web:shared", "bob", config));
        assertTrue(store.canWrite("web:shared", "alice", config));
        assertTrue(store.assign("web:shared", "bob", "alice", config));
        assertEquals("bob", store.get("web:shared").owner);
    }
}
