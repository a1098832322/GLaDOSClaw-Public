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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link KnowledgeBaseCatalog} 单测：登记表持久化/重载、按指纹分区隔离、
 * 中文 kbId 的物理名合规性，以及指纹计算（C8）。
 */
@DisplayName("KnowledgeBaseCatalog 测试")
class KnowledgeBaseCatalogTest {

    @Test
    @DisplayName("register/persist: 跨实例重新加载后条目仍可见（持久化落盘）")
    void register_PersistsAcrossInstances() {
        String fingerprint = "fp-persist-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        StoreCollection collection = new StoreCollection("kb1", "phys_kb1", null, 768);
        catalog.register(collection);

        KnowledgeBaseCatalog reloaded = new KnowledgeBaseCatalog(fingerprint);
        assertTrue(reloaded.contains("kb1"));
        assertEquals(collection, reloaded.get("kb1"));
    }

    @Test
    @DisplayName("remove: 删除后持久化生效，重新加载不再可见")
    void remove_PersistsAcrossInstances() {
        String fingerprint = "fp-remove-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        catalog.register(new StoreCollection("kb1", "phys_kb1", null, 768));
        catalog.remove("kb1");

        KnowledgeBaseCatalog reloaded = new KnowledgeBaseCatalog(fingerprint);
        assertFalse(reloaded.contains("kb1"));
    }

    @Test
    @DisplayName("分区隔离：不同指纹的登记表互不可见，同一 kbId 在两个分区各自独立")
    void differentFingerprints_AreIsolatedPartitions() {
        String fpA = "fp-a-" + System.nanoTime();
        String fpB = "fp-b-" + System.nanoTime();
        KnowledgeBaseCatalog catalogA = new KnowledgeBaseCatalog(fpA);
        KnowledgeBaseCatalog catalogB = new KnowledgeBaseCatalog(fpB);

        catalogA.register(new StoreCollection("kb1", "phys_a", null, 768));

        assertTrue(catalogA.contains("kb1"));
        assertFalse(catalogB.contains("kb1"));
        assertTrue(catalogB.listAll().isEmpty());
    }

    @Test
    @DisplayName("PhysicalNamePolicy: 中文 kbId 经 hex8(sha256) 转换后仍满足 NamingRule 字符集约束")
    void physicalName_ChineseKbIdProducesCompliantName() {
        NamingRule strict = NamingRule.of(java.util.regex.Pattern.compile("^[A-Za-z0-9_]+$"), 64, false);
        String physicalName = PhysicalNamePolicy.resolve("glados_", "中文知识库名称", null, strict).physicalName();

        assertTrue(strict.matchesCharset(physicalName), "物理名应满足严格命名规则: " + physicalName);
        assertTrue(physicalName.startsWith("glados_"));
    }

    @Test
    @DisplayName("fingerprint: 相同 type+url+options（不同顺序）得到相同指纹")
    void fingerprint_IsOrderIndependentForOptions() {
        VectorStoreConfig a = new VectorStoreConfig();
        a.setType("qdrant");
        a.setUrl("http://localhost:6333");
        Map<String, String> optionsA = new LinkedHashMap<>();
        optionsA.put("zKey", "1");
        optionsA.put("aKey", "2");
        a.setOptions(optionsA);

        VectorStoreConfig b = new VectorStoreConfig();
        b.setType("qdrant");
        b.setUrl("http://localhost:6333");
        Map<String, String> optionsB = new TreeMap<>();
        optionsB.put("aKey", "2");
        optionsB.put("zKey", "1");
        b.setOptions(optionsB);

        assertEquals(KnowledgeBaseCatalog.fingerprint(a), KnowledgeBaseCatalog.fingerprint(b));
    }

    @Test
    @DisplayName("fingerprint: 非密钥 options 变化会改变指纹（C8：不仅是 type+url）")
    void fingerprint_ChangesWhenNonSecretOptionChanges() {
        VectorStoreConfig base = new VectorStoreConfig();
        base.setType("qdrant");
        base.setUrl("http://localhost:6333");
        base.setOptions(Map.of("collectionPrefix", "glados_"));

        VectorStoreConfig changed = new VectorStoreConfig();
        changed.setType("qdrant");
        changed.setUrl("http://localhost:6333");
        changed.setOptions(Map.of("collectionPrefix", "other_"));

        assertNotEquals(KnowledgeBaseCatalog.fingerprint(base), KnowledgeBaseCatalog.fingerprint(changed));
    }

