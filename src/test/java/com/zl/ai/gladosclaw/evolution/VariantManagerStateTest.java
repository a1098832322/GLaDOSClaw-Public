package com.zl.ai.gladosclaw.evolution;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class VariantManagerStateTest {
    @TempDir Path tempDir;

    @Test
    void adoptionRejectionAndRollbackRemainPersistedAndAuditable() throws Exception {
        VariantManager manager = new VariantManager(tempDir.toString(), new EvolutionConfig());
        manager.setActivePrompt("base prompt");
        manager.saveVariant("accepted", "accepted prompt", 0.9, Map.of("strategy", "test"));
        manager.saveVariant("rejected", "rejected prompt", 0.1, Map.of());

        assertTrue(manager.applyVariant("accepted"));
        assertEquals("ADOPTED", manager.getVariant("accepted").metadata.get("state"));
        assertTrue(manager.removeVariant("rejected"));
        assertEquals("REJECTED", manager.getVariant("rejected").metadata.get("state"));

        Path active = tempDir.resolve("evolution/prompts/PROMPT_ACTIVE.md");
        assertEquals("accepted prompt", Files.readString(active));
        assertTrue(manager.rollback());
        assertEquals("base prompt", Files.readString(active));

        VariantManager restarted = new VariantManager(tempDir.toString(), new EvolutionConfig());
        assertEquals("ADOPTED", restarted.getVariant("accepted").metadata.get("state"));
        assertEquals("REJECTED", restarted.getVariant("rejected").metadata.get("state"));
    }
}
