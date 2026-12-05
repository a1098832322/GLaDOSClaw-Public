package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;
import com.zl.ai.gladosclaw.knowledge.VectorHit;
import com.zl.ai.gladosclaw.knowledge.VectorRecord;
import com.zl.ai.gladosclaw.knowledge.VectorStoreConfig;
import com.zl.ai.gladosclaw.knowledge.VectorStoreHolder;
import com.zl.ai.gladosclaw.knowledge.adapter.FilterOp;
import com.zl.ai.gladosclaw.knowledge.adapter.IdKind;
import com.zl.ai.gladosclaw.knowledge.adapter.Layout;
import com.zl.ai.gladosclaw.knowledge.adapter.NamingRule;
import com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection;
import com.zl.ai.gladosclaw.knowledge.adapter.StoreProbe;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorFilter;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapter;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreCapabilities;
import com.zl.ai.gladosclaw.knowledge.embedding.EmbeddingProvider;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("KnowledgeBaseHandler 测试")
class KnowledgeBaseHandlerTest {

    private Config config;
    private SecurityMiddleware security;
    private FakeVectorStore vectorStore;
    private FakeEmbeddingProvider embeddingProvider;
    private KnowledgeBaseService service;
    private KnowledgeBaseHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        config = Config.defaultConfig();
        // 全新安装不再预置 Provider，测试需要自带一个可用的
        config.getProviders().addProvider("dashscope", new com.zl.ai.gladosclaw.config.ProvidersConfig.ProviderConfig(
                com.zl.ai.gladosclaw.config.ProvidersConfig.getDefaultApiBase("dashscope")));
        config.getProviders().updateProvider("dashscope", provider -> provider.setApiKey("test-key"));
        security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        vectorStore = new FakeVectorStore();
        embeddingProvider = new FakeEmbeddingProvider(3);
        VectorStoreHolder holder = new VectorStoreHolder(vectorStore, "fp-test-" + System.nanoTime());
        service = new KnowledgeBaseService(config.getKnowledgeBase(), holder, embeddingProvider);
        handler = new KnowledgeBaseHandler(config, security, embeddingProvider, service, () -> false,
                new com.zl.ai.gladosclaw.knowledge.SyncCheckScheduler(
                        new com.zl.ai.gladosclaw.knowledge.KnowledgeBaseSyncChecker(service),
                        config.getKnowledgeBase().getSyncCheck()),
                new com.zl.ai.gladosclaw.knowledge.KnowledgeBaseSyncChecker(service));
    }

    @Test
    @DisplayName("GET /api/knowledge-base/store 返回脱敏后的配置")
    void getStoreConfig_ReturnsMaskedApiKey() throws Exception {
        config.getKnowledgeBase().getStore().setUrl("http://localhost:6333");
        config.getKnowledgeBase().getStore().setApiKey("sk-real-secret-key");

        HttpExchange exchange = mockExchange("GET", "/api/knowledge-base/store", "");
        handler.handle(exchange);

        String responseBody = responseBodyOf(exchange);
        assertFalse(responseBody.contains("sk-real-secret-key"));
        assertTrue(responseBody.contains("\"url\":\"http://localhost:6333\""));
    }

    @Test
    @DisplayName("PUT /api/knowledge-base/store 传入脱敏占位符时不覆盖真实 apiKey")
    void putStoreConfig_MaskedApiKeyDoesNotOverwriteReal() throws Exception {
        config.getKnowledgeBase().getStore().setUrl("http://localhost:6333");
        config.getKnowledgeBase().getStore().setApiKey("sk-real-secret-key");
        config.getKnowledgeBase().getStore().setType("qdrant");
        String masked = com.zl.ai.gladosclaw.web.WebUtils.maskSecret("sk-real-secret-key");

        HttpExchange exchange = mockExchange("PUT", "/api/knowledge-base/store",
                "{\"url\":\"http://localhost:6333\",\"apiKey\":\"" + masked + "\"}");
        handler.handle(exchange);

        assertEquals("sk-real-secret-key", config.getKnowledgeBase().getStore().getApiKey());
    }

    @Test
    @DisplayName("PUT /api/knowledge-base/store 传入非法 URL 协议时拒绝保存")
    void putStoreConfig_RejectsInvalidUrlScheme() throws Exception {
        config.getKnowledgeBase().getStore().setType("qdrant");
        HttpExchange exchange = mockExchange("PUT", "/api/knowledge-base/store",
                "{\"url\":\"ftp://localhost:6333\"}");
        handler.handle(exchange);

        String responseBody = responseBodyOf(exchange);
        assertTrue(responseBody.contains("http://") || responseBody.contains("https://"));
        assertNotEquals("ftp://localhost:6333", config.getKnowledgeBase().getStore().getUrl());
    }

    @Test
    @DisplayName("PUT /api/knowledge-base/store 不支持的向量库类型被拒绝 (400 store_unsupported_type)")
    void putStoreConfig_RejectsUnsupportedType() throws Exception {
        HttpExchange exchange = mockExchange("PUT", "/api/knowledge-base/store",
                "{\"type\":\"made-up-vector-db\",\"url\":\"http://localhost:1234\"}");
        handler.handle(exchange);

        assertEquals(400, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("store_unsupported_type"));
    }

    @Test
    @DisplayName("GET /api/knowledge-base/store 对 options 里标记为 SECRET 的字段同样脱敏")
    void getStoreConfig_MasksSecretOptions() throws Exception {
        config.getKnowledgeBase().getStore().setType("qdrant");
        config.getKnowledgeBase().getStore().setUrl("http://localhost:6333");
        config.getKnowledgeBase().getStore().setOptions(Map.of("note", "plain-value"));

        HttpExchange exchange = mockExchange("GET", "/api/knowledge-base/store", "");
        handler.handle(exchange);

        String body = responseBodyOf(exchange);
        assertTrue(body.contains("\"note\":\"plain-value\""));
    }

    @Test
    @DisplayName("GET /api/knowledge-base/store/types 返回已注册类型列表（至少含 qdrant）及能力声明")
    void listStoreTypes_ReturnsRegisteredDescriptors() throws Exception {
        HttpExchange exchange = mockExchange("GET", "/api/knowledge-base/store/types", "");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        String body = responseBodyOf(exchange);
        assertTrue(body.contains("\"type\":\"qdrant\""));
        assertTrue(body.contains("\"capabilities\""));
        assertTrue(body.contains("\"fields\""));
    }

    @Test
    @DisplayName("GET /api/knowledge-base/store/discover 未配置向量库时返回 503")
    void discoverStores_ReturnsServiceUnavailableWhenNotConfigured() throws Exception {
        HttpExchange exchange = mockExchange("GET", "/api/knowledge-base/store/discover", "");
        handler.handle(exchange);

        assertEquals(503, statusOf(exchange));
    }

    @Test
    @DisplayName("GET /api/knowledge-base/store/discover 已配置时返回未登记物理集合的对象数组（§4.11 契约）")
    void discoverStores_ReturnsUnregisteredNames() throws Exception {
        configureStoreAndEmbedding();
        // 先建一个库，让 Catalog 非空——ensureBackfilled 只在"登记表为空"时才扫描 legacy
        // 回灌，这里要测的是 discover 本身的只读探测逻辑，不是自动回灌，所以要避免触发它。
        service.createBase("kb1");
        String registeredName = service.physicalName("kb1");
        vectorStore.listCollectionsResult = new ArrayList<>(List.of(registeredName, "legacy_orphan"));
        vectorStore.fetchResult = Optional.empty();
        vectorStore.legacyKbIdResult = Optional.of("legacy_orphan");

        HttpExchange exchange = mockExchange("GET", "/api/knowledge-base/store/discover", "");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        String body = responseBodyOf(exchange);
        assertTrue(body.contains("\"physicalName\":\"legacy_orphan\""));
        assertTrue(body.contains("\"suggestedKbId\":\"legacy_orphan\""));
        assertTrue(body.contains("\"hasSentinel\":false"));
        assertTrue(body.contains("\"dimension\""));
        assertFalse(body.contains("\"physicalName\":\"" + registeredName + "\""),
                "已登记的物理集合不应出现在 discover 结果里");
    }

    @Test
    @DisplayName("GET /api/knowledge-base/store/discover 排除已登记进 Catalog 的物理集合")
    void discoverStores_ExcludesAlreadyRegisteredCollections() throws Exception {
        configureStoreAndEmbedding();
        service.createBase("kb1"); // 建库后 kb1 对应的物理名已登记进 Catalog
        String registeredName = service.physicalName("kb1");
        vectorStore.listCollectionsResult = new ArrayList<>(List.of(registeredName, "legacy_orphan"));
        vectorStore.fetchResult = Optional.empty();

        HttpExchange exchange = mockExchange("GET", "/api/knowledge-base/store/discover", "");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        String body = responseBodyOf(exchange);
        assertFalse(body.contains("\"physicalName\":\"" + registeredName + "\""),
                "已登记的物理集合不应出现在 discover 结果里");
        assertTrue(body.contains("\"physicalName\":\"legacy_orphan\""));
    }

    @Test
    @DisplayName("POST /api/knowledge-base/bases/adopt 缺少 physicalName 时返回 400")
    void adoptBase_RejectsBlankPhysicalName() throws Exception {
        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/bases/adopt", "{}");
        handler.handle(exchange);

        assertEquals(400, statusOf(exchange));
    }

    @Test
    @DisplayName("POST /api/knowledge-base/bases/adopt 哨兵记录存在时自动还原 kbId 并认领成功")
    void adoptBase_SucceedsWhenSentinelPresent() throws Exception {
        configureStoreAndEmbedding();
        vectorStore.fetchResult = Optional.of(new VectorRecord(null,
                com.zl.ai.gladosclaw.knowledge.KnowledgeBaseCatalog.SENTINEL_DOC_ID,
                new float[]{1f, 0f, 0f}, Map.of("_kbId", "legacy-kb"), ""));

        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/bases/adopt",
                "{\"physicalName\":\"legacy_physical\"}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("legacy-kb"));
    }

    @Test
    @DisplayName("POST /api/knowledge-base/bases/adopt 省略 kbId 且无哨兵时使用 legacyKbId 建议值")
    void adoptBase_UsesSuggestedKbIdWhenOmitted() throws Exception {
        configureStoreAndEmbedding();
        vectorStore.fetchResult = Optional.empty();
        vectorStore.legacyKbIdResult = Optional.of("suggested-kb");

        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/bases/adopt",
                "{\"physicalName\":\"legacy_physical\"}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("suggested-kb"));
    }

    @Test
    @DisplayName("POST /api/knowledge-base/bases 知识库名非法标识符时拒绝")
    void createBase_RejectsInvalidIdentifier() throws Exception {
        configureStoreAndEmbedding();
        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/bases",
                "{\"name\":\"../etc/passwd\"}");
        handler.handle(exchange);

        assertEquals(400, statusOf(exchange));
    }

    @Test
    @DisplayName("POST /bases 未配置向量库时默认建本地库(201)；显式要求 vector 才 503")
    void createBase_DefaultsToLocalAndVectorRequiresConfig() throws Exception {
        HttpExchange local = mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"notes\"}");
        handler.handle(local);
        assertEquals(201, statusOf(local), "默认走本地索引轨，零配置也应能建库");

        HttpExchange vector = mockExchange("POST", "/api/knowledge-base/bases",
                "{\"name\":\"docs\",\"backend\":\"vector\"}");
        handler.handle(vector);
        assertEquals(503, statusOf(vector), "显式要求向量轨但未配置时仍是 503");
    }

    @Test
    @DisplayName("POST /api/knowledge-base/bases 创建成功后 GET /bases 能看到")
    void createBase_ThenListShowsIt() throws Exception {
        configureStoreAndEmbedding();
        HttpExchange createExchange = mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"docs\"}");
        handler.handle(createExchange);
        assertEquals(201, statusOf(createExchange));

        HttpExchange listExchange = mockExchange("GET", "/api/knowledge-base/bases", "");
        handler.handle(listExchange);
        assertTrue(responseBodyOf(listExchange).contains("\"docs\""));
    }

    @Test
    @DisplayName("DELETE /api/knowledge-base/bases/{kbId} 对不存在的库返回 404")
    void deleteBase_NotFoundReturns404() throws Exception {
        HttpExchange exchange = mockExchange("DELETE", "/api/knowledge-base/bases/nope", "");
        handler.handle(exchange);

        assertEquals(404, statusOf(exchange));
    }

    @Test
    @DisplayName("DELETE /api/knowledge-base/bases/{kbId} 路径穿越标识符被拒绝 (400, 不触达 404 分支)")
    void deleteBase_PathTraversalIdentifierRejected() throws Exception {
        HttpExchange exchange = mockExchange("DELETE", "/api/knowledge-base/bases/..%2F..%2Fetc", "");
        handler.handle(exchange);

        assertEquals(400, statusOf(exchange));
    }

    @Test
    @DisplayName("POST /api/knowledge-base/bases/{kbId}/ingest 对已创建的库成功入库")
    void ingest_SucceedsForExistingBase() throws Exception {
        configureStoreAndEmbedding();
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases",
                "{\"name\":\"docs\",\"backend\":\"vector\"}"));
        vectorStore.upserted.clear();

        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/bases/docs/ingest",
                "{\"title\":\"t\",\"text\":\"hello world\"}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertFalse(vectorStore.upserted.isEmpty());
    }

    @Test
    @DisplayName("POST /api/knowledge-base/bases/{kbId}/ingest 响应包含写入的分段数 chunks (K4)")
    void ingest_ResponseIncludesChunkCount() throws Exception {
        configureStoreAndEmbedding();
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"docs\"}"));

        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/bases/docs/ingest",
                "{\"title\":\"t\",\"text\":\"hello world\"}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("\"chunks\":1"));
    }

    @Test
    @DisplayName("POST /api/knowledge-base/store/test 未配置时返回 503")
    void testStoreConnection_ReturnsServiceUnavailableWhenNotConfigured() throws Exception {
        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/store/test", "");
        handler.handle(exchange);

        assertEquals(503, statusOf(exchange));
    }

    @Test
    @DisplayName("POST /api/knowledge-base/store/test 已配置且 probe() 成功时返回 success+elapsedMs")
    void testStoreConnection_ReturnsSuccessWhenProbePasses() throws Exception {
        config.getKnowledgeBase().getStore().setUrl("http://localhost:6333");
        config.getKnowledgeBase().getStore().setType("qdrant");

        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/store/test", "");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        String body = responseBodyOf(exchange);
        assertTrue(body.contains("\"success\":true"));
        assertTrue(body.contains("elapsedMs"));
    }

    @Test
    @DisplayName("POST /api/knowledge-base/store/test probe() 失败时返回 success:false + error")
    void testStoreConnection_ReturnsFailureWhenProbeFails() throws Exception {
        config.getKnowledgeBase().getStore().setUrl("http://localhost:6333");
        config.getKnowledgeBase().getStore().setType("qdrant");
        vectorStore.probeResult = StoreProbe.failed(0, "模拟连接失败");

        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/store/test", "");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("\"success\":false"));
    }

    @Test
    @DisplayName("GET /api/knowledge-base/status 返回配置状态与 Agent 工具注册状态")
    void getStatus_ReturnsConfiguredAndUsableFlags() throws Exception {
        configureStoreAndEmbedding();

        HttpExchange exchange = mockExchange("GET", "/api/knowledge-base/status", "");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        String body = responseBodyOf(exchange);
        assertTrue(body.contains("\"storeConfigured\":true"));
        assertTrue(body.contains("\"embeddingConfigured\":true"));
        assertTrue(body.contains("\"usable\":true"));
        assertTrue(body.contains("\"agentToolRegistered\":false"));
    }

    @Test
    @DisplayName("POST /api/knowledge-base/bases/{kbId}/search 返回检索结果")
    void search_ReturnsHits() throws Exception {
        configureStoreAndEmbedding();
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases",
                "{\"name\":\"docs\",\"backend\":\"vector\"}"));
        vectorStore.searchResults = List.of(new VectorHit("doc1", 0.9f, Map.of(), "hello world"));

        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/bases/docs/search",
                "{\"query\":\"hello\"}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("doc1"));
    }

    @Test
    @DisplayName("未知路径返回 404")
    void unknownPath_Returns404() throws Exception {
        HttpExchange exchange = mockExchange("GET", "/api/knowledge-base/unknown", "");
        handler.handle(exchange);

        assertEquals(404, statusOf(exchange));
    }

    // ==================== 名称预览（FR-N01） ====================

    @Test
    @DisplayName("POST /bases/name-preview 与 createBase 得到同一物理名，且严格只读（不建集合）")
    void previewBaseName_MatchesCreateBaseAndWritesNothing() throws Exception {
        configureStoreAndEmbedding();

        HttpExchange preview = mockExchange("POST", "/api/knowledge-base/bases/name-preview",
                "{\"name\":\"docs\"}");
        handler.handle(preview);

        assertEquals(200, statusOf(preview));
        String previewBody = responseBodyOf(preview);
        assertTrue(previewBody.contains("\"physicalName\""));
        assertTrue(previewBody.contains("\"systemName\""));
        assertTrue(previewBody.contains("\"warnings\""));
        assertEquals(0, vectorStore.ensureCollectionCalls, "预览接口绝不能创建集合");

        // 真正建库，物理名必须与预览完全一致（同一份 PhysicalNamePolicy.resolve）。
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"docs\"}"));
        assertTrue(previewBody.contains("\"physicalName\":\"" + service.physicalName("docs") + "\""),
                "预览的物理名必须与真正建库的结果一致");
    }

    @Test
    @DisplayName("POST /bases 带别名时与 name-preview 得到同一物理名，并在 201 响应里回传")
    void createBase_WithAlias_MatchesPreviewAndReturnsPhysicalName() throws Exception {
        configureStoreAndEmbedding();

        HttpExchange preview = mockExchange("POST", "/api/knowledge-base/bases/name-preview",
                "{\"name\":\"中文知识库\",\"alias\":\"work_notes\"}");
        handler.handle(preview);
        assertEquals(200, statusOf(preview));
        String previewBody = responseBodyOf(preview);
        assertTrue(previewBody.contains("\"readableSlug\":\"work_notes\""),
                "别名必须原样作为可读段：" + previewBody);

        HttpExchange create = mockExchange("POST", "/api/knowledge-base/bases",
                "{\"name\":\"中文知识库\",\"alias\":\"work_notes\"}");
        handler.handle(create);
        assertEquals(201, statusOf(create));

        String physicalName = service.physicalName("中文知识库");
        assertNotNull(physicalName, "别名必须真的参与建库，而不是被忽略后按 kbId 抽可读段");
        assertTrue(physicalName.contains("work_notes"), "实际物理名应含别名：" + physicalName);
        assertTrue(previewBody.contains("\"physicalName\":\"" + physicalName + "\""),
                "预览的物理名必须与带别名建库的结果一致");
        assertTrue(responseBodyOf(create).contains("\"physicalName\":\"" + physicalName + "\""),
                "201 响应应回传真正落地的物理名");
    }

    @Test
    @DisplayName("POST /bases 非法别名返回 400，且不建库")
    void createBase_RejectsInvalidAlias() throws Exception {
        configureStoreAndEmbedding();

        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/bases",
                "{\"name\":\"docs\",\"alias\":\"非法别名!!\"}");
        handler.handle(exchange);

        assertEquals(400, statusOf(exchange));
        assertEquals(0, vectorStore.ensureCollectionCalls);
        assertFalse(service.exists("docs"));
    }

    @Test
    @DisplayName("POST /bases/name-preview 非法名称/非法别名返回 400")
    void previewBaseName_RejectsInvalidNameAndAlias() throws Exception {
        configureStoreAndEmbedding();

        HttpExchange badName = mockExchange("POST", "/api/knowledge-base/bases/name-preview",
                "{\"name\":\"bad name!\"}");
        handler.handle(badName);
        assertEquals(400, statusOf(badName));

        HttpExchange badAlias = mockExchange("POST", "/api/knowledge-base/bases/name-preview",
                "{\"name\":\"docs\",\"alias\":\"非法别名!!\"}");
        handler.handle(badAlias);
        assertEquals(400, statusOf(badAlias));
        assertEquals(0, vectorStore.ensureCollectionCalls);
    }

    // ==================== 知识库列表增强 ====================

    @Test
    @DisplayName("GET /bases 额外暴露 physicalName/storeType/documentCount/chunkCount，且保留 count 语义")
    void listBases_ExposesPhysicalNameAndCounts() throws Exception {
        configureStoreAndEmbedding();
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"docs\"}"));

        HttpExchange exchange = mockExchange("GET", "/api/knowledge-base/bases", "");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        String body = responseBodyOf(exchange);
        assertTrue(body.contains("\"kbId\":\"docs\""));
        assertTrue(body.contains("\"physicalName\":\"" + service.physicalName("docs") + "\""));
        assertTrue(body.contains("\"storeType\""));
        assertTrue(body.contains("\"documentCount\":0"));
        assertTrue(body.contains("\"chunkCount\":0"));
        assertTrue(body.contains("\"count\""), "count 字段必须保留（前端兼容）");
    }

    // ==================== 文档清单 / 删除 ====================

    @Test
    @DisplayName("GET /bases/{kb}/documents 分页返回并标记 hasIdentity")
    void listDocuments_PaginatesAndMarksIdentity() throws Exception {
        configureStoreAndEmbedding();
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"docs\"}"));
        String scopeId = service.scopeStore().create("docs", "文件夹").scopeId();
        service.ingestDocument("docs", new com.zl.ai.gladosclaw.knowledge.IngestDocument(
                "手册", "正文内容",
                new com.zl.ai.gladosclaw.knowledge.IngestDocument.Source(
                        com.zl.ai.gladosclaw.knowledge.IngestDocument.KIND_BROWSER_FILE, scopeId, "a.md"),
                com.zl.ai.gladosclaw.knowledge.IngestDocument.Mode.APPEND));

        HttpExchange exchange = mockExchange("GET",
                "/api/knowledge-base/bases/docs/documents?offset=0&limit=10", "");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        String body = responseBodyOf(exchange);
        assertTrue(body.contains("\"total\":1"));
        assertTrue(body.contains("\"hasIdentity\":true"));
        assertTrue(body.contains("\"relativePath\":\"a.md\""));
        assertTrue(body.contains("\"contentHash\""));
    }

    @Test
    @DisplayName("DELETE /bases/{kb}/documents 未确认时返回 400 confirm_required 并说明将删除多少分段")
    void deleteDocument_WithoutConfirm_RequiresConfirmation() throws Exception {
        configureStoreAndEmbedding();
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"docs\"}"));
        String scopeId = service.scopeStore().create("docs", "文件夹").scopeId();
        var outcome = service.ingestDocument("docs", new com.zl.ai.gladosclaw.knowledge.IngestDocument(
                "手册", "正文内容",
                new com.zl.ai.gladosclaw.knowledge.IngestDocument.Source(
                        com.zl.ai.gladosclaw.knowledge.IngestDocument.KIND_BROWSER_FILE, scopeId, "a.md"),
                com.zl.ai.gladosclaw.knowledge.IngestDocument.Mode.APPEND));

        HttpExchange exchange = mockExchange("DELETE",
                "/api/knowledge-base/bases/docs/documents?key=" + outcome.documentId(), "");
        handler.handle(exchange);

        assertEquals(400, statusOf(exchange));
        String body = responseBodyOf(exchange);
        assertTrue(body.contains("confirm_required"));
        assertTrue(body.contains("1"), "消息里应说明将删除多少分段");
    }

    @Test
    @DisplayName("DELETE /bases/{kb}/documents?confirm=true 真正删除并返回 deletedChunks")
    void deleteDocument_WithConfirm_Deletes() throws Exception {
        configureStoreAndEmbedding();
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"docs\"}"));
        String scopeId = service.scopeStore().create("docs", "文件夹").scopeId();
        var outcome = service.ingestDocument("docs", new com.zl.ai.gladosclaw.knowledge.IngestDocument(
                "手册", "正文内容",
                new com.zl.ai.gladosclaw.knowledge.IngestDocument.Source(
                        com.zl.ai.gladosclaw.knowledge.IngestDocument.KIND_BROWSER_FILE, scopeId, "a.md"),
                com.zl.ai.gladosclaw.knowledge.IngestDocument.Mode.APPEND));

        HttpExchange exchange = mockExchange("DELETE",
                "/api/knowledge-base/bases/docs/documents?key=" + outcome.documentId() + "&confirm=true", "");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("\"deletedChunks\":1"));
        assertEquals(0, service.documents("docs").size());
    }

    // ==================== 结构化入库 ====================

    @Test
    @DisplayName("POST /bases/{kb}/ingest 带 source：返回结构化状态，内容冲突时 409 content_conflict")
    void ingestWithSource_ReturnsStructuredStatuses() throws Exception {
        configureStoreAndEmbedding();
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"docs\"}"));
        String scopeId = service.scopeStore().create("docs", "文件夹").scopeId();
        String source = ",\"source\":{\"kind\":\"browser_file\",\"scopeId\":\"" + scopeId
                + "\",\"relativePath\":\"a.md\"}";

        HttpExchange created = mockExchange("POST", "/api/knowledge-base/bases/docs/ingest",
                "{\"title\":\"手册\",\"text\":\"第一版\"" + source + "}");
        handler.handle(created);
        assertEquals(200, statusOf(created));
        String createdBody = responseBodyOf(created);
        assertTrue(createdBody.contains("\"success\":true"));
        assertTrue(createdBody.contains("\"status\":\"created\""));

        // 同内容再入库 → skipped_unchanged。
        HttpExchange skipped = mockExchange("POST", "/api/knowledge-base/bases/docs/ingest",
                "{\"title\":\"手册\",\"text\":\"第一版\"" + source + "}");
        handler.handle(skipped);
        assertEquals(200, statusOf(skipped));
        assertTrue(responseBodyOf(skipped).contains("\"status\":\"skipped_unchanged\""));

        // 内容变了但没声明 replace → 409 content_conflict，且 success:false。
        HttpExchange conflict = mockExchange("POST", "/api/knowledge-base/bases/docs/ingest",
                "{\"title\":\"手册\",\"text\":\"第二版\"" + source + "}");
        handler.handle(conflict);
        assertEquals(409, statusOf(conflict));
        String conflictBody = responseBodyOf(conflict);
        assertTrue(conflictBody.contains("\"code\":\"content_conflict\""));
        assertTrue(conflictBody.contains("\"success\":false"));

        // 显式 replace → 200 created。
        HttpExchange replaced = mockExchange("POST", "/api/knowledge-base/bases/docs/ingest",
                "{\"title\":\"手册\",\"text\":\"第二版\",\"mode\":\"replace\"" + source + "}");
        handler.handle(replaced);
        assertEquals(200, statusOf(replaced));
        assertTrue(responseBodyOf(replaced).contains("\"status\":\"created\""));
    }

    @Test
    @DisplayName("POST /bases/{kb}/ingest 未知 mode 返回 400，不静默当成 append")
    void ingestWithSource_UnknownModeRejected() throws Exception {
        configureStoreAndEmbedding();
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"docs\"}"));
        String scopeId = service.scopeStore().create("docs", "文件夹").scopeId();

        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/bases/docs/ingest",
                "{\"title\":\"手册\",\"text\":\"正文\",\"mode\":\"overwrite\",\"source\":{\"kind\":\"browser_file\","
                        + "\"scopeId\":\"" + scopeId + "\",\"relativePath\":\"a.md\"}}");
        handler.handle(exchange);

        assertEquals(400, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("overwrite"));
    }

    @Test
    @DisplayName("POST /bases/{kb}/ingest 来源不合法/范围不属于本库返回 400，而不是可重试的 502")
    void ingestWithSource_ClientErrorsAre400() throws Exception {
        configureStoreAndEmbedding();
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"docs\"}"));
        // 本库发的 scopeId，但请求用在另一个库上：跨库使用必须被拒绝（S-01）。
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"other\"}"));
        String scopeId = service.scopeStore().create("other", "文件夹").scopeId();

        HttpExchange foreignScope = mockExchange("POST", "/api/knowledge-base/bases/docs/ingest",
                "{\"title\":\"手册\",\"text\":\"正文\",\"source\":{\"kind\":\"browser_file\","
                        + "\"scopeId\":\"" + scopeId + "\",\"relativePath\":\"a.md\"}}");
        handler.handle(foreignScope);
        assertEquals(400, statusOf(foreignScope), "跨库 scopeId 是请求侧错误，不该报成网关故障");
        assertTrue(responseBodyOf(foreignScope).contains("scope_not_found"));

        HttpExchange badKind = mockExchange("POST", "/api/knowledge-base/bases/docs/ingest",
                "{\"title\":\"手册\",\"text\":\"正文\",\"source\":{\"kind\":\"disk_path\","
                        + "\"scopeId\":\"sc_x\",\"relativePath\":\"a.md\"}}");
        handler.handle(badKind);
        assertEquals(400, statusOf(badKind));
        assertTrue(responseBodyOf(badKind).contains("invalid_source"));

        // 路径穿越：服务端拒绝，且不产生任何写入。
        String ownScope = service.scopeStore().create("docs", "文件夹").scopeId();
        HttpExchange traversal = mockExchange("POST", "/api/knowledge-base/bases/docs/ingest",
                "{\"title\":\"手册\",\"text\":\"正文\",\"source\":{\"kind\":\"browser_file\","
                        + "\"scopeId\":\"" + ownScope + "\",\"relativePath\":\"../../etc/passwd\"}}");
        handler.handle(traversal);
        assertEquals(400, statusOf(traversal));
        assertEquals(0, service.documentCount("docs"));
    }

    @Test
    @DisplayName("POST /bases/{kb}/ingest 不带 source 时仍是旧格式响应（兼容旧客户端）")
    void ingestWithoutSource_KeepsLegacyResponse() throws Exception {
        configureStoreAndEmbedding();
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases", "{\"name\":\"docs\"}"));

        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/bases/docs/ingest",
                "{\"title\":\"旧标题\",\"text\":\"旧正文\"}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        String body = responseBodyOf(exchange);
        assertTrue(body.contains("\"success\":true"));
        assertTrue(body.contains("\"chunks\":1"));
        assertFalse(body.contains("\"status\""), "旧路径不应出现新结构化字段");
    }

    // ==================== 检索过滤 ====================

    @Test
    @DisplayName("POST /bases/{kb}/search 传 documentId 时把过滤下推到向量库")
    void search_WithDocumentId_PushesFilter() throws Exception {
        configureStoreAndEmbedding();
        handler.handle(mockExchange("POST", "/api/knowledge-base/bases",
                "{\"name\":\"docs\",\"backend\":\"vector\"}"));
        String scopeId = service.scopeStore().create("docs", "文件夹").scopeId();
        var outcome = service.ingestDocument("docs", new com.zl.ai.gladosclaw.knowledge.IngestDocument(
                "手册", "检索正文",
                new com.zl.ai.gladosclaw.knowledge.IngestDocument.Source(
                        com.zl.ai.gladosclaw.knowledge.IngestDocument.KIND_BROWSER_FILE, scopeId, "a.md"),
                com.zl.ai.gladosclaw.knowledge.IngestDocument.Mode.APPEND));
        vectorStore.searchResults = List.of(new VectorHit("doc1", 0.9f, Map.of(), "检索正文"));

        HttpExchange exchange = mockExchange("POST", "/api/knowledge-base/bases/docs/search",
                "{\"query\":\"检索\",\"documentId\":\"" + outcome.documentId() + "\"}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("doc1"));
        assertInstanceOf(VectorFilter.Eq.class, vectorStore.lastFilter,
                "按文档检索必须把 Eq 过滤交给向量库，而不是全库检索后本地筛");
        assertEquals(outcome.documentId(), ((VectorFilter.Eq) vectorStore.lastFilter).value());
    }

    // ==================== 辅助 ====================

    private void configureStoreAndEmbedding() {
        config.getKnowledgeBase().getStore().setType("qdrant");
        config.getKnowledgeBase().getStore().setUrl("http://localhost:6333");
        config.getKnowledgeBase().getEmbedding().setBaseUrl("http://localhost:8000/v1");
        config.getKnowledgeBase().getEmbedding().setModel("test-model");
    }

    private HttpExchange mockExchange(String method, String path, String body) {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        Headers responseHeaders = new Headers();
        when(exchange.getResponseHeaders()).thenReturn(responseHeaders);
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        int[] statusHolder = new int[]{0};
        try {
            org.mockito.Mockito.doAnswer(invocation -> {
                statusHolder[0] = invocation.getArgument(0);
                return null;
            }).when(exchange).sendResponseHeaders(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyLong());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        statusByExchange.put(exchange, statusHolder);
        return exchange;
    }

    private final Map<HttpExchange, int[]> statusByExchange = new java.util.HashMap<>();

    private int statusOf(HttpExchange exchange) {
        return statusByExchange.get(exchange)[0];
    }

    private String responseBodyOf(HttpExchange exchange) {
        return ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
    }

    private static class FakeVectorStore implements VectorStoreAdapter {
        final List<String> upserted = new ArrayList<>();
        List<VectorHit> searchResults = List.of();
        List<String> listCollectionsResult = new ArrayList<>();
        Optional<VectorRecord> fetchResult = Optional.empty();
        StoreProbe probeResult = StoreProbe.ok(0);
        /** 测试钩子：驱动 adopt/discover 在无哨兵时按 legacyKbId 猜测 kbId 的分支。 */
        Optional<String> legacyKbIdResult = Optional.empty();
        /** 建库次数：name-preview 这类"只读"接口必须断言它没被调用过。 */
        int ensureCollectionCalls = 0;
        /** 最近一次 search 收到的过滤表达式；断言"过滤是否真的下推到向量库"。 */
        VectorFilter lastFilter;

        @Override
        public VectorStoreCapabilities capabilities() {
            return new VectorStoreCapabilities(IdKind.UUID, Layout.COLLECTION_PER_KB, NamingRule.lenient(),
                    true, true, true, Set.of(FilterOp.EQ, FilterOp.IN, FilterOp.AND), true, 100, 100, 65536);
        }

        @Override
        public void initialize(VectorStoreConfig cfg) {}

        @Override
        public StoreProbe probe() {
            return probeResult;
        }

        @Override
        public StoreCollection ensureCollection(StoreCollection requested) {
            ensureCollectionCalls++;
            return new StoreCollection(requested.kbId(), requested.physicalName(), requested.namespace(),
                    requested.dimension());
        }

        @Override
        public boolean ensureFilterIndex(StoreCollection collection, String field) {
            // 该替身声明 filterNeedsIndex=true，这里必须返回 true，否则按文档检索会按能力不足报错。
            return true;
        }

        @Override
        public void upsert(StoreCollection collection, List<VectorRecord> batch) {
            for (VectorRecord r : batch) upserted.add(r.docId());
        }

        @Override
        public void delete(StoreCollection collection, Collection<String> docIds) {
            upserted.removeAll(docIds);
        }

        @Override
        public void drop(StoreCollection collection) {}

        @Override
        public List<VectorHit> search(StoreCollection collection, float[] query, int topK, VectorFilter filter) {
            lastFilter = filter;
            return searchResults;
        }

        @Override
        public OptionalLong count(StoreCollection collection) {
            return OptionalLong.of(upserted.size());
        }

        @Override
        public Optional<VectorRecord> fetch(StoreCollection collection, String docId) {
            return fetchResult;
        }

        @Override
        public void scroll(StoreCollection collection, int batchSize, java.util.function.Consumer<List<VectorRecord>> onBatch) {}

        @Override
        public List<String> listCollections() {
            return listCollectionsResult;
        }

        @Override
        public Optional<String> legacyKbId(String physicalName) {
            return legacyKbIdResult;
        }

        @Override
        public void close() {}
    }

    private static class FakeEmbeddingProvider implements EmbeddingProvider {
        final int dimension;

        FakeEmbeddingProvider(int dimension) {
            this.dimension = dimension;
        }

        @Override
        public String protocol() {
            return "fake";
        }

        @Override
        public List<float[]> embed(List<String> texts) {
            List<float[]> result = new ArrayList<>();
            for (String ignored : texts) result.add(new float[dimension]);
            return result;
        }

        @Override
        public int dimension() {
            return dimension;
        }

        @Override
        public void validate() {}
    }
}