    @Test
    @DisplayName("fingerprint: 仅 apiKey（SECRET，顶层字段）变化不影响指纹——凭据不应导致分区切换")
    void fingerprint_ApiKeyChangeDoesNotAffectFingerprint() {
        VectorStoreConfig a = new VectorStoreConfig();
        a.setType("qdrant");
        a.setUrl("http://localhost:6333");
        a.setApiKey("secret-key-1");

        VectorStoreConfig b = new VectorStoreConfig();
        b.setType("qdrant");
        b.setUrl("http://localhost:6333");
        b.setApiKey("totally-different-secret");

        assertEquals(KnowledgeBaseCatalog.fingerprint(a), KnowledgeBaseCatalog.fingerprint(b));
    }

    @Test
    @DisplayName("fingerprint: url 末尾斜杠归一化，不应产生不同指纹")
    void fingerprint_NormalizesTrailingSlash() {
        VectorStoreConfig a = new VectorStoreConfig();
        a.setType("qdrant");
        a.setUrl("http://localhost:6333");

        VectorStoreConfig b = new VectorStoreConfig();
        b.setType("qdrant");
        b.setUrl("http://localhost:6333/");

        assertEquals(KnowledgeBaseCatalog.fingerprint(a), KnowledgeBaseCatalog.fingerprint(b));
    }

    // ==================== ensureBackfilled（B5）====================

    @Test
    @DisplayName("ensureBackfilled: 登记表非空时直接跳过，不调用 listCollections")
    void ensureBackfilled_SkipsWhenCatalogNonEmpty() {
        String fingerprint = "fp-backfill-skip-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        catalog.register(new StoreCollection("kb1", "phys_kb1", null, 768));

        FakeDiscoverAdapter adapter = new FakeDiscoverAdapter(true);
        catalog.ensureBackfilled(adapter);

        assertFalse(adapter.listCollectionsCalled, "登记表非空不应触发回灌扫描");
    }

    @Test
    @DisplayName("ensureBackfilled: 适配器不支持 discover 时跳过，不抛异常")
    void ensureBackfilled_SkipsWhenAdapterDoesNotSupportDiscover() {
        String fingerprint = "fp-backfill-nodiscover-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);

        FakeDiscoverAdapter adapter = new FakeDiscoverAdapter(false);
        assertDoesNotThrow(() -> catalog.ensureBackfilled(adapter));
        assertTrue(catalog.listAll().isEmpty());
    }

    @Test
    @DisplayName("ensureBackfilled: 有哨兵的物理集合按哨兵 _kbId/_dimension 回灌登记")
    void ensureBackfilled_RegistersFromSentinelMetadata() {
        String fingerprint = "fp-backfill-sentinel-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);

        FakeDiscoverAdapter adapter = new FakeDiscoverAdapter(true);
        adapter.physicalNames.add("phys_legacy");
        adapter.sentinelByPhysicalName.put("phys_legacy", new VectorRecord(null,
                KnowledgeBaseCatalog.SENTINEL_DOC_ID, new float[]{1f}, Map.of(
                "_kbId", "restored-kb", "_dimension", "512"), ""));

        catalog.ensureBackfilled(adapter);

        assertTrue(catalog.contains("restored-kb"));
        assertEquals(512, catalog.get("restored-kb").dimension());
    }

    @Test
    @DisplayName("ensureBackfilled: 无哨兵但适配器能猜出 legacyKbId 时只登记、不补写哨兵（2026-10-17 修订：避免数据污染）")
    void ensureBackfilled_FallsBackToLegacyKbId() {
        String fingerprint = "fp-backfill-legacy-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);

        FakeDiscoverAdapter adapter = new FakeDiscoverAdapter(true);
        adapter.physicalNames.add("glados_kb_old");
        adapter.legacyKbIdByPhysicalName.put("glados_kb_old", "old-kb");
        adapter.dimensionByPhysicalName.put("glados_kb_old", 256);

        catalog.ensureBackfilled(adapter);

        assertTrue(catalog.contains("old-kb"));
        assertEquals(256, catalog.get("old-kb").dimension());
        assertTrue(catalog.isSentinelMissing("old-kb"), "legacy 猜出的条目应标记缺哨兵，等待用户 ingest/adopt 时补写");
        assertTrue(adapter.upserted.isEmpty(),
                "自动回灌不应该往猜出来的外部集合里写任何数据（数据污染修复）");
    }

