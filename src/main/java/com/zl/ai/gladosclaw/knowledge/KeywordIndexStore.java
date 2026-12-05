package com.zl.ai.gladosclaw.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapter;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 关键词倒排索引的本地持久化外壳（§4.5）：每个知识库一份 JSON Lines 文件
 * {@code ~/.glados/knowledge/<fingerprint>/<hex8(kbId)>.kwi}，一行一条
 * {@code {docId,text,metadata}} 记录。
 *
 * <p>生命周期：</p>
 * <ul>
 *   <li>入库（ingest）时<b>同步</b>写本地索引（含元数据）——与向量库写入在同一次请求内
 *       完成，不是"最终一致"的后台任务，保证索引立刻可用于混合检索；</li>
 *   <li>删除（delete）时<b>同步</b>从本地索引移除；</li>
 *   <li>首次访问某知识库且本地索引文件不存在时，若适配器支持 scroll，后台异步从向量库
 *       全量拉取重建；不支持 scroll 的适配器（能力声明 {@code scroll=false}）直接降级为
 *       纯向量检索，不抛异常、不阻塞当前请求。</li>
 * </ul>
 */
public class KeywordIndexStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("knowledge");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String fingerprint;
    private final Map<String, KeywordIndex> indexes = new ConcurrentHashMap<>();
    /** docId -> metadata：供混合检索给仅命中关键词索引的结果补全元数据（原 metadataByDocId）。 */
    private final Map<String, Map<String, Map<String, String>>> metadataByKbAndDoc = new ConcurrentHashMap<>();
    private final Map<String, RebuildState> rebuildState = new ConcurrentHashMap<>();
    private final ExecutorService rebuildExecutor =
            Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "kb-keyword-rebuild");
                t.setDaemon(true);
                return t;
            });

    private enum RebuildState { NOT_STARTED, IN_PROGRESS, DONE, UNAVAILABLE }

    public KeywordIndexStore(String fingerprint) {
        this.fingerprint = fingerprint;
    }

    private Path fileFor(String kbId) {
        return Paths.get(System.getProperty("user.home"), ".glados", "knowledge", fingerprint,
                KnowledgeBaseCatalog.hex8(kbId) + ".kwi");
    }

    private Path backupFileFor(String kbId) {
        return fileFor(kbId).resolveSibling(fileFor(kbId).getFileName() + ".bak");
    }

    /**
     * 该知识库索引文件的落盘位置。切库时本地轨的知识库需要把文件搬到新分区，
     * 因此必须让 {@code KnowledgeBaseService} 能拿到真实路径，而不是自己再拼一遍。
     */
    Path pathFor(String kbId) {
        return fileFor(kbId);
    }

    public KeywordIndex indexFor(String kbId) {
        return indexes.computeIfAbsent(kbId, k -> loadFromDisk(k));
    }

    private KeywordIndex loadFromDisk(String kbId) {
        KeywordIndex index = new KeywordIndex();
        Path file = fileFor(kbId);
        Path backup = backupFileFor(kbId);
        boolean primaryMissing = !Files.exists(file) && Files.exists(backup);
        Path source = Files.exists(file) ? file : backup;
        if (!Files.exists(source)) return index;
        boolean malformed = false;
        try (BufferedReader reader = Files.newBufferedReader(source, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    Record record = MAPPER.readValue(line, Record.class);
                    index.index(record.docId(), record.text());
                    if (record.metadata() != null && !record.metadata().isEmpty()) {
                        metadataFor(kbId).put(record.docId(), record.metadata());
                    }
                } catch (IOException malformedLine) {
                    malformed = true;
                    // 单行损坏不放弃整份索引：跳过该行，其余行照常重建。
                    logger.warn("关键词索引文件存在损坏行，已跳过", Map.of("kbId", kbId));
                }
            }
        } catch (IOException e) {
            logger.warn("关键词索引文件读取失败，按空索引继续", Map.of(
                    "kbId", kbId, "error", e.getMessage() == null ? "" : e.getMessage()));
        }
        if (malformed && source.equals(file) && Files.exists(backup)) {
            // Prefer the last complete snapshot when the current append file is damaged.
            return loadFromDiskBackup(kbId);
        }
        if (primaryMissing && !source.equals(file)) {
            restorePrimaryFromBackup(file, backup);
        }
        return index;
    }

    private KeywordIndex loadFromDiskBackup(String kbId) {
        Path file = fileFor(kbId);
        Path backup = backupFileFor(kbId);
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".corrupt"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // Keep trying the backup even if the damaged file cannot be renamed.
        }
        metadataFor(kbId).clear();
        KeywordIndex restored = new KeywordIndex();
        try (BufferedReader reader = Files.newBufferedReader(backup, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    Record record = MAPPER.readValue(line, Record.class);
                    restored.index(record.docId(), record.text());
                    if (record.metadata() != null && !record.metadata().isEmpty()) {
                        metadataFor(kbId).put(record.docId(), record.metadata());
                    }
                } catch (IOException ignored) {
                    logger.warn("关键词索引备份也存在损坏行，已跳过", Map.of("kbId", kbId));
                }
            }
        } catch (IOException e) {
            logger.warn("关键词索引备份读取失败，按空索引继续", Map.of("kbId", kbId));
        }
        restorePrimaryFromBackup(file, backup);
        return restored;
    }

    private void restorePrimaryFromBackup(Path file, Path backup) {
        try {
            Files.copy(backup, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            logger.warn("关键词索引备份恢复主文件失败", Map.of(
                    "file", file.toString(), "error", e.getMessage() == null ? "" : e.getMessage()));
        }
    }

    private Map<String, Map<String, String>> metadataFor(String kbId) {
        return metadataByKbAndDoc.computeIfAbsent(kbId, k -> new ConcurrentHashMap<>());
    }

    public Map<String, String> metadataOf(String kbId, String docId) {
        // 先确保磁盘索引已懒加载：metadata 与索引在同一次 loadFromDisk 中恢复。
        indexFor(kbId);
        return metadataFor(kbId).getOrDefault(docId, Map.of());
    }

    /** 入库同步写：内存索引 + 追加落盘（含元数据），与向量库写入在同一次请求内完成。 */
    public synchronized void put(String kbId, String docId, String text, Map<String, String> metadata) {
        indexFor(kbId).index(docId, text);
        if (metadata != null && !metadata.isEmpty()) {
            metadataFor(kbId).put(docId, metadata);
        }
        appendRecord(kbId, new Record(docId, text, metadata == null ? Map.of() : metadata));
    }

    /** 删除同步：内存索引 + 重写落盘文件（JSON Lines 不支持原地删行，整份重写）。 */
    public synchronized void delete(String kbId, String docId) {
        KeywordIndex index = indexFor(kbId);
        index.remove(docId);
        metadataFor(kbId).remove(docId);
        rewriteFile(kbId, index);
    }

    /**
     * 按 metadata 精确匹配枚举 docId（例如 {@code sourceKey} 定位同一来源的全部分段）。
     * 返回按 docId 排序的稳定顺序，便于日志/测试复现；没有命中时返回空列表。
     */
    public List<String> docIdsByMetadata(String kbId, String key, String value) {
        if (kbId == null || key == null || value == null) {
            return List.of();
        }
        List<String> matched = new ArrayList<>();
        for (String docId : indexFor(kbId).docIds()) {
            Map<String, String> metadata = metadataOf(kbId, docId);
            if (value.equals(metadata.get(key))) {
                matched.add(docId);
            }
        }
        matched.sort(Comparator.naturalOrder());
        return List.copyOf(matched);
    }

    /**
     * 批量删除：内存索引 + metadata 一次性移除，落盘文件只重写一次。
     * 逐条调用 {@link #delete(String, String)} 会触发 N 次整份文件重写（O(n²)），
     * 同一来源的多分段清理必须走这里。
     */
    public synchronized void deleteAll(String kbId, Collection<String> docIds) {
        if (kbId == null || docIds == null || docIds.isEmpty()) {
            return;
        }
        KeywordIndex index = indexFor(kbId);
        Map<String, Map<String, String>> metadata = metadataFor(kbId);
        boolean changed = false;
        for (String docId : docIds) {
            if (docId == null) continue;
            index.remove(docId);
            metadata.remove(docId);
            changed = true;
        }
        if (changed) {
            rewriteFile(kbId, index);
        }
    }

    public synchronized void drop(String kbId) {
        indexes.remove(kbId);
        metadataByKbAndDoc.remove(kbId);
        rebuildState.remove(kbId);
        try {
            Files.deleteIfExists(fileFor(kbId));
            Files.deleteIfExists(backupFileFor(kbId));
        } catch (IOException e) {
            logger.warn("关键词索引文件删除失败", Map.of("kbId", kbId));
        }
    }

    private void appendRecord(String kbId, Record record) {
        Path file = fileFor(kbId);
        try {
            Files.createDirectories(file.getParent());
            String line = MAPPER.writeValueAsString(record) + System.lineSeparator();
            try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                writer.write(line);
            }
            Files.copy(file, backupFileFor(kbId), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            logger.error("关键词索引追加写入失败", Map.of(
                    "kbId", kbId, "error", e.getMessage() == null ? "" : e.getMessage()));
        }
    }

    /** 包级可见：测试可覆盖以验证 {@link #deleteAll} 只重写一次。 */
    void rewriteFile(String kbId, KeywordIndex index) {
        Path file = fileFor(kbId);
        try {
            Files.createDirectories(file.getParent());
            StringBuilder sb = new StringBuilder();
            for (String docId : index.docIds()) {
                Record record = new Record(docId, index.text(docId), metadataOf(kbId, docId));
                sb.append(MAPPER.writeValueAsString(record)).append(System.lineSeparator());
            }
            com.zl.ai.gladosclaw.util.AtomicJsonStore.write(file, sb.toString());
            Files.copy(file, backupFileFor(kbId), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            logger.error("关键词索引重写失败", Map.of(
                    "kbId", kbId, "error", e.getMessage() == null ? "" : e.getMessage()));
        }
    }

    /**
     * 确保某知识库的关键词索引"可用"：本地文件存在则已经在 {@link #indexFor} 懒加载时完成；
     * 本地缺失时，若适配器支持 scroll，后台异步从向量库全量重建一次（§4.5）；不支持则
     * 永久标记降级，当次及后续请求都走纯向量检索，不重复尝试。
     */
    public void ensureRebuiltIfMissing(String kbId, StoreCollection collection, VectorStoreAdapter adapter) {
        if (Files.exists(fileFor(kbId))) {
            rebuildState.putIfAbsent(kbId, RebuildState.DONE);
            return;
        }
        if (rebuildState.putIfAbsent(kbId, RebuildState.IN_PROGRESS) != null) {
            return;
        }
        if (!adapter.capabilities().scroll()) {
            rebuildState.put(kbId, RebuildState.UNAVAILABLE);
            return;
        }
        rebuildExecutor.submit(() -> rebuildInBackground(kbId, collection, adapter));
    }

    private void rebuildInBackground(String kbId, StoreCollection collection, VectorStoreAdapter adapter) {
        try {
            adapter.scroll(collection, 200, batch -> {
                for (VectorRecord record : batch) {
                    if (KnowledgeBaseCatalog.SENTINEL_DOC_ID.equals(record.docId())) continue;
                    put(kbId, record.docId(), record.text(), record.metadata());
                }
            });
            rebuildState.put(kbId, RebuildState.DONE);
        } catch (KnowledgeBaseException | RuntimeException e) {
            // 重建失败：降级为纯向量检索，不重试风暴——下次进程重启/本地文件被清理后会再尝试。
            // 捕获范围放宽到 RuntimeException（不止 KnowledgeBaseException）——切库场景下旧
            // 适配器可能在后台重建进行中被关闭，抛出的往往是未受检异常；窄捕获会让这类异常
            // 逃出异步任务，state 永久卡在 IN_PROGRESS，之后每次请求都会误判"重建仍在进行"。
            rebuildState.put(kbId, RebuildState.UNAVAILABLE);
            logger.warn("关键词索引后台重建失败，降级为纯向量检索", Map.of(
                    "kbId", kbId, "error", e.getMessage() == null ? "" : e.getMessage()));
        }
    }

    /** 清空内存态（切库场景）；不删盘上旧库文件——旧 fingerprint 分区天然不会再被读到。 */
    public void clearMemory() {
        indexes.clear();
        metadataByKbAndDoc.clear();
        rebuildState.clear();
    }

    private record Record(String docId, String text, Map<String, String> metadata) {
        Record() { this(null, null, Map.of()); }
    }
}
