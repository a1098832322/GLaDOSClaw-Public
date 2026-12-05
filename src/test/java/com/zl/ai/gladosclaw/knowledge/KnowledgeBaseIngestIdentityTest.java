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

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 受控来源入库与按文档检索/删除的身份语义测试（FR-D02/D03/D04、FR-R01、FR-R03）。
 *
 * <p>这里刻意用<b>独立</b>的假适配器（能记录过滤表达式与 upsert 原文），而不是复用
 * {@code KnowledgeBaseServiceTest} 里的那个——那里只关心"写了几条"，测不出"过滤条件到底
 * 有没有下推到向量库"这类契约。</p>
 */
@DisplayName("知识库文档身份（入库/检索/删除）测试")
class KnowledgeBaseIngestIdentityTest {

    private KnowledgeBaseConfig config;
    private RecordingVectorStore store;
    private FakeEmbeddingProvider embeddingProvider;
    private String fingerprint;

    @BeforeEach
    void setUp() {
        config = new KnowledgeBaseConfig();
        config.getStore().setUrl("http://localhost:6333");
        config.getEmbedding().setBaseUrl("http://localhost:8000/v1");
        config.getEmbedding().setModel("test-model");
        config.getChunking().setMaxChars(1000);
        config.getChunking().setOverlap(0);
        store = new RecordingVectorStore();
        embeddingProvider = new FakeEmbeddingProvider(3);
        // 每个测试用独立指纹：Catalog/关键词索引都按指纹分区落盘，复用同一个会互相串数据。
        fingerprint = "fp-identity-" + System.nanoTime();
    }

    private KnowledgeBaseService newService() {
        return new KnowledgeBaseService(config, new VectorStoreHolder(store, fingerprint), embeddingProvider);
    }

    /** 建库 + 建一个来源范围，返回可用的 scopeId。 */
    private String baseWithScope(KnowledgeBaseService service, String kbId) throws Exception {
        service.createBase(kbId);
        store.upsertedRecords.clear();
        return service.scopeStore().create(kbId, "文件夹").scopeId();
    }

    private IngestDocument doc(String title, String text, String scopeId, String path) {
        return new IngestDocument(title, text, new IngestDocument.Source(
                IngestDocument.KIND_BROWSER_FILE, scopeId, path));
    }

    private IngestDocument doc(String title, String text, String scopeId, String path, IngestDocument.Mode mode) {
        return new IngestDocument(title, text, new IngestDocument.Source(
                IngestDocument.KIND_BROWSER_FILE, scopeId, path), mode);
    }

    // ==================== 幂等 / 冲突 / 替换 ====================

    @Test
    @DisplayName("同来源同内容重复入库：SKIPPED_UNCHANGED，且不产生任何写入")
    void reIngestSameContent_SkippedUnchangedWithoutWrites() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");

        IngestOutcome first = service.ingestDocument("kb1", doc("手册", "内容一", scopeId, "a.md"));
        assertEquals(IngestOutcome.Status.CREATED, first.status());
        int writesAfterFirst = store.upsertedRecords.size();
        assertTrue(writesAfterFirst > 0);

        IngestOutcome second = service.ingestDocument("kb1", doc("手册", "内容一", scopeId, "a.md"));

