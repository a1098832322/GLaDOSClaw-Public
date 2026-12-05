package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** DR-02：按工作空间共享的整合互斥（跨 MemoryEvolver 实例）。 */
class MemoryEvolutionCoordinatorTest {

    @AfterEach
    void cleanup() {
        MemoryEvolutionCoordinator.end("ws-a");
        MemoryEvolutionCoordinator.end("ws-b");
    }

    @Test
    void sameWorkspaceIsMutuallyExclusive() {
        assertTrue(MemoryEvolutionCoordinator.tryBegin("ws-a"));
        assertFalse(MemoryEvolutionCoordinator.tryBegin("ws-a"), "second acquire must fail");
        assertTrue(MemoryEvolutionCoordinator.isRunning("ws-a"));

        MemoryEvolutionCoordinator.end("ws-a");
        assertFalse(MemoryEvolutionCoordinator.isRunning("ws-a"));
        assertTrue(MemoryEvolutionCoordinator.tryBegin("ws-a"), "acquire works after release");
        MemoryEvolutionCoordinator.end("ws-a");
    }

    @Test
    void differentWorkspacesDoNotBlockEachOther() {
        assertTrue(MemoryEvolutionCoordinator.tryBegin("ws-a"));
        assertTrue(MemoryEvolutionCoordinator.tryBegin("ws-b"));
        MemoryEvolutionCoordinator.end("ws-a");
        MemoryEvolutionCoordinator.end("ws-b");
    }

    @Test
    void endIsIdempotentAndBlankWorkspaceIsRejected() {
        MemoryEvolutionCoordinator.end("ws-a"); // no-op, never began
        assertFalse(MemoryEvolutionCoordinator.tryBegin(""));
        assertFalse(MemoryEvolutionCoordinator.tryBegin(null));
        assertFalse(MemoryEvolutionCoordinator.isRunning(null));
    }
}
