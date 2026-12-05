package com.zl.ai.gladosclaw.webtools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IntegrationStoreSecretStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void descriptorRoundtripAndDelete() throws Exception {
        IntegrationStore store = new IntegrationStore(tempDir);
        IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekSearch();
        descriptor.setId("custom-search");

        store.save(descriptor);
        assertTrue(Files.exists(tempDir.resolve("integrations/custom-search.json")));

        List<IntegrationDescriptor> all = store.loadAll();
        assertEquals(1, all.size());
        assertEquals("custom-search", all.get(0).getId());
        assertEquals(IntegrationCategory.SEARCH, all.get(0).getCategory());
        assertEquals("$.results", all.get(0).getResponse().getResultsPath());
        assertEquals("Bearer {secret.apiKey}",
                all.get(0).getRequest().getHeaders().get("Authorization"));

        assertTrue(store.find("custom-search").isPresent());
        assertFalse(store.find("missing").isPresent());

        assertTrue(store.delete("custom-search"));
        assertFalse(store.find("custom-search").isPresent());
        assertTrue(store.loadAll().isEmpty());
    }

    @Test
    void malformedFileIsSkippedWithWarning() throws Exception {
        IntegrationStore store = new IntegrationStore(tempDir);
        IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekSearch();
        descriptor.setId("custom-search");
        store.save(descriptor);
        Path broken = tempDir.resolve("integrations/broken.json");
        Files.writeString(broken, "{ this is not json");

        List<IntegrationDescriptor> all = store.loadAll();
        assertEquals(1, all.size());
        assertFalse(store.warnings().isEmpty());
        assertTrue(store.warnings().get(0).contains("broken.json"));
    }

    @Test
    void duplicateIdSkipsLaterFileWithWarning() throws Exception {
        IntegrationStore store = new IntegrationStore(tempDir);
        IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekFetch();
        descriptor.setId("custom-fetch");
        store.save(descriptor);
        // 手工复制一份不同文件名、相同 id 的描述符
        Files.copy(tempDir.resolve("integrations/custom-fetch.json"),
                tempDir.resolve("integrations/zzz-copy.json"));

        List<IntegrationDescriptor> all = store.loadAll();
        assertEquals(1, all.size());
        assertTrue(store.warnings().stream().anyMatch(w -> w.contains("id 冲突")));
    }

    @Test
    void builtInAliasesAreReservedAndCannotBeSavedOrLoaded() throws Exception {
        IntegrationStore store = new IntegrationStore(tempDir);
        for (String id : List.of("brave", "builtin", "deepseek",
                "deepseek-search", "deepseek-fetch", "none")) {
            assertTrue(IntegrationStore.isReservedId(id), id);
            IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekSearch();
            descriptor.setId(id);
            assertThrows(IllegalArgumentException.class, () -> store.save(descriptor), id);
        }

        // 手工放入的保留别名文件必须被 loadAll 跳过并告警
        IntegrationDescriptor forged = BuiltinDescriptors.deepSeekSearch();
        Files.createDirectories(tempDir.resolve("integrations"));
        Files.writeString(tempDir.resolve("integrations/aliased.json"),
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsString(forged));
        assertTrue(store.loadAll().isEmpty());
        assertTrue(store.warnings().stream()
                .anyMatch(w -> w.contains("保留别名")), store.warnings().toString());
    }

    @Test
    void rejectsPathTraversalIds() {
        IntegrationStore store = new IntegrationStore(tempDir);
        IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekFetch();
        descriptor.setId("../evil");
        assertThrows(IllegalArgumentException.class, () -> store.save(descriptor));
        assertFalse(IntegrationStore.isSafeId("../evil"));
        assertFalse(IntegrationStore.isSafeId("a/b"));
        assertTrue(IntegrationStore.isSafeId("deepseek-fetch"));
    }

    @Test
    void secretsMergeKeepOldOnBlankAndDelete() throws Exception {
        SecretStore store = new SecretStore(tempDir);
        store.put("deepseek-search", Map.of("apiKey", "sk-1"));
        assertEquals("sk-1", store.get("deepseek-search").get("apiKey"));

        store.put("deepseek-search", Map.of("apiKey", "   ", "user", "u"));
        Map<String, String> values = store.get("deepseek-search");
        assertEquals("sk-1", values.get("apiKey"), "空白值不应覆盖旧密钥");
        assertEquals("u", values.get("user"));

        store.put("deepseek-search", Map.of("apiKey", "sk-2"));
        assertEquals("sk-2", store.get("deepseek-search").get("apiKey"));

        store.delete("deepseek-search");
        assertTrue(store.get("deepseek-search").isEmpty());
    }

    @Test
    void secretsFileHasOwnerOnlyPermissionsWhenPosixSupported() throws Exception {
        SecretStore store = new SecretStore(tempDir);
        assertEquals(Map.of(), store.get("anything"));
        store.put("id1", Map.of("apiKey", "sk-1"));

        Path file = tempDir.resolve("secrets.json");
        assertTrue(Files.isRegularFile(file));
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file);
            assertEquals(PosixFilePermissions.fromString("rw-------"), permissions);
        }
    }

    @Test
    void reloadsSecretsFromDisk() throws Exception {
        SecretStore first = new SecretStore(tempDir);
        first.put("id1", Map.of("apiKey", "sk-1"));

        SecretStore second = new SecretStore(tempDir);
        assertEquals("sk-1", second.get("id1").get("apiKey"));
        assertNotNull(second.file());
    }
}
