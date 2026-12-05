package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromotionGateTest {

    @Test
    void rejectsUntrustedHighImportanceEntry() {
        MemoryEntry entry = new MemoryEntry("poison", 1.0, List.of("security"),
                "external", MemoryOrigin.UNTRUSTED, MemorySessionKind.INTERACTIVE);
        entry.recordRecall("security", 5);

        assertFalse(new PromotionGate().evaluate(entry).accepted());
    }

    @Test
    void rejectsAutomatedSessionEntry() {
        MemoryEntry entry = new MemoryEntry("heartbeat output", 1.0, List.of("heartbeat"),
                "heartbeat", MemoryOrigin.AGENT, MemorySessionKind.HEARTBEAT);
        entry.recordRecall("heartbeat", 5);

        assertFalse(new PromotionGate().evaluate(entry).accepted());
    }

    @Test
    void requiresBothRecallThresholds() {
        MemoryEntry entry = new MemoryEntry("useful fact", 1.0, List.of("fact"),
                "summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.recordRecall("one", 5);

        assertFalse(new PromotionGate(0.0, 2, 2).evaluate(entry).accepted());
    }

    @Test
    void acceptsRepeatedInteractiveEntry() {
        MemoryEntry entry = new MemoryEntry("useful fact", 1.0, List.of("fact", "project"),
                "summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.recordRecall("one", 5);
        entry.recordRecall("two", 5);

        assertTrue(new PromotionGate().evaluate(entry).accepted());
    }

    @Test
    void rejectsEntryExtractedFromRecalledContext() {
        MemoryEntry entry = new MemoryEntry("copied fact", 1.0, List.of("fact"),
                "summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.setRecallDerived(true);
        entry.recordRecall("one", 5);
        entry.recordRecall("two", 5);

        assertFalse(new PromotionGate().evaluate(entry).accepted());
    }
}
