package com.zl.ai.gladosclaw.knowledge;

import com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapter;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 索引同步检查器：比对 catalog 登记、向量库实际点、关键词索引三方是否一致。
 *
 * <p>只读实现，不修改任何数据。检查口径：</p>
 * <ul>
 *   <li>向量库里 {@code _docId} 是<b>分段级</b>的，同一文档的每个分段都不同，<b>不能</b>当作
 *       文档 ID（FR-D03 #4）；按<b>稳定来源身份</b>归组才能得到一个文档——优先分段 metadata
 *       的 {@code documentId}，其次旧链路的 {@code sourceKey}，都没有才退回 {@code title}
 *       并明确标注该条目为标题归组（FR-C02：同名文档不得按 title 混成一篇）；</li>
 *   <li>向量库里有一个 {@code __glados_kb_meta__} 哨兵点，统计时要排除；</li>
 *   <li>关键词索引按 docId 存记录，记录数与向量库分段数（去哨兵）比对。</li>
 * </ul>
 */
public class KnowledgeBaseSyncChecker {

    /** 向量库中的元数据哨兵点，不属于任何文档。 */
    static final String META_DOC_ID = KnowledgeBaseCatalog.SENTINEL_DOC_ID;

    /** scroll 单批条数。 */
    private static final int SCROLL_BATCH = 256;

    /** 无稳定身份的旧条目在问题详情里的提示：让用户知道这条是按标题归组的。 */
    static final String LEGACY_TITLE_HINT = "（旧数据无稳定来源身份，按标题归组）";

    private final KnowledgeBaseService service;

    public KnowledgeBaseSyncChecker(KnowledgeBaseService service) {
        this.service = service;
    }

    /** 执行一次全量检查。任何单个知识库出错都记录为该库的 CHECK_ERROR，不影响其他库。 */
    public SyncCheckResult check() {
        SyncCheckResult result = new SyncCheckResult(System.currentTimeMillis());
        if (service == null) {
            result.addIssue(new SyncCheckResult.Issue(
                    SyncCheckResult.IssueType.CHECK_ERROR, "-", "知识库服务未就绪，跳过检查"));
            result.setFinishedAt(System.currentTimeMillis());
            return result;
        }
        if (!service.isReady()) {
            result.addIssue(new SyncCheckResult.Issue(
                    SyncCheckResult.IssueType.CHECK_ERROR, "-", "知识库功能已关闭，跳过检查"));
            result.setFinishedAt(System.currentTimeMillis());
            return result;
        }

        List<String> kbIds;
        try {
            kbIds = service.listKnowledgeBaseIds();
        } catch (Exception e) {
            result.addIssue(new SyncCheckResult.Issue(
                    SyncCheckResult.IssueType.CHECK_ERROR, "-", "读取知识库列表失败：" + e.getMessage()));
            result.setFinishedAt(System.currentTimeMillis());
            return result;
        }

        boolean hasVectorBase = kbIds.stream().anyMatch(kbId -> !service.isLocal(kbId));
        if (!hasVectorBase) {
            // A local-only installation has no third side to compare. This is a healthy no-op,
            // rather than a configuration error shown to users.
            result.setFinishedAt(System.currentTimeMillis());
            return result;
        }
        if (!service.vectorReady()) {
            result.addIssue(new SyncCheckResult.Issue(
                    SyncCheckResult.IssueType.CHECK_ERROR, "-", "向量轨知识库存在，但向量库或 embedding 未就绪"));
            result.setFinishedAt(System.currentTimeMillis());
            return result;
        }

        for (String kbId : kbIds) {
            // 本地索引轨没有"向量库"这一侧，三方比对不适用；混在两轨里检查会全部误报成
            // MISSING_IN_STORE，把真正的向量不一致淹掉。
            if (service.isLocal(kbId)) {
                continue;
            }
            try {
                checkBase(kbId, result);
            } catch (Exception e) {
                result.addIssue(new SyncCheckResult.Issue(
                        SyncCheckResult.IssueType.CHECK_ERROR, kbId, "检查出错：" + e.getMessage()));
            }
        }

        result.setFinishedAt(System.currentTimeMillis());
        return result;
    }

