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
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("KnowledgeBaseSyncChecker 同步检查")
class KnowledgeBaseSyncCheckerTest {

    private static final String KB = "测试库";

    // ---------------- 配置与桩 ----------------

    private KnowledgeBaseConfig usableConfig() {
        KnowledgeBaseConfig cfg = new KnowledgeBaseConfig();
        cfg.getStore().setType(VectorStoreConfig.TYPE_QDRANT);
        cfg.getStore().setUrl("http://localhost:6333");
        cfg.getEmbedding().setBaseUrl("http://localhost:8000/v1");
        cfg.getEmbedding().setModel("test-model");
        cfg.getEmbedding().setDimension(3);
        return cfg;
    }

    private KnowledgeBaseService newService(VectorStoreAdapter adapter) {
        VectorStoreHolder holder = new VectorStoreHolder(adapter, "fp-sync-" + System.nanoTime());
        return new KnowledgeBaseService(usableConfig(), holder, new FakeEmbedding());
    }

    /** 走真实路径建库，让 catalog 里真的有这个知识库（listKnowledgeBaseIds 依赖它）。 */
    private void createBase(KnowledgeBaseService service) throws Exception {
        service.createBase(KB);
    }

    /** 在已建好的库上登记一篇文档，期望分段数固定。 */
    private void registerDocument(KnowledgeBaseService service, String title, int chunkCount) {
        var catalog = service.catalogForTest();
        catalog.mergeDocuments(KB, List.of(new KnowledgeBaseCatalog.DocumentEntry(
                title, chunkCount, System.currentTimeMillis(), "source:/test/" + title)));
    }

    /**
     * 构造一条向量记录。
     *
     * <p>刻意<b>不</b>把 {@code _docId} 放进 metadata —— 真实适配器
     * （QdrantStoreAdapter.extractMetadata）会把它从 metadata 中剔除，
     * 只保留在 record.docId() 上。测试桩必须与之一致，否则会漏掉
     * "按 metadata 取 _docId 导致哨兵识别失败"这类 bug。</p>
     */
    private VectorRecord record(String docId, String title, int chunkIndex) {
        Map<String, String> meta = new HashMap<>();
        meta.put("title", title);
        meta.put("chunkIndex", String.valueOf(chunkIndex));
        return new VectorRecord(KB, docId, new float[]{0f, 0f, 1f}, meta, "正文");
    }

    private VectorRecord sentinel() {
        // 哨兵点同样只有 docId 字段，metadata 为空
        return new VectorRecord(KB, KnowledgeBaseCatalog.SENTINEL_DOC_ID,
                new float[]{1f, 0f, 0f}, new HashMap<>(), "");
    }

    /** 在已建好的库上登记一篇带稳定身份的文档（documentId/sourceKey/relativePath 齐全）。 */
    private void registerIdentityDocument(KnowledgeBaseService service, String title, String relativePath,
                                          String documentId, int chunkCount) {
        var catalog = service.catalogForTest();
        catalog.mergeDocuments(KB, List.of(new KnowledgeBaseCatalog.DocumentEntry(
                documentId, "scope-test", relativePath, title, chunkCount, System.currentTimeMillis(),
                "doc:" + documentId, "hash-" + documentId, 2)));
    }

    /** 构造一条带稳定身份 metadata 的向量记录（分段 _docId 与 documentId 不同）。 */
    private VectorRecord identityRecord(String chunkDocId, String title, String relativePath,
                                        String documentId, int chunkIndex) {
        Map<String, String> meta = new HashMap<>();
        meta.put("title", title);
        meta.put("chunkIndex", String.valueOf(chunkIndex));
        meta.put("documentId", documentId);
        meta.put("relativePath", relativePath);
        meta.put("sourceKey", "doc:" + documentId);
        return new VectorRecord(KB, chunkDocId, new float[]{0f, 0f, 1f}, meta, "正文");
    }

    // ---------------- 用例 ----------------

    @Test
    @DisplayName("仅本地轨时同步检查是健康空操作，不要求向量服务")
    void localOnly_IsHealthyNoOp() throws Exception {
        KnowledgeBaseService service = new KnowledgeBaseService(
                new KnowledgeBaseConfig(),
                new VectorStoreHolder((VectorStoreAdapter) null, "fp-sync-local-" + System.nanoTime()),
                new FakeEmbedding());
        service.createBase(KB, null, KnowledgeBaseCatalog.BACKEND_LOCAL);
        service.ingest(KB, List.of(new IngestSource("本地文档", "本地索引内容")));

        SyncCheckResult r = new KnowledgeBaseSyncChecker(service).check();

        assertTrue(r.isHealthy(), "本地轨没有向量侧可比对象，不应报 CHECK_ERROR: " + r.getIssues());
        assertTrue(r.getIssues().isEmpty());
        assertTrue(r.getStats().isEmpty());
    }