    @Test
    @DisplayName("ensureBackfilled: 空前缀下猜出的 legacy 知识库登记后，catalog.json 落盘的 sentinelMissing 字段为 true")
    void ensureBackfilled_PersistsSentinelMissingFlag() {
        String fingerprint = "fp-backfill-legacy-persist-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);

        FakeDiscoverAdapter adapter = new FakeDiscoverAdapter(true);
        adapter.physicalNames.add("arbitrary_external_collection");
        adapter.legacyKbIdByPhysicalName.put("arbitrary_external_collection", "arbitrary-kb");
        adapter.dimensionByPhysicalName.put("arbitrary_external_collection", 128);

        catalog.ensureBackfilled(adapter);

        KnowledgeBaseCatalog reloaded = new KnowledgeBaseCatalog(fingerprint);
        assertTrue(reloaded.contains("arbitrary-kb"));
        assertTrue(reloaded.isSentinelMissing("arbitrary-kb"),
                "重新加载后仍应视为缺哨兵——该标记必须随 catalog.json 落盘");
    }

    @Test
    @DisplayName("ensureBackfilled: 物理名形如新命名规则（prefix+kb_<hex8>）但没有哨兵时不应被当成 legacy 库登记")
    void ensureBackfilled_DoesNotRegisterNewSchemeNameWithoutSentinel() {
        String fingerprint = "fp-backfill-newscheme-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);

        FakeDiscoverAdapter adapter = new FakeDiscoverAdapter(true);
        String newSchemeName = "kb_" + KnowledgeBaseCatalog.hex8("some-kb-id");
        adapter.physicalNames.add(newSchemeName);
        // 模拟修复后的适配器行为：新方案命名的集合即使没有哨兵，legacyKbId 也不会猜出 kbId
        // （真实 QdrantStoreAdapter.legacyKbId 对这种名字直接返回 empty，这里用假适配器
        // 不配置 legacyKbIdByPhysicalName 来等价模拟）。

        catalog.ensureBackfilled(adapter);

        assertFalse(catalog.contains("some-kb-id"), "新命名规则但缺哨兵的集合不应被回灌登记");
        assertTrue(catalog.listAll().isEmpty());
    }

    @Test
    @DisplayName("CatalogEntry: 旧版（无 sentinelMissing 字段）catalog.json 读出后视为有哨兵")
    void legacyCatalogJsonWithoutSentinelMissingField_IsTreatedAsHasSentinel() throws Exception {
        String fingerprint = "fp-legacy-json-" + System.nanoTime();
        java.nio.file.Path file = java.nio.file.Paths.get(
                System.getProperty("user.home"), ".glados", "knowledge", "catalog-" + fingerprint + ".json");
        java.nio.file.Files.createDirectories(file.getParent());
        // 手写一份"旧格式"（4 字段，没有 sentinelMissing）catalog 文档，模拟升级前写入的文件。
        // AtomicJsonStore.writeVersioned 是扁平字段（非信封包装）：{schemaVersion, ...原字段}。
        String oldFormatJson = "{\"schemaVersion\":1,\"entries\":[" +
                "{\"kbId\":\"legacy-kb\",\"physicalName\":\"phys_legacy_kb\",\"namespace\":null,\"dimension\":768}" +
                "]}";
        java.nio.file.Files.writeString(file, oldFormatJson);

        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        assertTrue(catalog.contains("legacy-kb"));
        assertFalse(catalog.isSentinelMissing("legacy-kb"),
                "旧 catalog 文件没有 sentinelMissing 字段，缺省应视为 false（有哨兵）");
    }

    @Test
    @DisplayName("ensureBackfilled: 既无哨兵也猜不出 legacyKbId 的物理集合被跳过，不报错")
    void ensureBackfilled_SkipsUnrecognizedCollection() {
        String fingerprint = "fp-backfill-skip-unknown-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);

        FakeDiscoverAdapter adapter = new FakeDiscoverAdapter(true);
        adapter.physicalNames.add("totally_unrelated_collection");

        assertDoesNotThrow(() -> catalog.ensureBackfilled(adapter));
        assertTrue(catalog.listAll().isEmpty());
    }

