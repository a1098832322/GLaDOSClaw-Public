package com.zl.ai.gladosclaw.knowledge;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("KnowledgeBaseService 测试")
class KnowledgeBaseServiceTest {

    private KnowledgeBaseConfig config;
    private FakeVectorStore fakeAdapter;
    private FakeEmbeddingProvider embeddingProvider;

    @BeforeEach
    void setUp() {
        config = new KnowledgeBaseConfig();
        fakeAdapter = new FakeVectorStore();
        embeddingProvider = new FakeEmbeddingProvider(3);
    }

    private void configureStoreAndEmbedding() {
        config.getStore().setType(VectorStoreConfig.TYPE_QDRANT);
        config.getStore().setUrl("http://localhost:6333");
        config.getEmbedding().setBaseUrl("http://localhost:8000/v1");
        config.getEmbedding().setModel("test-model");
    }

    /** 用假适配器构造服务；{@code adapterPresent=false} 模拟"未配置/未知类型"（holder.current()==null）。 */
    private KnowledgeBaseService newService(boolean adapterPresent) {
        VectorStoreHolder holder = new VectorStoreHolder(adapterPresent ? fakeAdapter : null, "fp-test-" + System.nanoTime());
        return new KnowledgeBaseService(config, holder, embeddingProvider);
    }

