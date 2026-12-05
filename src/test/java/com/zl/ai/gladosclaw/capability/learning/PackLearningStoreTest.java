package com.zl.ai.gladosclaw.capability.learning;

import com.zl.ai.gladosclaw.capability.CapabilityPack;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PackLearningStoreTest {

    @TempDir Path temp;

    @Test
    void appendsConcreteChineseCorrectionWithFixedUtcDate() throws Exception {
        Path localRoot = temp.resolve("learned");
        PackLearningStore store = new PackLearningStore(localRoot,
                Clock.fixed(Instant.parse("2026-03-01T23:45:00Z"), ZoneOffset.UTC));

        PackLearningStore.Result result = store.append(pack("local-pack", "published",
                CapabilityPack.Source.LOCAL, temp.resolve("source")),
                "不要输出笼统总结，应该列出具体改动文件");

        assertEquals(PackLearningStore.Status.APPENDED, result.status());
        assertEquals(localRoot.resolve("local-pack/learned.md").toAbsolutePath().normalize(), result.path());
        assertEquals("- 2026-03-01: 不要输出笼统总结，应该列出具体改动文件\n",
                Files.readString(result.path()));
    }

    @Test
    void ignoresGenericCorrectionWithoutWriting() throws Exception {
        PackLearningStore store = new PackLearningStore(temp.resolve("learned"), fixedClock());
        CapabilityPack.Loaded pack = pack("generic-pack", "published",
                CapabilityPack.Source.LOCAL, temp.resolve("source"));

        PackLearningStore.Result result = store.append(pack, "你错了");

        assertEquals(PackLearningStore.Status.IGNORED, result.status());
        assertFalse(Files.exists(result.path()));
        assertEquals("", store.read("generic-pack"));
    }

    @Test
    void suppressesDuplicatesAfterPunctuationAndWhitespaceNormalization() throws Exception {
        PackLearningStore store = new PackLearningStore(temp.resolve("learned"), fixedClock());
        CapabilityPack.Loaded pack = pack("duplicate-pack", "published",
                CapabilityPack.Source.LOCAL, temp.resolve("source"));

        assertEquals(PackLearningStore.Status.APPENDED,
                store.append(pack, "不要写成总结，应该列出具体步骤！").status());
        PackLearningStore.Result duplicate = store.append(pack, "不要 写成总结，应该列出具体步骤。");

        assertEquals(PackLearningStore.Status.DUPLICATE, duplicate.status());
        assertEquals(1, Files.readAllLines(duplicate.path()).size());
    }

    @Test
    void learnsBothPublishedBuiltinAndLocalPacks() throws Exception {
        Path localRoot = temp.resolve("learned");
        PackLearningStore store = new PackLearningStore(localRoot, fixedClock());

        PackLearningStore.Result builtin = store.append(
                pack("builtin-pack", "published", CapabilityPack.Source.BUILTIN, null),
                "应该先列出约束，再给出最终结论");
        PackLearningStore.Result local = store.append(
                pack("local-pack", "published", CapabilityPack.Source.LOCAL, temp.resolve("local-source")),
                "应该先列出步骤，再给出最终结论");

        assertTrue(builtin.appended());
        assertTrue(local.appended());
        assertEquals(localRoot.resolve("builtin-pack/learned.md"), builtin.path());
        assertEquals(localRoot.resolve("local-pack/learned.md"), local.path());
    }

    @Test
    void rejectsDraftPacksAndInvalidIds() {
        PackLearningStore store = new PackLearningStore(temp.resolve("learned"), fixedClock());

        assertThrows(IllegalArgumentException.class, () -> store.append(
                pack("draft-pack", "draft", CapabilityPack.Source.LOCAL, temp.resolve("source")),
                "应该列出具体步骤"));
        assertThrows(IllegalArgumentException.class, () -> store.append(
                pack("../escape", "published", CapabilityPack.Source.LOCAL, temp.resolve("source")),
                "应该列出具体步骤"));
        assertThrows(IllegalArgumentException.class, () -> store.read("-bad"));
    }

    @Test
    void boundsExcerptAtExactly2000Characters() throws Exception {
        PackLearningStore store = new PackLearningStore(temp.resolve("learned"), fixedClock());
        String exactlyAtLimit = "应该" + "改".repeat(1998);
        String overLimit = "应该" + "写".repeat(2000);
        assertEquals(2000, store.extract(exactlyAtLimit).length());

        PackLearningStore.Result result = store.append(
                pack("excerpt-pack", "published", CapabilityPack.Source.LOCAL, temp.resolve("source")),
                overLimit);

        assertEquals(PackLearningStore.Status.APPENDED, result.status());
        assertEquals(2000, result.excerpt().length());
        assertEquals("应该" + "写".repeat(1998), result.excerpt());
    }

    @Test
    void refusesAppendThatWouldExceed64KiB() throws Exception {
        Path localRoot = temp.resolve("learned");
        PackLearningStore store = new PackLearningStore(localRoot, fixedClock());
        CapabilityPack.Loaded pack = pack("limit-pack", "published",
                CapabilityPack.Source.LOCAL, temp.resolve("source"));
        Path learned = localRoot.resolve("limit-pack/learned.md");
        Files.createDirectories(learned.getParent());
        byte[] existing = "x".repeat(PackLearningStore.MAX_FILE_BYTES - 10)
                .getBytes(StandardCharsets.UTF_8);
        Files.write(learned, existing);

        PackLearningStore.Result result = store.append(pack, "应该列出所有具体修改步骤");

        assertEquals(PackLearningStore.Status.LIMIT_REACHED, result.status());
        assertArrayEquals(existing, Files.readAllBytes(learned));
    }

    @Test
    void learningNeverChangesPackSourceFiles() throws Exception {
        Path source = temp.resolve("source");
        Files.createDirectories(source);
        Path manifestPath = source.resolve("pack.json");
        Path markdownPath = source.resolve("PACK.md");
        byte[] manifestBefore = "{\"id\":\"source-pack\"}".getBytes(StandardCharsets.UTF_8);
        byte[] markdownBefore = "原始能力包指导".getBytes(StandardCharsets.UTF_8);
        Files.write(manifestPath, manifestBefore);
        Files.write(markdownPath, markdownBefore);
        CapabilityPack.Loaded pack = pack("source-pack", "published", CapabilityPack.Source.LOCAL, source);
        String contentHash = pack.contentHash();
        PackLearningStore store = new PackLearningStore(temp.resolve("learned"), fixedClock());

        assertTrue(store.append(pack, "不要省略测试结果，应该给出具体命令").appended());

        assertArrayEquals(manifestBefore, Files.readAllBytes(manifestPath));
        assertArrayEquals(markdownBefore, Files.readAllBytes(markdownPath));
        assertEquals(contentHash, pack.contentHash());
    }

    @Test
    void rejectsSymlinkedLearningFileWhenPlatformSupportsSymlinks() throws Exception {
        Path localRoot = temp.resolve("learned");
        PackLearningStore store = new PackLearningStore(localRoot, fixedClock());
        Path packDirectory = localRoot.resolve("link-pack");
        Path learned = packDirectory.resolve("learned.md");
        Path outside = temp.resolve("outside.md");
        Files.createDirectories(packDirectory);
        Files.writeString(outside, "do not modify");
        try {
            Files.createSymbolicLink(learned, outside.toAbsolutePath());
        } catch (UnsupportedOperationException | IOException | SecurityException exception) {
            Assumptions.abort("Symbolic links are not supported: " + exception);
        }

        assertThrows(IOException.class, () -> store.append(
                pack("link-pack", "published", CapabilityPack.Source.LOCAL, temp.resolve("source")),
                "应该列出具体修改步骤"));
        assertEquals("do not modify", Files.readString(outside));
        assertTrue(Files.isSymbolicLink(learned));
    }

    private static Clock fixedClock() {
        return Clock.fixed(Instant.parse("2026-03-01T12:00:00Z"), ZoneOffset.UTC);
    }

    private static CapabilityPack.Loaded pack(String id, String status,
                                               CapabilityPack.Source source, Path root) {
        CapabilityPack manifest = new CapabilityPack();
        manifest.setId(id);
        manifest.setVersion("1.0.0");
        manifest.setName(id);
        manifest.setStatus(status);
        manifest.normalize();
        return new CapabilityPack.Loaded(manifest, source, root, "PACK source",
                "test-content-hash", List.of());
    }
}