    @Test
    @DisplayName("三方一致时无任何问题")
    void healthyWhenAllMatch() throws Exception {
        FakeStore store = new FakeStore();
        store.records.addAll(List.of(
                record("d1", "文档A", 0),
                record("d2", "文档A", 1),
                sentinel()));

        KnowledgeBaseService service = newService(store);
        createBase(service);
        registerDocument(service, "文档A", 2);
        service.keywordIndexStoreForTest().put(KB, "d1", "正文", Map.of());
        service.keywordIndexStoreForTest().put(KB, "d2", "正文", Map.of());

        SyncCheckResult r = new KnowledgeBaseSyncChecker(service).check();

        assertTrue(r.isHealthy(), "应判定为一致，实际问题：" + r.getIssues());
        assertEquals(0, r.getIssues().size());
        assertEquals(1, r.getStats().size());
        assertEquals(2, r.getStats().get(0).getStorePoints(), "哨兵点不应计入分段数");
    }

    @Test
    @DisplayName("登记了但向量库没有 → MISSING_IN_STORE")
    void detectsMissingInStore() throws Exception {
        FakeStore store = new FakeStore();
        store.records.add(sentinel());

        KnowledgeBaseService service = newService(store);
        createBase(service);
        registerDocument(service, "已登记但缺失", 3);

        SyncCheckResult r = new KnowledgeBaseSyncChecker(service).check();

        assertFalse(r.isHealthy());
        assertTrue(r.getIssues().stream().anyMatch(i ->
                i.getType() == SyncCheckResult.IssueType.MISSING_IN_STORE),
                "应报 MISSING_IN_STORE");
    }

    @Test
    @DisplayName("向量库有但未登记 → ORPHAN_IN_STORE，且按文档聚合不按分段刷屏")
    void detectsOrphanAggregatedByTitle() throws Exception {
        FakeStore store = new FakeStore();
        store.records.addAll(List.of(
                record("o1", "野数据", 0),
                record("o2", "野数据", 1),
                record("o3", "野数据", 2),
                sentinel()));

        KnowledgeBaseService service = newService(store);
        createBase(service);

        SyncCheckResult r = new KnowledgeBaseSyncChecker(service).check();

        List<SyncCheckResult.Issue> orphans = r.getIssues().stream()
                .filter(i -> i.getType() == SyncCheckResult.IssueType.ORPHAN_IN_STORE)
                .toList();
        assertEquals(1, orphans.size(), "同一文档的多个分段应聚合为一条");
        assertTrue(orphans.get(0).getDetail().contains("3 段"), "应报告 3 段");
    }

    @Test
    @DisplayName("分段数与登记不符 → CHUNK_MISMATCH")
    void detectsChunkMismatch() throws Exception {
        FakeStore store = new FakeStore();
        store.records.addAll(List.of(
                record("a1", "文档A", 0),
                sentinel()));

        KnowledgeBaseService service = newService(store);
        createBase(service);
        registerDocument(service, "文档A", 5);

        SyncCheckResult r = new KnowledgeBaseSyncChecker(service).check();

        assertTrue(r.getIssues().stream().anyMatch(i ->
                i.getType() == SyncCheckResult.IssueType.CHUNK_MISMATCH),
                "应报 CHUNK_MISMATCH");
    }

    @Test
    @DisplayName("关键词索引与向量库条数不符 → INDEX_MISMATCH")
    void detectsIndexMismatch() throws Exception {
        FakeStore store = new FakeStore();
        store.records.addAll(List.of(
                record("a1", "文档A", 0),
                record("a2", "文档A", 1),
                sentinel()));

        KnowledgeBaseService service = newService(store);
        createBase(service);
        registerDocument(service, "文档A", 2);
        // 只写 1 条索引，制造不一致
        service.keywordIndexStoreForTest().put(KB, "a1", "正文", Map.of());

        SyncCheckResult r = new KnowledgeBaseSyncChecker(service).check();

        assertTrue(r.getIssues().stream().anyMatch(i ->
                i.getType() == SyncCheckResult.IssueType.INDEX_MISMATCH),
                "应报 INDEX_MISMATCH");
    }

