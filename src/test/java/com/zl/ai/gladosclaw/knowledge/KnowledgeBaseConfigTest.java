package com.zl.ai.gladosclaw.knowledge;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("KnowledgeBaseConfig 配置测试")
class KnowledgeBaseConfigTest {

    /** 全新安装不再预置 Provider：需要"其余校验都满足"的用例自行补一个有效提供商。 */
    private static void withValidProvider(Config config) {
        config.getProviders().addProvider("openai", new ProvidersConfig.ProviderConfig(
                ProvidersConfig.getDefaultApiBase("openai")));
        config.getProviders().updateProvider("openai", provider -> provider.setApiKey("sk-test"));
    }

    @Test
    @DisplayName("默认配置：零配置可启动，store/embedding 均未配置")
    void defaultConfig_IsUnconfiguredButEnabled() {
        KnowledgeBaseConfig kb = new KnowledgeBaseConfig();

        assertTrue(kb.isEnabled());
        assertEquals(VectorStoreConfig.TYPE_NONE, kb.getStore().getType());
        assertTrue(kb.getStore().isConfigured(), "none 是已配置的本地模式");
        assertFalse(kb.getStore().isRemoteConfigured());
        assertFalse(kb.getEmbedding().isConfigured());
        assertFalse(kb.semanticWanted());
        assertFalse(kb.isUsable());
    }

    @Test
    @DisplayName("none/embedded 存储类型无需远程 URL，只有非 none 才请求语义轨")
    void storeModes_DistinguishLocalAndRemoteConfiguration() {
        KnowledgeBaseConfig kb = new KnowledgeBaseConfig();
        kb.getEmbedding().setBaseUrl("http://localhost:8000/v1");
        kb.getEmbedding().setModel("test-model");

        kb.getStore().setType(VectorStoreConfig.TYPE_NONE);
        kb.getStore().setUrl("");
        assertTrue(kb.getStore().isConfigured());
        assertFalse(kb.getStore().isRemoteConfigured());
        assertFalse(kb.semanticWanted());

        kb.getStore().setType(VectorStoreConfig.TYPE_EMBEDDED);
        assertTrue(kb.getStore().isConfigured());
        assertFalse(kb.getStore().isRemoteConfigured());
        assertTrue(kb.semanticWanted(), "embedded 是预留的本地语义轨，不应被 URL 校验拦截");
    }

    @Test
    @DisplayName("分段/检索默认值符合需求文档")
    void defaultChunkingAndRetrieval_MatchSpec() {
        KnowledgeBaseConfig kb = new KnowledgeBaseConfig();

        assertEquals(800, kb.getChunking().getMaxChars());
        assertEquals(100, kb.getChunking().getOverlap());
        assertEquals(5, kb.getRetrieval().getTopK());
        assertEquals(0.35, kb.getRetrieval().getThreshold(), 0.0001);
        assertEquals(0.3, kb.getRetrieval().getKeywordWeight(), 0.0001);
    }

    @Test
    @DisplayName("配置齐全后 isUsable 为 true")
    void isUsable_TrueWhenStoreAndEmbeddingConfigured() {
        KnowledgeBaseConfig kb = new KnowledgeBaseConfig();
        kb.getStore().setType(VectorStoreConfig.TYPE_QDRANT);
        kb.getStore().setUrl("http://127.0.0.1:6333");
        kb.getEmbedding().setBaseUrl("https://api.openai.com/v1");
        kb.getEmbedding().setModel("text-embedding-3-small");

        assertTrue(kb.isUsable());
    }

    @Test
    @DisplayName("setter 传 null 时回退为新默认实例，不留空指针隐患")
    void setters_NullFallsBackToDefaultInstance() {
        KnowledgeBaseConfig kb = new KnowledgeBaseConfig();
        kb.setStore(null);
        kb.setEmbedding(null);
        kb.setChunking(null);
        kb.setRetrieval(null);

        assertNotNull(kb.getStore());
        assertNotNull(kb.getEmbedding());
        assertNotNull(kb.getChunking());
        assertNotNull(kb.getRetrieval());
    }

    @Test
    @DisplayName("Config 默认聚合包含 knowledgeBase 且默认可启动（不校验失败）")
    void config_DefaultConfig_HasUsableKnowledgeBaseSection() {
        Config config = Config.defaultConfig();
        assertNotNull(config.getKnowledgeBase());
        // 未配置 store/embedding 不应导致 validate() 报知识库相关错误
        assertTrue(config.validate().map(err -> !err.contains("知识库")).orElse(true));
    }

    @Test
    @DisplayName("Config.validate: 向量库 URL 非法协议时拒绝")
    void validate_RejectsInvalidStoreUrl() {
        Config config = Config.defaultConfig();
        // 先满足其余校验前提（provider/apiKey/workspace 等，补一个有效 provider）
        withValidProvider(config);
        config.getKnowledgeBase().getStore().setType(VectorStoreConfig.TYPE_QDRANT);
        config.getKnowledgeBase().getStore().setUrl("ftp://not-http");

        assertTrue(config.validate().isPresent());
        assertTrue(config.validate().get().contains("知识库向量库 URL"));
    }

    @Test
    @DisplayName("Config.validate: embedding Base URL 非法协议时拒绝")
    void validate_RejectsInvalidEmbeddingBaseUrl() {
        Config config = Config.defaultConfig();
        config.getProviders().addProvider("openai", new ProvidersConfig.ProviderConfig(
                ProvidersConfig.getDefaultApiBase("openai")));
        config.getProviders().updateProvider("openai", p -> p.setApiKey("sk-test"));
        config.getKnowledgeBase().getEmbedding().setBaseUrl("not-a-url");

        assertTrue(config.validate().isPresent());
        assertTrue(config.validate().get().contains("知识库 embedding Base URL"));
    }

    @Test
    @DisplayName("Config.validate: 合法的 http/https 知识库配置不报错")
    void validate_AcceptsValidKnowledgeBaseUrls() {
        Config config = Config.defaultConfig();
        config.getProviders().addProvider("openai", new ProvidersConfig.ProviderConfig(
                ProvidersConfig.getDefaultApiBase("openai")));
        config.getProviders().updateProvider("openai", p -> p.setApiKey("sk-test"));
        config.getKnowledgeBase().getStore().setType(VectorStoreConfig.TYPE_QDRANT);
        config.getKnowledgeBase().getStore().setUrl("http://127.0.0.1:6333");
        config.getKnowledgeBase().getEmbedding().setBaseUrl("https://api.openai.com/v1");

        assertTrue(config.validate().isEmpty());
    }
}
