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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link KeywordIndexStore} 单测：跨实例落盘持久化、delete/drop、损坏行容错、
 * scroll 后台重建（含 A4 的 RuntimeException 容错）、scroll=false 时的降级。
 */
@DisplayName("KeywordIndexStore 测试")
class KeywordIndexStoreTest {

    private Path fileFor(String fingerprint, String kbId) {
        return Paths.get(System.getProperty("user.home"), ".glados", "knowledge", fingerprint,
                KnowledgeBaseCatalog.hex8(kbId) + ".kwi");
    }

    /**
     * 手写有上限的轮询，替代 awaitility（项目不引入该依赖）：最多等待 5 秒，
     * 每 20ms 检查一次条件，超时则 fail，绝不无限等待。
     */
    private static void awaitAtMost5s(BooleanSupplier condition, String timeoutMessage) {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("等待过程中被中断: " + timeoutMessage);
            }
        }
        fail("等待超时（5秒）: " + timeoutMessage);
    }

    @Test
    @DisplayName("put: 同步落盘，新实例重新加载后仍可检索到")
    void put_PersistsAcrossInstances() {
        String fingerprint = "fp-kwi-persist-" + System.nanoTime();
        KeywordIndexStore store = new KeywordIndexStore(fingerprint);
        store.put("kb1", "doc1", "apple banana", Map.of("title", "水果"));

        KeywordIndexStore reloaded = new KeywordIndexStore(fingerprint);
        List<Map.Entry<String, Double>> hits = reloaded.indexFor("kb1").search("apple", 5);

        assertEquals(1, hits.size());
        assertEquals("doc1", hits.get(0).getKey());
        assertEquals("水果", reloaded.metadataOf("kb1", "doc1").get("title"));
    }

    @Test
    @DisplayName("delete: 同步从内存与落盘文件移除，重新加载后检索不到")
    void delete_RemovesFromDiskAndMemory() {
        String fingerprint = "fp-kwi-delete-" + System.nanoTime();
        KeywordIndexStore store = new KeywordIndexStore(fingerprint);
        store.put("kb1", "doc1", "apple banana", Map.of());
        store.put("kb1", "doc2", "cherry date", Map.of());

        store.delete("kb1", "doc1");

        assertTrue(store.indexFor("kb1").search("apple", 5).isEmpty());

        KeywordIndexStore reloaded = new KeywordIndexStore(fingerprint);
        assertTrue(reloaded.indexFor("kb1").search("apple", 5).isEmpty());
        assertFalse(reloaded.indexFor("kb1").search("cherry", 5).isEmpty());
    }

    @Test
    @DisplayName("drop: 删除整份索引文件，重新加载后是空索引")
    void drop_DeletesIndexFile() {
        String fingerprint = "fp-kwi-drop-" + System.nanoTime();
        KeywordIndexStore store = new KeywordIndexStore(fingerprint);
        store.put("kb1", "doc1", "apple banana", Map.of());

        store.drop("kb1");

        assertFalse(Files.exists(fileFor(fingerprint, "kb1")));
        assertFalse(Files.exists(fileFor(fingerprint, "kb1").resolveSibling(
                fileFor(fingerprint, "kb1").getFileName() + ".bak")));
        KeywordIndexStore reloaded = new KeywordIndexStore(fingerprint);
        assertTrue(reloaded.indexFor("kb1").docIds().isEmpty());
    }

    @Test
    @DisplayName("主索引文件被删除时从 .bak 恢复并自愈主文件")
    void loadFromDisk_RestoresMissingPrimaryFromBackup() throws IOException {
        String fingerprint = "fp-kwi-backup-" + System.nanoTime();
        Path file = fileFor(fingerprint, "kb1");
        KeywordIndexStore store = new KeywordIndexStore(fingerprint);
        store.put("kb1", "doc1", "backup content", Map.of("title", "备份"));
        Files.delete(file);
        assertFalse(Files.exists(file));

        KeywordIndexStore reloaded = new KeywordIndexStore(fingerprint);
        assertEquals(List.of("doc1"), reloaded.indexFor("kb1").docIds().stream().toList());
        assertEquals("备份", reloaded.metadataOf("kb1", "doc1").get("title"));
        assertTrue(Files.exists(file), "读取备份后应恢复主索引文件，避免每次启动重复降级");
    }

    @Test
    @DisplayName("主索引出现损坏行时回退到完整 .bak 快照")
    void loadFromDisk_RollsBackDamagedPrimaryToBackup() throws IOException {
        String fingerprint = "fp-kwi-backup-corrupt-" + System.nanoTime();
        Path file = fileFor(fingerprint, "kb1");
        KeywordIndexStore store = new KeywordIndexStore(fingerprint);
        store.put("kb1", "doc1", "stable content", Map.of("title", "稳定"));
        Files.writeString(file, "{broken-json}\n", StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);

        KeywordIndexStore reloaded = new KeywordIndexStore(fingerprint);
        assertEquals(1, reloaded.indexFor("kb1").search("stable", 5).size());
        assertEquals("稳定", reloaded.metadataOf("kb1", "doc1").get("title"));
        assertEquals(List.of("doc1"), reloaded.indexFor("kb1").docIds().stream().toList());
    }

    @Test
    @DisplayName("loadFromDisk: 单行损坏不放弃整份索引，其余行照常可用")
    void loadFromDisk_SkipsCorruptedLines() throws IOException {
        String fingerprint = "fp-kwi-corrupt-" + System.nanoTime();
        Path file = fileFor(fingerprint, "kb1");
        Files.createDirectories(file.getParent());
        String goodLine = "{\"docId\":\"doc1\",\"text\":\"apple banana\",\"metadata\":{}}";
        try (var writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            writer.write("{this is not valid json at all");
            writer.write(System.lineSeparator());
            writer.write(goodLine);
            writer.write(System.lineSeparator());
        }

        KeywordIndexStore store = new KeywordIndexStore(fingerprint);
        List<Map.Entry<String, Double>> hits = store.indexFor("kb1").search("apple", 5);

        assertEquals(1, hits.size());
        assertEquals("doc1", hits.get(0).getKey());
    }

    @Test
    @DisplayName("ensureRebuiltIfMissing: 本地文件缺失且适配器支持 scroll 时后台全量重建")
    void ensureRebuiltIfMissing_RebuildsFromScrollWhenFileMissing() {
        String fingerprint = "fp-kwi-rebuild-" + System.nanoTime();
        KeywordIndexStore store = new KeywordIndexStore(fingerprint);
        StoreCollection collection = new StoreCollection("kb1", "phys_kb1", null, 3);

        FakeScrollAdapter adapter = new FakeScrollAdapter(true, false);
        adapter.records.add(new VectorRecord("kb1", "doc1", new float[]{1f}, Map.of(), "apple banana"));
        adapter.records.add(new VectorRecord("kb1", KnowledgeBaseCatalog.SENTINEL_DOC_ID,
                new float[]{1f}, Map.of("_kbId", "kb1"), ""));

        store.ensureRebuiltIfMissing("kb1", collection, adapter);

        awaitAtMost5s(() -> !store.indexFor("kb1").search("apple", 5).isEmpty(),
                "后台重建未在超时前完成");

        List<Map.Entry<String, Double>> hits = store.indexFor("kb1").search("apple", 5);
        assertEquals(1, hits.size());
        assertEquals("doc1", hits.get(0).getKey());
        // 哨兵记录不应被当成普通文档写入关键词索引
        assertTrue(store.indexFor("kb1").search(KnowledgeBaseCatalog.SENTINEL_DOC_ID, 5).isEmpty());
    }

    @Test
    @DisplayName("ensureRebuiltIfMissing: 适配器不支持 scroll 时直接降级，不阻塞也不抛异常")
    void ensureRebuiltIfMissing_DegradesWhenScrollUnsupported() {
        String fingerprint = "fp-kwi-noscroll-" + System.nanoTime();
        KeywordIndexStore store = new KeywordIndexStore(fingerprint);
        StoreCollection collection = new StoreCollection("kb1", "phys_kb1", null, 3);

        FakeScrollAdapter adapter = new FakeScrollAdapter(false, false);
        assertDoesNotThrow(() -> store.ensureRebuiltIfMissing("kb1", collection, adapter));
        assertTrue(store.indexFor("kb1").docIds().isEmpty());
    }

    @Test
    @DisplayName("A4: 后台重建抛未受检异常（而非 KnowledgeBaseException）时不会永久卡在 IN_PROGRESS")
    void ensureRebuiltIfMissing_RecoversFromRuntimeExceptionDuringRebuild() {
        String fingerprint = "fp-kwi-runtime-fail-" + System.nanoTime();
        KeywordIndexStore store = new KeywordIndexStore(fingerprint);
        StoreCollection collection = new StoreCollection("kb1", "phys_kb1", null, 3);

        // 模拟切库场景：旧适配器在后台重建进行中被关闭，scroll 内部抛未受检异常
        // （例如连接池已关闭产生的 IllegalStateException），不是声明的 KnowledgeBaseException。
        FakeScrollAdapter adapter = new FakeScrollAdapter(true, true);

        store.ensureRebuiltIfMissing("kb1", collection, adapter);

        // 重建失败应该很快把状态降级为"不可用"，而不是永久挂在 IN_PROGRESS——
        // 用“再调用一次 ensureRebuiltIfMissing 不会抛异常、不会挂起”来间接验证状态已经跳出。
        awaitAtMost5s(() -> {
            try {
                store.ensureRebuiltIfMissing("kb1", collection, adapter);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }, "重建失败后状态未能从 IN_PROGRESS 跳出");
        assertDoesNotThrow(() -> store.ensureRebuiltIfMissing("kb1", collection, adapter));
    }

    @Test
    @DisplayName("docIdsByMetadata: 按 metadata 精确匹配并返回稳定排序")
    void docIdsByMetadata_ReturnsStableMatches() {
        String fingerprint = "fp-kwi-by-metadata-" + System.nanoTime();
        KeywordIndexStore store = new KeywordIndexStore(fingerprint);
        store.put("kb1", "doc-b", "banana", Map.of("sourceKey", "source:same"));
        store.put("kb1", "doc-a", "apple", Map.of("sourceKey", "source:same"));
        store.put("kb1", "doc-c", "cherry", Map.of("sourceKey", "source:other"));

        assertEquals(List.of("doc-a", "doc-b"),
                store.docIdsByMetadata("kb1", "sourceKey", "source:same"));
        assertEquals(List.of("doc-c"),
                store.docIdsByMetadata("kb1", "sourceKey", "source:other"));
        assertTrue(store.docIdsByMetadata("kb1", "sourceKey", "source:missing").isEmpty());
        assertTrue(store.docIdsByMetadata("kb1", "missing-key", "x").isEmpty());
    }

    @Test
    @DisplayName("deleteAll: 内存与落盘一次性清理，只重写一次文件且可重新加载")
    void deleteAll_RemovesAllAndRewritesOnce() {
        String fingerprint = "fp-kwi-delete-all-" + System.nanoTime();
        CountingStore store = new CountingStore(fingerprint);
        store.put("kb1", "doc-a", "apple", Map.of("sourceKey", "source:same"));
        store.put("kb1", "doc-b", "banana", Map.of("sourceKey", "source:same"));
        store.put("kb1", "doc-c", "cherry", Map.of("sourceKey", "source:other"));
        store.rewrites = 0;

        store.deleteAll("kb1", List.of("doc-a", "doc-b"));

        assertEquals(1, store.rewrites, "批量删除应只重写一次索引文件");
        assertTrue(store.indexFor("kb1").search("apple", 5).isEmpty());
        assertTrue(store.indexFor("kb1").search("banana", 5).isEmpty());

        KeywordIndexStore reloaded = new KeywordIndexStore(fingerprint);
        assertTrue(reloaded.indexFor("kb1").search("apple", 5).isEmpty());
        assertTrue(reloaded.indexFor("kb1").search("banana", 5).isEmpty());
        assertEquals(1, reloaded.indexFor("kb1").search("cherry", 5).size());
        assertTrue(reloaded.metadataOf("kb1", "doc-a").isEmpty());
        assertEquals("source:other", reloaded.metadataOf("kb1", "doc-c").get("sourceKey"));
    }

    // ==================== 测试替身 ====================

    /** 记录整份文件重写次数，用于验证 deleteAll 的 O(n) 行为。 */
    private static class CountingStore extends KeywordIndexStore {
        int rewrites;

        CountingStore(String fingerprint) {
            super(fingerprint);
        }

        @Override
        void rewriteFile(String kbId, KeywordIndex index) {
            rewrites++;
            super.rewriteFile(kbId, index);
        }
    }

    private static class FakeScrollAdapter implements VectorStoreAdapter {
        final boolean scrollSupported;
        final boolean throwRuntimeExceptionOnScroll;
        final List<VectorRecord> records = new java.util.ArrayList<>();

        FakeScrollAdapter(boolean scrollSupported, boolean throwRuntimeExceptionOnScroll) {
            this.scrollSupported = scrollSupported;
            this.throwRuntimeExceptionOnScroll = throwRuntimeExceptionOnScroll;
        }

        @Override
        public VectorStoreCapabilities capabilities() {
            return new VectorStoreCapabilities(IdKind.UUID, Layout.COLLECTION_PER_KB, NamingRule.lenient(),
                    scrollSupported, true, true, Set.of(FilterOp.EQ), true, 100, 100, 65536);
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
        public void upsert(StoreCollection collection, List<VectorRecord> batch) {}

        @Override
        public void delete(StoreCollection collection, Collection<String> docIds) {}

        @Override
        public void drop(StoreCollection collection) {}

        @Override
        public List<VectorHit> search(StoreCollection collection, float[] query, int topK, VectorFilter filter) {
            return List.of();
        }

        @Override
        public OptionalLong count(StoreCollection collection) { return OptionalLong.of(records.size()); }

        @Override
        public Optional<VectorRecord> fetch(StoreCollection collection, String docId) {
            return Optional.empty();
        }

        @Override
        public void scroll(StoreCollection collection, int batch, Consumer<List<VectorRecord>> onBatch)
                throws KnowledgeBaseException {
            if (throwRuntimeExceptionOnScroll) {
                // 故意用未受检异常——验证 A4 的 catch (KnowledgeBaseException | RuntimeException) 生效。
                throw new IllegalStateException("模拟适配器已被关闭");
            }
            onBatch.accept(records);
        }

        @Override
        public List<String> listCollections() { return List.of(); }

        @Override
        public void close() {}
    }
}
