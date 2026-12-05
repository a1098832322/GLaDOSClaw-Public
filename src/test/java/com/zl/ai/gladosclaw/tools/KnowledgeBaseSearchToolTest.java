package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseConfig;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;
import com.zl.ai.gladosclaw.knowledge.VectorHit;
import com.zl.ai.gladosclaw.knowledge.VectorRecord;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("KnowledgeBaseSearchTool 测试")
class KnowledgeBaseSearchToolTest {

    private KnowledgeBaseConfig config;
    private FakeVectorStore vectorStore;
    private FakeEmbeddingProvider embeddingProvider;
    private KnowledgeBaseService service;

    @BeforeEach
    void setUp() {
        config = new KnowledgeBaseConfig();
        config.getStore().setUrl("http://localhost:6333");
        config.getEmbedding().setBaseUrl("http://localhost:8000/v1");
        config.getEmbedding().setModel("test-model");
        vectorStore = new FakeVectorStore();
        embeddingProvider = new FakeEmbeddingProvider(3);
        VectorStoreHolder holder = new VectorStoreHolder(vectorStore, "fp-test-" + System.nanoTime());
        service = new KnowledgeBaseService(config, holder, embeddingProvider);
    }

    @Test
    @DisplayName("parameters: enum 随已创建知识库动态变化")
    void parameters_EnumReflectsRegisteredKnowledgeBases() throws Exception {
        KnowledgeBaseSearchTool tool = new KnowledgeBaseSearchTool(service);

        @SuppressWarnings("unchecked")
        Map<String, Object> propsBefore = (Map<String, Object>) tool.parameters().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> kbParamBefore = (Map<String, Object>) propsBefore.get("knowledge_base");
        assertFalse(kbParamBefore.containsKey("enum"), "未创建任何知识库时不应声明 enum");

        service.createBase("kb1");
        service.createBase("kb2");

        @SuppressWarnings("unchecked")
        Map<String, Object> propsAfter = (Map<String, Object>) tool.parameters().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> kbParamAfter = (Map<String, Object>) propsAfter.get("knowledge_base");
        String[] enumValues = (String[]) kbParamAfter.get("enum");
        assertEquals(2, enumValues.length);
        assertTrue(List.of(enumValues).containsAll(List.of("kb1", "kb2")));
    }

    @Test
    @DisplayName("execute: query 为空或缺失抛 IllegalArgumentException")
    void execute_BlankQueryThrows() {
        KnowledgeBaseSearchTool tool = new KnowledgeBaseSearchTool(service);

        assertThrows(IllegalArgumentException.class, () -> tool.execute(Map.of("knowledge_base", "kb1")));
        assertThrows(IllegalArgumentException.class,
                () -> tool.execute(Map.of("query", "  ", "knowledge_base", "kb1")));
    }

    @Test
    @DisplayName("execute: knowledge_base 缺失或指向不存在的库返回错误字符串而非抛出")
    void execute_UnknownKnowledgeBaseReturnsErrorString() {
        KnowledgeBaseSearchTool tool = new KnowledgeBaseSearchTool(service);

        String missing = tool.execute(Map.of("query", "test"));
        assertTrue(missing.startsWith("错误:"));

        String unknown = tool.execute(Map.of("query", "test", "knowledge_base", "nope"));
        assertTrue(unknown.startsWith("错误:"));
        assertTrue(unknown.contains("nope"));
    }

    @Test
    @DisplayName("execute: service 检索抛 KnowledgeBaseException 时返回错误字符串而非抛出")
    void execute_ServiceExceptionReturnsErrorString() throws Exception {
        service.createBase("kb1");
        KnowledgeBaseSearchTool tool = new KnowledgeBaseSearchTool(service);
        vectorStore.failSearch = true;

        String result = tool.execute(Map.of("query", "test", "knowledge_base", "kb1"));

        assertTrue(result.startsWith("错误:"), result);
    }

    @Test
    @DisplayName("execute: happy path 返回格式化结果，包含来源/相似度/原文")
    void execute_HappyPathReturnsFormattedHits() throws Exception {
        config.getRetrieval().setKeywordWeight(0.0);
        vectorStore.searchResults = List.of(
                new VectorHit("doc1", 0.9f, Map.of("title", "手册"), "这是原文内容")
        );
        service.createBase("kb1");
        KnowledgeBaseSearchTool tool = new KnowledgeBaseSearchTool(service);

        String result = tool.execute(Map.of("query", "测试查询", "knowledge_base", "kb1"));

        assertTrue(result.contains("kb1"));
        assertTrue(result.contains("手册"));
        assertTrue(result.contains("这是原文内容"));
        assertTrue(result.contains("0.9"));
        assertTrue(result.contains("引用时请标注"), "检索结果应就近提醒引用格式: " + result);
        assertTrue(result.contains("[1] 来源: 手册 | 相似度:"), "可引用命中应带连续数字编号: " + result);
    }