    private void checkBase(String kbId, SyncCheckResult result) throws Exception {
        List<KnowledgeBaseCatalog.DocumentEntry> documents = service.documents(kbId);
        if (documents == null) documents = List.of();

        Map<String, Long> storeCounts = new HashMap<>();
        Map<String, StoreGroup> storeGroups = new HashMap<>();
        long storeTotal = 0L;

        VectorStoreAdapter adapter = null;
        StoreCollection collection = null;
        KeywordIndexStore indexStore = null;
        try {
            KnowledgeBaseService.SyncCheckSnapshot snapshot = service.snapshotForSyncCheck(kbId);
            collection = snapshot.collection();
            adapter = snapshot.adapter();
            indexStore = snapshot.indexStore();
        } catch (Exception ignored) {
            // 集合不存在或向量库不可用时，跳过向量侧统计，catalog 侧仍会报 MISSING_IN_STORE
        }

        if (collection != null && adapter != null) {
            long[] counters = new long[]{0L};
            Map<String, Long> counts = storeCounts;
            Map<String, StoreGroup> groups = storeGroups;
            adapter.scroll(collection, SCROLL_BATCH, batch -> {
                for (VectorRecord record : batch) {
                    // 哨兵判定必须用 record.docId()：适配器在 extractMetadata 里
                    // 已把 _docId 从 metadata 中剔除，只保留在独立字段上。
                    if (META_DOC_ID.equals(record.docId())) continue;
                    counters[0]++;
                    // _docId 是分段级身份，不能当文档 ID；按稳定来源身份归组（FR-D03 #4 / FR-C02）。
                    Map<String, String> meta = record.metadata();
                    String documentId = metaValue(meta, "documentId");
                    String sourceKey = metaValue(meta, "sourceKey");
                    String title = metaValue(meta, "title");
                    String key;
                    boolean titleBased;
                    if (!documentId.isEmpty()) {
                        key = documentIdKey(documentId);
                        titleBased = false;
                    } else if (!sourceKey.isEmpty()) {
                        key = sourceKeyKey(sourceKey);
                        titleBased = false;
                    } else {
                        key = titleKey(title);
                        titleBased = true;
                    }
                    counts.merge(key, 1L, Long::sum);
                    String label = !documentId.isEmpty() || !sourceKey.isEmpty()
                            ? storeLabel(metaValue(meta, "relativePath"), title)
                            : displayTitle(title);
                    groups.putIfAbsent(key, new StoreGroup(titleBased, label));
                }
            });
            storeTotal = counters[0];
        }

        long indexRecords = countIndexRecords(indexStore, kbId);
        result.addStat(new SyncCheckResult.BaseStat(kbId, storeTotal, documents.size(), indexRecords));

        // ① catalog 登记了，向量库没有 / 分段数对不上
        Set<String> matchedStoreKeys = new HashSet<>();
        for (KnowledgeBaseCatalog.DocumentEntry doc : documents) {
            String title = doc.title() == null ? "" : doc.title();
            // 与向量侧同序：documentId → sourceKey → title，取第一个在向量库里出现过的身份键。
            String matchedKey = firstPresentKey(doc, title, storeCounts);
            String label = documentLabel(doc, title);
            if (matchedKey == null) {
                result.addIssue(new SyncCheckResult.Issue(
                        SyncCheckResult.IssueType.MISSING_IN_STORE, kbId,
                        "「" + label + "」已登记但向量库无对应分段" + legacyHint(doc)));
                continue;
            }
            matchedStoreKeys.add(matchedKey);
            StoreGroup group = storeGroups.get(matchedKey);
            long actual = storeCounts.get(matchedKey);
            long declared = doc.chunkCount();
            if (declared > 0 && actual != declared) {
                result.addIssue(new SyncCheckResult.Issue(
                        SyncCheckResult.IssueType.CHUNK_MISMATCH, kbId,
                        "「" + label + "」登记 " + declared + " 段，实际 " + actual + " 段"
                                + legacyHint(group != null && group.titleBased())));
            }
        }

        // ② 向量库有，catalog 没登记
        for (Map.Entry<String, Long> entry : storeCounts.entrySet()) {
            if (matchedStoreKeys.contains(entry.getKey())) continue;
            StoreGroup group = storeGroups.get(entry.getKey());
            String label = group == null ? displayTitle(entry.getKey()) : group.label();
            result.addIssue(new SyncCheckResult.Issue(
                    SyncCheckResult.IssueType.ORPHAN_IN_STORE, kbId,
                    "「" + label + "」" + entry.getValue()
                            + " 段未登记（可能未经知识库工具写入）"
                            + legacyHint(group != null && group.titleBased())));
        }

        // ③ 关键词索引与向量库分段数
        if (indexRecords >= 0 && indexRecords != storeTotal) {
            result.addIssue(new SyncCheckResult.Issue(
                    SyncCheckResult.IssueType.INDEX_MISMATCH, kbId,
                    "关键词索引 " + indexRecords + " 条，向量库 " + storeTotal + " 段，相差 "
                            + Math.abs(indexRecords - storeTotal) + " 条（索引可能未同步）"));
        }
    }

