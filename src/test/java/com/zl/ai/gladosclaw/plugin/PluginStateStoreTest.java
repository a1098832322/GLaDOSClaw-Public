package com.zl.ai.gladosclaw.plugin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginStateStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void persistsExplicitEnableAndDisableChoices() {
        PluginStateStore first = new PluginStateStore(tempDir.toString());
        assertTrue(first.getEnabledOverride("demo").isEmpty());

        first.setEnabled("demo", true);
        first.setEnabled("disabled-demo", false);

        PluginStateStore reloaded = new PluginStateStore(tempDir.toString());
        assertEquals(true, reloaded.getEnabledOverride("demo").orElse(null));
        assertEquals(false, reloaded.getEnabledOverride("disabled-demo").orElse(null));
    }

    @Test
    void removingChoiceRestoresManifestDefaultBehavior() {
        PluginStateStore store = new PluginStateStore(tempDir.toString());
        store.setEnabled("demo", false);
        store.remove("demo");

        assertFalse(store.getEnabledOverride("demo").isPresent());
    }
}