    @Test
    @DisplayName("服务未就绪时记录 CHECK_ERROR 而不是抛异常")
    void returnsCheckErrorWhenNotReady() {
        KnowledgeBaseService service = newService(null);
        service.config().setEnabled(false);
        SyncCheckResult r = new KnowledgeBaseSyncChecker(service).check();

        assertFalse(r.isHealthy());
        assertTrue(r.getIssues().stream().anyMatch(i ->
                i.getType() == SyncCheckResult.IssueType.CHECK_ERROR));
    }


    @Test
    @DisplayName("哨兵点不计入分段数，且不会误报 INDEX_MISMATCH")
    void sentinelExcludedFromCounts() throws Exception {
        FakeStore store = new FakeStore();
        store.records.addAll(List.of(
                record("x1", "文档X", 0),
                record("x2", "文档X", 1),
                sentinel()));

        KnowledgeBaseService service = newService(store);
        createBase(service);
        registerDocument(service, "文档X", 2);
        service.keywordIndexStoreForTest().put(KB, "x1", "正文", Map.of());
        service.keywordIndexStoreForTest().put(KB, "x2", "正文", Map.of());

        SyncCheckResult r = new KnowledgeBaseSyncChecker(service).check();

        assertTrue(r.isHealthy(), "哨兵不应造成任何问题，实际：" + r.getIssues());
        assertEquals(2, r.getStats().get(0).getStorePoints(),
                "哨兵点必须被排除，实际分段数应为 2");
    }

    // ---------------- FR-C02 稳定身份归组 ----------------

    @Test
    @DisplayName("FR-C02 同名不同文档按身份归组：只有一篇分段不符 → 一条问题并指认路径")
    void sameTitledDocumentsReportedSeparately() throws Exception {
        FakeStore store = new FakeStore();
        store.records.addAll(List.of(
                identityRecord("a1", "README.md", "guide/a/README.md", "doc_aaa", 0),
                identityRecord("a2", "README.md", "guide/a/README.md", "doc_aaa", 1),
                identityRecord("b1", "README.md", "guide/b/README.md", "doc_bbb", 0),
                sentinel()));

        KnowledgeBaseService service = newService(store);
        createBase(service);
        registerIdentityDocument(service, "README.md", "guide/a/README.md", "doc_aaa", 2);
        registerIdentityDocument(service, "README.md", "guide/b/README.md", "doc_bbb", 5);

        SyncCheckResult r = new KnowledgeBaseSyncChecker(service).check();

        List<SyncCheckResult.Issue> mismatches = r.getIssues().stream()
                .filter(i -> i.getType() == SyncCheckResult.IssueType.CHUNK_MISMATCH)
                .toList();
        assertEquals(1, mismatches.size(),
                "只有 doc_bbb 不符，且不能被同名文档合并: " + r.getIssues());
        assertTrue(mismatches.get(0).getDetail().contains("guide/b/README.md"),
                "问题详情应指认到具体路径: " + mismatches.get(0).getDetail());
        assertTrue(mismatches.get(0).getDetail().contains("登记 5 段，实际 1 段"),
                mismatches.get(0).getDetail());
        assertFalse(r.getIssues().stream().anyMatch(i ->
                        i.getType() == SyncCheckResult.IssueType.ORPHAN_IN_STORE),
                "两篇文档都已登记，不应报孤儿: " + r.getIssues());
    }

    @Test
    @DisplayName("FR-D03 #4 分段 _docId 不同但 documentId 相同 → 归为一篇文档，不按 _docId 拆开")
    void groupsByDocumentIdNotChunkDocId() throws Exception {
        FakeStore store = new FakeStore();
        store.records.addAll(List.of(
                identityRecord("chunk-1", "README.md", "guide/README.md", "doc_x", 0),
                identityRecord("chunk-2", "README.md", "guide/README.md", "doc_x", 1),
                sentinel()));

        KnowledgeBaseService service = newService(store);
        createBase(service);
        registerIdentityDocument(service, "README.md", "guide/README.md", "doc_x", 2);
        service.keywordIndexStoreForTest().put(KB, "chunk-1", "正文", Map.of());
        service.keywordIndexStoreForTest().put(KB, "chunk-2", "正文", Map.of());

        SyncCheckResult r = new KnowledgeBaseSyncChecker(service).check();

        assertTrue(r.isHealthy(), "两段属于同一文档，应判定一致，实际问题：" + r.getIssues());
        assertEquals(2, r.getStats().get(0).getStorePoints());
    }