    /** 一个向量库归组条目：是否标题归组（无稳定身份）+ 展示标签（路径或标题）。 */
    private record StoreGroup(boolean titleBased, String label) {
    }

    /** 按登记条目的身份优先级返回第一个在向量库里出现过的归组键；都没有返回 null。 */
    private static String firstPresentKey(KnowledgeBaseCatalog.DocumentEntry doc, String title,
                                          Map<String, Long> storeCounts) {
        String documentId = blankToEmpty(doc.documentId());
        if (!documentId.isEmpty() && storeCounts.containsKey(documentIdKey(documentId))) {
            return documentIdKey(documentId);
        }
        String sourceKey = blankToEmpty(doc.sourceKey());
        if (!sourceKey.isEmpty() && storeCounts.containsKey(sourceKeyKey(sourceKey))) {
            return sourceKeyKey(sourceKey);
        }
        String key = titleKey(title);
        return storeCounts.containsKey(key) ? key : null;
    }

    /** 登记条目的展示标签：优先相对路径，其次标题（让同名文档能指认到具体文件）。 */
    private static String documentLabel(KnowledgeBaseCatalog.DocumentEntry doc, String title) {
        String path = blankToEmpty(doc.relativePath());
        return path.isEmpty() ? displayTitle(title) : path;
    }

    /** 向量库条目的展示标签：优先相对路径，其次标题。 */
    private static String storeLabel(String relativePath, String title) {
        return relativePath == null || relativePath.isBlank() ? displayTitle(title) : relativePath;
    }

    /** 登记条目无稳定身份时，问题详情追加提示，说明该条是按标题归组的。 */
    private static String legacyHint(KnowledgeBaseCatalog.DocumentEntry doc) {
        boolean hasIdentity = !blankToEmpty(doc.documentId()).isEmpty()
                || !blankToEmpty(doc.sourceKey()).isEmpty();
        return hasIdentity ? "" : LEGACY_TITLE_HINT;
    }

    private static String legacyHint(boolean titleBased) {
        return titleBased ? LEGACY_TITLE_HINT : "";
    }

    private static String documentIdKey(String documentId) {
        return "doc:" + documentId;
    }

    private static String sourceKeyKey(String sourceKey) {
        return "src:" + sourceKey;
    }

    private static String titleKey(String title) {
        return "title:" + (title == null || title.isBlank() ? "__untitled__" : title);
    }

    private static String metaValue(Map<String, String> meta, String key) {
        if (meta == null) return "";
        String value = meta.get(key);
        return value == null ? "" : value.strip();
    }

    private static String blankToEmpty(String value) {
        return value == null ? "" : value.strip();
    }

    /** 读取关键词索引记录数；拿不到返回 -1，表示跳过该项比对。 */
    private long countIndexRecords(KeywordIndexStore store, String kbId) {
        try {
            if (store == null) return -1L;
            KeywordIndex index = store.indexFor(kbId);
            return index == null ? -1L : index.docIds().size();
        } catch (Exception e) {
            return -1L;
        }
    }

    private static String displayTitle(String title) {
        if (title == null || title.isBlank() || "__untitled__".equals(title)) return "（无标题）";
        return title;
    }

    /** 便于日志输出的一行摘要。 */
    public static String summarize(SyncCheckResult result) {
        if (result.isHealthy()) {
            return "三方一致（检查 " + result.getStats().size() + " 个知识库）";
        }
        return "发现 " + result.dataIssueCount() + " 项不一致（检查 "
                + result.getStats().size() + " 个知识库）";
    }
}
