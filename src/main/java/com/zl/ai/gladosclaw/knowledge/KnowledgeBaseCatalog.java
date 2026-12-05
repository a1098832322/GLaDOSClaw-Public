package com.zl.ai.gladosclaw.knowledge;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.knowledge.adapter.FieldKind;
import com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection;
import com.zl.ai.gladosclaw.knowledge.adapter.StoreFieldSpec;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapter;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapters;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreDescriptor;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 知识库 ↔ 向量库物理集合的本地登记表（§4.4）：{@code ~/.glados/knowledge/catalog.json}。
 *
 * <p>按"当前向量库指纹"分区——同一台机器配置过多个向量库实例时，各自的登记表互不
 * 污染；{@link #fingerprint} 变化（切换 type/url/非密钥 options）后，旧分区的条目不会被
 * 当成当前库的知识库误用（见 {@code KnowledgeBaseService.switchStore}）。</p>
 *
 * <p>物理集合名规则见 {@link PhysicalNamePolicy}：{@code prefix + "kb_" + [可读段 + "_"] +
 * hex8(sha256(kbId))}，不直接拿 kbId 做物理名——避免用户输入的 kbId 含向量库不允许的
 * 字符，也避免物理名直接暴露业务语义。本类只负责把解析出来的名字落盘登记，不再自己拼名。</p>
 *
 * <p>升级兼容自动回灌（B5）：老用户升级到本设计（Catalog 为唯一事实来源）后，首次启动
 * 时本地 catalog 是空的，老集合（旧命名规则、无哨兵）会"消失"。为避免要求用户手动逐个
 * {@code adopt}，本类暴露 {@link #ensureBackfilled(VectorStoreAdapter)}：由
 * {@code KnowledgeBaseService} 在拿到读锁、准备用 catalog+adapter 之前调用一次。
 * 回灌状态只在本 Catalog 实例内维护（{@link #backfillState}，NOT_ATTEMPTED/DONE 两态，
 * {@code synchronized} 保护）——探测/回灌过程中任何异常都不会把状态钉死在"已完成"，
 * 下次访问会重试；只有扫描完整跑完（即使部分集合因为既无哨兵又猜不出 legacyKbId 被
 * 跳过）才算 DONE，不再重复尝试。回灌只在 catalog 为空且适配器声明支持 discover 时
 * 触发，不影响已有正常使用的分区，也不替代显式的 {@code adopt} API。</p>
 *
 * <p><b>自动回灌不写哨兵（2026-10-17 评审修订，数据污染修复）</b>：{@code
 * collectionPrefix} 默认为空时，{@code legacyKbId} 的旧命名规则会命中用户向量库里任意
 * 合法名字的外部集合——自动回灌据此登记一个物理名完全是"猜的"知识库，如果像以前一样
 * 顺手往里补写一条哨兵记录，就是在用户不知情的情况下往一个可能完全无关的外部集合写入
 * 数据。改为：legacy 回灌分支只登记、标记 {@link #isSentinelMissing}，不调用
 * {@code adapter.upsert}；真正的哨兵写入推迟到用户第一次主动对这个 kbId 执行 {@code
 * ingest}（这证明他确实认得这个库）或显式 {@code adopt} 的时候，由 {@code
 * KnowledgeBaseService} 调用 {@link #markSentinelWritten} 配合写哨兵逻辑完成。</p>
 *
 * <p>线程安全：内部用 {@link ConcurrentHashMap} + 同步写盘；调用方（{@code
 * KnowledgeBaseService}）另有读写锁保护"整体切库"场景，这里只保证单次读写自身一致。</p>
 */
public class KnowledgeBaseCatalog {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("knowledge");
    /**
     * 忽略未知字段：新版本写入的 {@code documents} 等字段在回滚到旧版本代码时仍可读取，
     * 旧版本文件缺少新增字段时也能正常反序列化（回滚兼容）。
     */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final int SCHEMA_VERSION = 1;

    /** 哨兵记录的固定 docId：标识"这是知识库元信息承载点"，不是真实业务分段。 */
    public static final String SENTINEL_DOC_ID = "__glados_kb_meta__";

    /** {@link #documentsPage} 的默认页大小（{@code limit <= 0} 时）。 */
    private static final int DEFAULT_PAGE_LIMIT = 50;
    /** {@link #documentsPage} 的页大小上限：文档清单是内存里的本地数据，但要防止一次拉爆响应体。 */
    private static final int MAX_PAGE_LIMIT = 200;

    /** 默认实现轨：本地 {@code .kwi} 倒排 + BM25，零配置、不依赖向量库与 embedding。 */
    public static final String BACKEND_LOCAL = "local";
    /** 高级实现轨：现有向量库 + embedding 链路。旧条目/未登记一律按此处理。 */
    public static final String BACKEND_VECTOR = "vector";

    private final String fingerprint;
    private final Path file;
    private final Map<String, StoreCollection> entries = new ConcurrentHashMap<>();
    /**
     * 知识库的实现轨（bidirectional）：{@link #BACKEND_LOCAL} 表示只写本地
     * {@code .kwi}、不依赖向量库与 embedding；{@link #BACKEND_VECTOR} 表示走现有向量库链路。
     *
     * <p>与 {@link #sentinelMissingByKbId} 同思路——不放进 {@link StoreCollection} record，
     * 否则要改遍所有构造点（适配器、测试、回灌）。不在表里的 kbId 一律视为
     * {@link #BACKEND_VECTOR}，因此升级前登记的知识库不需要任何迁移。</p>
     */
    private final Map<String, String> backendByKbId = new ConcurrentHashMap<>();
    /**
     * 哨兵缺失标记（2026-10-17 评审修订）：{@code collectionPrefix} 默认为空时，旧命名规则
     * 回灌会命中用户 Qdrant 里任意合法名字的外部集合——这种情况下只登记、不写哨兵，否则
     * 等于往用户无关的集合里写入数据（数据污染）。不放进 {@link StoreCollection} record
     * 本身——那样要改遍所有构造点；单独用一个 kbId → boolean 的旁路表，随 entries 一起落盘。
     * 不在 {@code entries} 里的 kbId 一律视为"无此标记"（即有哨兵），调用方用
     * {@link #isSentinelMissing} 查询，不直接碰这个 Map。
     */
    private final Map<String, Boolean> sentinelMissingByKbId = new ConcurrentHashMap<>();
    /**
     * 文档清单旁路表：kbId → 该库已登记文档（身份 + 标题 + 分段数 + 登记时间）。与
     * {@link #sentinelMissingByKbId} 同思路，不放进 {@link StoreCollection} 泛型；
     * 随 {@code entries} 一起落盘。不在表里的 kbId 一律视为"文档清单未登记"。
     */
    private final Map<String, List<DocumentEntry>> documentsByKbId = new ConcurrentHashMap<>();
    private volatile boolean loaded = false;

    /** 回灌尝试状态：NOT_ATTEMPTED 允许重试，DONE 表示扫描曾完整跑完一次，不再重复。 */
    private enum BackfillState { NOT_ATTEMPTED, DONE }
    private BackfillState backfillState = BackfillState.NOT_ATTEMPTED;

    public KnowledgeBaseCatalog(String fingerprint) {
        this.fingerprint = fingerprint;
        this.file = catalogFile(fingerprint);
    }

    /**
     * 向量库指纹：{@code type + "|" + url + 按 key 排序的非密钥 options}（C8）。
     *
     * <p>只用 type+url 不够——未来某些向量库的分区相关维度不止 url（例如多租户/多
     * database 的 option），同 type+url 不同 option 会被误判成同一分区，跨租户串库。
     * 密钥字段（{@code apiKey} 本身，以及 options 里 {@code FieldKind.SECRET} 的字段）
     * 永远不参与指纹——只改凭证不应该导致分区切换/旧库"消失"。</p>
     *
     * <p>无法判断某个 option 是否为密钥时（未知 type，或该 key 在描述符里找不到对应
     * {@code StoreFieldSpec}），保守地当作非密钥纳入指纹——宁可过度分区，也不要让
     * 不认识的配置维度悄悄发生跨分区碰撞。</p>
     */
    public static String fingerprint(VectorStoreConfig config) {
        String type = config == null ? null : config.getType();
        String url = config == null ? null : config.getUrl();
        String normalizedType = type == null ? "" : type.trim().toLowerCase();
        String normalizedUrl = url == null ? "" : url.trim();
        while (normalizedUrl.endsWith("/")) {
            normalizedUrl = normalizedUrl.substring(0, normalizedUrl.length() - 1);
        }

        StringBuilder input = new StringBuilder(normalizedType).append('|').append(normalizedUrl);
        if (config != null && !config.getOptions().isEmpty()) {
            Optional<VectorStoreDescriptor> descriptor = VectorStoreAdapters.find(type);
            Map<String, String> nonSecretOptions = new TreeMap<>();
            for (Map.Entry<String, String> entry : config.getOptions().entrySet()) {
                if (!isSecretOption(descriptor, entry.getKey())) {
                    nonSecretOptions.put(entry.getKey(), entry.getValue());
                }
            }
            for (Map.Entry<String, String> entry : nonSecretOptions.entrySet()) {
                input.append('|').append(entry.getKey()).append('=').append(entry.getValue());
            }
        }
        return sha256Hex(input.toString()).substring(0, 16);
    }

    /** 某个 options key 在当前类型描述符下是否声明为 {@code FieldKind.SECRET}；查不到描述符/字段时保守返回 false（纳入指纹）。 */
    private static boolean isSecretOption(Optional<VectorStoreDescriptor> descriptor, String key) {
        if (descriptor.isEmpty()) return false;
        for (StoreFieldSpec field : descriptor.get().fields()) {
            String fieldKey = field.key().startsWith("options.") ? field.key().substring("options.".length()) : field.key();
            if (fieldKey.equals(key)) {
                return field.kind() == FieldKind.SECRET;
            }
        }
        return false;
    }

    private static Path catalogFile(String fingerprint) {
        return Paths.get(System.getProperty("user.home"), ".glados", "knowledge", "catalog-" + fingerprint + ".json");
    }

    public static String hex8(String value) {
        return sha256Hex(value).substring(0, 8);
    }

    private static String sha256Hex(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 懒加载：首次使用时读盘，之后全部走内存。 */
    private void ensureLoaded() {
        if (loaded) return;
        synchronized (this) {
            if (loaded) return;
            try {
                var versioned = AtomicJsonStore.readVersioned(file, MAPPER, SCHEMA_VERSION, CatalogDocument.class);
                if (versioned.data() != null && versioned.data().entries() != null) {
                    for (CatalogEntry e : versioned.data().entries()) {
                        entries.put(e.kbId(), new StoreCollection(e.kbId(), e.physicalName(), e.namespace(), e.dimension()));
                        // 旧 catalog 文件没有 sentinelMissing 字段，Jackson 反序列化为 false（已有哨兵）——
                        // 只在显式为 true 时才登记进旁路表，保持与"不在表里=有哨兵"的约定一致。
                        if (e.sentinelMissing()) {
                            sentinelMissingByKbId.put(e.kbId(), Boolean.TRUE);
                        }
                        // 旧 catalog 条目没有 documents 字段（反序列化为 null）：视为未登记，
                        // 不写入空清单，保证 documents() 与"未登记"语义一致。
                        if (e.documents() != null && !e.documents().isEmpty()) {
                            List<DocumentEntry> documents = new ArrayList<>(e.documents().size());
                            for (DocumentEntry document : e.documents()) {
                                // 只丢 null（数组里的空洞）；标题为空不再算"无效"——新身份模型下
                                // 标题只是展示字段，documentId/relativePath 才是身份，按标题过滤
                                // 会把真实存在的文档从清单里悄悄抹掉。
                                if (document != null) {
                                    documents.add(document);
                                }
                            }
                            if (!documents.isEmpty()) {
                                documentsByKbId.put(e.kbId(), List.copyOf(documents));
                            }
                        }
                        // 旧 catalog 条目没有 backend 字段（反序列化为 null）：按向量轨处理，
                        // 升级后行为与升级前完全一致，不做任何自动迁移。
                        if (BACKEND_LOCAL.equals(e.backend())) {
                            backendByKbId.put(e.kbId(), BACKEND_LOCAL);
                        }
                    }
                }
            } catch (IOException e) {
                // 文件不存在是正常的首次使用场景；读取失败（损坏）也不阻断——等同于空登记表，
                // 后续 discover/adopt 可以重新回灌。
                logger.warn("知识库登记表读取失败，按空登记表继续", Map.of(
                        "fingerprint", fingerprint, "error", e.getMessage() == null ? "" : e.getMessage()));
            }
            loaded = true;
        }
    }

    public boolean contains(String kbId) {
        ensureLoaded();
        return entries.containsKey(kbId);
    }

    public StoreCollection get(String kbId) {
        ensureLoaded();
        return entries.get(kbId);
    }

    public List<String> listKbIds() {
        ensureLoaded();
        return List.copyOf(entries.keySet());
    }

    public List<StoreCollection> listAll() {
        ensureLoaded();
        return List.copyOf(entries.values());
    }

    /**
     * 读取某知识库的文档清单（纯本地内存，不触达向量库）。
     *
     * @return 不可变副本；该库没有登记文档时返回空列表，绝不返回 {@code null}
     */
    public List<DocumentEntry> documents(String kbId) {
        ensureLoaded();
        if (kbId == null) {
            return List.of();
        }
        List<DocumentEntry> documents = documentsByKbId.get(kbId);
        return documents == null || documents.isEmpty() ? List.of() : List.copyOf(documents);
    }

    /**
     * 读取某知识库的文档清单分页（{@code offset/limit} + 标题/路径模糊过滤 + 来源范围过滤）。
     *
     * @param offset  起始下标，负数按 0 处理
     * @param limit   页大小，{@code <= 0} 取默认 50，上限 200
     * @param query   关键词；空白表示不过滤，否则对 {@code title}/{@code relativePath} 做大小写不敏感包含
     * @param scopeId 来源范围；空白表示不过滤
     * @return {@code total} 是过滤后、切片前的总条数（分页控件需要它算总页数）
     */
    public synchronized DocumentPage documentsPage(String kbId, int offset, int limit, String query, String scopeId) {
        ensureLoaded();
        List<DocumentEntry> filtered = new ArrayList<>();
        for (DocumentEntry document : documents(kbId)) {
            if (document == null) continue;
            if (!matchesScope(document, scopeId)) continue;
            if (!matchesQuery(document, query)) continue;
            filtered.add(document);
        }
        int safeOffset = Math.max(0, offset);
        int safeLimit = limit <= 0 ? DEFAULT_PAGE_LIMIT : Math.min(limit, MAX_PAGE_LIMIT);
        if (safeOffset >= filtered.size()) {
            return new DocumentPage(List.of(), filtered.size());
        }
        int end = Math.min(filtered.size(), safeOffset + safeLimit);
        return new DocumentPage(List.copyOf(filtered.subList(safeOffset, end)), filtered.size());
    }

    /**
     * 按稳定标识查找一篇已登记文档：{@code documentId} → {@code sourceKey} → 标题精确匹配。
     *
     * @return 未命中返回 {@code null}
     */
    public DocumentEntry findDocument(String kbId, String key) {
        if (kbId == null || key == null || key.isBlank()) {
            return null;
        }
        DocumentEntry bySourceKey = null;
        DocumentEntry byTitle = null;
        for (DocumentEntry document : documents(kbId)) {
            if (document == null) continue;
            if (key.equals(document.documentId())) {
                return document;
            }
            if (bySourceKey == null && key.equals(normalizeSourceKey(document.sourceKey()))) {
                bySourceKey = document;
            }
            if (byTitle == null && key.equals(document.title())) {
                byTitle = document;
            }
        }
        return bySourceKey != null ? bySourceKey : byTitle;
    }

    /** 本地登记的文档条数（纯内存，不触达向量库）。 */
    public int documentCount(String kbId) {
        return documents(kbId).size();
    }

    /** 本地登记的文档分段数之和；只反映"上次 ingest 时写了多少段"，不是向量库实时计数。 */
    public long localChunkCount(String kbId) {
        long total = 0L;
        for (DocumentEntry document : documents(kbId)) {
            if (document != null) {
                total += document.chunkCount();
            }
        }
        return total;
    }

    /**
     * 合并登记一批文档：同一 {@link #documentKey} 覆盖 chunkCount/title/ingestedAt（文档
     * 重命名后不残留旧标题），但保持首次登记顺序；缺少身份信息的旧条目退回按 title 去重。
     * 写入后立即落盘——<b>不再做条数淘汰</b>：本地清单是用户看到的知识库目录，超过某个
     * 阈值就把早期文档从目录里"变没"（而向量库里数据还在）比清单变大更糟。
     *
     * @return 是否成功落盘；落盘失败返回 {@code false}（内存清单仍然更新，调用方可据此提示）
     */
    public synchronized boolean mergeDocuments(String kbId, List<DocumentEntry> documents) {
        if (kbId == null || documents == null || documents.isEmpty()) {
            return false;
        }
        ensureLoaded();

        LinkedHashMap<String, DocumentEntry> merged = new LinkedHashMap<>();
        List<DocumentEntry> existing = documentsByKbId.get(kbId);
        if (existing != null) {
            for (DocumentEntry document : existing) {
                String key = documentKey(document);
                if (key != null) {
                    merged.put(key, document);
                }
            }
        }
        for (DocumentEntry document : documents) {
            String key = documentKey(document);
            if (key == null) {
                continue;
            }
            String sourceKey = normalizeSourceKey(document.sourceKey());
            if (sourceKey != null && !merged.containsKey(sourceKey)) {
                // 升级前登记的条目没有 sourceKey，只能按标题识别；同标题的旧条目先移除，
                // 避免新 sourceKey 条目与旧标题条目并存。
                String legacyKey = null;
                for (Map.Entry<String, DocumentEntry> entry : merged.entrySet()) {
                    DocumentEntry value = entry.getValue();
                    if (normalizeSourceKey(value.sourceKey()) == null
                            && document.title() != null && document.title().equals(value.title())) {
                        legacyKey = entry.getKey();
                        break;
                    }
                }
                if (legacyKey != null) {
                    merged.remove(legacyKey);
                }
            }
            // LinkedHashMap#put 覆盖已有 key 时不改变该 key 的插入顺序，天然保持首次登记顺序。
            merged.put(key, document);
        }

        documentsByKbId.put(kbId, List.copyOf(merged.values()));
        return persist();
    }

    /**
     * 从文档清单移除一篇文档（按 {@link #documentKey} 的键优先级匹配：{@code documentId}
     * → {@code sourceKey} → 标题；旧条目没有身份信息时就是按标题）。不存在时 no-op；
     * 有变化才落盘。
     *
     * @return 是否真的移除了条目
     */
    public synchronized boolean removeDocument(String kbId, String sourceKey) {
        return removeDocumentByKey(kbId, sourceKey);
    }

    /**
     * 与 {@link #removeDocument} 同一套键优先级，语义上表达"按稳定文档标识删除"，供新
     * 身份链路（{@code documentId}）调用。
     *
     * @return 是否真的移除了条目
     */
    public synchronized boolean removeDocumentById(String kbId, String key) {
        return removeDocumentByKey(kbId, key);
    }

    /** 两个 remove 入口的共用实现：键优先级由 {@link #documentKey} 统一决定。 */
    private boolean removeDocumentByKey(String kbId, String key) {
        if (kbId == null || key == null || key.isBlank()) {
            return false;
        }
        ensureLoaded();
        List<DocumentEntry> existing = documentsByKbId.get(kbId);
        if (existing == null || existing.isEmpty()) {
            return false;
        }
        List<DocumentEntry> remaining = new ArrayList<>(existing.size());
        boolean removed = false;
        for (DocumentEntry document : existing) {
            if (!removed && key.equals(documentKey(document))) {
                removed = true;
                continue;
            }
            remaining.add(document);
        }
        if (!removed) {
            return false;
        }
        if (remaining.isEmpty()) {
            documentsByKbId.remove(kbId);
        } else {
            documentsByKbId.put(kbId, List.copyOf(remaining));
        }
        persist();
        return true;
    }

    /** 合并键：优先稳定 {@code documentId}，其次 sourceKey，旧条目缺失身份时退回标题；全空返回 {@code null}。 */
    private static String documentKey(DocumentEntry document) {
        if (document == null) {
            return null;
        }
        String documentId = normalizeSourceKey(document.documentId());
        if (documentId != null) {
            return documentId;
        }
        String sourceKey = normalizeSourceKey(document.sourceKey());
        if (sourceKey != null) {
            return sourceKey;
        }
        return document.title() == null || document.title().isBlank() ? null : document.title();
    }

    private static String normalizeSourceKey(String sourceKey) {
        return sourceKey == null || sourceKey.isBlank() ? null : sourceKey;
    }

    /** 来源范围过滤：{@code scopeId} 空白表示不过滤。 */
    private static boolean matchesScope(DocumentEntry document, String scopeId) {
        return scopeId == null || scopeId.isBlank() || scopeId.equals(document.scopeId());
    }

    /** 关键词过滤：大小写不敏感地匹配标题或相对路径；{@code query} 空白表示不过滤。 */
    private static boolean matchesQuery(DocumentEntry document, String query) {
        if (query == null || query.isBlank()) {
            return true;
        }
        String needle = query.toLowerCase(Locale.ROOT);
        return containsIgnoreCase(document.title(), needle) || containsIgnoreCase(document.relativePath(), needle);
    }

    private static boolean containsIgnoreCase(String value, String lowerCaseNeedle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerCaseNeedle);
    }

    /**
     * 登记一条知识库物理定位（新建、或 discover/adopt 回灌）；覆盖式写入，幂等。
     *
     * <p>调用方此刻必须已经持有（或即将补写）一条哨兵记录——{@code createBase}/{@code adopt}
     * 都满足这个前提，因此这里清掉 sentinelMissing 标记。唯一的例外是自动回灌的 legacy
     * 分支，它不满足这个前提，走 {@link #registerWithoutSentinel} 而不是本方法。</p>
     */
    public synchronized void register(StoreCollection collection) {
        register(collection, BACKEND_VECTOR);
    }

    /**
     * 登记一条知识库物理定位并声明实现轨。{@code backend=local} 时不要求向量库可用：
     * {@code physicalName} 是本地索引目录名、{@code dimension} 恒为 0。
     */
    public synchronized void register(StoreCollection collection, String backend) {
        ensureLoaded();
        entries.put(collection.kbId(), collection);
        if (BACKEND_LOCAL.equals(backend)) {
            backendByKbId.put(collection.kbId(), BACKEND_LOCAL);
        } else {
            backendByKbId.remove(collection.kbId());
        }
        sentinelMissingByKbId.remove(collection.kbId());
        persist();
    }

    /** 该知识库走哪条轨；未登记/旧条目一律 {@link #BACKEND_VECTOR}。 */
    public String backendOf(String kbId) {
        ensureLoaded();
        return backendByKbId.getOrDefault(kbId, BACKEND_VECTOR);
    }

    /** 该知识库是否使用本地索引（不依赖向量库与 embedding）。 */
    public boolean isLocal(String kbId) {
        return BACKEND_LOCAL.equals(backendOf(kbId));
    }

    /** 按实现轨筛选知识库 id，供状态接口与列表分组使用。 */
    public List<String> listKbIdsByBackend(String backend) {
        ensureLoaded();
        List<String> result = new ArrayList<>();
        for (String kbId : entries.keySet()) {
            if (backendOf(kbId).equals(backend)) {
                result.add(kbId);
            }
        }
        return List.copyOf(result);
    }

    /**
     * 登记一条"物理集合已存在但本次没有写哨兵"的知识库定位（仅供自动回灌的 legacy 分支
     * 使用，§4.4 2026-10-17 评审修订）：{@code collectionPrefix} 为空时旧命名规则会命中
     * 用户向量库里任意合法名字的外部集合，自动回灌不能替用户往这些集合里写数据——只登记
     * 到本地目录（方便用户后续看到并显式 adopt/确认），不触碰远端集合本身。
     */
    synchronized void registerWithoutSentinel(StoreCollection collection) {
        ensureLoaded();
        entries.put(collection.kbId(), collection);
        sentinelMissingByKbId.put(collection.kbId(), Boolean.TRUE);
        persist();
    }

    public synchronized void remove(String kbId) {
        ensureLoaded();
        entries.remove(kbId);
        sentinelMissingByKbId.remove(kbId);
        documentsByKbId.remove(kbId);
        backendByKbId.remove(kbId);
        persist();
    }

    /** 该知识库当前是否缺哨兵（§4.4 修订）：自动回灌的 legacy 分支登记但未写哨兵时为真。 */
    public boolean isSentinelMissing(String kbId) {
        ensureLoaded();
        return Boolean.TRUE.equals(sentinelMissingByKbId.get(kbId));
    }

    /**
     * 清除哨兵缺失标记（用户主动 ingest 或显式 adopt 补写哨兵之后调用）。幂等：标记本就
     * 不存在时直接返回，不产生多余的落盘写入。
     */
    public synchronized void markSentinelWritten(String kbId) {
        ensureLoaded();
        if (sentinelMissingByKbId.remove(kbId) != null) {
            persist();
        }
    }

    /**
     * 升级兼容自动回灌（B5）：仅当当前分区登记表为空、且适配器声明支持 discover 时才
     * 尝试；已经成功跑完一次（{@link BackfillState#DONE}）或登记表非空则直接跳过，不侵入
     * 正常路径。由 {@code KnowledgeBaseService} 在读锁下、使用 catalog/adapter 前调用。
     *
     * <p>扫描步骤：{@code adapter.listCollections()} 取物理名列表 → 对每个未登记的物理名
     * 先尝试读哨兵（有则按哨兵 {@code _kbId}/{@code _dimension} 登记）→ 哨兵缺失则尝试
     * {@code adapter.legacyKbId(physicalName)}（有则按旧名登记并补写哨兵）→ 两者都没有
     * 就跳过这个物理名（不是每个物理集合都一定是 GLaDOS 知识库）。</p>
     *
     * <p>任何探测/网络异常都会中途跳出且不把状态置为 DONE——下次访问会整体重试；只有
     * 扫描完整走完（哪怕部分集合被跳过）才算完成，避免对一个长期打不通的向量库反复
     * 重新全量 discover+fetch。</p>
     */
    public synchronized void ensureBackfilled(VectorStoreAdapter adapter) {
        ensureLoaded();
        if (backfillState == BackfillState.DONE) return;
        if (!entries.isEmpty()) {
            // 已有正常登记内容：不是"升级后空注册表"场景，不需要回灌，直接视为完成。
            backfillState = BackfillState.DONE;
            return;
        }
        if (adapter == null || !adapter.capabilities().discover()) {
            return; // 不支持 discover：无法回灌，保持 NOT_ATTEMPTED，等条件变化（如切库）重试。
        }

        List<String> physicalNames;
        try {
            physicalNames = adapter.listCollections();
        } catch (RuntimeException | KnowledgeBaseException e) {
            logger.warn("知识库登记表自动回灌：listCollections 失败，本次跳过，下次访问重试", Map.of(
                    "fingerprint", fingerprint, "error", e.getMessage() == null ? "" : e.getMessage()));
            return;
        }

        for (String physicalName : physicalNames) {
            try {
                backfillOne(adapter, physicalName);
            } catch (RuntimeException | KnowledgeBaseException e) {
                // 单个集合探测失败：整体扫描视为未完成，下次访问重新来——不要把部分失败
                // 误判成"已完整处理"而永久放弃剩余集合。
                logger.warn("知识库登记表自动回灌：探测集合失败，本次扫描中止，下次访问重试", Map.of(
                        "fingerprint", fingerprint, "physicalName", physicalName,
                        "error", e.getMessage() == null ? "" : e.getMessage()));
                return;
            }
        }
        backfillState = BackfillState.DONE;
    }

    /** 回灌单个物理集合：哨兵优先，legacyKbId 兜底，两者皆无则跳过（留给用户显式 adopt）。 */
    private void backfillOne(VectorStoreAdapter adapter, String physicalName) throws KnowledgeBaseException {
        StoreCollection probe = new StoreCollection(null, physicalName, null, 0);
        Optional<VectorRecord> sentinel = adapter.fetch(probe, SENTINEL_DOC_ID);

        if (sentinel.isPresent() && sentinel.get().metadata() != null
                && sentinel.get().metadata().get("_kbId") != null) {
            String kbId = sentinel.get().metadata().get("_kbId");
            if (entries.containsKey(kbId)) return;
            int dimension = resolveSentinelDimension(sentinel.get(), adapter, physicalName);
            entries.put(kbId, new StoreCollection(kbId, physicalName, null, dimension));
            persist();
            return;
        }

        Optional<String> legacyKbId = adapter.legacyKbId(physicalName);
        if (legacyKbId.isEmpty() || entries.containsKey(legacyKbId.get())) return;

        String kbId = legacyKbId.get();
        OptionalInt dimension = adapter.dimensionOf(physicalName);
        StoreCollection collection = new StoreCollection(kbId, physicalName, null, dimension.orElse(0));
        // 自动回灌只登记、不写哨兵（2026-10-17 评审修订）：legacyKbId 是"猜"出来的——
        // collectionPrefix 为空时旧命名规则会命中用户向量库里任意合法名字的集合，这里要是
        // 像以前一样补写一条哨兵点，等于不经用户确认就往一个可能完全无关的外部集合写数据
        // （数据污染）。改为只登记 + 标记 sentinelMissing=true，真正写哨兵推迟到用户首次
        // 主动 ingest（这就证明这确实是他的库）或显式 adopt 的时候，由 Service 补写。
        registerWithoutSentinel(collection);
    }

    /** 哨兵 {@code _dimension} 优先；缺失/不可解析时回退 {@code adapter.dimensionOf}。 */
    private int resolveSentinelDimension(VectorRecord sentinel, VectorStoreAdapter adapter, String physicalName)
            throws KnowledgeBaseException {
        String raw = sentinel.metadata() == null ? null : sentinel.metadata().get("_dimension");
        if (raw != null) {
            try {
                return Integer.parseInt(raw);
            } catch (NumberFormatException ignored) {
                // 落到下面的 dimensionOf 兜底。
            }
        }
        return adapter.dimensionOf(physicalName).orElse(0);
    }

    /** @return 是否成功落盘；失败只记日志、不抛——调用方按需决定要不要提示用户。 */
    private boolean persist() {
        try {
            List<CatalogEntry> list = new java.util.ArrayList<>();
            for (StoreCollection c : entries.values()) {
                boolean sentinelMissing = Boolean.TRUE.equals(sentinelMissingByKbId.get(c.kbId()));
                List<DocumentEntry> documents = documentsByKbId.get(c.kbId());
                list.add(new CatalogEntry(c.kbId(), c.physicalName(), c.namespace(), c.dimension(), sentinelMissing,
                        documents == null || documents.isEmpty() ? List.of() : List.copyOf(documents),
                        backendOf(c.kbId())));
            }
            AtomicJsonStore.writeVersioned(file, MAPPER, SCHEMA_VERSION, new CatalogDocument(list));
            return true;
        } catch (IOException e) {
            logger.error("知识库登记表写盘失败", Map.of(
                    "fingerprint", fingerprint, "error", e.getMessage() == null ? "" : e.getMessage()));
            return false;
        }
    }

    /** 落盘文档结构（schemaVersion 字段由 {@code AtomicJsonStore} 另行附加）。 */
    public record CatalogDocument(List<CatalogEntry> entries) {
        public CatalogDocument() { this(List.of()); }
    }

    /**
     * {@code sentinelMissing} 缺省 {@code false}（Jackson 对 boolean 字段的默认反序列化
     * 行为）——保证已有 catalog 文件（本字段加入之前写的）里的条目读出来仍视为"有哨兵"，
     * 不会被这次修订意外当成缺哨兵。{@code SCHEMA_VERSION} 不需要因此变化：这是新增可选
     * 字段的向后兼容扩展，不是破坏性 schema 变更。
     */
    public record CatalogEntry(String kbId, String physicalName, String namespace, int dimension,
                                boolean sentinelMissing, List<DocumentEntry> documents, String backend) {
        public CatalogEntry() { this(null, null, null, 0, false, List.of(), BACKEND_VECTOR); }

        /** 兼容不关心文档清单与实现轨的调用方（自动回灌/旧测试等）。 */
        public CatalogEntry(String kbId, String physicalName, String namespace, int dimension,
                            boolean sentinelMissing) {
            this(kbId, physicalName, namespace, dimension, sentinelMissing, List.of(), BACKEND_VECTOR);
        }

        /** 兼容带文档清单但不关心实现轨的调用方：按向量轨处理。 */
        public CatalogEntry(String kbId, String physicalName, String namespace, int dimension,
                            boolean sentinelMissing, List<DocumentEntry> documents) {
            this(kbId, physicalName, namespace, dimension, sentinelMissing, documents, BACKEND_VECTOR);
        }
    }

    /**
     * 知识库内一篇文档的登记信息（§4.6）。
     *
     * <p>{@code documentId} 是稳定文档身份（见 {@code DocumentIdentity}），{@code scopeId}
     * 是导入来源范围（见 {@code KnowledgeScopeStore}）；{@code relativePath}/{@code contentHash}/
     * {@code identityVersion} 供增量同步与引用标注使用。{@code sourceKey} 是升级前的稳定
     * 来源标识（metadata 的 source/id/url/path 或正文 SHA-256），新链路仍会写入以兼容旧
     * 调用方。</p>
     *
     * <p>字段名与 record 组件名一一对应，直接作为落盘 JSON 的键；{@code SCHEMA_VERSION}
     * 不因新增可选字段而变——旧文件缺字段反序列化为 {@code null}/{@code 0}，新文件被旧版本
     * 读到也只是多几个被忽略的字段。</p>
     */
    public record DocumentEntry(String documentId, String scopeId, String relativePath, String title,
                                int chunkCount, long ingestedAt, String sourceKey, String contentHash,
                                int identityVersion) {
        public DocumentEntry() { this(null, null, null, "", 0, 0L, null, null, 0); }

        /** 兼容旧调用方：无身份信息，按标题去重。 */
        public DocumentEntry(String title, int chunkCount, long ingestedAt) {
            this(null, null, null, title, chunkCount, ingestedAt, title, null, 0);
        }

        /** 兼容旧调用方：只有 sourceKey。 */
        public DocumentEntry(String title, int chunkCount, long ingestedAt, String sourceKey) {
            this(null, null, null, title, chunkCount, ingestedAt, sourceKey, null, 0);
        }
    }

    /** {@link #documentsPage} 的返回：本页文档 + 过滤后的总条数（分页控件据此算总页数）。 */
    public record DocumentPage(List<DocumentEntry> documents, int total) {
    }
}