    @Test
    @DisplayName("parameters: 声明可选的 document_id，且不放进 required")
    void parameters_DeclaresOptionalDocumentId() {
        KnowledgeBaseSearchTool tool = new KnowledgeBaseSearchTool(service);

        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) tool.parameters().get("properties");
        assertTrue(props.containsKey("document_id"), "schema 必须暴露 document_id 供模型按文档检索");

        @SuppressWarnings("unchecked")
        List<String> required = List.of((String[]) tool.parameters().get("required"));
        assertFalse(required.contains("document_id"), "document_id 是可选的，不能进 required");
    }

    @Test
    @DisplayName("execute: 传 document_id 时把过滤下推到向量库，而不是全库检索")
    void execute_WithDocumentId_PushesFilter() throws Exception {
        service.createBase("kb1");
        String scopeId = service.scopeStore().create("kb1", "文件夹").scopeId();
        var outcome = service.ingestDocument("kb1", new com.zl.ai.gladosclaw.knowledge.IngestDocument(
                "手册", "正文",
                new com.zl.ai.gladosclaw.knowledge.IngestDocument.Source(
                        com.zl.ai.gladosclaw.knowledge.IngestDocument.KIND_BROWSER_FILE, scopeId, "a.md"),
                com.zl.ai.gladosclaw.knowledge.IngestDocument.Mode.APPEND));
        vectorStore.searchResults = List.of(new VectorHit("doc1", 0.9f, Map.of("title", "手册"), "正文"));
        KnowledgeBaseSearchTool tool = new KnowledgeBaseSearchTool(service);

        tool.execute(Map.of("query", "测试查询", "knowledge_base", "kb1",
                "document_id", outcome.documentId()));

        assertInstanceOf(VectorFilter.Eq.class, vectorStore.lastFilter,
                "document_id 必须翻译成向量库过滤表达式");
        assertEquals(outcome.documentId(), ((VectorFilter.Eq) vectorStore.lastFilter).value());
    }

    @Test
    @DisplayName("execute: 空白 document_id 等价于全库检索（不传过滤）")
    void execute_BlankDocumentId_NoFilter() throws Exception {
        config.getRetrieval().setKeywordWeight(0.0);
        service.createBase("kb1");
        vectorStore.searchResults = List.of(new VectorHit("doc1", 0.9f, Map.of(), "正文"));
        KnowledgeBaseSearchTool tool = new KnowledgeBaseSearchTool(service);

        tool.execute(Map.of("query", "测试查询", "knowledge_base", "kb1", "document_id", "   "));

        assertNull(vectorStore.lastFilter, "空白 document_id 不应产生任何过滤条件");
    }

    @Test
    @DisplayName("ToolCapability.forBuiltIn: knowledge_base_search 已声明只读 + 受限网络")
    void toolCapability_IsDeclaredReadOnlyWithGuardedNetwork() {
        ToolCapability capability = ToolCapability.forBuiltIn("knowledge_base_search");

        assertTrue(capability.declared());
        assertEquals(List.of("network", "read"), capability.capabilities());
        assertEquals(ToolCapability.SideEffectType.READ_ONLY, capability.sideEffectType());
        assertEquals(ToolCapability.NetworkBehavior.GUARDED, capability.networkBehavior());
    }

    // ==================== 测试替身 ====================

    private static class FakeVectorStore implements VectorStoreAdapter {
        List<VectorHit> searchResults = List.of();
        boolean failSearch = false;
        /** 最近一次 search 收到的过滤表达式；断言 document_id 是否真的下推。 */
        VectorFilter lastFilter;

        @Override
        public VectorStoreCapabilities capabilities() {
            return new VectorStoreCapabilities(IdKind.UUID, Layout.COLLECTION_PER_KB, NamingRule.lenient(),
                    true, true, true, Set.of(FilterOp.EQ, FilterOp.IN, FilterOp.AND), true, 100, 100, 65536);
        }

        @Override
        public void initialize(com.zl.ai.gladosclaw.knowledge.VectorStoreConfig cfg) {}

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
        public void upsert(StoreCollection collection, List<VectorRecord> batch) {}

        @Override
        public void delete(StoreCollection collection, Collection<String> docIds) {}

        @Override
        public void drop(StoreCollection collection) {}

        @Override
        public List<VectorHit> search(StoreCollection collection, float[] query, int topK, VectorFilter filter)
                throws KnowledgeBaseException {
            if (failSearch) {
                throw new KnowledgeBaseException("search_failed", "模拟检索失败", true);
            }
            lastFilter = filter;
            return searchResults;
        }

        @Override
        public boolean ensureFilterIndex(StoreCollection collection, String field) {
            // 该替身声明 filterNeedsIndex=true；返回 true 才能让按文档检索走到 search。
            return true;
        }

        @Override
        public OptionalLong count(StoreCollection collection) {
            return OptionalLong.of(0L);
        }

        @Override
        public Optional<VectorRecord> fetch(StoreCollection collection, String docId) {
            return Optional.empty();
        }

        @Override
        public void scroll(StoreCollection collection, int batchSize, java.util.function.Consumer<List<VectorRecord>> onBatch) {}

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
