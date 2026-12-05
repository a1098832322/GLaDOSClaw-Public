package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryPromotionMetadataTest {
    @TempDir Path tempDir;

    @Test
    void acceptedTopMemoryGetsTriggerAndImportanceMetadata() throws Exception {
        MemoryStore store = new MemoryStore(tempDir.toString());
        store.addEntry("Keep the gateway on loopback", 1.0,
                List.of("gateway", "network-safety"), "interactive",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        MemoryEntry entry = store.getEntries().get(0);
        entry.recordRecall("gateway", 5);
        store.promoteEntries(List.of(entry));
        store.rebuildIndexNow();

        String index = Files.readString(tempDir.resolve("memory/MEMORY.md"));
        assertTrue(index.contains("<!-- trigger: gateway, network-safety -->"));
        assertTrue(index.contains("<!-- importance: 10 -->"));
    }
}