    @Test
    @DisplayName("ensureBackfilled: 单个集合探测失败时整体扫描中止，不标记为 DONE——下次访问会重试")
    void ensureBackfilled_RetriesAfterPartialFailure() {
        String fingerprint = "fp-backfill-retry-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);

        FakeDiscoverAdapter failing = new FakeDiscoverAdapter(true);
        failing.physicalNames.add("phys_fails");
        failing.failFetchFor.add("phys_fails");

        catalog.ensureBackfilled(failing); // 第一次：探测失败，不应标记 DONE
        assertTrue(catalog.listAll().isEmpty());

        FakeDiscoverAdapter succeeding = new FakeDiscoverAdapter(true);
        succeeding.physicalNames.add("phys_fails");
        succeeding.legacyKbIdByPhysicalName.put("phys_fails", "recovered-kb");

        catalog.ensureBackfilled(succeeding); // 第二次：换一个不出错的适配器重试，应成功回灌
        assertTrue(catalog.contains("recovered-kb"), "失败后的下一次访问应重新尝试回灌，而非被永久跳过");
    }

    // ==================== 文档清单（T-08 ~ T-13）====================

    @Test
    @DisplayName("T-08 mergeDocuments: 落盘后新实例可读")
    void mergeDocuments_PersistsAcrossInstances() {
        String fingerprint = "fp-docs-persist-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        catalog.register(new StoreCollection("kb1", "phys_kb1", null, 768));

        catalog.mergeDocuments("kb1", List.of(
                new KnowledgeBaseCatalog.DocumentEntry("文档A", 3, 100L)));

        KnowledgeBaseCatalog reloaded = new KnowledgeBaseCatalog(fingerprint);
        List<KnowledgeBaseCatalog.DocumentEntry> documents = reloaded.documents("kb1");
        assertEquals(1, documents.size());
        assertEquals("文档A", documents.get(0).title());
        assertEquals(3, documents.get(0).chunkCount());
        assertEquals(100L, documents.get(0).ingestedAt());
    }

    @Test
    @DisplayName("T-09 旧格式（无 documents 字段）可读且 documents() 返回空列表")
    void legacyCatalogWithoutDocumentsField_IsReadable() throws Exception {
        String fingerprint = "fp-docs-legacy-" + System.nanoTime();
        java.nio.file.Path file = java.nio.file.Paths.get(
                System.getProperty("user.home"), ".glados", "knowledge", "catalog-" + fingerprint + ".json");
        java.nio.file.Files.createDirectories(file.getParent());
        String oldFormatJson = "{\"schemaVersion\":1,\"entries\":[" +
                "{\"kbId\":\"legacy-kb\",\"physicalName\":\"phys_legacy_kb\",\"namespace\":null,\"dimension\":768}" +
                "]}";
        java.nio.file.Files.writeString(file, oldFormatJson);

        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);

