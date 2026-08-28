package com.zl.ai.gladosclaw.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AtomicJsonStoreTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void recoversBackupWhenPrimaryJsonIsMalformed() throws Exception {
        Path target = tempDir.resolve("state.json");
        AtomicJsonStore.write(target, mapper.writeValueAsString(Map.of("version", 1)));
        AtomicJsonStore.write(target, mapper.writeValueAsString(Map.of("version", 2)));
        Files.writeString(target, "{ malformed");

        Map<?, ?> restored = AtomicJsonStore.readJsonOrNull(target, mapper, Map.class);

        assertEquals(1, restored.get("version"));
    }

    @Test
    void returnsNullWhenNoValidPrimaryOrBackupExists() throws Exception {
        Path target = tempDir.resolve("state.json");
        Files.writeString(target, "{ malformed");

        assertNull(AtomicJsonStore.readJsonOrNull(target, mapper, Map.class));
    }
}