    @Test
    @DisplayName("向量轨建库: embedding 未配置时抛明确异常而非 NPE")
    void createBase_ThrowsWhenEmbeddingNotConfigured() {
        config.getStore().setUrl("http://localhost:6333");
        KnowledgeBaseService service = newService(true);

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.createBase("kb1", null, KnowledgeBaseCatalog.BACKEND_VECTOR));
        assertEquals("embedding_not_configured", ex.error().code());
    }

    @Test
    @DisplayName("向量轨建库: 向量库未配置(holder.current()==null)时抛明确异常而非 NPE")
    void createBase_ThrowsWhenStoreNotConfigured() {
        config.getEmbedding().setBaseUrl("http://localhost:8000/v1");
        config.getEmbedding().setModel("test-model");
        KnowledgeBaseService service = newService(false);

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.createBase("kb1", null, KnowledgeBaseCatalog.BACKEND_VECTOR));
        assertEquals("vector_store_not_configured", ex.error().code());
    }

    @Test
    @DisplayName("retrieve: 未创建知识库时抛明确异常而非 NPE")
    void retrieve_ThrowsWhenNotConfigured() {
        KnowledgeBaseService service = newService(true);
        assertThrows(KnowledgeBaseException.class, () -> service.retrieve("kb1", "query", 5));
    }

    @Test
    @DisplayName("ingest: 空来源列表直接返回，不调用 embedding/store")
    void ingest_EmptySourcesNoOp() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        fakeAdapter.upserted.clear(); // 清掉建库时写入的哨兵

        service.ingest("kb1", List.of());

        assertEquals(0, embeddingProvider.embedCallCount);
        assertTrue(fakeAdapter.upserted.isEmpty());
    }

    @Test
    @DisplayName("ingest: 分段入库后写入向量库并更新关键词索引")
    void ingest_ChunksAndUpsertsWithKeywordIndexing() throws Exception {
        configureStoreAndEmbedding();
        config.getChunking().setMaxChars(1000);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        service.ingest("kb1", List.of(new IngestSource("标题", "hello world")));

        // upserted 里含建库写入的哨兵(1) + 本次分段(1)
        assertEquals(2, fakeAdapter.upserted.size());
        assertTrue(fakeAdapter.ensureCollectionCalled);
    }

    @Test
    @DisplayName("KB-07 ingest: metadata source 作为稳定 sourceKey，重命名后替换旧标题")
    void ingest_UsesMetadataSourceKeyAndReplacesRenamedTitle() throws Exception {
        configureStoreAndEmbedding();
        config.getChunking().setMaxChars(1000);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        service.ingest("kb1", List.of(
                new IngestSource("旧标题", "hello world", Map.of("source", "doc-1"))));
        service.ingest("kb1", List.of(
                new IngestSource("新标题", "hello world", Map.of("source", "doc-1"))));

        List<KnowledgeBaseCatalog.DocumentEntry> documents = service.documents("kb1");
        assertEquals(1, documents.size(), "同一来源重命名后不应残留旧标题");
        assertEquals("新标题", documents.get(0).title());
        assertEquals("source:doc-1", documents.get(0).sourceKey());
    }

    @Test
    @DisplayName("KB-07 ingest: metadata 无来源标识时使用正文 SHA-256，重命名仍可替换")
    void ingest_FallsBackToTextSha256SourceKey() throws Exception {
        configureStoreAndEmbedding();
        config.getChunking().setMaxChars(1000);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        service.ingest("kb1", List.of(new IngestSource("旧标题", "同一段正文")));
        String firstKey = service.documents("kb1").get(0).sourceKey();
        assertTrue(firstKey.startsWith("sha256:"), "缺少 metadata 来源时应使用正文摘要: " + firstKey);

        service.ingest("kb1", List.of(new IngestSource("新标题", "同一段正文")));

        List<KnowledgeBaseCatalog.DocumentEntry> documents = service.documents("kb1");
        assertEquals(1, documents.size());
        assertEquals("新标题", documents.get(0).title());
        assertEquals(firstKey, documents.get(0).sourceKey(), "正文不变时 sourceKey 应稳定");
    }

    @Test
    @DisplayName("retrieve: 空查询返回空列表")
    void retrieve_BlankQueryReturnsEmptyList() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        assertTrue(service.retrieve("kb1", "", 5).isEmpty());
        assertTrue(service.retrieve("kb1", null, 5).isEmpty());
    }

    @Test
    @DisplayName("retrieve: 混合检索按 score = vectorScore*(1-w) + keywordScore*w 合并排序")
    void retrieve_MergesHybridScoreByFormula() throws Exception {
        configureStoreAndEmbedding();
        config.getRetrieval().setKeywordWeight(0.5);
        config.getRetrieval().setThreshold(0.0);
        config.getChunking().setMaxChars(1000);
        config.getChunking().setOverlap(0);

        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        // 让 doc-both 同时出现在关键词索引里（通过真实 ingest 写入 "apple banana"）
        service.ingest("kb1", List.of(new IngestSource("水果", "apple banana")));
        String docBothId = fakeAdapter.lastDocIds.get(fakeAdapter.lastDocIds.size() - 1);

        fakeAdapter.searchResults = List.of(
                new VectorHit("doc-vector-only", 0.8f, Map.of(), "vector only text"),
                new VectorHit(docBothId, 0.6f, Map.of(), "both text")
        );

        List<VectorHit> results = service.retrieve("kb1", "apple banana", 5);

        assertFalse(results.isEmpty());
        // doc-both: vector 0.6*0.5=0.3 + keyword 1.0*0.5=0.5 = 0.8 > doc-vector-only: 0.8*0.5=0.4
        assertEquals(docBothId, results.get(0).docId());
        assertEquals(0.8, results.get(0).score(), 0.01);
    }

    @Test
    @DisplayName("retrieve: 向量分数低于 threshold 的结果被过滤")
    void retrieve_FiltersBelowThreshold() throws Exception {
        configureStoreAndEmbedding();
        config.getRetrieval().setThreshold(0.5);
        config.getRetrieval().setKeywordWeight(0.0);

        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        fakeAdapter.searchResults = List.of(
                new VectorHit("doc-low", 0.1f, Map.of(), "low score"),
                new VectorHit("doc-high", 0.9f, Map.of(), "high score")
        );

        List<VectorHit> results = service.retrieve("kb1", "query", 5);

        assertEquals(1, results.size());
        assertEquals("doc-high", results.get(0).docId());
    }

    @Test
    @DisplayName("createBase: 创建后 exists 为真，重复创建抛 already_exists")
    void createBase_RegistersAndRejectsDuplicate() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);

        assertFalse(service.exists("kb1"));
        service.createBase("kb1");
        assertTrue(service.exists("kb1"));
        assertEquals(List.of("kb1"), service.listKnowledgeBaseIds());

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class, () -> service.createBase("kb1"));
        assertEquals("already_exists", ex.error().code());
    }

    @Test
    @DisplayName("createBase(kbId, alias): 登记进 Catalog 的物理名 = PhysicalNamePolicy.resolve(前缀, kbId, alias)")
    void createBase_WithAliasUsesResolvedPhysicalName() throws Exception {
        configureStoreAndEmbedding();
        config.getStore().setCollectionPrefix("glados_");
        KnowledgeBaseService service = newService(true);

        service.createBase("kb1", "my_alias");

        String expected = PhysicalNamePolicy.resolve("glados_", "kb1", "my_alias",
                fakeAdapter.capabilities().naming()).physicalName();
        assertEquals(expected, service.physicalName("kb1"));
        assertEquals(expected, fakeAdapter.lastEnsureCollectionPhysicalName, "适配器应收到解析后的物理名");
        // 预览接口与真正创建必须给出同一个名字，否则用户确认的别名和落库的名字会对不上。
        assertEquals(expected, service.previewPhysicalName("kb1", "my_alias").physicalName());
    }

    @Test
    @DisplayName("createBase: 解析出的物理名已被其它知识库登记时抛 physical_name_conflict")
    void createBase_RejectsPhysicalNameCollision() throws Exception {
        configureStoreAndEmbedding();
        config.getStore().setCollectionPrefix("glados_");
        KnowledgeBaseService service = newService(true);
        // 模拟"这个名字已经被别的知识库占用"——例如用户 adopt 过一个同名的历史集合。
        String taken = PhysicalNamePolicy.resolve("glados_", "kb1", null,
                fakeAdapter.capabilities().naming()).physicalName();
        service.catalogForTest().register(new StoreCollection("other-kb", taken, null, 3));

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.createBase("kb1"));
        assertEquals("physical_name_conflict", ex.error().code());
    }

    @Test
    @DisplayName("deleteBase: 删除未知库抛 not_found；删除后 ingest/retrieve 需重新创建")
    void deleteBase_RemovesRegistrationAndRejectsUnknown() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);

        KnowledgeBaseException notFound = assertThrows(KnowledgeBaseException.class,
                () -> service.deleteBase("kb1"));
        assertEquals("not_found", notFound.error().code());

        service.createBase("kb1");
        service.deleteBase("kb1");
        assertFalse(service.exists("kb1"));

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.retrieve("kb1", "query", 5));
        assertEquals("not_found", ex.error().code());
    }

    @Test
    @DisplayName("ingest/retrieve: 未创建的知识库抛 not_found 而非静默操作")
    void ingestAndRetrieve_RejectUnknownKnowledgeBase() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);

        KnowledgeBaseException ingestEx = assertThrows(KnowledgeBaseException.class,
                () -> service.ingest("kb1", List.of(new IngestSource("t", "text"))));
        assertEquals("not_found", ingestEx.error().code());

        KnowledgeBaseException retrieveEx = assertThrows(KnowledgeBaseException.class,
                () -> service.retrieve("kb1", "query", 5));
        assertEquals("not_found", retrieveEx.error().code());
    }

    @Test
    @DisplayName("ingest: 返回实际写入的分段数 (K4)")
    void ingest_ReturnsChunkCount() throws Exception {
        configureStoreAndEmbedding();
        config.getChunking().setMaxChars(5);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        fakeAdapter.upserted.clear();

        int chunks = service.ingest("kb1", List.of(new IngestSource("t", "hello world foo bar")));

        assertTrue(chunks > 1);
        assertEquals(chunks, fakeAdapter.upserted.size());
    }

    @Test
    @DisplayName("count: 向量库总条数去掉哨兵记录本身 (§4.4)")
    void count_SubtractsSentinelRecord() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        assertEquals(0L, service.count("kb1")); // 只有哨兵，去掉后为 0

        service.ingest("kb1", List.of(new IngestSource("t", "x")));
        assertEquals(1L, service.count("kb1"));
    }

    @Test
    @DisplayName("count: sentinelMissing 的知识库没有真实哨兵可减，不应减 1（2026-10-17 修订）")
    void count_DoesNotSubtractWhenSentinelMissing() throws Exception {
        configureStoreAndEmbedding();
        String fingerprint = "fp-sentinel-missing-" + System.nanoTime();

        // 模拟自动回灌：直接用同一指纹的 Catalog 登记一条 sentinelMissing=true 的条目，
        // 对应向量库里只有 legacy 回灌猜出来的物理集合、从未写过哨兵的场景。
        KnowledgeBaseCatalog seedCatalog = new KnowledgeBaseCatalog(fingerprint);
        seedCatalog.registerWithoutSentinel(new StoreCollection("legacy-kb", "legacy-kb", null, 3));

        VectorStoreHolder holder = new VectorStoreHolder(fakeAdapter, fingerprint);
        KnowledgeBaseService service = new KnowledgeBaseService(config, holder, embeddingProvider);

        // 向量库里真实只有 2 条用户分段，没有哨兵——如果 count 像以前一样无条件减 1，
        // 会错误地少报一条。
        fakeAdapter.upserted.add("doc-1");
        fakeAdapter.upserted.add("doc-2");

        assertEquals(2L, service.count("legacy-kb"));
    }

    @Test
    @DisplayName("ingest: sentinelMissing 的知识库首次 ingest 时补写哨兵并清除标记，之后 count 正常减 1")
    void ingest_BackfillsSentinelOnFirstIngestWhenMissing() throws Exception {
        configureStoreAndEmbedding();
        String fingerprint = "fp-sentinel-backfill-ingest-" + System.nanoTime();

        KnowledgeBaseCatalog seedCatalog = new KnowledgeBaseCatalog(fingerprint);
        seedCatalog.registerWithoutSentinel(new StoreCollection("legacy-kb", "legacy-kb", null, 3));
        assertTrue(seedCatalog.isSentinelMissing("legacy-kb"));

        VectorStoreHolder holder = new VectorStoreHolder(fakeAdapter, fingerprint);
        KnowledgeBaseService service = new KnowledgeBaseService(config, holder, embeddingProvider);

        service.ingest("legacy-kb", List.of(new IngestSource("t", "x")));

        // 补写的哨兵 + 本次 ingest 真实写入的 1 个分段，count 应该把哨兵减掉，只报真实分段数。
        assertEquals(1L, service.count("legacy-kb"));

        KnowledgeBaseCatalog reloaded = new KnowledgeBaseCatalog(fingerprint);
        assertFalse(reloaded.isSentinelMissing("legacy-kb"), "首次 ingest 后应清除 sentinelMissing 标记");
    }

    @Test
    @DisplayName("ingest: 维度不匹配时整次调用先抛异常，不应补写哨兵（2026-10-17 二次评审修订）")
    void ingest_DoesNotWriteSentinelWhenDimensionMismatches() throws Exception {
        configureStoreAndEmbedding();
        String fingerprint = "fp-sentinel-dim-mismatch-" + System.nanoTime();

        // legacy 回灌登记的维度是 3，但当前 embeddingProvider 是 5 维——必然触发维度校验失败。
        KnowledgeBaseCatalog seedCatalog = new KnowledgeBaseCatalog(fingerprint);
        seedCatalog.registerWithoutSentinel(new StoreCollection("legacy-kb", "legacy-kb", null, 3));

        VectorStoreHolder holder = new VectorStoreHolder(fakeAdapter, fingerprint);
        FakeEmbeddingProvider mismatchedEmbedding = new FakeEmbeddingProvider(5);
        KnowledgeBaseService service = new KnowledgeBaseService(config, holder, mismatchedEmbedding);

        assertThrows(KnowledgeBaseException.class,
                () -> service.ingest("legacy-kb", List.of(new IngestSource("t", "x"))));

        assertTrue(fakeAdapter.upserted.isEmpty(), "维度校验失败不应该写任何东西，包括哨兵");
        KnowledgeBaseCatalog reloaded = new KnowledgeBaseCatalog(fingerprint);
        assertTrue(reloaded.isSentinelMissing("legacy-kb"), "校验失败不应清除 sentinelMissing，留给下次重试");
    }

    @Test
    @DisplayName("ingest: sources 为空时直接返回 0，不应补写哨兵（2026-10-17 二次评审修订）")
    void ingest_DoesNotWriteSentinelWhenSourcesEmpty() throws Exception {
        configureStoreAndEmbedding();
        String fingerprint = "fp-sentinel-empty-sources-" + System.nanoTime();

        KnowledgeBaseCatalog seedCatalog = new KnowledgeBaseCatalog(fingerprint);
        seedCatalog.registerWithoutSentinel(new StoreCollection("legacy-kb", "legacy-kb", null, 3));

        VectorStoreHolder holder = new VectorStoreHolder(fakeAdapter, fingerprint);
        KnowledgeBaseService service = new KnowledgeBaseService(config, holder, embeddingProvider);

        int written = service.ingest("legacy-kb", List.of());

        assertEquals(0, written);
        assertTrue(fakeAdapter.upserted.isEmpty(), "sources 为空时什么都不该写，包括哨兵");
        KnowledgeBaseCatalog reloaded = new KnowledgeBaseCatalog(fingerprint);
        assertTrue(reloaded.isSentinelMissing("legacy-kb"), "sources 为空不应清除 sentinelMissing");
    }

    @Test
    @DisplayName("ingest: 哨兵补写失败时本次入库仍成功，sentinelMissing 标记保留待下次重试（2026-10-17 二次评审修订）")
    void ingest_SucceedsEvenWhenSentinelBackfillFails() throws Exception {
        configureStoreAndEmbedding();
        String fingerprint = "fp-sentinel-write-fails-" + System.nanoTime();

        KnowledgeBaseCatalog seedCatalog = new KnowledgeBaseCatalog(fingerprint);
        seedCatalog.registerWithoutSentinel(new StoreCollection("legacy-kb", "legacy-kb", null, 3));

        VectorStoreHolder holder = new VectorStoreHolder(fakeAdapter, fingerprint);
        KnowledgeBaseService service = new KnowledgeBaseService(config, holder, embeddingProvider);
        fakeAdapter.failSentinelUpsert = true;

        int written = service.ingest("legacy-kb", List.of(new IngestSource("t", "x")));

        assertEquals(1, written, "哨兵补写失败不应该让已经成功的分段写入跟着失败");
        assertTrue(fakeAdapter.upserted.contains(
                fakeAdapter.lastDocIds.get(0)), "用户分段应该写入成功");
        assertFalse(fakeAdapter.upserted.contains(KnowledgeBaseCatalog.SENTINEL_DOC_ID),
                "哨兵本身应该没写进去（upsert 被模拟成抛异常）");

        KnowledgeBaseCatalog reloaded = new KnowledgeBaseCatalog(fingerprint);
        assertTrue(reloaded.isSentinelMissing("legacy-kb"), "补写失败应保留 sentinelMissing，下次 ingest 再试");
    }

    @Test
    @DisplayName("retrieve: 哨兵记录命中时被剔除，不占用户可见的 topK 名额")
    void retrieve_StripsSentinelFromResults() throws Exception {
        configureStoreAndEmbedding();
        config.getRetrieval().setKeywordWeight(0.0);
        config.getRetrieval().setThreshold(0.0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        fakeAdapter.searchResults = List.of(
                new VectorHit(KnowledgeBaseCatalog.SENTINEL_DOC_ID, 1.0f, Map.of(), ""),
                new VectorHit("doc-real", 0.5f, Map.of(), "real content")
        );

        List<VectorHit> results = service.retrieve("kb1", "query", 5);

        assertEquals(1, results.size());
        assertEquals("doc-real", results.get(0).docId());
    }

    @Test
    @DisplayName("retrieve: Service 侧统一 max(0,cos)，负分向量命中被裁剪为 0")
    void retrieve_ClampsNegativeScoreToZero() throws Exception {
        configureStoreAndEmbedding();
        config.getRetrieval().setKeywordWeight(0.0);
        config.getRetrieval().setThreshold(-1.0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        fakeAdapter.searchResults = List.of(new VectorHit("doc-neg", -0.3f, Map.of(), "negative"));

        List<VectorHit> results = service.retrieve("kb1", "query", 5);

        assertEquals(1, results.size());
        assertEquals(0f, results.get(0).score(), 0.0001f);
    }

    @Test
    @DisplayName("ingest: 按 min(adapter.maxBatchSize,100) 切批调用 upsert")
    void ingest_BatchesBySmallerOfCapabilityAndHundred() throws Exception {
        configureStoreAndEmbedding();
        fakeAdapter.maxBatchSize = 2;
        config.getChunking().setMaxChars(5);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        fakeAdapter.upsertCallBatchSizes.clear();

        service.ingest("kb1", List.of(new IngestSource("t", "aa bb cc dd ee")));

        assertFalse(fakeAdapter.upsertCallBatchSizes.isEmpty());
        for (int size : fakeAdapter.upsertCallBatchSizes) {
            assertTrue(size <= 2, "每批应 <= maxBatchSize=2，实际=" + size);
        }
    }

    @Test
    @DisplayName("retrieve: 仅命中关键词索引的 docId 补全真实原文与元数据，而非空壳 (B4/K5)")
    void retrieve_KeywordOnlyHitFillsRealTextAndMetadata() throws Exception {
        configureStoreAndEmbedding();
        config.getRetrieval().setKeywordWeight(1.0);
        config.getRetrieval().setThreshold(0.0);
        config.getChunking().setMaxChars(1000);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        service.ingest("kb1", List.of(new IngestSource("水果手册", "apple banana")));
        fakeAdapter.searchResults = List.of();

        List<VectorHit> results = service.retrieve("kb1", "apple banana", 5);

        assertEquals(1, results.size());
        assertEquals("apple banana", results.get(0).text());
        assertEquals("水果手册", results.get(0).metadata().get("title"));
    }

    @Test
    @DisplayName("discoverUnregistered: 返回向量库里存在但未登记进 Catalog 的物理集合名")
    void discoverUnregistered_ReturnsUnregisteredPhysicalNames() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        fakeAdapter.listCollectionsResult = new ArrayList<>(List.of("kb1", "legacy_orphan"));
        // kb1 建库后物理名已登记，只有 legacy_orphan 是未登记的
        List<KnowledgeBaseService.DiscoveredCollection> unregistered = service.discoverUnregistered();
        List<String> unregisteredNames = unregistered.stream()
                .map(KnowledgeBaseService.DiscoveredCollection::physicalName).toList();

        assertFalse(unregisteredNames.contains(fakeAdapter.lastEnsureCollectionPhysicalName));
        assertTrue(unregisteredNames.contains("legacy_orphan"));
    }

    @Test
    @DisplayName("adopt: 哨兵记录存在时自动还原 kbId，不需要显式指定")
    void adopt_RestoresKbIdFromSentinel() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);

        fakeAdapter.fetchResult = Optional.of(new VectorRecord(null, KnowledgeBaseCatalog.SENTINEL_DOC_ID,
                new float[]{1f, 0f, 0f}, Map.of("_kbId", "legacy-kb"), ""));

        String kbId = service.adopt("legacy_physical_name", null);

        assertEquals("legacy-kb", kbId);
        assertTrue(service.exists("legacy-kb"));
    }

    @Test
    @DisplayName("adopt: 无哨兵且未提供 fallbackKbId 时抛 adopt_kbid_required")
    void adopt_RequiresFallbackKbIdWhenNoSentinel() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        fakeAdapter.fetchResult = Optional.empty();

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.adopt("legacy_physical_name", null));
        assertEquals("adopt_kbid_required", ex.error().code());
    }

    @Test
    @DisplayName("adopt: 无哨兵但提供 fallbackKbId 时按旧集合认领并补写哨兵")
    void adopt_BackfillsSentinelWhenNoneExists() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        fakeAdapter.fetchResult = Optional.empty();
        fakeAdapter.upserted.clear();

        String kbId = service.adopt("legacy_physical_name", "legacy-kb");

        assertEquals("legacy-kb", kbId);
        assertTrue(service.exists("legacy-kb"));
        assertEquals(1, fakeAdapter.upserted.size()); // 补写的哨兵
    }

    @Test
    @DisplayName("switchStore: 切到新适配器后旧库的知识库不再可见")
    void switchStore_ResetsCatalogAndKeywordIndex() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        assertTrue(service.exists("kb1"));

        VectorStoreConfig newConfig = new VectorStoreConfig();
        newConfig.setType("unknown-type-xyz");
        newConfig.setUrl("http://localhost:9999");
        boolean ok = service.switchStore(newConfig);

        assertFalse(ok); // 未知类型，切换后不落地可用适配器
        assertFalse(service.vectorReady());
        assertFalse(service.exists("kb1")); // 新分区（指纹变化）看不到旧库
    }

    @Test
    @DisplayName("switchStore: 切换后旧适配器被 close()，且后续写入不再落到旧适配器上 (A1)")
    void switchStore_ClosesOldAdapterAndStopsRoutingWritesToIt() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        fakeAdapter.upserted.clear();

        VectorStoreConfig newConfig = new VectorStoreConfig();
        newConfig.setType("qdrant"); // 注册表里真实存在的类型，确保切换后 holder.current() != 旧适配器
        newConfig.setUrl("http://127.0.0.1:1"); // 不会被连接，initialize() 只是字段赋值不发请求

        boolean ok = service.switchStore(newConfig);

        assertTrue(ok, "已知类型应切换成功，落地一个新适配器");
        assertTrue(fakeAdapter.closed, "切库后旧适配器应被 close()");
        assertNotSame(fakeAdapter, service.vectorStore(), "当前适配器应已替换为新适配器");

        // 旧适配器上不应再有新的写入：此刻的 kbId 已经不在新分区的 catalog 里，
        // 任何后续 ingest 都会先 catalog.get() 失败（not_found），根本不会走到 adapter.upsert。
        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.ingest("kb1", List.of(new IngestSource("t", "text"))));
        assertEquals("not_found", ex.error().code());
        assertTrue(fakeAdapter.upserted.isEmpty(), "旧适配器不应再收到写入");
    }

    @Test
    @DisplayName("switchStore: 并发——正在进行的 ingest 会阻塞 switchStore 直到写入完成 (A1 读写锁互斥)")
    void switchStore_BlocksUntilInProgressIngestCompletes() throws Exception {
        configureStoreAndEmbedding();
        config.getChunking().setMaxChars(1000);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        fakeAdapter.upsertStartedLatch = new java.util.concurrent.CountDownLatch(1);
        fakeAdapter.upsertBlockLatch = new java.util.concurrent.CountDownLatch(1);

        Thread ingestThread = new Thread(() -> {
            try {
                service.ingest("kb1", List.of(new IngestSource("t", "hello world")));
            } catch (KnowledgeBaseException e) {
                throw new RuntimeException(e);
            }
        }, "ingest-in-progress");
        ingestThread.start();

        // 等 ingest 真正进入 upsert（已持有读锁），再发起 switchStore——必须被读锁挡住。
        assertTrue(fakeAdapter.upsertStartedLatch.await(5, java.util.concurrent.TimeUnit.SECONDS),
                "ingest 未能在超时前进入 upsert");

        java.util.concurrent.CountDownLatch switchDone = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean switchCompletedBeforeIngestThreadJoined =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread switchThread = new Thread(() -> {
            VectorStoreConfig newConfig = new VectorStoreConfig();
            newConfig.setType("qdrant");
            newConfig.setUrl("http://127.0.0.1:1");
            service.switchStore(newConfig);
            switchDone.countDown();
        }, "switch-store");
        switchThread.start();

        // switchStore 应该被 ingest 的读锁挡住一段时间：短暂等待后仍未完成才是正确行为。
        boolean finishedQuickly = switchDone.await(300, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertFalse(finishedQuickly, "switchStore 不应在 ingest 持有读锁期间就完成——说明没有互斥");

        // 放开 ingest 的 upsert，让它完成并释放读锁，switchStore 才能继续往下走。
        fakeAdapter.upsertBlockLatch.countDown();
        ingestThread.join(5000);
        switchCompletedBeforeIngestThreadJoined.set(!ingestThread.isAlive());

        assertTrue(switchDone.await(5, java.util.concurrent.TimeUnit.SECONDS), "switchStore 应在 ingest 完成后很快完成");
        switchThread.join(5000);

        assertTrue(switchCompletedBeforeIngestThreadJoined.get(), "ingest 线程应先于/伴随 switchStore 完成");
        assertTrue(fakeAdapter.closed, "切库完成后旧适配器应被 close()");
    }

    @Test
    @DisplayName("readinessListener: 就绪状态跟随总开关，与 embedding 配置无关（本地轨恒可用）")
    void readinessListener_FollowsEnabledSwitch() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        List<Boolean> fired = new ArrayList<>();
        service.addReadinessListener(fired::add);
        assertTrue(service.isReady());

        // embedding 被改坏不再影响"知识库是否可用"——本地索引轨不需要它。
        config.getEmbedding().setBaseUrl("");
        config.getEmbedding().setModel("");
        service.refreshReadiness();
        assertTrue(fired.isEmpty(), "embedding 配置变化不应改变就绪状态");
        assertFalse(service.vectorReady(), "但高级轨应变为未就绪");

        config.setEnabled(false);
        service.refreshReadiness();
        config.setEnabled(true);
        service.refreshReadiness();
        assertEquals(List.of(false, true), fired, "只有总开关变化才应触发监听器");
    }

    @Test
    @DisplayName("readinessListener: 状态未变时重复 refreshReadiness 不重复触发")
    void refreshReadiness_OnlyFiresOnActualChange() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        List<Boolean> fired = new ArrayList<>();
        service.addReadinessListener(fired::add);

        service.refreshReadiness();
        service.refreshReadiness();

        assertTrue(fired.isEmpty(), "true -> true 不应触发监听器");
    }

    @Test
    @DisplayName("ingest: 知识库建库维度与当前 Embedding 模型维度不一致时拦截，不写入向量库 (B7)")
    void ingest_InterceptsOnDimensionMismatch() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1"); // 用 embeddingProvider.dimension()=3 建库
        fakeAdapter.upserted.clear();

        // 模拟模型切换：换一个声明维度不同的 embeddingProvider，但 Service 持有的是同一个实例，
        // 这里改用 "直接换 embeddingProvider 维度" 不现实（embeddingProvider 是构造时注入的 final
        // 依赖），因此改为驱动更贴近真实触发路径的场景：catalog 里已登记的 collection.dimension()
        // 与当前 embeddingProvider.dimension() 不一致——通过先用一个不同维度的 provider 建库来构造。
        FakeEmbeddingProvider differentDimensionProvider = new FakeEmbeddingProvider(1536);
        KnowledgeBaseService serviceWithDifferentModel = new KnowledgeBaseService(
                config, new VectorStoreHolder(fakeAdapter, service.storeHolder().fingerprint()),
                differentDimensionProvider);

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> serviceWithDifferentModel.ingest("kb1", List.of(new IngestSource("t", "text"))));
        assertEquals("store_dimension_mismatch", ex.error().code());
        assertTrue(fakeAdapter.upserted.isEmpty(), "维度不一致时不应写入向量库");
    }

    // ==================== 文档清单登记（T-14 ~ T-15）====================

    @Test
    @DisplayName("T-14 ingest: 登记两篇文档，空标题回退正文首行，分段数正确")
    void ingest_RegistersDocumentTitles() throws Exception {
        configureStoreAndEmbedding();
        config.getChunking().setMaxChars(1000);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        service.ingest("kb1", List.of(
                new IngestSource("有标题文档", "内容一"),
                new IngestSource("", "第一行标题\n正文内容")));

        List<KnowledgeBaseCatalog.DocumentEntry> documents =
                new KnowledgeBaseCatalog(service.storeHolder().fingerprint()).documents("kb1");
        assertEquals(2, documents.size());

        boolean foundTitled = false;
        boolean foundFallback = false;
        for (KnowledgeBaseCatalog.DocumentEntry document : documents) {
            if ("有标题文档".equals(document.title())) {
                foundTitled = true;
                assertEquals(1, document.chunkCount());
            } else if ("第一行标题".equals(document.title())) {
                foundFallback = true;
                assertEquals(1, document.chunkCount());
            }
        }
        assertTrue(foundTitled, "显式标题应原样登记");
        assertTrue(foundFallback, "空标题应回退到正文第一个非空行");
    }

    @Test
    @DisplayName("T-15 ingest: embedding 抛异常时不登记任何文档")
    void ingest_DoesNotRegisterDocumentsWhenEmbeddingFails() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        // 已存在的哨兵不影响文档断言：embedding 失败发生在写向量库/登记文档之前。
        embeddingProvider.fail = true;

        assertThrows(RuntimeException.class,
                () -> service.ingest("kb1", List.of(new IngestSource("失败文档", "内容"))));

        assertTrue(new KnowledgeBaseCatalog(service.storeHolder().fingerprint()).documents("kb1").isEmpty(),
                "embedding 失败时不应登记文档清单");
    }

    // ==================== Agent 写工具服务层（ingest sourceKey / replace / delete） ====================

    @Test
    @DisplayName("ingest: 每个分段的 metadata 写入 resolveSourceKey 结果")
    void ingest_WritesSourceKeyMetadata() throws Exception {
        configureStoreAndEmbedding();
        config.getChunking().setMaxChars(1000);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        service.ingest("kb1", List.of(
                new IngestSource("标题", "hello world", Map.of("source", "doc-1"))));

        String docId = fakeAdapter.lastDocIds.get(fakeAdapter.lastDocIds.size() - 1);
        KeywordIndexStore keywordIndex =
                new KeywordIndexStore(service.storeHolder().fingerprint());
        assertEquals("source:doc-1", keywordIndex.metadataOf("kb1", docId).get("sourceKey"));
        assertEquals("标题", keywordIndex.metadataOf("kb1", docId).get("title"));
    }

    @Test
    @DisplayName("replaceSource: 同一来源更新后旧分段被删除，chunk 数正确")
    void replaceSource_ReplacesOldChunksForSameSource() throws Exception {
        configureStoreAndEmbedding();
        config.getChunking().setMaxChars(10);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        fakeAdapter.upserted.clear();

        service.ingest("kb1", List.of(
                new IngestSource("旧标题", "aa bb cc dd ee", Map.of("source", "doc-1"))));
        String fingerprint = service.storeHolder().fingerprint();
        List<String> oldDocIds = new KeywordIndexStore(fingerprint)
                .docIdsByMetadata("kb1", "sourceKey", "source:doc-1");
        assertTrue(oldDocIds.size() > 1, "测试前置：旧内容应产生多个分段");

        KnowledgeBaseService.ReplaceResult result = service.replaceSource("kb1", "source:doc-1",
                new IngestSource("新标题", "zz yy xx", Map.of("source", "doc-1")));

        assertEquals(oldDocIds.size(), result.deletedChunks());
        assertTrue(result.chunks() > 0);
        for (String oldDocId : oldDocIds) {
            assertFalse(fakeAdapter.upserted.contains(oldDocId), "旧分段应已从向量库删除: " + oldDocId);
        }

        List<KnowledgeBaseCatalog.DocumentEntry> documents = service.documents("kb1");
        assertEquals(1, documents.size());
        assertEquals("新标题", documents.get(0).title());
        assertEquals(result.chunks(), documents.get(0).chunkCount());

        List<String> newDocIds = new KeywordIndexStore(fingerprint)
                .docIdsByMetadata("kb1", "sourceKey", "source:doc-1");
        assertEquals(result.chunks(), newDocIds.size());
        assertTrue(newDocIds.stream().noneMatch(oldDocIds::contains),
                "新 docId 集合不应再包含旧 docId");
    }

    @Test
    @DisplayName("replaceSource: 目标不存在时直接报错且不写入任何数据")
    void replaceSource_TargetMissingFailsBeforeWriting() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        fakeAdapter.upserted.clear();

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.replaceSource("kb1", "source:missing",
                        new IngestSource("t", "content", Map.of("source", "missing"))));

        assertEquals("document_not_tracked", ex.error().code());
        assertTrue(fakeAdapter.upserted.isEmpty(), "定位失败不应产生任何写入");
        assertTrue(service.documents("kb1").isEmpty());
    }

    @Test
    @DisplayName("deleteDocument: 同时删除向量分段、关键词索引与 Catalog 登记")
    void deleteDocument_RemovesVectorKeywordAndCatalog() throws Exception {
        configureStoreAndEmbedding();
        config.getChunking().setMaxChars(10);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        fakeAdapter.upserted.clear();

        service.ingest("kb1", List.of(
                new IngestSource("待删除", "aa bb cc dd ee", Map.of("source", "doc-1"))));
        String fingerprint = service.storeHolder().fingerprint();
        List<String> docIds = new KeywordIndexStore(fingerprint)
                .docIdsByMetadata("kb1", "sourceKey", "source:doc-1");
        assertFalse(docIds.isEmpty());

        int deleted = service.deleteDocument("kb1", "source:doc-1");

        assertEquals(docIds.size(), deleted);
        for (String docId : docIds) {
            assertFalse(fakeAdapter.upserted.contains(docId), "向量库分段应已删除: " + docId);
        }
        assertTrue(service.documents("kb1").isEmpty(), "Catalog 文档登记应已移除");
        assertTrue(new KeywordIndexStore(fingerprint)
                        .docIdsByMetadata("kb1", "sourceKey", "source:doc-1").isEmpty(),
                "关键词索引 metadata 应已删除");
    }

    @Test
    @DisplayName("deleteDocument: 未知 sourceKey 抛 document_not_tracked")
    void deleteDocument_UnknownSourceKeyThrows() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.deleteDocument("kb1", "source:unknown"));

        assertEquals("document_not_tracked", ex.error().code());
    }

    @Test
    @DisplayName("deleteDocument: 旧文档无 sourceKey metadata 时按 title 回退定位")
    void deleteDocument_FallsBackToTitleForLegacyDocuments() throws Exception {
        configureStoreAndEmbedding();
        config.getChunking().setMaxChars(1000);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        fakeAdapter.upserted.clear();

        service.ingest("kb1", List.of(
                new IngestSource("旧文档", "legacy body", Map.of("source", "doc-1"))));
        String fingerprint = service.storeHolder().fingerprint();
        stripSourceKeyMetadata(fingerprint, "kb1");

        KnowledgeBaseService reloaded = new KnowledgeBaseService(config,
                new VectorStoreHolder(fakeAdapter, fingerprint), embeddingProvider);
        int deleted = reloaded.deleteDocument("kb1", "source:doc-1");

        assertEquals(1, deleted);
        assertTrue(reloaded.documents("kb1").isEmpty());
    }

    @Test
    @DisplayName("deleteDocument: 旧文档按 title 回退但同标题多篇时拒绝（document_ambiguous）")
    void deleteDocument_RejectsAmbiguousLegacyTitle() throws Exception {
        configureStoreAndEmbedding();
        config.getChunking().setMaxChars(1000);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(true);
        service.createBase("kb1");
        fakeAdapter.upserted.clear();

        service.ingest("kb1", List.of(
                new IngestSource("同名文档", "alpha body", Map.of("source", "doc-a"))));
        service.ingest("kb1", List.of(
                new IngestSource("同名文档", "beta body", Map.of("source", "doc-b"))));
        String fingerprint = service.storeHolder().fingerprint();
        stripSourceKeyMetadata(fingerprint, "kb1");
        int before = fakeAdapter.upserted.size();

        KnowledgeBaseService reloaded = new KnowledgeBaseService(config,
                new VectorStoreHolder(fakeAdapter, fingerprint), embeddingProvider);
        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> reloaded.deleteDocument("kb1", "source:doc-a"));

        assertEquals("document_ambiguous", ex.error().code());
        assertEquals(before, fakeAdapter.upserted.size(), "歧义拒绝不应删除任何分段");
    }

    @Test
    @DisplayName("networkEndpoints: 返回向量库与 embedding 地址，去重且不含 apiKey")
    void networkEndpoints_OmitsSecrets() {
        configureStoreAndEmbedding();
        config.getStore().setApiKey("store-secret");
        config.getEmbedding().setApiKey("embedding-secret");
        KnowledgeBaseService service = newService(true);

        List<String> endpoints = service.networkEndpoints();

        assertEquals(List.of("http://localhost:6333", "http://localhost:8000/v1"), endpoints);
        assertTrue(endpoints.stream().noneMatch(value -> value.contains("secret")));
    }

    /** 模拟升级前写入的旧索引：移除 metadata.sourceKey，只保留 title/chunkIndex。 */
    private static void stripSourceKeyMetadata(String fingerprint, String kbId) throws Exception {
        java.nio.file.Path file = java.nio.file.Paths.get(System.getProperty("user.home"),
                ".glados", "knowledge", fingerprint, KnowledgeBaseCatalog.hex8(kbId) + ".kwi");
        com.fasterxml.jackson.databind.ObjectMapper mapper =
                new com.fasterxml.jackson.databind.ObjectMapper();
        List<String> rewritten = new ArrayList<>();
        for (String line : java.nio.file.Files.readAllLines(file, java.nio.charset.StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> record = mapper.readValue(line, Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> metadata = (Map<String, Object>) record.get("metadata");
            if (metadata != null) {
                metadata.remove("sourceKey");
            }
            rewritten.add(mapper.writeValueAsString(record));
        }
        java.nio.file.Files.write(file, rewritten, java.nio.charset.StandardCharsets.UTF_8);
    }

    // ==================== 测试替身 ====================

    private static class FakeVectorStore implements VectorStoreAdapter {
        boolean ensureCollectionCalled = false;
        final List<String> upserted = new ArrayList<>();
        final List<String> lastDocIds = new ArrayList<>();
        final List<Integer> upsertCallBatchSizes = new ArrayList<>();
        List<VectorHit> searchResults = List.of();
        List<String> listCollectionsResult = new ArrayList<>();
        Optional<VectorRecord> fetchResult = Optional.empty();
        String lastEnsureCollectionPhysicalName;
        int maxBatchSize = 100;
        volatile boolean closed = false;
        /** 测试钩子：非 null 时 upsert() 内部会先 await 这个闩锁，用来模拟"写入耗时未完成"（切库并发测试用）。 */
        volatile java.util.concurrent.CountDownLatch upsertStartedLatch;
        volatile java.util.concurrent.CountDownLatch upsertBlockLatch;
        /** 测试钩子：true 时专门让"补写哨兵"这一次 upsert（batch 里只有 SENTINEL_DOC_ID）抛异常，
         *  模拟"用户分段已经写成功，哨兵补写失败"这种只影响内部自描述、不影响用户数据的场景。 */
        volatile boolean failSentinelUpsert = false;
        private final Map<String, Integer> dimensionByKbId = new ConcurrentHashMap<>();

        private static final VectorStoreCapabilities CAPS_TEMPLATE = new VectorStoreCapabilities(
                IdKind.UUID, Layout.COLLECTION_PER_KB, NamingRule.lenient(),
                true, true, true,
                Set.of(FilterOp.EQ, FilterOp.IN, FilterOp.AND), true,
                100, 100, 65536);

        @Override
        public VectorStoreCapabilities capabilities() {
            return new VectorStoreCapabilities(CAPS_TEMPLATE.idKind(), CAPS_TEMPLATE.layout(), CAPS_TEMPLATE.naming(),
                    CAPS_TEMPLATE.scroll(), CAPS_TEMPLATE.discover(), CAPS_TEMPLATE.readAfterWrite(),
                    CAPS_TEMPLATE.filterOps(), CAPS_TEMPLATE.filterNeedsIndex(), maxBatchSize,
                    CAPS_TEMPLATE.maxTopK(), CAPS_TEMPLATE.maxDimension());
        }

        @Override
        public void initialize(VectorStoreConfig cfg) {}

        @Override
        public StoreProbe probe() {
            return StoreProbe.ok(0);
        }

        @Override
        public StoreCollection ensureCollection(StoreCollection requested) {
            ensureCollectionCalled = true;
            dimensionByKbId.put(requested.kbId(), requested.dimension());
            // 物理名由 PhysicalNamePolicy 解析后随请求传入，fake 原样回显（并记录，供断言命名链路）。
            lastEnsureCollectionPhysicalName = requested.physicalName();
            return new StoreCollection(requested.kbId(), requested.physicalName(), requested.namespace(),
                    requested.dimension());
        }

        @Override
        public void upsert(StoreCollection collection, List<VectorRecord> batch) {
            if (upsertStartedLatch != null) {
                upsertStartedLatch.countDown();
            }
            if (upsertBlockLatch != null) {
                try {
                    // 有上限等待，绝不无限阻塞：测试侧必须在 5 秒内释放这个闩锁。
                    boolean released = upsertBlockLatch.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    if (!released) {
                        throw new IllegalStateException("upsertBlockLatch 等待超时（5秒），测试未按预期释放");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            boolean isSentinelBatch = batch.size() == 1
                    && KnowledgeBaseCatalog.SENTINEL_DOC_ID.equals(batch.get(0).docId());
            if (isSentinelBatch && failSentinelUpsert) {
                throw new RuntimeException("模拟哨兵补写失败");
            }
            upsertCallBatchSizes.add(batch.size());
            for (VectorRecord r : batch) {
                upserted.add(r.docId());
                lastDocIds.add(r.docId());
            }
        }

        @Override
        public void delete(StoreCollection collection, Collection<String> docIds) {
            upserted.removeAll(docIds);
        }

        @Override
        public void drop(StoreCollection collection) {}

        @Override
        public List<VectorHit> search(StoreCollection collection, float[] query, int topK, VectorFilter filter) {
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
        public void scroll(StoreCollection collection, int batchSize, java.util.function.Consumer<List<VectorRecord>> onBatch) {
            // 本轮 Service 测试不依赖后台 scroll 重建路径，留空即可（KeywordIndexStore 的异步重建
            // 另有独立单测覆盖）。
        }

        @Override
        public List<String> listCollections() {
            return listCollectionsResult;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    // ==================== 本地索引轨（默认，不依赖向量库与 embedding） ====================

    @Test
    @DisplayName("readDocument: 分段按 chunkIndex 拼接并去掉重叠窗口，完整还原原文")
    void readDocument_JoinsChunksWithoutOverlap() throws Exception {
        // 20/5 的窗口让一篇短文切成多段且相邻段有 5 字重叠——直接拼接会看到重复片段。
        config.getChunking().setMaxChars(20);
        config.getChunking().setOverlap(5);
        KnowledgeBaseService service = newService(false);
        service.createBase("notes", null, KnowledgeBaseCatalog.BACKEND_LOCAL);

        StringBuilder original = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            original.append((char) ('a' + (i % 26)));
        }
        service.ingest("notes", List.of(new IngestSource("长文", original.toString())));

        KnowledgeBaseService.DocumentContent content = service.readDocument("notes", "长文", 0, 0);

        assertEquals(original.toString(), content.text(), "重叠窗口必须去掉，且分段必须按序拼接");
        assertEquals(original.length(), content.totalChars());
        assertFalse(content.hasMore());
    }

    @Test
    @DisplayName("readDocument: offset/length 分片续读，末段 hasMore 为 false")
    void readDocument_SupportsOffsetAndLength() throws Exception {
        config.getChunking().setMaxChars(30);
        config.getChunking().setOverlap(0);
        KnowledgeBaseService service = newService(false);
        service.createBase("notes", null, KnowledgeBaseCatalog.BACKEND_LOCAL);

        // 刻意用重复内容：整段分段都可能出现在前一段末尾，去重上界若按"整个 chunk"算，
        // 会把后面的正文当成重叠全部吞掉（overlap=0 时一个字都不该去掉）。
        String original = "0123456789".repeat(10);
        service.ingest("notes", List.of(new IngestSource("数字", original)));

        KnowledgeBaseService.DocumentContent first = service.readDocument("notes", "数字", 0, 30);
        assertEquals(original.substring(0, 30), first.text());
        assertTrue(first.hasMore());
        assertEquals(100, first.totalChars(), "重复内容不能被当成重叠窗口吞掉");

        KnowledgeBaseService.DocumentContent last = service.readDocument("notes", "数字", 90, 30);
        assertEquals(original.substring(90), last.text(), "超出末尾的部分直接截断，不补空");
        assertFalse(last.hasMore());
    }

    @Test
    @DisplayName("readDocument: 文档不存在时抛 document_not_found")
    void readDocument_ThrowsWhenDocumentNotFound() throws Exception {
        KnowledgeBaseService service = newService(false);
        service.createBase("notes", null, KnowledgeBaseCatalog.BACKEND_LOCAL);

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.readDocument("notes", "没有这篇", 0, 0));
        assertEquals("document_not_found", ex.error().code());
    }

    @Test
    @DisplayName("本地轨: 无向量库、无 embedding 也能建库/入库/检索/删除")
    void localBackend_WorksWithoutAnyExternalConfig() throws Exception {
        KnowledgeBaseService service = newService(false);

        assertTrue(service.isReady(), "本地轨可用即视为就绪");
        assertFalse(service.vectorReady(), "但没有可用的向量库");

        service.createBase("notes", null, KnowledgeBaseCatalog.BACKEND_LOCAL);
        assertTrue(service.exists("notes"));
        assertTrue(service.isLocal("notes"));

        int chunks = service.ingest("notes", List.of(new IngestSource(
                "向量库接入", "向量库接入采用 SPI 抽象，每个适配器只实现自己的协议转换。")));
        assertTrue(chunks > 0);
        assertEquals(chunks, service.count("notes"), "本地轨的分段数直接来自倒排索引");
        assertEquals(1, service.documentCount("notes"));

        List<VectorHit> hits = service.retrieve("notes", "向量库接入", 5);
        assertFalse(hits.isEmpty(), "本地轨应能召回");
        assertEquals(1.0, hits.get(0).score(), 0.001, "首位按最大分归一，展示语义与向量轨一致");
        assertTrue(hits.get(0).text().contains("SPI"));

        service.deleteBase("notes");
        assertFalse(service.exists("notes"));
    }

    @Test
    @DisplayName("双轨共存: 本地库与向量库在同一服务里各自独立")
    void dualBackend_CoexistIndependently() throws Exception {
        configureStoreAndEmbedding();
        KnowledgeBaseService service = newService(true);
        service.createBase("local-kb", null, KnowledgeBaseCatalog.BACKEND_LOCAL);
        service.createBase("vector-kb", null, KnowledgeBaseCatalog.BACKEND_VECTOR);

        assertTrue(service.isLocal("local-kb"));
        assertFalse(service.isLocal("vector-kb"), "未显式声明的一律按向量轨处理（升级兼容）");
        assertEquals(2, service.catalogSize());

        service.ingest("local-kb", List.of(new IngestSource("本地笔记", "本地索引只写 kwi，不调用向量化。")));
        assertFalse(service.retrieve("local-kb", "本地索引", 5).isEmpty());
    }

    @Test
    @DisplayName("切换向量库分区时保留本地轨的目录、索引和全文读取")
    void switchStore_PreservesLocalCatalogAndIndex() throws Exception {
        KnowledgeBaseService service = newService(true);
        service.createBase("notes", null, KnowledgeBaseCatalog.BACKEND_LOCAL);
        service.ingest("notes", List.of(new IngestSource("迁移文档", "切库后本地全文仍然可读。")));

        VectorStoreConfig localOnly = new VectorStoreConfig();
        localOnly.setType(VectorStoreConfig.TYPE_NONE);
        localOnly.setUrl("");
        assertFalse(service.switchStore(localOnly), "none 模式没有远程适配器，但切换仍应完成本地迁移");

        assertTrue(service.isLocal("notes"));
        assertEquals(1, service.documentCount("notes"));
        assertFalse(service.retrieve("notes", "切库后", 5).isEmpty());
        assertEquals("切库后本地全文仍然可读。",
                service.readDocument("notes", "迁移文档", 0, 0).text());
    }

    private static class FakeEmbeddingProvider implements EmbeddingProvider {
        final int dimension;
        int embedCallCount = 0;
        /** 测试钩子：true 时模拟 embedding 服务失败。 */
        volatile boolean fail = false;

        FakeEmbeddingProvider(int dimension) {
            this.dimension = dimension;
        }

        @Override
        public String protocol() {
            return "fake";
        }

        @Override
        public List<float[]> embed(List<String> texts) {
            embedCallCount++;
            if (fail) {
                throw new RuntimeException("模拟 embedding 失败");
            }
            List<float[]> result = new ArrayList<>();
            for (String ignored : texts) {
                result.add(new float[dimension]);
            }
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
