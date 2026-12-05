package com.zl.ai.gladosclaw.plugin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PluginManifestTest {

    @TempDir
    Path tempDir;

    @Test
    void readsOfficialChannelConfigSchema() throws Exception {
        Path manifest = tempDir.resolve("openclaw.plugin.json");
        Files.writeString(manifest, """
                {
                  "id": "qqbot",
                  "name": "QQ Bot",
                  "channels": ["qqbot"],
                  "configSchema": {"type": "object", "properties": {"legacy": {"type": "string"}}},
                  "channelConfigs": {
                    "qqbot": {
                      "label": "QQ Bot",
                      "schema": {
                        "type": "object",
                        "properties": {
                          "appId": {"type": "string"},
                          "clientSecret": {"type": "string", "writeOnly": true}
                        }
                      }
                    }
                  }
                }
                """);

        PluginManifest loaded = PluginManifest.load(manifest);

        assertNotNull(loaded.getChannelConfigs());
        assertEquals("QQ Bot", loaded.getChannelConfigs().get("qqbot").getLabel());
        assertEquals("object", loaded.getChannelConfigSchema("qqbot").get("type"));
        java.util.Map<?, ?> properties = (java.util.Map<?, ?>) loaded.getChannelConfigSchema("qqbot").get("properties");
        assertEquals("string", ((java.util.Map<?, ?>) properties.get("appId")).get("type"));
        assertTrue(properties.containsKey("clientSecret"));
        assertNull(loaded.getChannelConfigSchema("missing"));
    }
}
