package com.zl.ai.gladosclaw.share;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.knowledge.EmbeddingConfig;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseConfig;
import com.zl.ai.gladosclaw.knowledge.VectorStoreConfig;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 预览（设计 §7.2）：只做解密与差异对比，不修改 Config、不写盘。
 * 重点覆盖冲突矩阵、密钥脱敏与"预览结果可直接用于导入决策"。
 */
class ShareInspectorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ShareSelection selection(String provider) {
        return new ShareSelection(java.util.List.of(provider), java.util.List.of(),
                java.util.List.of(), true, null);
    }

    private String shareText(Config source, String provider, String password) {
        ShareExporter exporter = new ShareExporter(MAPPER);
        JsonNode bundle = exporter.buildBundle(source, selection(provider), "test");
        ShareCipher.Encrypted encrypted = new ShareCipher()
                .encrypt(bundle.toString(), password.toCharArray());
        return encrypted.envelope().toString();
    }

    private Config localConfig() {
        Config config = new Config();
        config.setProviders(new ProvidersConfig());
        ProvidersConfig.ProviderConfig local =
                new ProvidersConfig.ProviderConfig("https://local.example/v1");
        local.setApiKey("sk-local-secret");
        config.getProviders().addProvider("existing", local);

        config.setModels(new ModelsConfig());
        config.getModels().getDefinitions().put("existing-model",
                new ModelsConfig.ModelDefinition("existing", "existing-model", 128000));
        config.setKnowledgeBase(new KnowledgeBaseConfig());
        return config;
    }

    private Config remoteConfig(String providerName) {
        Config config = new Config();
        config.setProviders(new ProvidersConfig());
        ProvidersConfig.ProviderConfig remote =
                new ProvidersConfig.ProviderConfig("https://remote.example/v1");
        remote.setApiKey("sk-remote-secret-123");
        config.getProviders().addProvider(providerName, remote);

        config.setModels(new ModelsConfig());
        config.getModels().getDefinitions().put("remote-model",
                new ModelsConfig.ModelDefinition(providerName, "remote-model", 128000));
        config.setKnowledgeBase(new KnowledgeBaseConfig());
        return config;
    }

    @Test
    void newProviderIsReportedAsNew() throws Exception {
        Config remote = remoteConfig("remote");
        String text = shareText(remote, "remote", "correct-horse-battery");

        ShareInspector inspector = new ShareInspector(MAPPER, new ShareCipher());
        ShareBundle bundle = inspector.open(text, "correct-horse-battery".toCharArray());
        JsonNode preview = inspector.inspect(localConfig(), bundle);

        assertTrue(preview.path("success").asBoolean());
        JsonNode provider = preview.path("providers").get(0);
        assertEquals("remote", provider.path("name").asText());
        assertEquals("new", provider.path("status").asText());
        assertEquals(1, provider.path("modelCount").asInt());
    }

    @Test
    void existingProviderIsReportedAsConflict() throws Exception {
        Config remote = remoteConfig("existing");
        String text = shareText(remote, "existing", "correct-horse-battery");

        ShareInspector inspector = new ShareInspector(MAPPER, new ShareCipher());
        JsonNode preview = inspector.inspect(localConfig(),
                inspector.open(text, "correct-horse-battery".toCharArray()));

        assertEquals("conflict", preview.path("providers").get(0).path("status").asText());
    }

    @Test
    void previewNeverContainsPlaintextKey() throws Exception {
        Config remote = remoteConfig("remote");
        String text = shareText(remote, "remote", "correct-horse-battery");

        ShareInspector inspector = new ShareInspector(MAPPER, new ShareCipher());
        JsonNode preview = inspector.inspect(localConfig(),
                inspector.open(text, "correct-horse-battery".toCharArray()));

        assertFalse(preview.toString().contains("sk-remote-secret-123"),
                "预览响应不得包含明文 Key");
        JsonNode provider = preview.path("providers").get(0);
        assertTrue(provider.path("hasSecret").asBoolean());
        assertTrue(provider.path("apiKeyMasked").asText().contains("****"));
    }

    @Test
    void templateWithoutSecretsAsksForCredential() throws Exception {
        Config remote = remoteConfig("remote");
        // 不含密钥的模板：apiKey 不落进 payload
        ShareSelection noSecrets = new ShareSelection(java.util.List.of("remote"),
                java.util.List.of(), java.util.List.of(), false, null);
        JsonNode bundle = new ShareExporter(MAPPER).buildBundle(remote, noSecrets, "test");
        String text = new ShareCipher().encrypt(bundle.toString(), "correct-horse-battery".toCharArray())
                .envelope().toString();

        ShareInspector inspector = new ShareInspector(MAPPER, new ShareCipher());
        JsonNode preview = inspector.inspect(localConfig(),
                inspector.open(text, "correct-horse-battery".toCharArray()));

        assertFalse(preview.path("includesSecrets").asBoolean());
        JsonNode provider = preview.path("providers").get(0);
        assertFalse(provider.path("hasSecret").asBoolean());
        assertTrue(provider.path("needsCredential").asBoolean());
    }

    @Test
    void previewDoesNotMutateConfig() throws Exception {
        Config remote = remoteConfig("remote");
        String text = shareText(remote, "remote", "correct-horse-battery");
        Config local = localConfig();
        String before = MAPPER.writeValueAsString(local.getProviders());

        ShareInspector inspector = new ShareInspector(MAPPER, new ShareCipher());
        inspector.inspect(local, inspector.open(text, "correct-horse-battery".toCharArray()));

        assertEquals(before, MAPPER.writeValueAsString(local.getProviders()));
    }

    @Test
    void wrongPasswordIsIndistinguishableFromTampering() throws Exception {
        Config remote = remoteConfig("remote");
        String text = shareText(remote, "remote", "correct-horse-battery");
        ShareInspector inspector = new ShareInspector(MAPPER, new ShareCipher());

        ShareValidation.ShareException e = assertThrows(ShareValidation.ShareException.class,
                () -> inspector.open(text, "wrong-password-value".toCharArray()));
        assertEquals(ShareValidation.ERR_PASSWORD_WRONG, e.code());
        assertEquals("口令错误，或文件已损坏/被篡改", e.getMessage());
    }

    @Test
    void knowledgeBasePreviewReflectsLocalState() throws Exception {
        Config remote = remoteConfig("remote");
        VectorStoreConfig store = new VectorStoreConfig();
        store.setType("qdrant");
        store.setUrl("http://127.0.0.1:6333");
        store.setApiKey("store-secret-key");
        remote.getKnowledgeBase().setStore(store);

        EmbeddingConfig embedding = new EmbeddingConfig();
        embedding.setBaseUrl("http://127.0.0.1:11434/v1");
        embedding.setModel("bge-m3");
        remote.getKnowledgeBase().setEmbedding(embedding);

        ShareSelection kbOnly = new ShareSelection(java.util.List.of(), java.util.List.of(),
                java.util.List.of(ShareSelection.KB_STORE, ShareSelection.KB_EMBEDDING),
                true, null);
        JsonNode bundle = new ShareExporter(MAPPER).buildBundle(remote, kbOnly, "test");
        String text = new ShareCipher().encrypt(bundle.toString(), "correct-horse-battery".toCharArray())
                .envelope().toString();

        ShareInspector inspector = new ShareInspector(MAPPER, new ShareCipher());
        JsonNode preview = inspector.inspect(localConfig(),
                inspector.open(text, "correct-horse-battery".toCharArray()));

        JsonNode kb = preview.path("knowledgeBase");
        assertEquals("new", kb.path("store").path("status").asText());
        assertEquals("new", kb.path("embedding").path("status").asText());
        assertFalse(preview.toString().contains("store-secret-key"));
    }

    @Test
    void unknownSectionFailsClosed() {
        // 手工构造一个 payload 里带未知 section 的信封，预览必须拒绝
        String plaintext = "{\"schema\":1,\"includesSecrets\":true,"
                + "\"providers\":[],\"models\":[],\"mcpServers\":[]}";
        String text = new ShareCipher()
                .encrypt(plaintext, "correct-horse-battery".toCharArray())
                .envelope().toString();
        ShareInspector inspector = new ShareInspector(MAPPER, new ShareCipher());
        ShareValidation.ShareException e = assertThrows(ShareValidation.ShareException.class,
                () -> inspector.open(text, "correct-horse-battery".toCharArray()));
        assertEquals(ShareValidation.ERR_UNKNOWN_SECTION, e.code());
    }

    @Test
    void decisionKeysMatchPreviewEntries() throws Exception {
        Config remote = remoteConfig("existing");
        String text = shareText(remote, "existing", "correct-horse-battery");

        ShareInspector inspector = new ShareInspector(MAPPER, new ShareCipher());
        JsonNode preview = inspector.inspect(localConfig(),
                inspector.open(text, "correct-horse-battery".toCharArray()));

        // 前端逐项决策用的 key 必须与导入端解析的前缀一致
        Map<String, String> decisions = new LinkedHashMap<>();
        decisions.put("provider:existing", "skip");
        decisions.put("model:remote-model", "skip");
        assertDoesNotThrow(() -> new ShareImporter(MAPPER).apply(
                localConfig(), java.nio.file.Files.createTempDirectory("share-inspector")
                        .resolve("config.json").toString(),
                inspector.open(text, "correct-horse-battery".toCharArray()), decisions));
        assertEquals("conflict", preview.path("providers").get(0).path("status").asText());
    }
}
