package com.zl.ai.gladosclaw.team;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TeamPresenceStoreTest {
    @Test
    void tracksEphemeralParticipantState() {
        TeamPresenceStore store = new TeamPresenceStore();
        store.touch("web:shared", "alice", true, true);

        assertEquals(1, store.get("web:shared").size());
        assertTrue(store.get("web:shared").get(0).isViewing());
        assertTrue(store.get("web:shared").get(0).isTyping());

        store.remove("web:shared", "alice");
        assertTrue(store.get("web:shared").isEmpty());
    }
}