        assertTrue(catalog.contains("legacy-kb"));
        assertTrue(catalog.documents("legacy-kb").isEmpty());
    }

    @Test
    @DisplayName("T-10 同 title 二次登记只保留 1 条，chunkCount 使用新值")
    void mergeDocuments_OverwritesSameTitle() {
        String fingerprint = "fp-docs-merge-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        catalog.register(new StoreCollection("kb1", "phys_kb1", null, 768));

        catalog.mergeDocuments("kb1", List.of(
                new KnowledgeBaseCatalog.DocumentEntry("同名文档", 2, 100L)));
        catalog.mergeDocuments("kb1", List.of(
                new KnowledgeBaseCatalog.DocumentEntry("同名文档", 5, 200L)));

        List<KnowledgeBaseCatalog.DocumentEntry> documents = catalog.documents("kb1");
        assertEquals(1, documents.size());
        assertEquals("同名文档", documents.get(0).title());
        assertEquals(5, documents.get(0).chunkCount());
        assertEquals(200L, documents.get(0).ingestedAt());
    }

    @Test
    @DisplayName("KB-07 同一 sourceKey 重命名后只保留新标题，不残留旧标题")
    void mergeDocuments_ReplacesSameSourceKeyAfterRename() {
        String fingerprint = "fp-docs-sourcekey-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        catalog.register(new StoreCollection("kb1", "phys_kb1", null, 768));

        catalog.mergeDocuments("kb1", List.of(
                new KnowledgeBaseCatalog.DocumentEntry("旧标题", 2, 100L, "url:https://x/doc")));
        catalog.mergeDocuments("kb1", List.of(
                new KnowledgeBaseCatalog.DocumentEntry("新标题", 3, 200L, "url:https://x/doc")));

        List<KnowledgeBaseCatalog.DocumentEntry> documents = catalog.documents("kb1");
        assertEquals(1, documents.size(), "同一来源重命名后不应残留旧条目");
        assertEquals("新标题", documents.get(0).title());
        assertEquals(3, documents.get(0).chunkCount());
        assertEquals("url:https://x/doc", documents.get(0).sourceKey());

        KnowledgeBaseCatalog reloaded = new KnowledgeBaseCatalog(fingerprint);
        assertEquals("新标题", reloaded.documents("kb1").get(0).title(), "sourceKey 应随 catalog 落盘");
    }

    @Test
    @DisplayName("KB-07 无 sourceKey 的旧条目在同标题升级时被 sourceKey 条目替换")
    void mergeDocuments_LegacyTitleEntryIsReplacedBySourceKey() {
        String fingerprint = "fp-docs-legacy-source-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        catalog.register(new StoreCollection("kb1", "phys_kb1", null, 768));
        catalog.mergeDocuments("kb1", List.of(
                new KnowledgeBaseCatalog.DocumentEntry("同一标题", 1, 100L, null)));

        catalog.mergeDocuments("kb1", List.of(
                new KnowledgeBaseCatalog.DocumentEntry("同一标题", 2, 200L, "path:/tmp/doc.md")));

        List<KnowledgeBaseCatalog.DocumentEntry> documents = catalog.documents("kb1");
        assertEquals(1, documents.size(), "旧标题键不应与新 sourceKey 条目并存");
        assertEquals("path:/tmp/doc.md", documents.get(0).sourceKey());
    }

    @Test
    @DisplayName("T-11 文档清单不再按条数淘汰：登记 1000 条全部保留，且顺序不丢")
    void mergeDocuments_RetainsAllDocumentsBeyondLegacyLimit() {
        String fingerprint = "fp-docs-retain-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        catalog.register(new StoreCollection("kb1", "phys_kb1", null, 768));

        // 先来 201 条（旧实现的淘汰阈值），再来 1000 条——旧实现会把最早的条目悄悄删掉，
        // 而向量库里的数据还在，用户看到的目录与真实内容对不上。
        List<KnowledgeBaseCatalog.DocumentEntry> firstBatch = new ArrayList<>();
        for (int i = 0; i <= 200; i++) {
            firstBatch.add(new KnowledgeBaseCatalog.DocumentEntry("doc-" + i, 1, i));
        }
        catalog.mergeDocuments("kb1", firstBatch);

        List<KnowledgeBaseCatalog.DocumentEntry> secondBatch = new ArrayList<>();
        for (int i = 201; i < 1000; i++) {
            secondBatch.add(new KnowledgeBaseCatalog.DocumentEntry("doc-" + i, 1, i));
        }
        catalog.mergeDocuments("kb1", secondBatch);

        assertEquals(1000, catalog.documents("kb1").size(), "超过 200 条后不应再淘汰任何文档");

        // 落盘后重开：条数与首次登记顺序都必须完整保留。
        KnowledgeBaseCatalog reloaded = new KnowledgeBaseCatalog(fingerprint);
        List<KnowledgeBaseCatalog.DocumentEntry> documents = reloaded.documents("kb1");
        assertEquals(1000, documents.size(), "文档清单应完整落盘");
        for (int i = 0; i < 1000; i++) {
            assertEquals("doc-" + i, documents.get(i).title(), "第 " + i + " 条应按首次登记顺序保留");
        }
    }

    @Test
    @DisplayName("T-12 register() 更新物理字段时文档清单不丢")
    void register_KeepsDocuments() {
        String fingerprint = "fp-docs-register-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        catalog.register(new StoreCollection("kb1", "phys_old", null, 768));
        catalog.mergeDocuments("kb1", List.of(
                new KnowledgeBaseCatalog.DocumentEntry("保留文档", 2, 100L)));

        catalog.register(new StoreCollection("kb1", "phys_new", null, 512));

        assertEquals("phys_new", catalog.get("kb1").physicalName());
        assertEquals(1, catalog.documents("kb1").size());
        assertEquals("保留文档", catalog.documents("kb1").get(0).title());
    }

    @Test
    @DisplayName("T-13 remove() 后文档清单为空")
    void remove_ClearsDocuments() {
        String fingerprint = "fp-docs-remove-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        catalog.register(new StoreCollection("kb1", "phys_kb1", null, 768));
        catalog.mergeDocuments("kb1", List.of(
                new KnowledgeBaseCatalog.DocumentEntry("待删除文档", 1, 100L)));

        catalog.remove("kb1");

        assertTrue(catalog.documents("kb1").isEmpty());
        assertTrue(new KnowledgeBaseCatalog(fingerprint).documents("kb1").isEmpty());
    }

    @Test
    @DisplayName("T-14 文档身份：documentId 优先作为合并键，findDocument/removeDocumentById 按同一优先级命中")
    void documentIdentity_DrivesMergeLookupAndRemoval() {
        String fingerprint = "fp-docs-identity-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        catalog.register(new StoreCollection("kb1", "phys_kb1", null, 768));

        catalog.mergeDocuments("kb1", List.of(new KnowledgeBaseCatalog.DocumentEntry(
                "doc_aaa", "sc_1", "docs/a.md", "旧标题", 2, 100L, "doc:doc_aaa", "hash1", 1)));
        // 同一 documentId 重命名 + 改路径：仍应只保留一条，且是新值。
        catalog.mergeDocuments("kb1", List.of(new KnowledgeBaseCatalog.DocumentEntry(
                "doc_aaa", "sc_1", "docs/a.md", "新标题", 3, 200L, "doc:doc_aaa", "hash2", 1)));

        List<KnowledgeBaseCatalog.DocumentEntry> documents = catalog.documents("kb1");
        assertEquals(1, documents.size(), "同一 documentId 应覆盖而不是新增");
        assertEquals("新标题", documents.get(0).title());
        assertEquals(3, documents.get(0).chunkCount());
        assertEquals(1, documents.get(0).identityVersion());
        assertEquals("docs/a.md", documents.get(0).relativePath());
        assertEquals("hash2", documents.get(0).contentHash());

        assertEquals("新标题", catalog.findDocument("kb1", "doc_aaa").title(), "documentId 命中");
        assertEquals("新标题", catalog.findDocument("kb1", "doc:doc_aaa").title(), "sourceKey 命中");
        assertEquals("新标题", catalog.findDocument("kb1", "新标题").title(), "标题命中");
        assertNull(catalog.findDocument("kb1", "不存在"));

        assertEquals(1, catalog.documentCount("kb1"));
        assertEquals(3L, catalog.localChunkCount("kb1"));

        assertTrue(catalog.removeDocumentById("kb1", "doc_aaa"));
        assertTrue(catalog.documents("kb1").isEmpty());
        assertFalse(catalog.removeDocumentById("kb1", "doc_aaa"), "已删除的键再删应返回 false");
    }

    @Test
    @DisplayName("T-15 documentsPage: offset/limit 收敛，query 与 scopeId 过滤，total 为过滤后总数")
    void documentsPage_FiltersAndClamps() {
        String fingerprint = "fp-docs-page-" + System.nanoTime();
        KnowledgeBaseCatalog catalog = new KnowledgeBaseCatalog(fingerprint);
        catalog.register(new StoreCollection("kb1", "phys_kb1", null, 768));

        List<KnowledgeBaseCatalog.DocumentEntry> entries = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            entries.add(new KnowledgeBaseCatalog.DocumentEntry(
                    "doc_" + i, i % 2 == 0 ? "sc_1" : "sc_2", "dir/doc-" + i + ".md",
                    "标题" + i, 1, i, "doc:doc_" + i, null, 1));
        }
        catalog.mergeDocuments("kb1", entries);

        // 不传过滤：total 是过滤后总数，本页条数受 limit 限制。
        KnowledgeBaseCatalog.DocumentPage firstPage = catalog.documentsPage("kb1", 0, 3, null, null);
        assertEquals(10, firstPage.total());
        assertEquals(3, firstPage.documents().size());
        assertEquals("标题0", firstPage.documents().get(0).title());

        // 负数 offset 收敛为 0；limit <= 0 用默认 50。
        assertEquals(10, catalog.documentsPage("kb1", -5, 0, null, null).documents().size());

        // limit 上限 200：一次要 1000 条也只给 200（这里只有 10 条，验证的是不抛错且不越界）。
        assertEquals(10, catalog.documentsPage("kb1", 0, 1000, null, null).documents().size());

        // offset 超出范围：空页但 total 仍是过滤后总数。
        KnowledgeBaseCatalog.DocumentPage beyond = catalog.documentsPage("kb1", 99, 10, null, null);
        assertTrue(beyond.documents().isEmpty());
        assertEquals(10, beyond.total());

        // 关键词大小写不敏感地匹配标题或相对路径。
        assertEquals(10, catalog.documentsPage("kb1", 0, 50, "DOC-", null).total());
        assertEquals(1, catalog.documentsPage("kb1", 0, 50, "标题7", null).total());

        // scopeId 过滤。
        KnowledgeBaseCatalog.DocumentPage scoped = catalog.documentsPage("kb1", 0, 50, null, "sc_2");
        assertEquals(5, scoped.total());
        assertTrue(scoped.documents().stream().allMatch(d -> "sc_2".equals(d.scopeId())));
    }

    // ==================== 测试替身 ====================

    /** 支持/不支持 discover 的假适配器，驱动 ensureBackfilled 的各条分支。 */
    private static class FakeDiscoverAdapter implements VectorStoreAdapter {
        final boolean discoverSupported;
        boolean listCollectionsCalled = false;
        final List<String> physicalNames = new ArrayList<>();
        final Map<String, VectorRecord> sentinelByPhysicalName = new java.util.HashMap<>();
        final Map<String, String> legacyKbIdByPhysicalName = new java.util.HashMap<>();
        final Map<String, Integer> dimensionByPhysicalName = new java.util.HashMap<>();
        final Set<String> failFetchFor = new java.util.HashSet<>();
        final List<VectorRecord> upserted = new ArrayList<>();

        FakeDiscoverAdapter(boolean discoverSupported) {
            this.discoverSupported = discoverSupported;
        }

        @Override
        public VectorStoreCapabilities capabilities() {
            return new VectorStoreCapabilities(IdKind.UUID, Layout.COLLECTION_PER_KB, NamingRule.lenient(),
                    true, discoverSupported, true, Set.of(FilterOp.EQ), true, 100, 100, 65536);
        }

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
        public void upsert(StoreCollection collection, List<VectorRecord> batch) {
            upserted.addAll(batch);
        }

        @Override
        public void delete(StoreCollection collection, Collection<String> docIds) {}

        @Override
        public void drop(StoreCollection collection) {}

        @Override
        public List<VectorHit> search(StoreCollection collection, float[] query, int topK, VectorFilter filter) {
            return List.of();
        }

        @Override
        public OptionalLong count(StoreCollection collection) { return OptionalLong.of(0); }

        @Override
        public Optional<VectorRecord> fetch(StoreCollection collection, String docId) throws KnowledgeBaseException {
            String physicalName = collection.physicalName();
            if (failFetchFor.contains(physicalName)) {
                throw new KnowledgeBaseException("probe_failed", "模拟探测失败", true);
            }
            return Optional.ofNullable(sentinelByPhysicalName.get(physicalName));
        }

        @Override
        public void scroll(StoreCollection collection, int batch, Consumer<List<VectorRecord>> onBatch) {}

        @Override
        public List<String> listCollections() {
            listCollectionsCalled = true;
            return physicalNames;
        }

        @Override
        public Optional<String> legacyKbId(String physicalName) {
            return Optional.ofNullable(legacyKbIdByPhysicalName.get(physicalName));
        }

        @Override
        public OptionalInt dimensionOf(String physicalName) {
            Integer dim = dimensionByPhysicalName.get(physicalName);
            return dim == null ? OptionalInt.empty() : OptionalInt.of(dim);
        }

        @Override
        public void close() {}
    }
}
