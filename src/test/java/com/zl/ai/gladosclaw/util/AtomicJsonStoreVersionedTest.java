package com.zl.ai.gladosclaw.util;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-X-R02：版本化原子持久化文档的读写与迁移错误语义。 */
class AtomicJsonStoreVersionedTest {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public static class Sample {
        public String name = "";
        public List<String> items = List.of();
    }

    @TempDir
    Path tempDir;

    @Test
    void roundTripsSchemaVersionField() throws IOException {
        Path target = tempDir.resolve("versioned.json");
        Sample sample = new Sample();
        sample.name = "pairing";
        sample.items = List.of("a", "b");

        AtomicJsonStore.writeVersioned(target, MAPPER, 2, sample);

        AtomicJsonStore.VersionedRead<Sample> read =
                AtomicJsonStore.readVersioned(target, MAPPER, 2, Sample.class);
        assertEquals(2, read.schemaVersion());
        assertEquals("pairing", read.data().name);
        assertEquals(List.of("a", "b"), read.data().items);
        // 版本字段不透传到数据对象
        assertTrue(MAPPER.readTree(AtomicJsonStore.read(target)).has("schemaVersion"));
    }

    @Test
    void missingSchemaVersionIsTreatedAsV1() throws IOException {
        Path target = tempDir.resolve("legacy.json");
        AtomicJsonStore.write(target, "{\"name\":\"legacy\",\"items\":[]}");

        AtomicJsonStore.VersionedRead<Sample> read =
                AtomicJsonStore.readVersioned(target, MAPPER, 1, Sample.class);
        assertEquals(1, read.schemaVersion());
        assertEquals("legacy", read.data().name);
    }

    @Test
    void newerSchemaVersionIsRejectedWithMigrationError() throws IOException {
        Path target = tempDir.resolve("future.json");
        Sample sample = new Sample();
        sample.name = "future";
        AtomicJsonStore.writeVersioned(target, MAPPER, 99, sample);

        IOException error = assertThrows(IOException.class,
                () -> AtomicJsonStore.readVersioned(target, MAPPER, 2, Sample.class));
        assertTrue(error.getMessage().contains("schema 版本过新"), error.getMessage());
        assertTrue(error.getMessage().contains("迁移"), error.getMessage());
    }
}
