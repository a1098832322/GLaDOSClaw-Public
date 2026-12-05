package com.zl.ai.gladosclaw.capability;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.SessionMetadata;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CapabilityPackWorkbenchTest {
    @Test
    void previewUsesRealStablePromptAndBudget(@TempDir Path root) {
        String old = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
            var service = new CapabilityPackService(new Config(), sessions, root.resolve("packs"), root.resolve("config.json"));
            Map<String, Object> first = service.workbenchPreview(List.of("writing", "coding"));
            Map<String, Object> second = service.workbenchPreview(List.of("writing", "coding"));
            assertEquals(first, second);
            assertTrue(first.get("prompt").toString().contains("已启用的能力包"));
            assertTrue(first.get("prompt").toString().contains("交付前验收"));
            assertTrue((int) first.get("estimatedTokens") > 0);
            assertEquals(false, first.get("degraded"));
            assertThrows(IllegalArgumentException.class, () -> service.workbenchPreview(List.of("missing")));
            assertThrows(IllegalArgumentException.class, () -> service.workbenchPreview(List.of("coding", "testing", "writing", "office")));
        } finally { restoreHome(old); }
    }

    @Test
    void recommendedBuiltinSurvivesIsolatedContextLoaderAndRepeatedBinding(@TempDir Path root) throws Exception {
        String old = System.getProperty("user.home");
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        System.setProperty("user.home", root.toString());
        Thread.currentThread().setContextClassLoader(new ClassLoader(null) {});
        try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
            var service = service(root, sessions);
            var writing = service.getRegistry().find("writing").orElseThrow();
            var requested = new SessionMetadata.CapabilityPackBinding(
                    "writing", writing.manifest().getVersion(), writing.contentHash(), "recommendation", null);
            var first = service.setSessionPacks("web:recommendation", List.of(requested), "recommendation");
            var second = service.setSessionPacks("web:recommendation", List.of(requested), "recommendation");
            assertEquals(List.of("writing"), first.stream()
                    .map(SessionMetadata.CapabilityPackBinding::getId).toList());
            assertBinding(second.get(0), first.get(0));
            var persisted = service.sessionPacks("web:recommendation");
            assertEquals(1, persisted.size());
            assertBinding(persisted.get(0), first.get(0));
            try (SessionManager restored = new SessionManager(root.resolve("sessions").toString())) {
                var bindings = restored.getOrCreate("web:recommendation").getMetadata().getCapabilityPacks();
                assertEquals(1, bindings.size());
                assertBinding(bindings.get(0), first.get(0));
            }
        } finally {
            Thread.currentThread().setContextClassLoader(original);
            restoreHome(old);
        }
    }

    @Test
    void copiedPackEditChangesTextAndHashAndChecksConcurrency(@TempDir Path root) throws Exception {
        String old = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
            var service = service(root, sessions);
            service.copyAsLocal("writing", "writing-custom", "owner");
            var before = service.getRegistry().find("writing-custom").orElseThrow();
            ObjectNode manifest = manifest(before.root());
            String version = manifest.path("version").asText();
            manifest.put("description", "edited locally");
            String markdown = before.packMarkdown() + "\n新增编辑内容。\n";

            var saved = service.edit("writing-custom", manifest, markdown, before.contentHash(), "owner");
            var after = service.getRegistry().find("writing-custom").orElseThrow();
            assertEquals("edited locally", saved.get("description"));
            assertEquals(markdown, Files.readString(after.root().resolve("PACK.md")));
            assertNotEquals(before.contentHash(), after.contentHash());
            assertEquals(version, after.manifest().getVersion());
            assertEquals("writing-custom", after.manifest().getId());
            assertThrows(IllegalStateException.class, () -> service.edit("writing-custom", manifest,
                    "stale write", before.contentHash(), "owner"));
            assertEquals(markdown, Files.readString(after.root().resolve("PACK.md")));
            assertThrows(IllegalArgumentException.class,
                    () -> service.copyAsLocal("writing-custom", "another-copy", "owner"));
        } finally { restoreHome(old); }
    }

    @Test
    void editingPublishedPackAlwaysReturnsToDraftWithoutChangingIdOrVersion(@TempDir Path root) throws Exception {
        String old = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
            var service = service(root, sessions);
            service.copyAsLocal("writing", "writing-custom", "owner");
            service.publish("writing-custom", true, "reviewer");
            var before = service.getRegistry().find("writing-custom").orElseThrow();
            ObjectNode manifest = manifest(before.root());
            String version = before.manifest().getVersion();
            manifest.put("status", "published");

            var saved = service.edit("writing-custom", manifest,
                    before.packMarkdown() + "\n需要重新审核。\n", before.contentHash(), "owner");
            var after = service.getRegistry().find("writing-custom").orElseThrow();
            assertEquals("draft", saved.get("status"));
            assertEquals("draft", after.manifest().getStatus());
            assertEquals("draft", manifest(after.root()).path("status").asText());
            assertEquals("writing-custom", after.manifest().getId());
            assertEquals(version, after.manifest().getVersion());
            assertThrows(IllegalArgumentException.class, () -> service.setDefaults(List.of("writing-custom"), "owner"));
        } finally { restoreHome(old); }
    }

    @Test
    void invalidManifestOrIdDoesNotTouchEitherFile(@TempDir Path root) throws Exception {
        String old = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
            var service = service(root, sessions);
            service.copyAsLocal("writing", "writing-custom", "owner");
            var pack = service.getRegistry().find("writing-custom").orElseThrow();
            byte[] manifestBefore = Files.readAllBytes(pack.root().resolve("pack.json"));
            byte[] markdownBefore = Files.readAllBytes(pack.root().resolve("PACK.md"));
            ObjectNode wrongId = manifest(pack.root());
            wrongId.put("id", "other-id");
            assertThrows(IllegalArgumentException.class,
                    () -> service.edit("writing-custom", wrongId, pack.packMarkdown(), null, "owner"));
            ObjectNode invalid = manifest(pack.root());
            invalid.put("notAllowed", true);
            assertThrows(IllegalArgumentException.class,
                    () -> service.edit("writing-custom", invalid, pack.packMarkdown() + "changed", null, "owner"));
            assertArrayEquals(manifestBefore, Files.readAllBytes(pack.root().resolve("pack.json")));
            assertArrayEquals(markdownBefore, Files.readAllBytes(pack.root().resolve("PACK.md")));
        } finally { restoreHome(old); }
    }

    @Test
    void secondFileReplacementFailureRestoresBothOriginalFiles(@TempDir Path root) throws Exception {
        String old = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
            var service = service(root, sessions);
            service.copyAsLocal("writing", "writing-custom", "owner");
            var pack = service.getRegistry().find("writing-custom").orElseThrow();
            Path manifestPath = pack.root().resolve("pack.json");
            Path markdownPath = pack.root().resolve("PACK.md");
            Path savedMarkdown = root.resolve("original-PACK.md");
            byte[] manifestBefore = Files.readAllBytes(manifestPath);
            byte[] markdownBefore = Files.readAllBytes(markdownPath);
            ObjectNode changed = manifest(pack.root());
            changed.put("description", "must roll back");

            Files.move(markdownPath, savedMarkdown);
            Files.createDirectory(markdownPath); // Atomic replacement of PACK.md now fails.
            try {
                assertThrows(IllegalStateException.class, () -> service.edit("writing-custom", changed,
                        pack.packMarkdown() + "changed", pack.contentHash(), "owner"));
                assertArrayEquals(manifestBefore, Files.readAllBytes(manifestPath));
            } finally {
                Files.delete(markdownPath);
                Files.move(savedMarkdown, markdownPath);
            }
            assertArrayEquals(markdownBefore, Files.readAllBytes(markdownPath));
            try (var children = Files.list(pack.root())) {
                assertTrue(children.noneMatch(path -> path.getFileName().toString().startsWith(".pack-")));
            }
        } finally { restoreHome(old); }
    }

    @Test
    void draftAndPublishedLocalPacksCanBeDeletedButBuiltinsCannotChange(@TempDir Path root) throws Exception {
        String old = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
            var service = service(root, sessions);
            service.copyAsLocal("writing", "draft-local", "owner");
            Path draftRoot = service.getRegistry().find("draft-local").orElseThrow().root();
            assertThrows(IllegalArgumentException.class, () -> service.delete("draft-local", false, "owner"));
            assertTrue(Files.exists(draftRoot));
            assertEquals(true, service.delete("draft-local", true, "owner").get("deleted"));
            assertFalse(Files.exists(draftRoot));

            service.copyAsLocal("writing", "published-local", "owner");
            service.publish("published-local", true, "reviewer");
            Path publishedRoot = service.getRegistry().find("published-local").orElseThrow().root();
            service.delete("published-local", true, "owner");
            assertFalse(Files.exists(publishedRoot));
            assertTrue(service.getRegistry().find("published-local").isEmpty());

            var builtin = service.getRegistry().find("writing").orElseThrow();
            assertThrows(IllegalArgumentException.class, () -> service.edit("writing",
                    WebUtils.MAPPER.valueToTree(builtin.manifest()), builtin.packMarkdown(), null, "owner"));
            assertThrows(IllegalArgumentException.class, () -> service.delete("writing", true, "owner"));
            assertTrue(service.getRegistry().find("writing").isPresent());
        } finally { restoreHome(old); }
    }

    @Test
    void deletionPersistsDefaultAndEveryWebSessionBindingCleanup(@TempDir Path root) throws Exception {
        String old = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
            Config config = new Config();
            var service = new CapabilityPackService(config, sessions, root.resolve("packs"), root.resolve("config.json"));
            service.copyAsLocal("writing", "writing-custom", "owner");
            service.publish("writing-custom", true, "reviewer");
            service.setDefaults(List.of("writing-custom"), "owner");
            service.setSessionPacks("web:first", List.of(binding("writing-custom")), "owner");
            service.setSessionPacks("web:second", List.of(binding("writing-custom")), "owner");

            service.delete("writing-custom", true, "owner");
            assertTrue(config.getCapabilityPacks().getDefaults().isEmpty());
            assertTrue(service.sessionPacks("web:first").isEmpty());
            assertTrue(service.sessionPacks("web:second").isEmpty());
            assertTrue(ConfigLoader.load(root.resolve("config.json").toString())
                    .getCapabilityPacks().getDefaults().isEmpty());
            try (SessionManager restoredSessions = new SessionManager(root.resolve("sessions").toString())) {
                assertTrue(restoredSessions.getOrCreate("web:first").getMetadata().getCapabilityPacks().isEmpty());
                assertTrue(restoredSessions.getOrCreate("web:second").getMetadata().getCapabilityPacks().isEmpty());
            }
        } finally { restoreHome(old); }
    }

    @Test
    void symlinkedPackRootIsRejectedWithoutTouchingTarget(@TempDir Path root) throws Exception {
        String old = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
            var service = service(root, sessions);
            service.copyAsLocal("writing", "writing-custom", "owner");
            Path packRoot = root.resolve("packs/writing-custom");
            Path outside = root.resolve("outside-pack");
            Files.move(packRoot, outside, StandardCopyOption.ATOMIC_MOVE);
            try {
                Files.createSymbolicLink(packRoot, outside);
            } catch (UnsupportedOperationException | java.nio.file.FileSystemException e) {
                return; // Filesystem does not support this security test.
            }
            service.getRegistry().reload();
            assertThrows(IllegalArgumentException.class, () -> service.delete("writing-custom", true, "owner"));
            assertTrue(Files.exists(outside.resolve("pack.json")));
            assertTrue(Files.isSymbolicLink(packRoot));
        } finally { restoreHome(old); }
    }

    private static CapabilityPackService service(Path root, SessionManager sessions) {
        return new CapabilityPackService(new Config(), sessions, root.resolve("packs"), root.resolve("config.json"));
    }

    private static ObjectNode manifest(Path packRoot) throws Exception {
        return (ObjectNode) WebUtils.MAPPER.readTree(Files.readString(packRoot.resolve("pack.json")));
    }

    private static SessionMetadata.CapabilityPackBinding binding(String id) {
        return new SessionMetadata.CapabilityPackBinding(id, "", "", "user", null);
    }

    private static void assertBinding(SessionMetadata.CapabilityPackBinding actual,
                                      SessionMetadata.CapabilityPackBinding expected) {
        assertEquals(expected.getId(), actual.getId());
        assertEquals(expected.getVersion(), actual.getVersion());
        assertEquals(expected.getContentHash(), actual.getContentHash());
        assertEquals(expected.getEnabledBy(), actual.getEnabledBy());
        assertEquals(expected.getEnabledAt(), actual.getEnabledAt());
    }

    private static void restoreHome(String old) {
        if (old == null) System.clearProperty("user.home"); else System.setProperty("user.home", old);
    }
}
