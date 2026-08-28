package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AgentDefinitionStatusTest {

    @Test
    void workerCannotOverwriteConcurrentOfflineTransition() {
        AgentDefinition agent = AgentDefinition.builder("agent-1", "Agent", "test")
                .build();

        agent.setStatus("busy");
        agent.setStatus("offline");

        assertFalse(agent.setIdleIfBusy());
        assertEquals("offline", agent.getStatus());
    }

    @Test
    void busyAgentCanReturnToIdle() {
        AgentDefinition agent = AgentDefinition.builder("agent-1", "Agent", "test")
                .build();

        agent.setStatus("busy");

        assertTrue(agent.setIdleIfBusy());
        assertEquals("idle", agent.getStatus());
    }
}
