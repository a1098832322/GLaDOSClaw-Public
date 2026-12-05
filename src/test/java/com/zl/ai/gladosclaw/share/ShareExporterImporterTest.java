package com.zl.ai.gladosclaw.share;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.knowledge.EmbeddingConfig;
import com.zl.ai.gladosclaw.knowledge.VectorStoreConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 导出选择、导入决策矩阵与回滚（设计 §12.1）。
 *
 * <p>{@code user.home} 由全局 {@code IsolatedHomeExtension} 自动隔离；
 * 本类额外把所有落盘路径指向 {@code @TempDir}，不触碰任何真实配置。</p>
 */
class ShareExporterImporterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // ==================== 夹具 ====================

    private static Config baseConfig() {
        Config config = new Config();
        config.setProviders(new ProvidersConfig());
        ProvidersConfig.ProviderConfig openai = new ProvidersConfig.ProviderConfig("https://api.openai.com/v1");
        openai.setDisplayName("OpenAI");
        openai.setApiKey("sk-local-openai");
        config.getProviders().addProvider("openai", openai);

        config.setModels(new ModelsConfig());
        config.getModels().getDefinitions().put("gpt-5",
                new ModelsConfig.ModelDefinition("openai", "gpt-5", 128000));
        config.getModels().getDefinitions().put("gpt-4o",
                new ModelsConfig.ModelDefinition("openai", "gpt-4o", 128000));
        config.getAgent().setModel("gpt-5");
        return config;
    }

    private static ShareBundle bundleWithProvider(String name, String apiKey, String... modelIds) {
        StringBuilder providers = new StringBuilder();
        providers.append("{\"name\":\"").append(name).append("\",")
                .append("\"apiBase\":\"https://example.com/v1\",")
                .append("\"apiKey\":\"").append(apiKey).append("\"}");
        StringBuilder models = new StringBuilder();
        for (int i = 0; i < modelIds.length; i++) {
            if (i > 0) models.append(',');
            models.append("{\"id\":\"").append(modelIds[i]).append("\",\"provider\":\"")
                    .append(name).append("\",\"model\":\"").append(modelIds[i])
                    .append("\",\"type\":\"text\"}");
        }
        String json = "{\"schema\":1,\"includesSecrets\":true,"
                + "\"providers\":[" + providers + "],"
                + "\"models\":[" + models + "]}";
        return ShareBundle.parse(json, MAPPER);
    }

    private static ShareImporter importer() {
        return new ShareImporter(MAPPER);
    }

    // ==================== 导出 ====================

    @Test
    void exportIncludesProviderAndItsModels() {
        Config config = baseConfig();
        ShareSelection selection = new ShareSelection(
                List.of("openai"), List.of(), List.of(), true, "test");
        ObjectNode bundle = new ShareExporter(MAPPER).buildBundle(config, selection, "2.6.1");

        assertEquals(1, bundle.path("providers").size());
        assertEquals(2, bundle.path("models").size(), "provider 选择应自动带出其下所有模型");
        assertEquals("sk-local-openai", bundle.path("providers").get(0).path("apiKey").asText());
    }

    @Test
    void exportWithoutSecretsOmitsApiKeyField() {
        Config config = baseConfig();
        ShareSelection selection = new ShareSelection(
                List.of("openai"), List.of(), List.of(), false, null);
        ObjectNode bundle = new ShareExporter(MAPPER).buildBundle(config, selection, "2.6.1");
        assertFalse(bundle.path("providers").get(0).has("apiKey"),
                "includesSecrets=false 时不写 apiKey 字段");
    }

    @Test
    void exportRejectsUnknownProvider() {
        Config config = baseConfig();
        ShareSelection selection = new ShareSelection(
                List.of("nope"), List.of(), List.of(), true, null);
        assertThrows(ShareValidation.ShareException.class,
                () -> new ShareExporter(MAPPER).buildBundle(config, selection, "2.6.1"));
    }

    @Test
    void exportKnowledgeBaseOnlySelectedSections() {
        Config config = baseConfig();
        VectorStoreConfig store = config.getKnowledgeBase().getStore();
        store.setUrl("http://127.0.0.1:6333");
        EmbeddingConfig embedding = config.getKnowledgeBase().getEmbedding();
        embedding.setBaseUrl("http://127.0.0.1:11435/v1");
        embedding.setModel("bge-m3");

        ShareSelection selection = new ShareSelection(
                List.of(), List.of(), List.of("store"), true, null);
        ObjectNode bundle = new ShareExporter(MAPPER).buildBundle(config, selection, "2.6.1");
        assertTrue(bundle.path("knowledgeBase").has("store"));
        assertFalse(bundle.path("knowledgeBase").has("embedding"));
    }

    @Test
    void exportEmptySelectionRejected() {
        Config config = baseConfig();
        ShareSelection selection = new ShareSelection(
                List.of(), List.of(), List.of(), true, null);
        assertThrows(ShareValidation.ShareException.class,
                () -> new ShareExporter(MAPPER).buildBundle(config, selection, "2.6.1"));
    }

    @Test
    void exportEnvironmentWithoutOverwritingModelReferences() {
        Config config = baseConfig();
        config.getAgent().setCompressionEnabled(false);
        config.getAgent().getSecurity().getAuditAi().setEnabled(false);
        ShareSelection selection = new ShareSelection(
                List.of(), List.of(), List.of(), true, true, "environment");

        ObjectNode bundle = new ShareExporter(MAPPER).buildBundle(config, selection, "3.0.1");

        assertTrue(bundle.has("environment"));
        assertFalse(bundle.path("environment").path("agent").has("model"));
        assertFalse(bundle.path("environment").path("agent").has("provider"));
        assertFalse(bundle.path("environment").path("agent").has("workspace"));
        assertFalse(bundle.path("environment").path("agent").path("compressionEnabled").asBoolean());
    }

    @Test
    void importEnvironmentAppliesOnlyWhenExplicitlyOverwritten(@TempDir Path dir) throws Exception {
        Config source = baseConfig();
        source.getAgent().setCompressionEnabled(false);
        source.getAgent().getSecurity().getAuditAi().setEnabled(false);
        ShareSelection selection = new ShareSelection(
                List.of(), List.of(), List.of(), true, true, "environment");
        ObjectNode exported = new ShareExporter(MAPPER).buildBundle(source, selection, "3.0.1");
        ShareBundle bundle = ShareBundle.parse(MAPPER.writeValueAsString(exported), MAPPER);

        Config target = baseConfig();
        target.getAgent().setCompressionEnabled(true);
        ShareImporter.Result skipped = importer().apply(target, dir.resolve("skip.json").toString(), bundle, Map.of());
        assertFalse(skipped.environmentApplied());
        assertTrue(target.getAgent().isCompressionEnabled());

        ShareImporter.Result applied = importer().apply(target, dir.resolve("apply.json").toString(), bundle,
                Map.of(ShareValidation.DECISION_ENVIRONMENT, ShareImporter.OVERWRITE));
        assertTrue(applied.environmentApplied());
        assertFalse(target.getAgent().isCompressionEnabled());
    }

    // ==================== 导入：决策矩阵 ====================

    @Test
    void newProviderAndModelsAdded(@TempDir Path dir) throws Exception {
        Config config = baseConfig();
        ShareBundle bundle = bundleWithProvider("anthropic", "sk-ant", "claude-5");
        Path configPath = dir.resolve("config.json");

        ShareImporter.Result result = importer().apply(config, configPath.toString(), bundle, Map.of());

        assertEquals(1, result.providersAdded());
        assertEquals(1, result.modelsAdded());
        assertNotNull(config.getProviders().getByName("anthropic"));
        assertEquals("sk-ant", config.getProviders().getByName("anthropic").getApiKey());
        assertNotNull(config.getModels().getDefinitions().get("claude-5"));
        assertTrue(Files.exists(configPath), "成功导入必须落盘");
    }

    @Test
    void existingProviderSkippedByDefault(@TempDir Path dir) {
        Config config = baseConfig();
        ShareBundle bundle = bundleWithProvider("openai", "sk-remote", "gpt-5");
        Path configPath = dir.resolve("config.json");

        ShareImporter.Result result = importer().apply(config, configPath.toString(), bundle, Map.of());

        assertEquals(1, result.providersSkipped());
        assertEquals(1, result.modelsSkipped());
        assertEquals("sk-local-openai", config.getProviders().getByName("openai").getApiKey(),
                "默认 skip 不得覆盖本地 Key");
    }

    @Test
    void overwriteReplacesProviderFields(@TempDir Path dir) {
        Config config = baseConfig();
        ShareBundle bundle = bundleWithProvider("openai", "sk-remote", "gpt-5");
        Path configPath = dir.resolve("config.json");

        ShareImporter.Result result = importer().apply(config, configPath.toString(), bundle,
                Map.of("provider:openai", "overwrite", "model:gpt-5", "overwrite"));

        assertEquals(1, result.providersUpdated());
        assertEquals(1, result.modelsUpdated());
        assertEquals("sk-remote", config.getProviders().getByName("openai").getApiKey());
        assertEquals("https://example.com/v1", config.getProviders().getByName("openai").getApiBase());
    }

    @Test
    void renameCreatesNewProviderAndRewritesModelReference(@TempDir Path dir) {
        Config config = baseConfig();
        ShareBundle bundle = bundleWithProvider("openai", "sk-remote", "gpt-5-remote");
        Path configPath = dir.resolve("config.json");

        ShareImporter.Result result = importer().apply(config, configPath.toString(), bundle,
                Map.of("provider:openai", "rename:openai-2"));

        assertEquals(1, result.providersAdded());
        assertNotNull(config.getProviders().getByName("openai-2"));
        assertNotNull(config.getProviders().getByName("openai"), "原 provider 保持不变");
        ModelsConfig.ModelDefinition imported = config.getModels().getDefinitions().get("gpt-5-remote");
        assertNotNull(imported);
        assertEquals("openai-2", imported.getProvider(), "模型引用应跟随重命名");
    }

    @Test
    void renameToExistingTargetRejected(@TempDir Path dir) {
        Config config = baseConfig();
        ShareBundle bundle = bundleWithProvider("openai", "sk-remote", "gpt-5");
        Path configPath = dir.resolve("config.json");
        assertEquals(ShareValidation.ERR_INVALID_VALUE, assertThrows(
                ShareValidation.ShareException.class,
                () -> importer().apply(config, configPath.toString(), bundle,
                        Map.of("provider:openai", "rename:openai"))).code());
    }

    @Test
    void renameModelInUseRejected(@TempDir Path dir) {
        Config config = baseConfig(); // agent.model = gpt-5
        ShareBundle bundle = bundleWithProvider("openai", "sk-remote", "gpt-5");
        Path configPath = dir.resolve("config.json");
        ShareValidation.ShareException error = assertThrows(ShareValidation.ShareException.class,
                () -> importer().apply(config, configPath.toString(), bundle,
                        Map.of("provider:openai", "overwrite",
                                "model:gpt-5", "rename:gpt-5-imported")));
        assertTrue(error.getMessage().contains("引用"), error.getMessage());
        assertEquals("gpt-5", config.getAgent().getModel(), "拒绝后配置不得改变");
        assertEquals("sk-local-openai", config.getProviders().getByName("openai").getApiKey(),
                "拒绝后 provider 覆盖必须回滚");
    }

    @Test
    void modelWithUnknownProviderSkipped(@TempDir Path dir) {
        Config config = baseConfig();
        ShareBundle bundle = ShareBundle.parse("{\"schema\":1,\"providers\":["
                + "{\"name\":\"p\",\"apiBase\":\"https://example.com/v1\",\"apiKey\":\"k\"}],"
                + "\"models\":[{\"id\":\"m\",\"provider\":\"ghost\"}]}", MAPPER);
        Path configPath = dir.resolve("config.json");
        ShareImporter.Result result = importer().apply(config, configPath.toString(), bundle, Map.of());
        assertEquals(1, result.modelsSkipped());
        assertFalse(config.getModels().getDefinitions().containsKey("m"));
    }

    @Test
    void maskedSecretRejectedAtParseBeforeImport(@TempDir Path dir) {
        // 掩码值在 payload 解析阶段就被拒绝，根本到不了合并/落盘
        assertEquals(ShareValidation.ERR_INVALID_VALUE, assertThrows(
                ShareValidation.ShareException.class,
                () -> ShareBundle.parse("{\"schema\":1,\"providers\":["
                        + "{\"name\":\"x\",\"apiBase\":\"https://example.com/v1\","
                        + "\"apiKey\":\"sk-****abcd\"}]}", MAPPER)).code());
        assertFalse(Files.exists(dir.resolve("config.json")));
    }

    @Test
    void mergeFailureRollsBackEarlierProviders(@TempDir Path dir) {
        Config config = baseConfig();
        // 第一个 provider 合法、第二个流式恢复参数越界 → 合并中途失败
        ShareBundle bundle = ShareBundle.parse("{\"schema\":1,\"providers\":["
                + "{\"name\":\"aaa-new\",\"apiBase\":\"https://example.com/v1\",\"apiKey\":\"k\"},"
                + "{\"name\":\"zzz-bad\",\"apiBase\":\"https://example.com/v1\",\"apiKey\":\"k\","
                + "\"streamMaxRetries\":99}]}", MAPPER);
        Path configPath = dir.resolve("config.json");

        assertEquals(ShareValidation.ERR_INVALID_VALUE, assertThrows(
                ShareValidation.ShareException.class,
                () -> importer().apply(config, configPath.toString(), bundle, Map.of())).code());
        assertNull(config.getProviders().getByName("aaa-new"), "失败必须回滚已合并的 provider");
        assertFalse(Files.exists(configPath), "失败不得写盘");
    }

    @Test
    void writeFailureRollsBackMemory(@TempDir Path dir) throws Exception {
        Config config = baseConfig();
        ShareBundle bundle = bundleWithProvider("brand-new", "sk-new", "new-model");
        Path conflict = dir.resolve("blocked");
        Files.writeString(conflict, "x"); // 父路径是普通文件 → createDirectories 失败
        Path badPath = conflict.resolve("config.json");

        ShareValidation.ShareException error = assertThrows(ShareValidation.ShareException.class,
                () -> importer().apply(config, badPath.toString(), bundle, Map.of()));
        assertEquals(ShareValidation.ERR_WRITE_FAILED, error.code());
        assertNull(config.getProviders().getByName("brand-new"), "写盘失败必须回滚内存");
        assertFalse(config.getModels().getDefinitions().containsKey("new-model"));
    }

    @Test
    void knowledgeBaseDefaultsToSkipWhenConfigured(@TempDir Path dir) {
        Config config = baseConfig();
        // "已配置"以 type 为准：3.0.x 起 type 默认 none（本地索引），只有远程类型 + url 才算配了向量库。
        config.getKnowledgeBase().getStore().setType(VectorStoreConfig.TYPE_QDRANT);
        config.getKnowledgeBase().getStore().setUrl("http://local:6333");
        config.getKnowledgeBase().getEmbedding().setBaseUrl("http://local:11435/v1");
        config.getKnowledgeBase().getEmbedding().setModel("local-model");

        ShareBundle bundle = ShareBundle.parse("{\"schema\":1,"
                + "\"providers\":[{\"name\":\"p\",\"apiBase\":\"https://example.com/v1\",\"apiKey\":\"k\"}],"
                + "\"knowledgeBase\":{\"store\":{\"type\":\"qdrant\",\"url\":\"http://remote:6333\"},"
                + "\"embedding\":{\"baseUrl\":\"http://remote/v1\",\"model\":\"remote-model\"}}}", MAPPER);
        ShareImporter.Result result = importer().apply(config, dir.resolve("config.json").toString(),
                bundle, Map.of());

        assertFalse(result.storeApplied());
        assertFalse(result.embeddingApplied());
        assertEquals("http://local:6333", config.getKnowledgeBase().getStore().getUrl());
        assertEquals("local-model", config.getKnowledgeBase().getEmbedding().getModel());
    }

    @Test
    void knowledgeBaseOverwriteApplied(@TempDir Path dir) {
        Config config = baseConfig();
        config.getKnowledgeBase().getStore().setUrl("http://local:6333");

        ShareBundle bundle = ShareBundle.parse("{\"schema\":1,"
                + "\"providers\":[{\"name\":\"p\",\"apiBase\":\"https://example.com/v1\",\"apiKey\":\"k\"}],"
                + "\"knowledgeBase\":{\"store\":{\"type\":\"qdrant\",\"url\":\"http://remote:6333\"}}}", MAPPER);
        ShareImporter.Result result = importer().apply(config, dir.resolve("config.json").toString(),
                bundle, Map.of("kb.store", "overwrite"));

        assertTrue(result.storeApplied());
        assertEquals("http://remote:6333", config.getKnowledgeBase().getStore().getUrl());
    }

    @Test
    void knowledgeBaseUnconfiguredAppliedWithoutDecision(@TempDir Path dir) {
        Config config = baseConfig(); // 本地 store 为空
        ShareBundle bundle = ShareBundle.parse("{\"schema\":1,"
                + "\"providers\":[{\"name\":\"p\",\"apiBase\":\"https://example.com/v1\",\"apiKey\":\"k\"}],"
                + "\"knowledgeBase\":{\"store\":{\"type\":\"qdrant\",\"url\":\"http://remote:6333\"}}}", MAPPER);
        ShareImporter.Result result = importer().apply(config, dir.resolve("config.json").toString(),
                bundle, Map.of());

        assertTrue(result.storeApplied(), "本地未配置时无需决策即可应用");
        assertEquals("http://remote:6333", config.getKnowledgeBase().getStore().getUrl());
    }
}
