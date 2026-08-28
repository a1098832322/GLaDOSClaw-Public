package com.zl.ai.gladosclaw.marketplace;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class MarketplaceArchiveInstallerTest {

    @Test
    void normalizesScopedClawHubNamesWithoutAllowingTraversal() throws Exception {
        assertEquals("openclaw-qqbot",
                MarketplaceArchiveInstaller.safeInstallName("@openclaw/qqbot", "fallback"));
        assertEquals("owner-plugin",
                MarketplaceArchiveInstaller.safeInstallName("owner/plugin", "fallback"));
        assertThrows(IOException.class,
                () -> MarketplaceArchiveInstaller.safeInstallName("../outside", "fallback"));
    }

    @Test
    void installsNestedSkillZipAndReplacesExistingVersion() throws Exception {
        Path workspace = Files.createTempDirectory("clawhub-install-test-");
        try {
            Path first = createZip(workspace, "skill-v1/SKILL.md", "version: 1");
            Path target = MarketplaceArchiveInstaller.extractAndInstall(
                    first, workspace.resolve("skills"), "demo-skill", "SKILL.md");
            assertEquals("version: 1", Files.readString(target.resolve("SKILL.md")));

            Path second = createZip(workspace, "demo-skill/SKILL.md", "version: 2");
            target = MarketplaceArchiveInstaller.extractAndInstall(
                    second, workspace.resolve("skills"), "demo-skill", "SKILL.md");
            assertEquals("version: 2", Files.readString(target.resolve("SKILL.md")));
        } finally {
            MarketplaceArchiveInstaller.deleteRecursively(workspace);
        }
    }

    @Test
    void rejectsZipSlipEntry() throws Exception {
        Path workspace = Files.createTempDirectory("clawhub-zip-slip-test-");
        try {
            Path archive = createZip(workspace, "../outside.txt", "blocked");
            assertThrows(IOException.class, () -> MarketplaceArchiveInstaller.extractAndInstall(
                    archive, workspace.resolve("skills"), "demo-skill", "SKILL.md"));
            assertFalse(Files.exists(workspace.resolve("outside.txt")));
        } finally {
            MarketplaceArchiveInstaller.deleteRecursively(workspace);
        }
    }

    @Test
    void rejectsSymbolicLinkInstallParent() throws Exception {
        Path workspace = Files.createTempDirectory("clawhub-symlink-test-");
        try {
            Path realParent = workspace.resolve("real");
            Files.createDirectories(realParent);
            Path linkParent = workspace.resolve("link");
            try {
                Files.createSymbolicLink(linkParent, realParent);
            } catch (UnsupportedOperationException | java.nio.file.FileSystemException e) {
                return; // Symbolic links may be unavailable on the host filesystem.
            }
            Path archive = createZip(workspace, "demo-skill/SKILL.md", "blocked");
            assertThrows(IOException.class, () -> MarketplaceArchiveInstaller.extractAndInstall(
                    archive, linkParent, "demo-skill", "SKILL.md"));
            assertFalse(Files.exists(realParent.resolve("demo-skill")));
        } finally {
            MarketplaceArchiveInstaller.deleteRecursively(workspace);
        }
    }

    private Path createZip(Path directory, String entryName, String content) throws IOException {
        Path zip = Files.createTempFile(directory, "artifact-", ".zip");
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(zip))) {
            output.putNextEntry(new ZipEntry(entryName));
            output.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            output.closeEntry();
        }
        return zip;
    }
}
