package com.zl.ai.gladosclaw.feedback;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FeedbackStoreTest {

    @Test
    void rejectsTraversalIds(@TempDir Path workspace) throws Exception {
        Path outside = workspace.resolve("outside.json");
        Files.writeString(outside, "must remain");
        FeedbackStore store = new FeedbackStore(workspace.toString());

        assertFalse(store.delete("../outside"));
        assertTrue(Files.exists(outside));
        assertFalse(store.delete("bad/name"));
    }
}