    @Test
    @DisplayName("旧数据无身份：仍按标题检查，并在详情标注为标题归组")
    void legacyTitleOnlyRegistrationStillCheckedAndLabelled() throws Exception {
        FakeStore store = new FakeStore();
        store.records.addAll(List.of(
                record("a1", "旧文档", 0),
                sentinel()));

        KnowledgeBaseService service = newService(store);
        createBase(service);
        // 旧登记只有 sourceKey，向量库没有对应 sourceKey → 退回标题匹配
        registerDocument(service, "旧文档", 5);

        SyncCheckResult r = new KnowledgeBaseSyncChecker(service).check();

        List<SyncCheckResult.Issue> mismatches = r.getIssues().stream()
                .filter(i -> i.getType() == SyncCheckResult.IssueType.CHUNK_MISMATCH)
                .toList();
        assertEquals(1, mismatches.size(), r.getIssues().toString());
        assertTrue(mismatches.get(0).getDetail().contains(KnowledgeBaseSyncChecker.LEGACY_TITLE_HINT),
                "旧数据条目必须明确标注为标题归组: " + mismatches.get(0).getDetail());
    }

    @Test
    @DisplayName("无身份的向量条目在 ORPHAN 详情里标注为标题归组")
    void orphanWithoutIdentityIsLabelledTitleBased() throws Exception {
        FakeStore store = new FakeStore();
        store.records.addAll(List.of(
                record("o1", "野数据", 0),
                record("o2", "野数据", 1),
                sentinel()));

        KnowledgeBaseService service = newService(store);
        createBase(service);

        SyncCheckResult r = new KnowledgeBaseSyncChecker(service).check();

        List<SyncCheckResult.Issue> orphans = r.getIssues().stream()
                .filter(i -> i.getType() == SyncCheckResult.IssueType.ORPHAN_IN_STORE)
                .toList();
        assertEquals(1, orphans.size(), r.getIssues().toString());
        assertTrue(orphans.get(0).getDetail().contains(KnowledgeBaseSyncChecker.LEGACY_TITLE_HINT),
                "无身份条目必须标注为标题归组: " + orphans.get(0).getDetail());
    }

    // ---------------- 桩实现 ----------------

    private static class FakeEmbedding implements EmbeddingProvider {
        @Override
        public List<float[]> embed(List<String> texts) {
            List<float[]> out = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) out.add(new float[]{0f, 0f, 1f});
            return out;
        }

        @Override
        public String protocol() { return "openai-compatible"; }

        @Override
        public int dimension() { return 3; }

        @Override
        public void validate() {}
    }

    private static class FakeStore implements VectorStoreAdapter {
        final List<VectorRecord> records = new ArrayList<>();
        private static final VectorStoreCapabilities CAPS = new VectorStoreCapabilities(
                IdKind.UUID, Layout.COLLECTION_PER_KB, NamingRule.lenient(),
                true, false, true,
                Set.of(FilterOp.EQ), false, 100, 100, 65536);

        @Override
        public VectorStoreCapabilities capabilities() { return CAPS; }

        @Override
        public void initialize(VectorStoreConfig cfg) {}

        @Override
        public StoreProbe probe() { return StoreProbe.ok(0); }

        @Override
        public StoreCollection ensureCollection(StoreCollection requested) {
            return new StoreCollection(requested.kbId(), requested.physicalName(), requested.namespace(),
                    requested.dimension());
        }

        @Override
        public void drop(StoreCollection collection) {}

        @Override
        public List<VectorHit> search(StoreCollection collection, float[] query,
                                      int topK, VectorFilter filter) {
            return List.of();
        }

        @Override
        public OptionalLong count(StoreCollection collection) {
            return OptionalLong.of(records.size());
        }

        @Override
        public Optional<VectorRecord> fetch(StoreCollection collection, String docId) {
            return records.stream().filter(r -> docId.equals(r.docId())).findFirst();
        }

        @Override
        public void scroll(StoreCollection collection, int batch, Consumer<List<VectorRecord>> onBatch) {
            onBatch.accept(new ArrayList<>(records));
        }

        @Override
        public List<String> listCollections() { return List.of(); }

        @Override
        public void upsert(StoreCollection collection, List<VectorRecord> batch) {}

        @Override
        public void delete(StoreCollection collection, Collection<String> docIds) {}

        @Override
        public void close() {}
    }
}