        assertEquals(IngestOutcome.Status.SKIPPED_UNCHANGED, second.status());
        assertEquals("skipped_unchanged", second.wireStatus());
        assertTrue(second.success());
        assertEquals(writesAfterFirst, store.upsertedRecords.size(), "未变化的重入库不应再写任何向量");
        assertEquals(first.documentId(), second.documentId());
    }

    @Test
    @DisplayName("同来源内容变化：APPEND 先 CONFLICT 零写入，REPLACE 才删旧写新并更新 contentHash")
    void changedContent_ConflictThenReplace() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");

        IngestOutcome first = service.ingestDocument("kb1", doc("手册", "第一版内容", scopeId, "a.md"));
        String documentId = first.documentId();
        String oldChunkId = DocumentIdentity.chunkId(documentId, 0, "第一版内容");
        assertTrue(store.upsertedRecords.stream().anyMatch(r -> oldChunkId.equals(r.docId())));
        String hashAfterFirst = service.findDocument("kb1", documentId).contentHash();

        // APPEND（默认模式）：内容变了但没确认替换 → CONFLICT，且一个字节都不写。
        int writesBeforeConflict = store.upsertedRecords.size();
        IngestOutcome conflict = service.ingestDocument("kb1", doc("手册", "第二版内容", scopeId, "a.md"));
        assertEquals(IngestOutcome.Status.CONFLICT, conflict.status());
        assertEquals("content_conflict", conflict.errorCode());
        assertFalse(conflict.success());
        assertEquals(writesBeforeConflict, store.upsertedRecords.size(), "冲突时不允许有任何写入");
        assertEquals(hashAfterFirst, service.findDocument("kb1", documentId).contentHash());

        // REPLACE：写新 → 删旧。
        IngestOutcome replaced = service.ingestDocument("kb1",
                doc("手册", "第二版内容", scopeId, "a.md", IngestDocument.Mode.REPLACE));
        assertEquals(IngestOutcome.Status.CREATED, replaced.status());

        String newChunkId = DocumentIdentity.chunkId(documentId, 0, "第二版内容");
        assertTrue(store.upsertedRecords.stream().anyMatch(r -> newChunkId.equals(r.docId())),
                "新分段必须写入");
        assertTrue(store.deletedDocIds.contains(oldChunkId), "旧分段必须被删除");
        assertNotEquals(hashAfterFirst, service.findDocument("kb1", documentId).contentHash(),
                "contentHash 必须随内容更新");
    }

    @Test
    @DisplayName("D-04 回归：不同路径的相同正文是两个文档，documentId/分段 id 都不同且都保留")
    void differentPathsIdenticalText_TwoDistinctDocuments() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");

        IngestOutcome a = service.ingestDocument("kb1", doc("副本", "完全一样的正文", scopeId, "dir/a.md"));
        IngestOutcome b = service.ingestDocument("kb1", doc("副本", "完全一样的正文", scopeId, "dir/b.md"));

        assertNotEquals(a.documentId(), b.documentId(), "路径不同 → 文档身份必须不同");
        String chunkA = DocumentIdentity.chunkId(a.documentId(), 0, "完全一样的正文");
        String chunkB = DocumentIdentity.chunkId(b.documentId(), 0, "完全一样的正文");
        assertNotEquals(chunkA, chunkB, "相同正文在不同文档里必须有不同的分段 id，否则会互相覆盖");

        Set<String> upserted = new HashSet<>();
        for (VectorRecord record : store.upsertedRecords) upserted.add(record.docId());
        assertTrue(upserted.contains(chunkA));
        assertTrue(upserted.contains(chunkB), "第二篇文档的分段不能被第一篇覆盖掉");
        assertEquals(2, service.documents("kb1").size());
    }

    @Test
    @DisplayName("同路径不同来源范围是两个文档（scopeId 参与身份计算）")
    void samePathDifferentScope_TwoDocuments() throws Exception {
        KnowledgeBaseService service = newService();
        service.createBase("kb1");
        store.upsertedRecords.clear();
        String scopeA = service.scopeStore().create("kb1", "范围A").scopeId();
        String scopeB = service.scopeStore().create("kb1", "范围B").scopeId();

        IngestOutcome a = service.ingestDocument("kb1", doc("说明", "同样的内容", scopeA, "same.md"));
        IngestOutcome b = service.ingestDocument("kb1", doc("说明", "同样的内容", scopeB, "same.md"));

        assertNotEquals(a.documentId(), b.documentId());
        assertEquals(2, service.documents("kb1").size());
    }

    @Test
    @DisplayName("未知/跨库 scopeId：抛 scope_not_found，且不写入")
    void unknownOrForeignScope_ThrowsScopeNotFound() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");
        service.createBase("kb2");
        String foreignScope = service.scopeStore().create("kb2", "别的库").scopeId();

        int writesBefore = store.upsertedRecords.size();
        KnowledgeBaseException unknown = assertThrows(KnowledgeBaseException.class,
                () -> service.ingestDocument("kb1", doc("x", "正文", "not-a-real-scope", "a.md")));
        assertEquals("scope_not_found", unknown.error().code());

        KnowledgeBaseException foreign = assertThrows(KnowledgeBaseException.class,
                () -> service.ingestDocument("kb1", doc("x", "正文", foreignScope, "a.md")));
        assertEquals("scope_not_found", foreign.error().code());

        assertEquals(writesBefore, store.upsertedRecords.size());
        assertNotNull(scopeId);
    }

    @Test
    @DisplayName("来源类型不是 browser_file：抛 invalid_source")
    void kindNotBrowserFile_ThrowsInvalidSource() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");

        IngestDocument wrongKind = new IngestDocument("t", "正文",
                new IngestDocument.Source("server_scan", scopeId, "a.md"), IngestDocument.Mode.APPEND);
        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.ingestDocument("kb1", wrongKind));
        assertEquals("invalid_source", ex.error().code());

        IngestDocument noSource = new IngestDocument("t", "正文", null, IngestDocument.Mode.APPEND);
        KnowledgeBaseException missing = assertThrows(KnowledgeBaseException.class,
                () -> service.ingestDocument("kb1", noSource));
        assertEquals("invalid_source", missing.error().code());
    }

    // ==================== 分段 metadata / 身份字段 ====================

    @Test
    @DisplayName("新身份分段 metadata 带 documentId/relativePath/contentHash/identityVersion=2，分段 id 由 chunkId 派生")
    void newIdentityChunks_CarryIdentityMetadata() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");

        IngestOutcome outcome = service.ingestDocument("kb1", doc("手册", "身份测试正文", scopeId, "docs/a.md"));

        VectorRecord record = store.upsertedRecords.stream()
                .filter(r -> !KnowledgeBaseCatalog.SENTINEL_DOC_ID.equals(r.docId()))
                .findFirst().orElseThrow();
        assertEquals(DocumentIdentity.chunkId(outcome.documentId(), 0, "身份测试正文"), record.docId());
        assertEquals(outcome.documentId(), record.metadata().get("documentId"));
        assertEquals("docs/a.md", record.metadata().get("relativePath"));
        assertEquals(DocumentIdentity.contentHash("身份测试正文"), record.metadata().get("contentHash"));
        assertEquals("2", record.metadata().get("identityVersion"));
        assertEquals(DocumentIdentity.sourceKey(outcome.documentId()), record.metadata().get("sourceKey"));
    }

    @Test
    @DisplayName("旧 ingest 路径的分段 id 仍与 legacyChunkId 兼容（旧行为不被改坏）")
    void legacyIngest_StillUsesLegacyChunkId() throws Exception {
        KnowledgeBaseService service = newService();
        service.createBase("kb1");
        store.upsertedRecords.clear();

        service.ingest("kb1", List.of(new IngestSource("旧标题", "旧正文")));

        String expected = DocumentIdentity.legacyChunkId("旧标题", 0, "旧正文");
        assertTrue(store.upsertedRecords.stream().anyMatch(r -> expected.equals(r.docId())),
                "旧路径必须继续用 legacyChunkId 生成分段 id");
    }

    // ==================== 部分完成（PARTIAL） ====================

    @Test
    @DisplayName("向量写入成功但 Catalog 登记失败：返回 PARTIAL 而不是成功")
    void catalogRegistrationFails_ReturnsPartial() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");

        // 让 catalog 落盘失败：把 catalog 文件路径先占成一个目录，AtomicJsonStore 的
        // 原子替换会抛 IOException → mergeDocuments 返回 false。内存里的 Catalog 已经
        // 加载过（createBase 时），所以读取不受影响，只有"写"这一半会失败。
        Path catalogFile = Paths.get(System.getProperty("user.home"), ".glados", "knowledge",
                "catalog-" + fingerprint + ".json");
        Files.deleteIfExists(catalogFile);
        Files.createDirectory(catalogFile);
        try {
            IngestOutcome outcome = service.ingestDocument("kb1", doc("手册", "部分写入正文", scopeId, "a.md"));

            assertEquals(IngestOutcome.Status.PARTIAL, outcome.status());
            assertEquals("partial_write", outcome.errorCode());
            assertFalse(outcome.success(), "部分完成绝不能被当成成功");
            assertTrue(store.upsertedRecords.stream()
                            .anyMatch(r -> DocumentIdentity.chunkId(outcome.documentId(), 0, "部分写入正文").equals(r.docId())),
                    "向量确实已经写进去了，状态必须如实反映这一点");
        } finally {
            Files.deleteIfExists(catalogFile);
        }
    }

    @Test
    @DisplayName("向量写入失败：异常直接抛出，不吞成 PARTIAL")
    void vectorUpsertFails_PropagatesException() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");
        store.failUpsert = true;

        assertThrows(RuntimeException.class,
                () -> service.ingestDocument("kb1", doc("手册", "正文", scopeId, "a.md")));
    }

    // ==================== 按文档过滤检索（FR-R01） ====================

    @Test
    @DisplayName("按文档检索：向量分支收到 documentId 的 Eq 过滤表达式")
    void filteredRetrieve_PushesEqFilterToAdapter() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");
        IngestOutcome outcome = service.ingestDocument("kb1", doc("手册", "检索正文", scopeId, "a.md"));

        service.retrieve("kb1", "检索", 5, outcome.documentId());

        assertEquals(1, store.searchFilters.size());
        VectorFilter filter = store.searchFilters.get(0);
        assertInstanceOf(VectorFilter.Eq.class, filter, "按文档检索必须下推 Eq 过滤，而不是全库检索后筛");
        VectorFilter.Eq eq = (VectorFilter.Eq) filter;
        assertEquals("documentId", eq.key());
        assertEquals(outcome.documentId(), eq.value());
        assertTrue(store.ensureFilterIndexCalls.contains("documentId"), "需要预建索引的适配器必须先建索引");
    }

    @Test
    @DisplayName("按文档检索：全库模式不带任何过滤表达式（旧语义不变）")
    void unfilteredRetrieve_SendsNoFilter() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");
        service.ingestDocument("kb1", doc("手册", "检索正文", scopeId, "a.md"));

        service.retrieve("kb1", "检索", 5);

        assertEquals(1, store.searchFilters.size());
        assertNull(store.searchFilters.get(0));
    }

    @Test
    @DisplayName("按文档检索：关键词分支也过滤，只命中目标文档（向量分支为空时仍能查到）")
    void filteredRetrieve_KeywordBranchAlsoFiltered() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");
        IngestOutcome target = service.ingestDocument("kb1", doc("目标", "独一无二的关键词甲", scopeId, "a.md"));
        IngestOutcome other = service.ingestDocument("kb1", doc("别的", "独一无二的关键词甲", scopeId, "b.md"));

        // 让向量分支什么都返回不了，强制走关键词兜底——这正是"过滤必须下推到关键词分支"的场景。
        store.searchResults = List.of();
        List<VectorHit> hits = service.retrieve("kb1", "关键词甲", 5, target.documentId());

        assertFalse(hits.isEmpty(), "目标文档的关键词命中不能因为向量分支为空而丢失");
        for (VectorHit hit : hits) {
            assertEquals(DocumentIdentity.chunkId(target.documentId(), 0, "独一无二的关键词甲"), hit.docId());
        }
        assertTrue(hits.stream().noneMatch(h -> h.docId()
                        .equals(DocumentIdentity.chunkId(other.documentId(), 0, "独一无二的关键词甲"))),
                "过滤后不能带出其它文档的分段");
    }

    @Test
    @DisplayName("按文档检索：未登记文档抛 document_not_tracked")
    void filteredRetrieve_UnknownDocument_Throws() throws Exception {
        KnowledgeBaseService service = newService();
        baseWithScope(service, "kb1");

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.retrieve("kb1", "查询", 5, "doc_does_not_exist"));
        assertEquals("document_not_tracked", ex.error().code());
    }

    @Test
    @DisplayName("按文档检索：旧版登记（无 documentId）抛 document_filter_unsupported")
    void filteredRetrieve_LegacyDocument_Unsupported() throws Exception {
        KnowledgeBaseService service = newService();
        service.createBase("kb1");
        // 直接登记一条"旧格式"条目：documentId 为 null，只有标题。
        service.documents("kb1");
        assertTrue(service.catalogForTest().mergeDocuments("kb1", List.of(
                new KnowledgeBaseCatalog.DocumentEntry("旧文档", 1, 1L))));

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.retrieve("kb1", "查询", 5, "旧文档"));
        assertEquals("document_filter_unsupported", ex.error().code());
    }

    @Test
    @DisplayName("按文档检索：适配器不支持 EQ 时抛 store_capability_missing，绝不退回全库检索")
    void filteredRetrieve_AdapterWithoutFilterCapability_NoFallback() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");
        IngestOutcome outcome = service.ingestDocument("kb1", doc("手册", "正文", scopeId, "a.md"));

        store.filterOps = Set.of(); // 适配器不会过滤
        int searchesBefore = store.searchFilters.size();

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.retrieve("kb1", "正文", 5, outcome.documentId()));
        assertEquals("store_capability_missing", ex.error().code());
        assertEquals(searchesBefore, store.searchFilters.size(),
                "不支持过滤时必须直接报错，不能静默退回全库检索");
    }

    @Test
    @DisplayName("按文档检索：过滤字段需要索引但建不出来时同样抛 store_capability_missing")
    void filteredRetrieve_FilterIndexUnavailable_Throws() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");
        IngestOutcome outcome = service.ingestDocument("kb1", doc("手册", "正文", scopeId, "a.md"));

        store.filterNeedsIndex = true;
        store.ensureFilterIndexResult = false;

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.retrieve("kb1", "正文", 5, outcome.documentId()));
        assertEquals("store_capability_missing", ex.error().code());
    }

    // ==================== 按文档删除（FR-R03） ====================

    @Test
    @DisplayName("按 documentId 删除：只删目标文档的分段，同名文档不受影响")
    void deleteDocumentById_DeletesOnlyTarget() throws Exception {
        KnowledgeBaseService service = newService();
        String scopeId = baseWithScope(service, "kb1");
        IngestOutcome a = service.ingestDocument("kb1", doc("同名标题", "甲正文", scopeId, "a.md"));
        IngestOutcome b = service.ingestDocument("kb1", doc("同名标题", "乙正文", scopeId, "b.md"));

        int deleted = service.deleteDocumentById("kb1", a.documentId());

        assertEquals(1, deleted);
        assertTrue(store.deletedDocIds.contains(DocumentIdentity.chunkId(a.documentId(), 0, "甲正文")));
        assertFalse(store.deletedDocIds.contains(DocumentIdentity.chunkId(b.documentId(), 0, "乙正文")),
                "同名文档绝不能跟着一起被删");
        assertEquals(1, service.documents("kb1").size());
    }

    @Test
    @DisplayName("按 documentId 删除：标题对应多篇旧登记时拒绝 document_ambiguous")
    void deleteDocumentById_LegacyAmbiguousTitle_Refuses() throws Exception {
        KnowledgeBaseService service = newService();
        service.createBase("kb1");
        // 两条旧格式登记：无 documentId、标题相同但来源键不同（否则会被 mergeDocuments 按标题去重成一条）。
        service.catalogForTest().mergeDocuments("kb1", List.of(
                new KnowledgeBaseCatalog.DocumentEntry(null, null, null, "重名", 1, 1L, "src:1", null, 0),
                new KnowledgeBaseCatalog.DocumentEntry(null, null, null, "重名", 1, 2L, "src:2", null, 0)));

        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.deleteDocumentById("kb1", "重名"));
        assertEquals("document_ambiguous", ex.error().code());
    }

    // ==================== 来源范围（§4.6） ====================

    @Test
    @DisplayName("listScopes/createScope：新建后可列出，且 scopeId 由服务端发放")
    void scopes_CreateThenList() throws Exception {
        KnowledgeBaseService service = newService();
        service.createBase("kb1");

        KnowledgeScopeStore.Scope created = service.createScope("kb1", "我的文件夹");

        assertNotNull(created.scopeId());
        assertEquals("我的文件夹", created.name());
        List<KnowledgeScopeStore.Scope> scopes = service.listScopes("kb1");
        assertEquals(1, scopes.size());
        assertEquals(created.scopeId(), scopes.get(0).scopeId());
        assertTrue(scopes.get(0).lastUsedAt() > 0);
    }

    @Test
    @DisplayName("createScope：知识库不存在时抛 not_found")
    void createScope_UnknownBase_ThrowsNotFound() {
        KnowledgeBaseService service = newService();
        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> service.createScope("no-such-kb", "范围"));
        assertEquals("not_found", ex.error().code());
    }

    // ==================== 测试替身 ====================

    private static class RecordingVectorStore implements VectorStoreAdapter {
        final List<VectorRecord> upsertedRecords = new ArrayList<>();
        final List<String> deletedDocIds = new ArrayList<>();
        final List<VectorFilter> searchFilters = new ArrayList<>();
        final List<String> ensureFilterIndexCalls = new ArrayList<>();
        List<VectorHit> searchResults = List.of();
        Set<FilterOp> filterOps = Set.of(FilterOp.EQ, FilterOp.IN, FilterOp.AND);
        boolean filterNeedsIndex = true;
        boolean ensureFilterIndexResult = true;
        volatile boolean failUpsert = false;

        @Override
        public VectorStoreCapabilities capabilities() {
            return new VectorStoreCapabilities(IdKind.UUID, Layout.COLLECTION_PER_KB, NamingRule.lenient(),
                    true, true, true, filterOps, filterNeedsIndex, 100, 100, 65536);
        }

        @Override
        public void initialize(VectorStoreConfig cfg) {}

        @Override
        public StoreProbe probe() {
            return StoreProbe.ok(0);
        }

        @Override
        public StoreCollection ensureCollection(StoreCollection requested) {
            return new StoreCollection(requested.kbId(), requested.physicalName(), requested.namespace(),
                    requested.dimension());
        }

        @Override
        public boolean ensureFilterIndex(StoreCollection collection, String field) {
            ensureFilterIndexCalls.add(field);
            return ensureFilterIndexResult;
        }

        @Override
        public void upsert(StoreCollection collection, List<VectorRecord> batch) {
            if (failUpsert && batch.stream().anyMatch(r -> !KnowledgeBaseCatalog.SENTINEL_DOC_ID.equals(r.docId()))) {
                throw new RuntimeException("模拟向量写入失败");
            }
            upsertedRecords.addAll(batch);
        }

        @Override
        public void delete(StoreCollection collection, Collection<String> docIds) {
            deletedDocIds.addAll(docIds);
            upsertedRecords.removeIf(r -> docIds.contains(r.docId()));
        }

        @Override
        public void drop(StoreCollection collection) {}

        @Override
        public List<VectorHit> search(StoreCollection collection, float[] query, int topK, VectorFilter filter) {
            searchFilters.add(filter);
            return searchResults;
        }

        @Override
        public OptionalLong count(StoreCollection collection) {
            return OptionalLong.of(upsertedRecords.size());
        }

        @Override
        public Optional<VectorRecord> fetch(StoreCollection collection, String docId) {
            return Optional.empty();
        }

        @Override
        public void scroll(StoreCollection collection, int batchSize,
                           java.util.function.Consumer<List<VectorRecord>> onBatch) {}

        @Override
        public List<String> listCollections() {
            return List.of();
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
