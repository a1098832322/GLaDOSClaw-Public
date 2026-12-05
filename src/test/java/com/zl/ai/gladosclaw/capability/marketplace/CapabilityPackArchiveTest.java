package com.zl.ai.gladosclaw.capability.marketplace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class CapabilityPackArchiveTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir Path temp;

    @Test
    void rejectsTraversalWithoutWritingOutsideStaging() throws Exception {
        Path root = temp.resolve("packs");
        Path archive = temp.resolve("traversal.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            entry(zip, "pack.json", manifest("safe-pack", "published"));
            entry(zip, "../escaped.txt", "must not escape");
        }
        assertThrows(PackValidationException.class, () -> new CapabilityPackArchive(root).installDraft(archive));
        assertFalse(Files.exists(temp.resolve("escaped.txt")));
        assertFalse(Files.exists(root.resolve("safe-pack")));
        assertStagingClean(root);
    }

    @Test
    void rejectsBuiltinIdAndDoesNotChangeBuiltin() throws Exception {
        Path root = temp.resolve("packs");
        byte[] before = resource("packs/coding/pack.json").readAllBytes();
        Path archive = packZip(temp.resolve("coding.zip"), "coding", "published", "");
        PackValidationException error = assertThrows(PackValidationException.class,
                () -> new CapabilityPackArchive(root).installDraft(archive));
        assertTrue(error.errors().stream().anyMatch(value -> value.contains("内置")));
        assertArrayEquals(before, resource("packs/coding/pack.json").readAllBytes());
        assertFalse(Files.exists(root.resolve("coding")));
        assertStagingClean(root);
    }

    @Test
    void validationFailureHasErrorsAndCleansStagingAndTarget() throws Exception {
        Path root = temp.resolve("packs");
        Path archive = packZip(temp.resolve("invalid.zip"), "bad-pack", "published", "");
        // Replace the manifest with an invalid manifest and omit required package resources.
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            entry(zip, "bad-pack/pack.json", "{\"id\":\"bad-pack\",\"version\":\"bad\"}");
        }
        PackValidationException error = assertThrows(PackValidationException.class,
                () -> new CapabilityPackArchive(root).installDraft(archive));
        assertFalse(error.errors().isEmpty());
        assertNotNull(error.report());
        assertFalse(Files.exists(root.resolve("bad-pack")));
        assertStagingClean(root);
    }

    @Test
    void rejectsUnixSymlinkFromCentralDirectory() throws Exception {
        Path archive = packZip(temp.resolve("symlink.zip"), "symlink-pack", "published", "");
        Path link = temp.resolve("link-target");
        Files.writeString(link, "target");
        Path linked = temp.resolve("symlink-entry");
        Files.createSymbolicLink(linked, link.getFileName());
        // Create through the platform ZIP tool to preserve Unix external attributes.
        Process process = new ProcessBuilder("zip", "-q", "-y", archive.toAbsolutePath().toString(),
                linked.getFileName().toString()).directory(temp.toFile()).start();
        assertEquals(0, process.waitFor());
        PackValidationException error = assertThrows(PackValidationException.class,
                () -> new CapabilityPackArchive(temp.resolve("packs")).installDraft(archive));
        assertTrue(error.errors().stream().anyMatch(message -> message.contains("符号链接")));
        assertStagingClean(temp.resolve("packs"));
    }

    @Test
    void existingLocalPackIsNeverOverwritten() throws Exception {
        Path root = temp.resolve("packs");
        Path target = root.resolve("local-pack");
        Files.createDirectories(target);
        Files.writeString(target.resolve("sentinel.txt"), "keep");
        Path archive = packZip(temp.resolve("local.zip"), "local-pack", "published", "wrapper");
        assertThrows(PackValidationException.class, () -> new CapabilityPackArchive(root).installDraft(archive));
        assertEquals("keep", Files.readString(target.resolve("sentinel.txt")));
        assertFalse(Files.exists(target.resolve("pack.json")));
        assertStagingClean(root);
    }

    @Test
    void exportsLocalAndBuiltinWithRootManifestWithoutClosingCallerStream() throws Exception {
        Path root = temp.resolve("packs");
        Path installed = new CapabilityPackArchive(root).installDraft(
                packZip(temp.resolve("local-export.zip"), "local-export", "published", "")).root();
        TrackingOutputStream local = new TrackingOutputStream();
        new CapabilityPackArchive(root).exportZip("local-export", local);
        assertFalse(local.closed);
        Map<String, String> localEntries = unzip(local.toByteArray());
        assertTrue(localEntries.containsKey("pack.json"));
        assertEquals("draft", MAPPER.readTree(localEntries.get("pack.json")).get("status").asText());

        ByteArrayOutputStream builtin = new ByteArrayOutputStream();
        new CapabilityPackArchive(root).exportZip("coding", builtin);
        Map<String, String> builtinEntries = unzip(builtin.toByteArray());
        assertTrue(builtinEntries.containsKey("pack.json"));
        assertTrue(builtinEntries.containsKey("PACK.md"));
        assertEquals("coding", MAPPER.readTree(builtinEntries.get("pack.json")).get("id").asText());
        assertTrue(Files.isDirectory(installed));
    }

    static Path packZip(Path path, String id, String status, String wrapper) throws IOException {
        String prefix = wrapper == null || wrapper.isEmpty() ? "" : wrapper + "/";
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
            entry(zip, prefix + "pack.json", manifest(id, status));
            entry(zip, prefix + "PACK.md", "A concise review workflow for the installed pack.");
            entry(zip, prefix + "blueprint.md", "Review and test.");
            entry(zip, prefix + "evals/cases.jsonl", """
                    {"task":"one","acceptance":"ok"}
                    {"task":"two","acceptance":"ok"}
                    {"task":"three","acceptance":"ok"}
                    """);
        }
        return path;
    }

    static String manifest(String id, String status) {
        return "{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"1.0.0\","
                + "\"name\":\"Test pack\",\"description\":\"Test\",\"status\":\"" + status + "\"}";
    }

    static void entry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static java.io.InputStream resource(String name) {
        return CapabilityPackArchiveTest.class.getClassLoader().getResourceAsStream(name);
    }

    private static Map<String, String> unzip(byte[] bytes) throws IOException {
        Map<String, String> result = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                result.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return result;
    }

    private static void assertStagingClean(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.list(root)) {
            assertTrue(paths.noneMatch(path -> path.getFileName().toString().startsWith(".installing-")));
        }
    }

    private static final class TrackingOutputStream extends ByteArrayOutputStream {
        boolean closed;
        @Override public void close() { closed = true; }
    }
}
