package com.zl.ai.gladosclaw.knowledge;

import com.zl.ai.gladosclaw.knowledge.adapter.FilterOp;
import com.zl.ai.gladosclaw.knowledge.adapter.NamingRule;
import com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorFilter;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapter;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreCapabilities;
import com.zl.ai.gladosclaw.knowledge.embedding.EmbeddingProvider;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

/**
 * 知识库编排服务：解析 → 分段 → embed → 入库 → 检索（向量 + 关键词混合）。
 *
 * <p>v2（§4.3-§4.6）：向量库通过 {@link VectorStoreHolder} 热替换访问，物理定位信息
 * 来自 {@link KnowledgeBaseCatalog}（不再直接拿 kbId 当集合名），关键词索引落盘于
 * {@link KeywordIndexStore}。知识库是否存在的唯一事实来源是 Catalog。</p>
 *
 * <p>未配置 {@link EmbeddingProvider}/向量库时，所有操作抛出明确的
 * {@link KnowledgeBaseException}，不是 NPE——体现「零配置可启动，仅操作时报缺配置」。</p>
 *
 * <p>并发正确性（A1 修订）：本类持有<b>唯一一把</b>覆盖 {@code adapter + fingerprint +
 * catalog + keywordIndexStore + scopeStore} 五项状态的读写锁 {@link #stateLock}。
 * {@link #createBase}/{@link #deleteBase}/{@link #ingest}/{@link #retrieve}/{@link #count}/
 * {@link #discoverUnregistered}/{@link #adopt} 在<b>整个方法体执行期间</b>持读锁——不是只
 * 锁"取适配器引用"这一瞬间，否则切库可能发生在"拿到适配器引用"和"真正发请求"之间，导致
 * 写到一个已经被关闭的旧适配器，或者 adapter 已经是新的、但 catalog/keywordIndexStore/
 * scopeStore 还是旧分区（反过来也一样）。{@link #switchStore} 持写锁，在锁内把
 * {@code VectorStoreHolder} 的适配器引用、{@link #catalog}、{@link #keywordIndexStore}、
 * {@link #scopeStore} 一并原子替换；旧适配器的 {@code close()} 放在释放写锁<b>之后</b>才
 * 调用，避免可能耗时的关闭操作拖长写锁持有时间、阻塞其他线程的读操作。</p>
 *
 * <p>{@link #isReady()}/{@link #vectorStore()}/{@link #catalogSize()} 不acquire这把大锁——
 * 它们是状态条/只读展示类场景在用的轻量访问器，底层只读 {@code volatile} 字段或
 * {@link VectorStoreHolder} 自己的小锁，刻意不参与大锁的互斥，避免被一次正在进行的
 * ingest/retrieve 挡住。代价是这几个访问器可能短暂读到切换中间状态的某个"快照"（例如
 * {@code catalogSize()} 读到切换前一刻的 catalog），但它们本身就只是展示用途，不是
 * "读之后还要据此做写操作"的场景，可接受。</p>
 */
public class KnowledgeBaseService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("knowledge");

    /**
     * 新身份链路的元数据/登记版本号（§4.6 FR-D03）：读取旧记录时按旧字段使用，写入新记录时
     * 带上这个版本。之所以要版本号而不是"直接换算法"：旧分段 id 是旧公式算出来的，删除/覆盖
     * 老文档时还得靠旧公式命中；只有写入侧用新身份，读取侧才能按版本区分两代数据。
     */
    private static final int IDENTITY_VERSION = 2;

    /** 按文档过滤时在向量库 payload 上使用的字段名（与 {@code writeIdentityChunks} 写入的一致）。 */
    private static final String DOCUMENT_ID_FIELD = "documentId";

    /** 本地轨标题/路径加权的最大幅度：全部查询词都命中标题时为 1.4 倍。 */
    private static final double TITLE_BOOST_RANGE = 0.4;
    /** 本地轨查询整体作为子串出现时的加分倍数。 */
    private static final double PHRASE_BOOST = 1.2;
    /** 本地轨同一文档最多返回的分段数：避免 top-K 被同一篇的相邻段占满。 */
    private static final int MAX_CHUNKS_PER_DOC = 3;

    private final KnowledgeBaseConfig config;
    private final VectorStoreHolder storeHolder;
    private final EmbeddingProvider embeddingProvider;
    /** 覆盖 adapter + fingerprint（经 storeHolder）+ catalog + keywordIndexStore 的唯一大锁。 */
    private final ReentrantReadWriteLock stateLock = new ReentrantReadWriteLock();
    private volatile KnowledgeBaseCatalog catalog;
    private volatile KeywordIndexStore keywordIndexStore;
    /**
     * 导入来源范围登记表（§4.6）：与 {@code catalog}/{@code keywordIndexStore} 同属"当前
     * 向量库分区"的状态，必须跟着 {@link #switchStore} 一起原子替换——否则切库后新库的
     * 文档会带着旧库的 scopeId，{@code documentId} 随之算错。
     */
    private volatile KnowledgeScopeStore scopeStore;
    private final List<Consumer<Boolean>> readinessListeners = new CopyOnWriteArrayList<>();
    /** 上一次广播的就绪状态，供 {@link #fireIfChanged()} 判断"是否真的变化了"（A3）。 */
    private volatile boolean lastReadyState;

    /**
     * 单一入口工厂（§4.10）：CLI 与 Web 都应调用这个方法构造服务，而不是各自
     * {@code new QdrantStoreAdapter()} —— 向量库类型、热切换、Catalog 分区等逻辑
     * 只在这里组装一次。
     */
    public static KnowledgeBaseService create(KnowledgeBaseConfig kbConfig) {
        VectorStoreHolder holder = new VectorStoreHolder(kbConfig.getStore());
        EmbeddingProvider embeddingProvider = new com.zl.ai.gladosclaw.knowledge.embedding.OpenAiCompatibleEmbeddingProvider(
                kbConfig.getEmbedding());
        return new KnowledgeBaseService(kbConfig, holder, embeddingProvider);
    }

    public KnowledgeBaseService(KnowledgeBaseConfig config, VectorStoreHolder storeHolder,
                                 EmbeddingProvider embeddingProvider) {
        this.config = config;
        this.storeHolder = storeHolder;
        this.embeddingProvider = embeddingProvider;
        this.catalog = new KnowledgeBaseCatalog(storeHolder.fingerprint());
        this.keywordIndexStore = new KeywordIndexStore(storeHolder.fingerprint());
        this.scopeStore = new KnowledgeScopeStore(storeHolder.fingerprint());
        this.lastReadyState = isReady();
    }

    /** 供 Web 层在复用本服务时取回同一个向量库适配器实例（避免重复 new，见 K6）。 */
    public VectorStoreAdapter vectorStore() {
        return storeHolder.current();
    }

    public VectorStoreHolder storeHolder() {
        return storeHolder;
    }

    /** 供 Web 层在复用本服务时取回同一个 embedding 适配器实例（避免重复 new，见 K6）。 */
    public EmbeddingProvider embeddingProvider() {
        return embeddingProvider;
    }

    public KnowledgeBaseConfig config() {
        return config;
    }

    /** 当前分区的导入来源范围登记表（§4.6）；切库后自动换成新分区的实例。 */
    public KnowledgeScopeStore scopeStore() {
        return scopeStore;
    }

    /** 当前知识库数量（状态条/切库响应用），不触发 discover，只读本地 Catalog。 */
    public int catalogSize() {
        return catalog.listKbIds().size();
    }

    /**
     * 知识库功能是否可用。**本地索引轨不依赖向量库与 embedding**，所以只看总开关——
     * 这是「轻量用户不配模型也能用」的关键：这里返回 false 会让工具不注册、页面不注入目录，
     * 整块功能等于消失。
     */
    public boolean isReady() {
        return config.isEnabled();
    }

    /**
     * 高级轨（向量库）是否就绪：已启用 + embedding 已配置 + 适配器初始化成功。
     * 只用于决定「要不要走向量分支」和设置页的状态展示，<b>不参与</b> {@link #isReady()}。
     */
    public boolean vectorReady() {
        return config.semanticWanted() && storeHolder.current() != null;
    }

    /** 该知识库是否使用本地索引轨；未知/未登记返回 false（按向量轨处理，保持升级兼容）。 */
    public boolean isLocal(String kbId) {
        return catalog.isLocal(kbId);
    }

    /** 注册就绪状态变化监听器（CLI/Web 共用，驱动 {@code knowledge_base_search} 工具动态注册）。 */
    public void addReadinessListener(Consumer<Boolean> listener) {
        readinessListeners.add(listener);
    }

    /**
     * 重新评估就绪状态，仅在真的变化时才广播（A3）。公开供配置变更入口在"不经过
     * {@link #switchStore}"的场景下主动调用——例如仅保存了 Embedding 配置：此时向量库
     * 适配器没变，但"整体是否就绪"可能从 false 变成 true（先配好向量库、后配 Embedding
     * 的顺序），如果没人调用这个方法，{@code knowledge_base_search} 工具永远不会被动态注册。
     */
    public void refreshReadiness() {
        fireIfChanged();
    }

    /** 只在 {@link #isReady()} 相对上一次广播的状态真的变化时才通知监听器，避免无意义重复触发。 */
    private void fireIfChanged() {
        boolean ready = isReady();
        if (ready == lastReadyState) {
            return;
        }
        lastReadyState = ready;
        for (Consumer<Boolean> listener : readinessListeners) {
            listener.accept(ready);
        }
    }

    // ==================== 向量库切换（§4.10） ====================

    /**
     * 切换向量库配置：构建新适配器 → 在写锁内把 adapter/fingerprint/catalog/
     * keywordIndexStore 一并原子替换 → 释放写锁后关闭旧适配器 → 触发就绪状态广播（A1）。
     *
     * <p>旧适配器放在释放写锁之后才关闭——{@code close()} 可能涉及网络/IO，若在锁内调用会
     * 不必要地拖长写锁持有时间，阻塞其他等待读锁的 ingest/retrieve。</p>
     *
     * @return 切换后是否落地一个可用适配器（{@code false} 表示类型未知/初始化失败）
     */
    public boolean switchStore(VectorStoreConfig newConfig) {
        VectorStoreAdapter old;
        boolean ok;
        KnowledgeBaseCatalog previousCatalog;
        KeywordIndexStore previousKeywordIndex;
        KnowledgeScopeStore previousScopes;
        String previousFingerprint;
        stateLock.writeLock().lock();
        try {
            previousCatalog = this.catalog;
            previousKeywordIndex = this.keywordIndexStore;
            previousScopes = this.scopeStore;
            previousFingerprint = storeHolder.fingerprint();
            old = storeHolder.switchStore(newConfig);
            String newFingerprint = storeHolder.fingerprint();
            this.catalog = new KnowledgeBaseCatalog(newFingerprint);
            this.keywordIndexStore = new KeywordIndexStore(newFingerprint);
            this.scopeStore = new KnowledgeScopeStore(newFingerprint);
            migrateLocalKnowledgeBases(previousCatalog, previousKeywordIndex, previousScopes,
                    previousFingerprint, newFingerprint);
            ok = storeHolder.current() != null;
        } finally {
            stateLock.writeLock().unlock();
        }
        if (old != null) {
            try {
                old.close();
            } catch (RuntimeException e) {
                logger.warn("关闭旧向量库适配器时出错，已忽略", Map.of(
                        "error", e.getMessage() == null ? "" : e.getMessage()));
            }
        }
        fireIfChanged();
        return ok;
    }

    /**
     * 切换向量库配置时把<b>本地轨</b>知识库带到新分区。
     *
     * <p>为什么必须做：{@code catalog-<fp>.json} 与 {@code <fp>/<kbId>.kwi} 都按向量库指纹分区。
     * 本地轨的定义是"与向量库无关"，如果用户先用本地索引建库、之后又去设置里配了 Qdrant，
     * 指纹一变这些库就会从列表里消失（数据还在旧目录里），看起来完全像数据丢失。</p>
     *
     * <p>只迁移 {@code backend=local} 的条目：向量轨知识库本来就属于旧向量库，换库后不该
     * 出现在新分区里，这是既有语义。</p>
     */
    private void migrateLocalKnowledgeBases(KnowledgeBaseCatalog previousCatalog,
            KeywordIndexStore previousIndex, KnowledgeScopeStore previousScopes,
            String previousFingerprint, String newFingerprint) {
        if (previousFingerprint != null && previousFingerprint.equals(newFingerprint)) {
            return;
        }
        for (StoreCollection collection : previousCatalog.listAll()) {
            String kbId = collection.kbId();
            if (!previousCatalog.isLocal(kbId)) {
                continue;
            }
            catalog.register(collection, KnowledgeBaseCatalog.BACKEND_LOCAL);
            List<KnowledgeBaseCatalog.DocumentEntry> documents = previousCatalog.documents(kbId);
            if (documents != null && !documents.isEmpty()) {
                catalog.mergeDocuments(kbId, documents);
            }
            moveIfAbsent(previousIndex.pathFor(kbId), keywordIndexStore.pathFor(kbId));
        }
        copyIfAbsent(previousScopes.filePath(), scopeStore.filePath());
    }

    private void moveIfAbsent(Path from, Path to) {
        if (from == null || to == null || from.equals(to)) return;
        try {
            if (!Files.exists(from) || Files.exists(to)) return;
            Files.createDirectories(to.getParent());
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            logger.warn("本地索引文件迁移失败，该知识库需要重新导入", Map.of(
                    "from", String.valueOf(from), "error", e.getMessage() == null ? "" : e.getMessage()));
        }
    }

    private void copyIfAbsent(Path from, Path to) {
        if (from == null || to == null || from.equals(to)) return;
        try {
            if (!Files.exists(from) || Files.exists(to)) return;
            Files.createDirectories(to.getParent());
            Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            logger.warn("来源范围登记表迁移失败", Map.of(
                    "from", String.valueOf(from), "error", e.getMessage() == null ? "" : e.getMessage()));
        }
    }

    // ==================== 知识库注册表 ====================

    public boolean exists(String kbId) {
        stateLock.readLock().lock();
        try {
            return catalog.contains(kbId);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    public List<String> listKnowledgeBaseIds() {
        stateLock.readLock().lock();
        try {
            return catalog.listKbIds();
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** 按实现轨筛选知识库 id；{@code backend} 非法时返回空列表。 */
    public List<String> listKnowledgeBaseIds(String backend) {
        stateLock.readLock().lock();
        try {
            if (!KnowledgeBaseCatalog.BACKEND_LOCAL.equals(backend)
                    && !KnowledgeBaseCatalog.BACKEND_VECTOR.equals(backend)) {
                return List.of();
            }
            return catalog.listKbIdsByBackend(backend);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /**
     * 已登记的知识库文档块数量：向量库总条数去掉哨兵记录本身（§4.4）。
     *
     * <p>只在该知识库<b>确实有哨兵</b>时才减 1（2026-10-17 评审修订）：legacy 自动回灌
     * 登记但未补写哨兵（{@link KnowledgeBaseCatalog#isSentinelMissing}）的知识库，向量库里
     * 根本没有那条哨兵记录可减，unconditional {@code total - 1} 会把用户真实的最后一个
     * 分段也算丢，导致计数少报一个。</p>
     */
    public long count(String kbId) throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            if (catalog.isLocal(kbId)) {
                requireCollection(kbId);
                return keywordIndexStore.indexFor(kbId).docCount();
            }
            catalog.ensureBackfilled(storeHolder.current());
            StoreCollection collection = requireCollection(kbId);
            VectorStoreAdapter adapter = requireAdapter();
            long total = adapter.count(collection).orElse(0L);
            if (catalog.isSentinelMissing(kbId)) {
                return Math.max(0, total);
            }
            return Math.max(0, total - 1); // 去掉哨兵记录
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /**
     * 建库并登记物理定位（§4.4 可读性改造）。
     *
     * <p>物理集合名不再由适配器内部拼装，而是由 {@link PhysicalNamePolicy} 解析（预览接口
     * {@link #previewPhysicalName} 走同一份逻辑，避免"预览看到的和真正建出来的不一致"）。
     * 名字里带用户别名时可能撞上另一个已登记知识库的物理名——这种冲突在本地就能判定，
     * 直接拒绝，不要落到向量库层面变成一个已存在集合的归属校验失败。</p>
     *
     * @param alias 用户填写的可读别名；{@code null}/空白表示不填，由 kbId 抽可读段
     */
    public void createBase(String kbId, String alias) throws KnowledgeBaseException {
        createBase(kbId, alias, KnowledgeBaseCatalog.BACKEND_VECTOR);
    }

    /**
     * 建库（不指定别名）：默认走向量轨，保持既有调用方语义不变。
     * 需要本地轨时用 {@link #createBase(String, String, String)}。
     */
    public void createBase(String kbId) throws KnowledgeBaseException {
        createBase(kbId, null, KnowledgeBaseCatalog.BACKEND_VECTOR);
    }

    /**
     * 建库并登记物理定位（§4.4 可读性改造），支持双轨。
     *
     * <p>{@code backend=local}（默认轨）：只登记一条 {@code dimension=0} 的本地定位，不触碰
     * 向量库、不调 embedding、不写哨兵——这条轨的价值就在于"没有任何外部依赖"。
     * {@code backend=vector}：与改造前完全一致，物理名仍由适配器的 {@link NamingRule} 解析。</p>
     *
     * <p>物理集合名不再由适配器内部拼装，而是由 {@link PhysicalNamePolicy} 解析（预览接口
     * {@link #previewPhysicalName} 走同一份逻辑，避免"预览看到的和真正建出来的不一致"）。
     * 名字里带用户别名时可能撞上另一个已登记知识库的物理名——这种冲突在本地就能判定，
     * 直接拒绝，不要落到向量库层面变成一个已存在集合的归属校验失败。</p>
     *
     * @param alias   用户填写的可读别名；{@code null}/空白表示不填，由 kbId 抽可读段
     * @param backend {@link KnowledgeBaseCatalog#BACKEND_LOCAL} 或
     *                {@link KnowledgeBaseCatalog#BACKEND_VECTOR}；未知值按向量轨处理
     */
    public void createBase(String kbId, String alias, String backend) throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            requireEnabled();
            boolean local = KnowledgeBaseCatalog.BACKEND_LOCAL.equals(backend);
            if (!local) {
                requireVector();
                catalog.ensureBackfilled(storeHolder.current());
            }
            if (catalog.contains(kbId)) {
                throw new KnowledgeBaseException("already_exists", "知识库 '" + kbId + "' 已存在", false);
            }
            NamingRule naming = local ? NamingRule.lenient() : requireAdapter().capabilities().naming();
            PhysicalNamePolicy.ResolvedName resolved = PhysicalNamePolicy.resolve(
                    config.getStore().getCollectionPrefix(), kbId, alias, naming);
            requirePhysicalNameFree(resolved.physicalName());

            if (local) {
                // 本地轨没有"维度"概念：0 表示未知，也让高级轨的维度校验自然跳过这个库。
                catalog.register(new StoreCollection(kbId, resolved.physicalName(), null, 0),
                        KnowledgeBaseCatalog.BACKEND_LOCAL);
                return;
            }

            VectorStoreAdapter adapter = requireAdapter();
            StoreCollection requested = new StoreCollection(kbId, resolved.physicalName(), null,
                    embeddingProvider.dimension());
            StoreCollection collection = adapter.ensureCollection(requested);
            catalog.register(collection);
            writeSentinel(adapter, collection);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** 物理集合名在本分区内必须唯一：同名会让两个知识库互相覆盖数据、互相删除对方的分段。 */
    private void requirePhysicalNameFree(String physicalName) throws KnowledgeBaseException {
        for (StoreCollection registered : catalog.listAll()) {
            if (physicalName.equals(registered.physicalName())) {
                throw new KnowledgeBaseException("physical_name_conflict",
                        "物理集合名 '" + physicalName + "' 已被知识库 '" + registered.kbId()
                                + "' 占用，请换一个别名", false);
            }
        }
    }

    public void deleteBase(String kbId) throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            requireEnabled();
            StoreCollection collection = requireCollection(kbId);
            if (!catalog.isLocal(kbId)) {
                catalog.ensureBackfilled(storeHolder.current());
                requireAdapter().drop(collection);
            }
            catalog.remove(kbId);
            keywordIndexStore.drop(kbId);
            scopeStore.removeBase(kbId);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** 入库并返回实际写入的分段（chunk）数量，供调用方展示「入库成功，写入 N 个分段」。 */
    public int ingest(String kbId, List<IngestSource> sources) throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            return ingestLocked(kbId, sources).chunks();
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /**
     * 一次 ingest 的完整结果：对外仍只暴露 chunk 数，替换流程还需要本次写入的 docId
     * 来计算 {@code stale = oldDocIds - newDocIds}。
     */
    private record IngestResult(int chunks, List<String> docIds) {
    }

    private IngestResult ingestLocked(String kbId, List<IngestSource> sources) throws KnowledgeBaseException {
        requireEnabled();
        StoreCollection collection = requireCollection(kbId);
        boolean local = catalog.isLocal(kbId);
        VectorStoreAdapter adapter = null;
        if (!local) {
            catalog.ensureBackfilled(storeHolder.current());
            adapter = requireAdapter();
        }

        if (sources == null || sources.isEmpty()) {
            return new IngestResult(0, List.of());
        }

        // 维度一致性校验（B7）：模型切换后维度变了，不能再往按旧维度建库的集合写入——
        // 向量库层通常会直接拒绝写入或写入错误形状的数据，这里提前给出明确错误。
        // 本地轨没有向量，也就不存在维度概念，不参与这项校验。
        if (!local) {
            requireDimensionMatch(kbId, collection);
        }

        ChunkingConfig chunking = config.getChunking();

        List<String> chunkTexts = new ArrayList<>();
        List<Map<String, String>> chunkMetadata = new ArrayList<>();
        List<String> chunkDocIds = new ArrayList<>();
        // 本次 ingest 涉及的文档清单：sourceKey → 标题/分段数。同一 sourceKey 的多份来源
        // 累加分段数，标题取最后一次出现的值（重命名后覆盖旧标题，KB-07）。
        Map<String, String> titlesBySourceKey = new LinkedHashMap<>();
        Map<String, Integer> chunksBySourceKey = new LinkedHashMap<>();

        for (IngestSource source : sources) {
            String displayTitle = DocumentTitles.resolve(source.title(), source.text());
            String sourceKey = resolveSourceKey(source);
            List<String> chunks = TextChunker.chunk(source.text(), chunking.getMaxChars(), chunking.getOverlap());
            for (int i = 0; i < chunks.size(); i++) {
                String chunkText = chunks.get(i);
                Map<String, String> metadata = new HashMap<>(source.metadata() == null ? Map.of() : source.metadata());
                metadata.put("title", displayTitle);
                metadata.put("chunkIndex", String.valueOf(i));
                // 每个分段都带稳定来源标识，后续按来源删除/替换时可直接从关键词索引
                // 反查全部 docId，不依赖标题（标题可重名、可重命名）。
                metadata.put("sourceKey", sourceKey);

                chunkTexts.add(chunkText);
                chunkMetadata.add(metadata);
                chunkDocIds.add(chunkDocId(displayTitle, i, chunkText));
            }
            if (!chunks.isEmpty()) {
                titlesBySourceKey.put(sourceKey, displayTitle);
                chunksBySourceKey.merge(sourceKey, chunks.size(), Integer::sum);
            }
        }

        if (chunkTexts.isEmpty()) {
            return new IngestResult(0, List.of());
        }

        // 向量写入只在高级轨发生。本地轨的"入库"就是写关键词索引 + 登记文档清单——
        // 不调 embedding、不碰任何外部服务，因此断网/无模型也能入库。
        if (!local) {
            List<float[]> vectors = embeddingProvider.embed(chunkTexts);
            List<VectorRecord> records = new ArrayList<>(chunkTexts.size());
            for (int i = 0; i < chunkTexts.size(); i++) {
                records.add(new VectorRecord(kbId, chunkDocIds.get(i), vectors.get(i),
                        chunkMetadata.get(i), chunkTexts.get(i)));
            }
            upsertInBatches(adapter, collection, records);
        }

        // 本地关键词索引同步写（含元数据），与向量库写入在同一次请求内完成（§4.5）。
        for (int i = 0; i < chunkTexts.size(); i++) {
            keywordIndexStore.put(kbId, chunkDocIds.get(i), chunkTexts.get(i), chunkMetadata.get(i));
        }

        if (!local) {
            ensureSentinelAfterWrite(kbId, collection, adapter);
        }

        // 文档清单登记（纯本地 Catalog，失败不影响已经成功的入库）：标题用于系统提示里的
        // 知识库目录与检索结果的引用标注，不参与向量检索本身。
        try {
            long ingestedAt = Instant.now().toEpochMilli();
            List<KnowledgeBaseCatalog.DocumentEntry> entries = new ArrayList<>(chunksBySourceKey.size());
            for (Map.Entry<String, Integer> entry : chunksBySourceKey.entrySet()) {
                entries.add(new KnowledgeBaseCatalog.DocumentEntry(
                        titlesBySourceKey.get(entry.getKey()), entry.getValue(), ingestedAt, entry.getKey()));
            }
            catalog.mergeDocuments(kbId, entries);
        } catch (RuntimeException e) {
            logger.warn("知识库文档登记失败（不影响入库）", Map.of(
                    "kbId", kbId,
                    "error", e.getMessage() == null ? "" : e.getMessage()));
        }

        return new IngestResult(chunkTexts.size(), List.copyOf(chunkDocIds));
    }

    // ==================== 受控来源入库（§4.6 / FR-D02~D04） ====================

    /**
     * 按受控来源身份入库一份文档（FR-D02）：{@code documentId} 由 kbId + scopeId + 规范化
     * 相对路径派生，标题只作为展示字段。
     *
     * <p>为什么不复用 {@link #ingest}：{@code ingest} 的分段 id 由"标题+序号+正文"算出，
     * 标题一改、或两份不同路径的文件正文相同，就会算成同一个 id 互相覆盖——这正是"批量导入
     * 后多份文件像被合成一篇"的根因。新链路把身份锚定在服务端发放的 scopeId + 浏览器返回的
     * 相对路径上：不同路径即不同文档，相同正文也各有独立登记与分段。</p>
     *
     * <p>幂等与冲突：同路径同内容返回 {@link IngestOutcome.Status#SKIPPED_UNCHANGED} 且不写
     * 任何数据；同路径内容变化默认返回 {@link IngestOutcome.Status#CONFLICT}，只有调用方显式
     * 声明 {@link IngestDocument.Mode#REPLACE} 才走"先写新、再删旧"的替换流程。</p>
     *
     * <p>写入分阶段（FR-D04）：向量写入成功但关键词索引或 Catalog 登记失败时返回
     * {@link IngestOutcome.Status#PARTIAL} 并说明失败阶段——数据确实已经写进去了，不能对调用方
     * 谎报"完整成功"。向量写入本身失败则让 {@link KnowledgeBaseException} 直接抛出，由 Web 层
     * 映射成失败响应。</p>
     *
     * @throws IllegalArgumentException 相对路径非法（绝对路径/{@code ..}/控制字符/过长），Web 层转 400
     */
    public IngestOutcome ingestDocument(String kbId, IngestDocument document) throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            return ingestDocumentLocked(kbId, document);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    private IngestOutcome ingestDocumentLocked(String kbId, IngestDocument document) throws KnowledgeBaseException {
        requireEnabled();
        StoreCollection collection = requireCollection(kbId);
        boolean local = catalog.isLocal(kbId);
        VectorStoreAdapter adapter = null;
        if (!local) {
            catalog.ensureBackfilled(storeHolder.current());
            adapter = requireAdapter();
            requireDimensionMatch(kbId, collection);
        }

        IngestDocument.Source source = document == null ? null : document.source();
        if (source == null) {
            throw new KnowledgeBaseException("invalid_source", "缺少受控来源信息", false);
        }
        if (source.kind() == null || !IngestDocument.KIND_BROWSER_FILE.equalsIgnoreCase(source.kind().trim())) {
            throw new KnowledgeBaseException("invalid_source",
                    "不支持的来源类型: " + (source.kind() == null ? "" : source.kind()), false);
        }
        if (source.scopeId() == null || source.scopeId().isBlank()) {
            throw new KnowledgeBaseException("invalid_source", "来源范围标识不能为空", false);
        }
        if (source.relativePath() == null || source.relativePath().isBlank()) {
            throw new KnowledgeBaseException("invalid_source", "相对路径不能为空", false);
        }
        String text = document.text();
        if (text == null || text.isBlank()) {
            throw new KnowledgeBaseException("empty_content", "入库文本不能为空", false);
        }

        // scopeId 必须由本库发放（防把 A 库的 scopeId 用到 B 库上，S-01）：require 在缺失或
        // 跨库时抛 scope_not_found；确认属于本库后再 touch 记录一次使用。
        scopeStore.require(kbId, source.scopeId());
        scopeStore.touch(kbId, source.scopeId());

        // 路径规范化失败（绝对路径/.. /控制字符）抛 IllegalArgumentException，由 Web 层转 400。
        String path = DocumentIdentity.normalizeRelativePath(source.relativePath());
        String documentId = DocumentIdentity.documentId(kbId, source.scopeId(), path);
        String sourceKey = DocumentIdentity.sourceKey(documentId);
        String contentHash = DocumentIdentity.contentHash(text);
        String title = DocumentTitles.resolve(document.title(), text);

        // 只认"documentId 真的相等"的登记条目：catalog.findDocument 还会按 sourceKey/标题兜底
        // 命中，用兜底结果去判幂等会把别的文档误当成这一篇（例如标题恰好等于 documentId）。
        KnowledgeBaseCatalog.DocumentEntry existing = catalog.findDocument(kbId, documentId);
        if (existing != null && documentId.equals(existing.documentId())) {
            if (contentHash.equals(existing.contentHash())) {
                return IngestOutcome.skippedUnchanged(documentId, sourceKey, title, path, existing.chunkCount());
            }
            if (document.mode() != IngestDocument.Mode.REPLACE) {
                return IngestOutcome.conflict(documentId, sourceKey, title, path, existing.chunkCount(),
                        "同一来源的内容已变化，需要确认替换");
            }
            return replaceIdentityDocumentLocked(kbId, collection, adapter, documentId, source.scopeId(),
                    sourceKey, title, path, contentHash, text);
        }
        return createIdentityDocumentLocked(kbId, collection, adapter, documentId, source.scopeId(),
                sourceKey, title, path, contentHash, text);
    }

    /** 新身份文档的首次入库：写分段 → 补哨兵 → 写关键词索引 → 登记 Catalog（任一步失败转 PARTIAL）。 */
    private IngestOutcome createIdentityDocumentLocked(String kbId, StoreCollection collection,
            VectorStoreAdapter adapter, String documentId, String scopeId, String sourceKey, String title,
            String relativePath, String contentHash, String text) throws KnowledgeBaseException {
        ChunkWrite write = writeIdentityChunks(kbId, collection, adapter, documentId, sourceKey, title,
                relativePath, contentHash, text);
        ensureSentinelAfterWrite(kbId, collection, adapter);
        int chunks = write.chunkIds().size();
        if (!write.keywordIndexWritten()) {
            return IngestOutcome.partial(documentId, sourceKey, title, relativePath, chunks,
                    "向量已写入，但关键词索引写入失败；请执行一致性检查后重试");
        }
        if (!registerDocumentEntry(kbId, documentId, scopeId, relativePath, title, chunks, sourceKey, contentHash)) {
            return IngestOutcome.partial(documentId, sourceKey, title, relativePath, chunks,
                    "向量已写入，但文档登记失败；请执行一致性检查后重试");
        }
        return IngestOutcome.created(documentId, sourceKey, title, relativePath, chunks);
    }

    /**
     * 同来源内容变化的确认替换：沿用"先写新、再删旧"的既有纪律（向量库没有事务，先删旧一旦
     * 新内容写失败就真的丢数据）。
     *
     * <p>旧分段按 {@code sourceKey} 定位——新身份条目每个分段都带 {@code sourceKey}，与
     * documentId 同源，不需要也不应该退回标题匹配。清理失败时抛
     * {@code replace_cleanup_failed}，明确告知"新内容已写入、旧分段仍在"，绝不假装回滚。</p>
     */
    private IngestOutcome replaceIdentityDocumentLocked(String kbId, StoreCollection collection,
            VectorStoreAdapter adapter, String documentId, String scopeId, String sourceKey, String title,
            String relativePath, String contentHash, String text) throws KnowledgeBaseException {
        List<String> oldDocIds = keywordIndexStore.docIdsByMetadata(kbId, "sourceKey", sourceKey);

        ChunkWrite write = writeIdentityChunks(kbId, collection, adapter, documentId, sourceKey, title,
                relativePath, contentHash, text);
        ensureSentinelAfterWrite(kbId, collection, adapter);

        Set<String> newDocIds = Set.copyOf(write.chunkIds());
        List<String> stale = new ArrayList<>();
        for (String oldDocId : oldDocIds) {
            if (!newDocIds.contains(oldDocId)) {
                stale.add(oldDocId);
            }
        }
        try {
            deleteChunks(collection, adapter, stale);
            keywordIndexStore.deleteAll(kbId, stale);
        } catch (KnowledgeBaseException | RuntimeException e) {
            String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new KnowledgeBaseException("replace_cleanup_failed",
                    "新内容已写入，但旧分段清理失败，可重试；失败原因: " + detail, true, e);
        }

        int chunks = write.chunkIds().size();
        if (!write.keywordIndexWritten()) {
            return IngestOutcome.partial(documentId, sourceKey, title, relativePath, chunks,
                    "向量已写入，但关键词索引写入失败；请执行一致性检查后重试");
        }
        if (!registerDocumentEntry(kbId, documentId, scopeId, relativePath, title, chunks, sourceKey, contentHash)) {
            return IngestOutcome.partial(documentId, sourceKey, title, relativePath, chunks,
                    "向量已写入，但文档登记失败；请执行一致性检查后重试");
        }
        return IngestOutcome.created(documentId, sourceKey, title, relativePath, chunks);
    }

    /** 一次身份入库写入的分段结果：分段 id + 关键词索引是否写入成功。 */
    private record ChunkWrite(List<String> chunkIds, boolean keywordIndexWritten) {
    }

    /**
     * 写入新身份文档的全部分段：embed → 分批 upsert 向量 → 同步写本地关键词索引（§4.5）。
     *
     * <p>分段 metadata 携带 {@code documentId/relativePath/contentHash/identityVersion}
     * （FR-D03），分段 id 由 {@link DocumentIdentity#chunkId} 从 documentId 派生——不同路径的
     * 相同正文因此得到不同的分段 id，不会再互相覆盖。</p>
     *
     * <p>向量写入失败直接抛异常（调用方按失败处理）；关键词索引写失败只记日志并回传
     * {@code false}，由调用方决定返回 {@link IngestOutcome.Status#PARTIAL}。</p>
     */
    private ChunkWrite writeIdentityChunks(String kbId, StoreCollection collection, VectorStoreAdapter adapter,
            String documentId, String sourceKey, String title, String relativePath, String contentHash, String text)
            throws KnowledgeBaseException {
        ChunkingConfig chunking = config.getChunking();
        List<String> chunks = TextChunker.chunk(text, chunking.getMaxChars(), chunking.getOverlap());
        if (chunks.isEmpty()) {
            return new ChunkWrite(List.of(), true);
        }

        List<String> chunkDocIds = new ArrayList<>(chunks.size());
        List<Map<String, String>> chunkMetadata = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            String chunkText = chunks.get(i);
            Map<String, String> metadata = new HashMap<>();
            metadata.put("title", title);
            metadata.put("chunkIndex", String.valueOf(i));
            metadata.put("sourceKey", sourceKey);
            metadata.put("documentId", documentId);
            metadata.put("relativePath", relativePath);
            metadata.put("contentHash", contentHash);
            metadata.put("identityVersion", String.valueOf(IDENTITY_VERSION));
            chunkMetadata.add(metadata);
            chunkDocIds.add(DocumentIdentity.chunkId(documentId, i, chunkText));
        }

        // adapter 为 null 表示本地轨：跳过 embedding 与向量写入，只写本地关键词索引。
        if (adapter != null) {
            List<float[]> vectors = embeddingProvider.embed(chunks);
            List<VectorRecord> records = new ArrayList<>(chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                records.add(new VectorRecord(kbId, chunkDocIds.get(i), vectors.get(i),
                        chunkMetadata.get(i), chunks.get(i)));
            }
            upsertInBatches(adapter, collection, records);
        }

        boolean keywordIndexWritten = true;
        try {
            for (int i = 0; i < chunks.size(); i++) {
                keywordIndexStore.put(kbId, chunkDocIds.get(i), chunks.get(i), chunkMetadata.get(i));
            }
        } catch (RuntimeException e) {
            keywordIndexWritten = false;
            logger.warn("关键词索引写入失败（向量已写入，将返回部分完成）", Map.of(
                    "kbId", kbId, "documentId", documentId,
                    "error", e.getMessage() == null ? "" : e.getMessage()));
        }
        return new ChunkWrite(List.copyOf(chunkDocIds), keywordIndexWritten);
    }

    /**
     * 登记/更新文档清单条目（纯本地 Catalog）。
     *
     * @return 是否成功落盘；失败只记日志并回传 {@code false}，由调用方转成
     *         {@link IngestOutcome.Status#PARTIAL}
     */
    private boolean registerDocumentEntry(String kbId, String documentId, String scopeId, String relativePath,
            String title, int chunkCount, String sourceKey, String contentHash) {
        try {
            return catalog.mergeDocuments(kbId, List.of(new KnowledgeBaseCatalog.DocumentEntry(
                    documentId, scopeId, relativePath, title, chunkCount, Instant.now().toEpochMilli(),
                    sourceKey, contentHash, IDENTITY_VERSION)));
        } catch (RuntimeException e) {
            logger.warn("知识库文档登记失败", Map.of(
                    "kbId", kbId, "documentId", documentId,
                    "error", e.getMessage() == null ? "" : e.getMessage()));
            return false;
        }
    }

    /** metadata 中可作为稳定来源标识的键，按优先级尝试。 */
    private static final String[] SOURCE_KEY_METADATA_KEYS = {"source", "id", "url", "path"};

    /**
     * 计算文档的稳定来源标识（KB-07）：优先 metadata 的 source/id/url/path；
     * 全缺失时退回正文 SHA-256。带字段前缀避免不同字段同值误合并。
     */
    private static String resolveSourceKey(IngestSource source) {
        Map<String, String> metadata = source.metadata();
        if (metadata != null) {
            for (String key : SOURCE_KEY_METADATA_KEYS) {
                String value = metadata.get(key);
                if (value != null && !value.isBlank()) {
                    return key + ":" + value.strip();
                }
            }
        }
        return "sha256:" + sha256(source.text());
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /**
     * 读取某知识库的文档清单：只读本地 Catalog（纯内存、无 IO），供系统提示注入目录。
     * 刻意不调用 {@link #count}——那会向向量库发起远程请求。
     */
    public List<KnowledgeBaseCatalog.DocumentEntry> documents(String kbId) {
        stateLock.readLock().lock();
        try {
            return catalog.documents(kbId);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /**
     * 读取某知识库的文档清单分页（纯本地内存，不触达向量库），供 Web 层的文档列表接口。
     */
    public KnowledgeBaseCatalog.DocumentPage documentsPage(String kbId, int offset, int limit,
                                                           String query, String scopeId) {
        stateLock.readLock().lock();
        try {
            return catalog.documentsPage(kbId, offset, limit, query, scopeId);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** 单篇文档正文的读取结果；{@code text} 是按 {@code offset/length} 截出的片段。 */
    public record DocumentContent(String documentId, String title, String relativePath,
                                  int totalChars, int offset, String text) {
        /** 是否还有后续内容（调用方可据此决定要不要再读一段）。 */
        public boolean hasMore() {
            return offset + text.length() < totalChars;
        }
    }

    /** 未指定 length 时一次返回的字符数：约 4k 字，对上下文友好，覆盖单篇文档的多数情况。 */
    private static final int DEFAULT_READ_CHARS = 4000;
    /** 单次读取上限：超过后靠 offset 续读，避免一次把整本书塞进上下文。 */
    private static final int MAX_READ_CHARS = 12000;

    /**
     * 读取一篇已登记文档的正文（可分段续读），供 {@code knowledge_base_read} 使用。
     *
     * <p>正文取自 L0 本地分段存储（{@code .kwi}，双轨共用同一份），向量库里只有向量与同一份
     * metadata。因此本地轨和向量轨在这里行为完全一致，也不会因为"高级轨"而多发一次网络请求。</p>
     *
     * <p>分段按 {@code chunkIndex} 排序后拼接，并去掉重叠窗口：入库按 {@code maxChars/overlap}
     * 切窗，第 i+1 段的开头就是第 i 段的末尾 {@code overlap} 个字符，直接拼会让正文出现重复段落。
     * 去重长度以配置的 {@code overlap} 为上界（{@link TextChunker} 保证不会超过它），按"最长
     * 可匹配前缀"精确匹配，因此即使 chunking 配置在两次入库之间被改小也能正确工作——
     * 只会少去掉一点重复，不会误删正文。</p>
     *
     * @param documentKey documentId / sourceKey / 标题（三者任一，见 {@code findDocument}）
     * @param offset      起始字符偏移，负数按 0 处理
     * @param length      本次最多返回的字符数；≤0 用默认值，超过上限按上限截断
     * @throws KnowledgeBaseException 知识库未启用/不存在 {@code not_found}、文档未登记
     *                                {@code document_not_found}、正文未在本机留存
     *                                {@code document_not_tracked}
     */
    public DocumentContent readDocument(String kbId, String documentKey, int offset, int length)
            throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            requireEnabled();
            requireCollection(kbId);
            if (documentKey == null || documentKey.isBlank()) {
                throw new KnowledgeBaseException("document_required", "必须指定要读取的文档", false);
            }
            KnowledgeBaseCatalog.DocumentEntry entry = catalog.findDocument(kbId, documentKey.strip());
            if (entry == null) {
                throw new KnowledgeBaseException("document_not_found",
                        "知识库 '" + kbId + "' 中没有文档 '" + documentKey + "'", false);
            }

            String documentId = entry.documentId();
            List<String> chunkIds = documentId == null || documentId.isBlank()
                    ? keywordIndexStore.docIdsByMetadata(kbId, "title", entry.title())
                    : keywordIndexStore.docIdsByMetadata(kbId, DOCUMENT_ID_FIELD, documentId);
            if (chunkIds.isEmpty()) {
                throw new KnowledgeBaseException("document_not_tracked",
                        "文档「" + entry.title() + "」的正文未在本机留存（例如从向量库回灌的旧集合），"
                                + "请改用 knowledge_base_search 检索", false);
            }

            String fullText = joinChunks(kbId, sortByChunkIndex(kbId, chunkIds));
            int total = fullText.length();
            int safeOffset = Math.max(0, Math.min(offset, total));
            int safeLength = length <= 0 ? DEFAULT_READ_CHARS : Math.min(length, MAX_READ_CHARS);
            int end = Math.min(total, safeOffset + safeLength);
            // 不把代理对（emoji 等增补平面字符）切成两半，否则返回的是半个非法字符。
            if (end > safeOffset && end < total
                    && Character.isHighSurrogate(fullText.charAt(end - 1))
                    && Character.isLowSurrogate(fullText.charAt(end))) {
                end--;
            }
            return new DocumentContent(documentId, entry.title(), entry.relativePath(),
                    total, safeOffset, fullText.substring(safeOffset, end));
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** 按 metadata 的 {@code chunkIndex} 数值升序排列；缺失/非法值退回原顺序（末尾）。 */
    private List<String> sortByChunkIndex(String kbId, List<String> chunkIds) {
        List<String> sorted = new ArrayList<>(chunkIds);
        sorted.sort(Comparator.comparingInt(docId -> chunkIndexOf(kbId, docId)));
        return sorted;
    }

    private int chunkIndexOf(String kbId, String docId) {
        String raw = keywordIndexStore.metadataOf(kbId, docId).get("chunkIndex");
        if (raw == null || raw.isBlank()) {
            return Integer.MAX_VALUE;
        }
        try {
            return Integer.parseInt(raw.strip());
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    /** 拼接全部分段并去掉相邻重叠窗口。 */
    private String joinChunks(String kbId, List<String> chunkIds) {
        StringBuilder sb = new StringBuilder();
        KeywordIndex index = keywordIndexStore.indexFor(kbId);
        int overlapBound = overlapBound();
        for (String chunkId : chunkIds) {
            String chunk = index.text(chunkId);
            if (chunk == null || chunk.isEmpty()) {
                continue;
            }
            sb.append(chunk, overlapPrefixLength(sb, chunk, overlapBound), chunk.length());
        }
        return sb.toString();
    }

    /**
     * 去重扫描上界，与 {@link TextChunker} 的 {@code safeOverlap = min(overlap, maxChars-1)}
     * 保持一致：相邻分段最多只有这么多字符可能重叠。
     */
    private int overlapBound() {
        ChunkingConfig chunking = config.getChunking();
        return Math.max(0, Math.min(chunking.getOverlap(), chunking.getMaxChars() - 1));
    }

    /**
     * {@code chunk} 开头有多少字符已经出现在 {@code acc} 末尾，最多看 {@code bound} 个字符。
     *
     * <p>从最长的候选开始试（{@code acc} 末尾对齐），第一次命中就是最长重叠。上界必须卡在
     * {@code bound} 而不是"整个 chunk"：遇到重复排版的内容（表格、重复句式）时，整段 chunk
     * 都可能出现在上一段末尾，若无上界就会把整段正文当成重叠全部吞掉。</p>
     */
    private static int overlapPrefixLength(CharSequence acc, String chunk, int bound) {
        int limit = Math.min(Math.min(chunk.length(), acc.length()), bound);
        for (int len = limit; len > 0; len--) {
            if (regionMatches(acc, acc.length() - len, chunk, len)) {
                return len;
            }
        }
        return 0;
    }

    /** {@code acc[start..start+len)} 是否等于 {@code chunk[0..len)}。 */
    private static boolean regionMatches(CharSequence acc, int start, String chunk, int len) {
        for (int i = 0; i < len; i++) {
            if (acc.charAt(start + i) != chunk.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /** 该知识库在向量库里的物理集合名；未登记时返回 {@code null}。 */
    public String physicalName(String kbId) {
        stateLock.readLock().lock();
        try {
            StoreCollection collection = catalog.get(kbId);
            return collection == null ? null : collection.physicalName();
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** 本地登记的文档条数（纯内存，不触达向量库，因此不会像 {@link #count} 那样抛网络异常）。 */
    public int documentCount(String kbId) {
        stateLock.readLock().lock();
        try {
            return catalog.documentCount(kbId);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** 本地登记的分段数之和（上次 ingest 写入的规模，非向量库实时计数）。 */
    public long localChunkCount(String kbId) {
        stateLock.readLock().lock();
        try {
            return catalog.localChunkCount(kbId);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** 当前向量库类型（配置值，不代表连通性）；供 Web 层展示。 */
    public String storeType() {
        return config.getStore().getType();
    }

    /**
     * 预览 {@link #createBase(String, String)} 将会使用的物理集合名——与真正创建走同一份
     * {@link PhysicalNamePolicy#resolve} 逻辑，用户看到的就是最终会建出来的名字。
     *
     * @throws KnowledgeBaseException 未配置可用向量库时
     * @throws IllegalArgumentException kbId 为空或别名非法（{@link PhysicalNamePolicy#validateAlias}）
     */
    public PhysicalNamePolicy.ResolvedName previewPhysicalName(String kbId, String alias)
            throws KnowledgeBaseException {
        return previewPhysicalName(kbId, alias, KnowledgeBaseCatalog.BACKEND_VECTOR);
    }

    /**
     * 按实现轨预览物理名：本地轨用 {@link NamingRule#lenient()}，不要求向量库可用——
     * 否则"没配向量库就建不了库、连名字都预览不了"，正好是轻量轨要解决的问题。
     */
    public PhysicalNamePolicy.ResolvedName previewPhysicalName(String kbId, String alias, String backend)
            throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            boolean local = KnowledgeBaseCatalog.BACKEND_LOCAL.equals(backend);
            NamingRule naming = local ? NamingRule.lenient() : requireAdapter().capabilities().naming();
            return PhysicalNamePolicy.resolve(config.getStore().getCollectionPrefix(), kbId, alias, naming);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /**
     * 同步检查用的只读快照：返回该知识库的物理集合、向量库适配器和关键词索引。
     *
     * <p>这些成员都是私有字段，外部无法直接访问；此方法把它们一次性交给
     * {@link KnowledgeBaseSyncChecker}，避免为校验单独开放多个内部访问器。
     * 返回内容只用于读取，不做任何修改。</p>
     */
    public SyncCheckSnapshot snapshotForSyncCheck(String kbId) throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            requireUsable();
            StoreCollection collection = requireCollection(kbId);
            VectorStoreAdapter adapter = requireAdapter();
            KeywordIndexStore indexStore = keywordIndexStore;
            if (indexStore != null) {
                indexStore.ensureRebuiltIfMissing(kbId, collection, adapter);
            }
            return new SyncCheckSnapshot(collection, adapter, indexStore);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** 同步检查所需的只读句柄集合。 */
    public record SyncCheckSnapshot(StoreCollection collection,
                                    VectorStoreAdapter adapter,
                                    KeywordIndexStore indexStore) {
    }

    /**
     * 测试专用：直接拿到 catalog，用于在不走完整 ingest 流程的前提下构造比对场景。
     * 生产代码不要调用。
     */
    public KnowledgeBaseCatalog catalogForTest() {
        return catalog;
    }

    /**
     * 测试专用：直接拿到关键词索引存储，用于构造"索引与向量库不同步"的场景。
     * 生产代码不要调用。
     */
    public KeywordIndexStore keywordIndexStoreForTest() {
        return keywordIndexStore;
    }

    /**
     * 知识库读写在网络上的目标端点（向量库 URL + Embedding baseUrl），供审批卡展示
     * networkTargets。永远不包含 apiKey；去重、去空、保持配置顺序。
     */
    public List<String> networkEndpoints() {
        LinkedHashSet<String> endpoints = new LinkedHashSet<>();
        String storeUrl = config.getStore().getUrl();
        if (storeUrl != null && !storeUrl.isBlank()) {
            endpoints.add(storeUrl.strip());
        }
        String embeddingUrl = config.getEmbedding().getBaseUrl();
        if (embeddingUrl != null && !embeddingUrl.isBlank()) {
            endpoints.add(embeddingUrl.strip());
        }
        return List.copyOf(endpoints);
    }

    /** 一次来源替换的结果：写入的新分段数 + 清理掉的旧分段数。 */
    public record ReplaceResult(int chunks, int deletedChunks) {
    }

    /**
     * 删除一篇文档的全部历史分段（不可逆）。
     *
     * <p>定位顺序：Catalog 中按 {@code sourceKey} 找到登记条目 → 关键词索引里按
     * {@code sourceKey} metadata 枚举 docId；升级前的旧文档 metadata 没有
     * {@code sourceKey}，退回按标题定位，但同标题登记了多篇时拒绝（{@code
     * document_ambiguous}），无任何定位信息时抛 {@code document_not_tracked} 提示重新入库。</p>
     *
     * <p>删除顺序：向量库批删成功后才清理关键词索引与 Catalog，避免"本地已忘、远端还在"。
     * 向量库删除失败时 Catalog/关键词索引保持原样，调用方可重试。</p>
     *
     * @return 实际删除的分段数
     */
    public int deleteDocument(String kbId, String sourceKey) throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            requireEnabled();
            boolean local = catalog.isLocal(kbId);
            if (!local) {
                catalog.ensureBackfilled(storeHolder.current());
            }
            StoreCollection collection = requireCollection(kbId);
            VectorStoreAdapter adapter = local ? null : requireAdapter();
            KnowledgeBaseCatalog.DocumentEntry target = findRegisteredDocument(kbId, sourceKey);
            List<String> oldDocIds = locateDocumentChunks(kbId, target);

            deleteChunks(collection, adapter, oldDocIds);
            keywordIndexStore.deleteAll(kbId, oldDocIds);
            catalog.removeDocument(kbId, documentKeyOf(target));
            return oldDocIds.size();
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /**
     * 按稳定文档身份精确删除一篇文档（FR-R03）：重名不误删。
     *
     * <p>删除顺序与 {@link #deleteDocument} 一致（先向量库、再关键词索引、最后 Catalog），区别
     * 只在定位入口是 {@code documentId}。旧版登记没有 documentId，由
     * {@link #locateDocumentChunks} 退回标题路径，并在标题对应多篇登记时拒绝
     * （{@code document_ambiguous}）——刻意不提供"按标题删掉全部同名文档"的行为，一次误点不该
     * 抹掉另一篇的内容。</p>
     *
     * @return 实际删除的分段数
     * @throws KnowledgeBaseException 文档未登记 {@code document_not_tracked}、标题歧义
     *                                {@code document_ambiguous}
     */
    public int deleteDocumentById(String kbId, String documentId) throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            requireEnabled();
            boolean local = catalog.isLocal(kbId);
            if (!local) {
                catalog.ensureBackfilled(storeHolder.current());
            }
            StoreCollection collection = requireCollection(kbId);
            VectorStoreAdapter adapter = local ? null : requireAdapter();
            KnowledgeBaseCatalog.DocumentEntry target = findRegisteredDocumentById(kbId, documentId);
            List<String> oldDocIds = locateDocumentChunks(kbId, target);

            deleteChunks(collection, adapter, oldDocIds);
            keywordIndexStore.deleteAll(kbId, oldDocIds);
            catalog.removeDocumentById(kbId, documentId);
            return oldDocIds.size();
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** 按稳定文档标识定位 Catalog 条目（含 sourceKey/标题兜底）；未登记时抛 {@code document_not_tracked}。 */
    private KnowledgeBaseCatalog.DocumentEntry findRegisteredDocumentById(String kbId, String documentId)
            throws KnowledgeBaseException {
        KnowledgeBaseCatalog.DocumentEntry entry = catalog.findDocument(kbId, documentId);
        if (entry == null) {
            throw new KnowledgeBaseException("document_not_tracked",
                    "未找到文档 '" + (documentId == null ? "" : documentId) + "' 的登记信息", false);
        }
        return entry;
    }

    /**
     * 按 documentId/sourceKey/标题解析已登记文档（只读本地 Catalog），供 Web 层把用户传来的
     * 来源键归一成稳定文档身份；未登记返回 {@code null}。
     */
    public KnowledgeBaseCatalog.DocumentEntry findDocument(String kbId, String key) {
        stateLock.readLock().lock();
        try {
            return catalog.findDocument(kbId, key);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** 列出某知识库的导入来源范围（§4.6）；纯本地读，不触达向量库。 */
    public List<KnowledgeScopeStore.Scope> listScopes(String kbId) {
        stateLock.readLock().lock();
        try {
            return scopeStore.list(kbId);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /**
     * 新建一个导入来源范围（§4.6）：scopeId 由服务端发放并绑定当前知识库，浏览器只负责回传。
     * 同名来源每次调用都会得到新的 scopeId——"重新选一次文件夹"必须是新来源，否则两批文件会
     * 被当成同一来源而互相覆盖。
     *
     * @throws KnowledgeBaseException 知识库不存在时 {@code not_found}
     */
    public KnowledgeScopeStore.Scope createScope(String kbId, String name) throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            catalog.ensureBackfilled(storeHolder.current());
            requireCollection(kbId);
            return scopeStore.create(kbId, name);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /**
     * 用新来源内容替换一篇已登记文档：先定位旧分段，再 upsert 新内容，最后删除
     * {@code stale = oldDocIds - newDocIds}。旧分段清理失败时异常会明确说明"新内容已写入，
     * 旧分段清理失败，可重试"——此时不要假装整次替换回滚（向量库没有事务）。
     *
     * <p>目标文档不存在/定位不到时在<b>任何写入之前</b>直接报错。新 sourceKey 与目标不同
     * （例如标题从无来源变为 {@code title:} 来源）时，旧 Catalog 条目在新内容写入成功后移除。</p>
     */
    public ReplaceResult replaceSource(String kbId, String targetSourceKey, IngestSource source)
            throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            requireEnabled();
            boolean local = catalog.isLocal(kbId);
            StoreCollection collection = requireCollection(kbId);
            VectorStoreAdapter adapter = null;
            if (!local) {
                requireVector();
                catalog.ensureBackfilled(storeHolder.current());
                adapter = requireAdapter();
            }

            // 1. 先校验目标与旧分段定位；任何失败都不允许产生写入。
            KnowledgeBaseCatalog.DocumentEntry target = findRegisteredDocument(kbId, targetSourceKey);
            List<String> oldDocIds = locateDocumentChunks(kbId, target);
            if (source == null) {
                throw new KnowledgeBaseException("invalid_source", "替换来源不能为空", false);
            }

            // 2. 写入新内容（复用 ingest 的分段/向量/关键词/Catalog 全链路）。
            IngestResult result = ingestLocked(kbId, List.of(source));
            if (result.chunks() == 0) {
                throw new KnowledgeBaseException("empty_content",
                        "新内容为空，未写入任何分段，已取消替换", false);
            }

            // 3. 先写后删：只清理由旧内容独有、且新内容没有覆盖的 docId。
            Set<String> newDocIds = Set.copyOf(result.docIds());
            List<String> stale = new ArrayList<>();
            for (String docId : oldDocIds) {
                if (!newDocIds.contains(docId)) {
                    stale.add(docId);
                }
            }
            try {
                deleteChunks(collection, adapter, stale);
                keywordIndexStore.deleteAll(kbId, stale);
            } catch (KnowledgeBaseException | RuntimeException e) {
                String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                throw new KnowledgeBaseException("replace_cleanup_failed",
                        "新内容已写入，但旧分段清理失败，可重试；失败原因: " + detail, true, e);
            }

            // 4. 来源标识变化时移除旧登记条目（新条目已由 ingestLocked 合并写入）。
            String newSourceKey = resolveSourceKey(source);
            if (!newSourceKey.equals(documentKeyOf(target))) {
                catalog.removeDocument(kbId, documentKeyOf(target));
            }
            return new ReplaceResult(result.chunks(), stale.size());
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** Catalog 中按稳定来源标识（sourceKey，旧条目退回标题）定位文档登记条目。 */
    private KnowledgeBaseCatalog.DocumentEntry findRegisteredDocument(String kbId, String sourceKey)
            throws KnowledgeBaseException {
        if (sourceKey != null && !sourceKey.isBlank()) {
            for (KnowledgeBaseCatalog.DocumentEntry document : catalog.documents(kbId)) {
                if (sourceKey.equals(documentKeyOf(document))) {
                    return document;
                }
            }
        }
        throw new KnowledgeBaseException("document_not_tracked",
                "未找到来源为 '" + (sourceKey == null ? "" : sourceKey)
                        + "' 的文档登记信息；旧文档需要重新入库后才能按来源定位", false);
    }

    /** Catalog 条目的稳定键：有 sourceKey 用 sourceKey，旧条目退回标题。 */
    private static String documentKeyOf(KnowledgeBaseCatalog.DocumentEntry document) {
        String sourceKey = document.sourceKey();
        return sourceKey == null || sourceKey.isBlank() ? document.title() : sourceKey;
    }

    /**
     * 定位一篇已登记文档的全部 docId：优先 sourceKey metadata；旧文档缺失该 metadata 时
     * 退回按标题，但同样标题存在多篇登记条目时拒绝，避免误删同名文档。
     */
    private List<String> locateDocumentChunks(String kbId, KnowledgeBaseCatalog.DocumentEntry target)
            throws KnowledgeBaseException {
        String sourceKey = target.sourceKey();
        if (sourceKey != null && !sourceKey.isBlank()) {
            List<String> bySource = keywordIndexStore.docIdsByMetadata(kbId, "sourceKey", sourceKey);
            if (!bySource.isEmpty()) {
                return bySource;
            }
        }

        int sameTitle = 0;
        for (KnowledgeBaseCatalog.DocumentEntry document : catalog.documents(kbId)) {
            if (target.title() != null && target.title().equals(document.title())) {
                sameTitle++;
            }
        }
        if (sameTitle > 1) {
            throw new KnowledgeBaseException("document_ambiguous",
                    "标题「" + target.title() + "」对应多篇文档，无法安全定位；请按 sourceKey 指定", false);
        }
        List<String> byTitle = keywordIndexStore.docIdsByMetadata(kbId, "title", target.title());
        if (byTitle.isEmpty()) {
            throw new KnowledgeBaseException("document_not_tracked",
                    "文档「" + target.title() + "」缺少可定位的分段信息；旧文档需要重新入库后才能删除/替换", false);
        }
        return byTitle;
    }

    /** 按适配器能力分批删除 docId（≤ min(maxBatchSize,100)），避免一次请求过大。 */
    private void deleteChunks(StoreCollection collection, VectorStoreAdapter adapter, List<String> docIds)
            throws KnowledgeBaseException {
        if (docIds == null || docIds.isEmpty() || adapter == null) {
            return;
        }
        int maxBatchSize = Math.min(adapter.capabilities().maxBatchSize(), 100);
        if (maxBatchSize <= 0) maxBatchSize = 100;
        for (int i = 0; i < docIds.size(); i += maxBatchSize) {
            int end = Math.min(docIds.size(), i + maxBatchSize);
            adapter.delete(collection, docIds.subList(i, end));
        }
    }

    /** 全库检索：语义与阈值/topK 默认值不变（FR-R01 的"默认全库检索"仍保留）。 */
    public List<VectorHit> retrieve(String kbId, String query, int topK) throws KnowledgeBaseException {
        return retrieve(kbId, query, topK, null);
    }

    /**
     * 检索，可选限定到某一篇文档（FR-R01）。
     *
     * <p>为什么过滤必须下推到两条候选分支内部，而不是"全库取 topK 再筛"：向量与关键词各自的
     * topK 名额会被其它文档占满，目标文档即使相关度很高也可能进不了候选集，用户就会看到"明明
     * 有这个内容却搜不到"。因此向量分支把过滤翻译成适配器的 {@code Eq} 过滤表达式，关键词分支
     * 在打分前用 docId 谓词过滤，{@link #mergeHybrid} 拿到的已经是过滤后的候选。</p>
     *
     * <p>不支持的适配器明确报 {@code store_capability_missing}，绝不静默退回全库——否则"仅当前
     * 文档"会悄悄泄漏其它文档的内容。</p>
     *
     * @param documentId 目标文档身份；{@code null}/空白表示全库检索（行为与三参重载完全一致）
     * @throws KnowledgeBaseException 文档未登记 {@code document_not_tracked}、旧版登记缺身份
     *                                {@code document_filter_unsupported}、适配器不支持过滤
     *                                {@code store_capability_missing}
     */
    public List<VectorHit> retrieve(String kbId, String query, int topK, String documentId)
            throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            return retrieveLocked(kbId, query, topK, documentId);
        } finally {
            stateLock.readLock().unlock();
        }
    }

    private List<VectorHit> retrieveLocked(String kbId, String query, int topK, String documentId)
            throws KnowledgeBaseException {
        requireEnabled();
        StoreCollection collection = requireCollection(kbId);
        if (query == null || query.isBlank()) {
            return List.of();
        }
        if (catalog.isLocal(kbId)) {
            return retrieveLocalLocked(kbId, query, topK, documentId);
        }
        catalog.ensureBackfilled(storeHolder.current());
        VectorStoreAdapter adapter = requireAdapter();

        String filterDocumentId = resolveFilterDocumentId(kbId, documentId);

        float[] queryVector = embeddingProvider.embed(List.of(query)).get(0);
        RetrievalConfig retrieval = config.getRetrieval();
        int effectiveTopK = topK > 0 ? topK : retrieval.getTopK();

        VectorFilter vectorFilter = buildDocumentFilter(collection, adapter, filterDocumentId);
        // 哨兵记录（§4.4）：多取一条，命中后在结果里剔除，不占用户可见的 topK 名额。
        List<VectorHit> rawHits = adapter.search(collection, queryVector, effectiveTopK + 1, vectorFilter);
        List<VectorHit> vectorHits = new ArrayList<>(rawHits.size());
        for (VectorHit hit : rawHits) {
            if (KnowledgeBaseCatalog.SENTINEL_DOC_ID.equals(hit.docId())) continue;
            // 分数契约（§4.6）：Service 侧统一 max(0,cos)，不信任适配器已经做了这层裁剪。
            float clamped = Math.max(0f, hit.score());
            vectorHits.add(new VectorHit(hit.docId(), clamped, hit.metadata(), hit.text()));
        }
        if (vectorHits.size() > effectiveTopK) {
            vectorHits = vectorHits.subList(0, effectiveTopK);
        }

        keywordIndexStore.ensureRebuiltIfMissing(kbId, collection, adapter);
        KeywordIndex keywordIndex = keywordIndexStore.indexFor(kbId);
        List<Map.Entry<String, Double>> keywordHits = filterDocumentId == null
                ? keywordIndex.search(query, effectiveTopK * 2)
                : keywordIndex.search(query, effectiveTopK * 2,
                        docId -> matchesDocumentFilter(kbId, docId, filterDocumentId));

        return mergeHybrid(kbId, vectorHits, keywordHits, retrieval, effectiveTopK, keywordIndex);
    }

    /**
     * 本地索引轨的检索：纯 BM25，不产生任何网络请求。
     *
     * <p>流程：倒排取候选 → 标题/路径加权 → 短语命中加分 → 按结果集最大值归一 →
     * 文档级去重 → 组装 {@link VectorHit}（复用同一返回结构，上层工具/前端无需分支）。</p>
     *
     * <p><b>为什么按最大值归一</b>：BM25 的归一化分数（"覆盖了多少查询权重"）通常落在
     * 0.2～0.5，不归一直接展示成"相关度 30%"会让用户误以为不匹配；归一后首位恒为 1.0，
     * 与向量轨"首位≈最相关"的展示语义一致。它只影响展示，排序仍由 BM25 决定。</p>
     */
    private List<VectorHit> retrieveLocalLocked(String kbId, String query, int topK, String documentId)
            throws KnowledgeBaseException {
        String filterDocumentId = resolveFilterDocumentId(kbId, documentId);
        RetrievalConfig retrieval = config.getRetrieval();
        int effectiveTopK = topK > 0 ? topK : retrieval.getTopK();
        int candidateLimit = Math.max(effectiveTopK * 3, 10);

        KeywordIndex keywordIndex = keywordIndexStore.indexFor(kbId);
        List<Map.Entry<String, Double>> candidates = filterDocumentId == null
                ? keywordIndex.search(query, candidateLimit)
                : keywordIndex.search(query, candidateLimit,
                        docId -> matchesDocumentFilter(kbId, docId, filterDocumentId));
        if (candidates.isEmpty()) {
            return List.of();
        }

        Set<String> queryTokens = KeywordIndex.tokenize(query);
        Map<String, Double> scored = new LinkedHashMap<>();
        double max = 0;
        for (Map.Entry<String, Double> candidate : candidates) {
            String docId = candidate.getKey();
            Map<String, String> metadata = keywordIndexStore.metadataOf(kbId, docId);
            String text = keywordIndex.text(docId);
            double score = candidate.getValue()
                    * titleBoost(metadata, queryTokens)
                    * phraseBoost(text, query);
            scored.put(docId, score);
            if (score > max) max = score;
        }
        if (max <= 0) {
            return List.of();
        }

        List<Map.Entry<String, Double>> ranked = new ArrayList<>(scored.entrySet());
        ranked.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));

        List<VectorHit> result = new ArrayList<>(effectiveTopK);
        Map<String, Integer> perDocument = new HashMap<>();
        for (Map.Entry<String, Double> entry : ranked) {
            if (result.size() >= effectiveTopK) break;
            String docId = entry.getKey();
            Map<String, String> metadata = keywordIndexStore.metadataOf(kbId, docId);
            // 文档级去重：同一篇的最多 MAX_CHUNKS_PER_DOC 段，否则 top-5 会被相邻段占满，
            // 对模型没有增量信息（实测"向量库接入"的 top-3 全是同一篇的不同分段）。
            String groupKey = documentGroupKey(metadata, docId);
            int used = perDocument.getOrDefault(groupKey, 0);
            if (used >= MAX_CHUNKS_PER_DOC) continue;
            perDocument.put(groupKey, used + 1);
            String text = keywordIndex.text(docId);
            result.add(new VectorHit(docId, (float) (entry.getValue() / max), metadata, text == null ? "" : text));
        }
        return result;
    }

    /** 标题/路径命中查询词时加权：标题命中比正文顺带一提强得多，上限 1.4 倍。 */
    private double titleBoost(Map<String, String> metadata, Set<String> queryTokens) {
        if (queryTokens.isEmpty()) return 1.0;
        String title = metadata.getOrDefault("title", "");
        String path = metadata.getOrDefault("relativePath", "");
        String haystack = title + " " + path;
        if (haystack.isBlank()) return 1.0;
        Set<String> titleTokens = KeywordIndex.tokenize(haystack);
        int hit = 0;
        for (String token : queryTokens) {
            if (titleTokens.contains(token)) hit++;
        }
        return 1.0 + TITLE_BOOST_RANGE * hit / queryTokens.size();
    }

    /** 查询整体作为子串出现时的加分：中文短查询整体命中几乎必然相关。 */
    private double phraseBoost(String text, String query) {
        if (text == null || text.isEmpty()) return 1.0;
        String trimmed = query.trim();
        if (trimmed.length() < 3 || trimmed.chars().anyMatch(Character::isWhitespace)) {
            return 1.0;
        }
        return text.contains(trimmed) ? PHRASE_BOOST : 1.0;
    }

    /** 分段所属的文档分组键：优先稳定 documentId，其次 sourceKey，最后退回 docId 本身。 */
    private String documentGroupKey(Map<String, String> metadata, String docId) {
        String documentId = metadata.get("documentId");
        if (documentId != null && !documentId.isBlank()) return documentId;
        String sourceKey = metadata.get("sourceKey");
        if (sourceKey != null && !sourceKey.isBlank()) return sourceKey;
        return docId;
    }

    /**
     * 把请求里的文档标识解析成稳定的 {@code documentId}；空白表示不过滤。
     *
     * <p>旧版登记（{@code documentId} 为空）无法按文档过滤——与其按标题"近似"过滤（同名文档
     * 会串来源），不如明确报 {@code document_filter_unsupported}，让调用方知道这条能力边界。</p>
     */
    private String resolveFilterDocumentId(String kbId, String documentId) throws KnowledgeBaseException {
        if (documentId == null || documentId.isBlank()) {
            return null;
        }
        KnowledgeBaseCatalog.DocumentEntry entry = catalog.findDocument(kbId, documentId);
        if (entry == null) {
            throw new KnowledgeBaseException("document_not_tracked",
                    "未找到文档 '" + documentId + "' 的登记信息", false);
        }
        if (entry.documentId() == null || entry.documentId().isBlank()) {
            throw new KnowledgeBaseException("document_filter_unsupported",
                    "该文档为旧版登记，缺少稳定文档身份，无法按文档过滤", false);
        }
        return entry.documentId();
    }

    /**
     * 构造按文档过滤的向量过滤表达式；{@code documentId} 为 {@code null} 时返回 {@code null}
     * （全库检索）。适配器不支持 {@code EQ}、或需要预建索引却建不出来时抛
     * {@code store_capability_missing}——绝不静默忽略过滤条件。
     */
    private VectorFilter buildDocumentFilter(StoreCollection collection, VectorStoreAdapter adapter,
                                             String documentId) throws KnowledgeBaseException {
        if (documentId == null) {
            return null;
        }
        VectorStoreCapabilities capabilities = adapter.capabilities();
        if (capabilities.filterOps() == null || !capabilities.filterOps().contains(FilterOp.EQ)) {
            throw new KnowledgeBaseException("store_capability_missing", "当前向量库不支持按文档过滤", false);
        }
        if (capabilities.filterNeedsIndex() && !adapter.ensureFilterIndex(collection, DOCUMENT_ID_FIELD)) {
            throw new KnowledgeBaseException("store_capability_missing", "当前向量库不支持按文档过滤", false);
        }
        return new VectorFilter.Eq(DOCUMENT_ID_FIELD, documentId);
    }

    /**
     * 判断某个分段是否属于目标文档：优先比 metadata 的 {@code documentId}；早于该字段写入的
     * 分段退回 {@code sourceKey} 相等（新身份条目的 sourceKey 就是 {@code "doc:" + documentId}）。
     */
    private boolean matchesDocumentFilter(String kbId, String docId, String documentId) {
        Map<String, String> metadata = keywordIndexStore.metadataOf(kbId, docId);
        String metadataDocumentId = metadata.get(DOCUMENT_ID_FIELD);
        if (metadataDocumentId != null && !metadataDocumentId.isBlank()) {
            return documentId.equals(metadataDocumentId);
        }
        return DocumentIdentity.sourceKey(documentId).equals(metadata.get("sourceKey"));
    }

    // ==================== 内部辅助 ====================

    private VectorStoreAdapter requireAdapter() throws KnowledgeBaseException {
        VectorStoreAdapter adapter = storeHolder.current();
        if (adapter == null) {
            throw new KnowledgeBaseException("store_unsupported_type",
                    "向量库未配置或类型不受支持", false);
        }
        return adapter;
    }

    private StoreCollection requireCollection(String kbId) throws KnowledgeBaseException {
        StoreCollection collection = catalog.get(kbId);
        if (collection == null) {
            throw new KnowledgeBaseException("not_found", "知识库 '" + kbId + "' 不存在", false);
        }
        return collection;
    }

    private void requireEnabled() throws KnowledgeBaseException {
        if (!config.isEnabled()) {
            throw new KnowledgeBaseException("knowledge_base_disabled", "知识库未启用", false);
        }
    }

    /** 高级轨（向量库）前置条件；本地轨<b>不调用</b>这个方法。 */
    private void requireVector() throws KnowledgeBaseException {
        if (!config.getEmbedding().isConfigured()) {
            throw new KnowledgeBaseException("embedding_not_configured", "未配置向量化模型", false);
        }
        if (storeHolder.current() == null) {
            throw new KnowledgeBaseException("vector_store_not_configured", "未配置向量库或向量库类型不受支持", false);
        }
    }

    /** 两项都要：仅供仍然只支持向量轨的路径（同步检查、切换/回灌等）使用。 */
    private void requireUsable() throws KnowledgeBaseException {
        requireEnabled();
        requireVector();
    }

    /**
     * 维度一致性校验（B7）：模型切换后维度变了，不能再往按旧维度建库的集合写入——向量库层
     * 通常会直接拒绝写入或写入错误形状的数据，这里提前给出明确错误。legacy 回灌出来的集合
     * 维度可能是 0（未知），此时不做判断。
     */
    private void requireDimensionMatch(String kbId, StoreCollection collection) throws KnowledgeBaseException {
        int currentDimension = embeddingProvider.dimension();
        if (collection.dimension() > 0 && currentDimension != collection.dimension()) {
            throw new KnowledgeBaseException("store_dimension_mismatch",
                    "知识库 '" + kbId + "' 建库维度为 " + collection.dimension() + "，当前 Embedding 模型维度为 "
                            + currentDimension + "，不一致，请更换模型或重建该知识库", false);
        }
    }

    /** 按适配器能力分批 upsert（≤ min(maxBatchSize,100)），避免一次请求过大。 */
    private void upsertInBatches(VectorStoreAdapter adapter, StoreCollection collection, List<VectorRecord> records)
            throws KnowledgeBaseException {
        if (records == null || records.isEmpty()) {
            return;
        }
        int maxBatchSize = Math.min(adapter.capabilities().maxBatchSize(), 100);
        if (maxBatchSize <= 0) maxBatchSize = 100;

        List<VectorRecord> pending = new ArrayList<>(maxBatchSize);
        for (VectorRecord record : records) {
            pending.add(record);
            if (pending.size() >= maxBatchSize) {
                adapter.upsert(collection, pending);
                pending = new ArrayList<>(maxBatchSize);
            }
        }
        if (!pending.isEmpty()) {
            adapter.upsert(collection, pending);
        }
    }

    /**
     * 写入成功后补写哨兵（2026-10-17 二次评审修订）：只在"本次真的写了数据"之后调用——避免在
     * "维度不匹配必然失败"或"什么都没写"的调用里就抹掉 {@code sentinelMissing} 标记，那样集合
     * 里既没有真实数据、也没有哨兵，却被标记成"已补齐"，之后再也没有机会重试。
     *
     * <p>哨兵维度优先用 {@code collection.dimension()}（建库时登记的维度）；legacy 猜出来的
     * 集合这个字段可能是 0（未知），这时才退到本次 {@code embeddingProvider.dimension()}，
     * 决不写一条全零的"空哨兵"。补写失败只记 warn、不让这次已经成功的写入跟着失败——保留
     * {@code sentinelMissing}，下次写入再试，用户不会因为哨兵这个内部实现细节而看到报错。</p>
     */
    private void ensureSentinelAfterWrite(String kbId, StoreCollection collection, VectorStoreAdapter adapter) {
        if (adapter == null || !catalog.isSentinelMissing(kbId)) {
            return;
        }
        try {
            int sentinelDimension = collection.dimension() > 0 ? collection.dimension() : embeddingProvider.dimension();
            StoreCollection sentinelCollection = collection.dimension() > 0
                    ? collection
                    : new StoreCollection(collection.kbId(), collection.physicalName(), collection.namespace(), sentinelDimension);
            writeSentinel(adapter, sentinelCollection);
            catalog.markSentinelWritten(kbId);
        } catch (RuntimeException | KnowledgeBaseException e) {
            logger.warn("补写哨兵失败，保留 sentinelMissing 标记待下次重试", Map.of(
                    "kbId", kbId,
                    "error", e.getMessage() == null ? "" : e.getMessage()));
        }
    }

    /**
     * 哨兵记录（§4.4/B6）：单位向量 e₁ + 固定 docId，写在知识库刚建好之后。作用是让该集合
     * "自描述"——即便本地 Catalog 丢失，也能通过 discover + 读取哨兵的 payload 还原
     * kbId/维度/建库时的 Embedding 模型/建库时间，而不是让集合变成一个无法回收的孤儿。
     */
    private void writeSentinel(VectorStoreAdapter adapter, StoreCollection collection) throws KnowledgeBaseException {
        float[] unitVector = new float[collection.dimension()];
        if (unitVector.length > 0) unitVector[0] = 1f;
        Map<String, String> metadata = new HashMap<>();
        metadata.put("_kbId", collection.kbId());
        metadata.put("_dimension", String.valueOf(collection.dimension()));
        metadata.put("_embeddingModel", config.getEmbedding().getModel());
        metadata.put("_createdAt", Instant.now().toString());
        VectorRecord sentinel = new VectorRecord(collection.kbId(), KnowledgeBaseCatalog.SENTINEL_DOC_ID,
                unitVector, metadata, "");
        adapter.upsert(collection, List.of(sentinel));
    }

    private List<VectorHit> mergeHybrid(String kbId, List<VectorHit> vectorHits, List<Map.Entry<String, Double>> keywordHits,
                                         RetrievalConfig retrieval, int topK, KeywordIndex keywordIndex) {
        double keywordWeight = retrieval.getKeywordWeight();
        double vectorWeight = 1.0 - keywordWeight;

        // 关键词分支在候选集内按最大值归一：BM25 的绝对值随查询词稀有度浮动（常见词查询
        // 只有 0.1~0.2，罕见词查询能到 0.5），不归一会让 keywordWeight 的实际影响随查询漂移。
        // 归一后"本查询最相关的关键词命中"恒为 1.0，与改造前"覆盖率"量纲一致。
        double maxKeywordScore = 0;
        for (Map.Entry<String, Double> entry : keywordHits) {
            if (entry.getValue() > maxKeywordScore) maxKeywordScore = entry.getValue();
        }
        double keywordScale = maxKeywordScore > 0 ? 1.0 / maxKeywordScore : 0;

        Map<String, VectorHit> byDocId = new HashMap<>();
        Map<String, Double> mergedScore = new HashMap<>();

        for (VectorHit hit : vectorHits) {
            if (hit.score() < retrieval.getThreshold()) continue;
            byDocId.put(hit.docId(), hit);
            mergedScore.put(hit.docId(), hit.score() * vectorWeight);
        }

        for (Map.Entry<String, Double> entry : keywordHits) {
            String docId = entry.getKey();
            double keywordScore = entry.getValue() * keywordScale * keywordWeight;
            mergedScore.merge(docId, keywordScore, Double::sum);
            // 关键词命中但向量搜索未命中的 docId：用关键词索引里存的原文 + 本地元数据补全，
            // 不让前端/Agent 看到 text=""/metadata={} 的空壳。
            byDocId.computeIfAbsent(docId, k -> {
                String text = keywordIndex.text(k);
                Map<String, String> metadata = keywordIndexStore.metadataOf(kbId, k);
                return new VectorHit(k, 0f, metadata, text == null ? "" : text);
            });
        }

        List<Map.Entry<String, Double>> ranked = new ArrayList<>(mergedScore.entrySet());
        ranked.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));

        List<VectorHit> result = new ArrayList<>();
        for (Map.Entry<String, Double> entry : ranked) {
            if (result.size() >= topK) break;
            VectorHit base = byDocId.get(entry.getKey());
            result.add(new VectorHit(base.docId(), entry.getValue().floatValue(), base.metadata(), base.text()));
        }
        return result;
    }

    /** 确定性 docId：标题+分段序号+内容哈希，保证重复入库幂等覆盖而非重复新增。 */
    private String chunkDocId(String title, int chunkIndex, String chunkText) {
        String base = (title == null ? "" : title) + "#" + chunkIndex + "#" + chunkText;
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(base.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) hex.append(String.format("%02x", b));
            return hex.substring(0, 32);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ==================== Discover / Adopt（§4.11） ====================

    /**
     * discover 返回的单个候选集合（§4.11）：{@code suggestedKbId} 取哨兵 {@code _kbId}，
     * 没有则取 {@code legacyKbId}，都没有为 {@code null}；{@code dimension} 取哨兵
     * {@code _dimension} 或 {@code dimensionOf}，未知为 0。字段名是前端契约，不能改。
     */
    public record DiscoveredCollection(String physicalName, String suggestedKbId, int dimension, boolean hasSentinel) {
    }

    /**
     * 列出向量库里"看起来像知识库"但尚未登记在本地 Catalog 的物理集合（discover，§4.11）。
     * 严格只读——不写任何哨兵，也不登记进 Catalog，只是把"猜测结果"报告给调用方，交给用户
     * 显式 {@link #adopt} 决定要不要真的认领。不支持 listCollections 的适配器抛
     * unsupported，由 Handler 转译成 {@code store_capability_missing}。
     */
    public List<DiscoveredCollection> discoverUnregistered() throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            VectorStoreAdapter adapter = requireAdapter();
            catalog.ensureBackfilled(adapter);
            List<String> physicalNames = adapter.listCollections();
            List<String> registeredPhysicalNames = new ArrayList<>();
            for (StoreCollection c : catalog.listAll()) {
                registeredPhysicalNames.add(c.physicalName());
            }
            List<DiscoveredCollection> result = new ArrayList<>();
            for (String name : physicalNames) {
                if (registeredPhysicalNames.contains(name)) continue;
                result.add(describeCandidate(adapter, name));
            }
            return result;
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /** 探测单个未登记物理集合：读哨兵优先，没有则尝试 legacyKbId 猜测；全程只读，不写入。 */
    private DiscoveredCollection describeCandidate(VectorStoreAdapter adapter, String physicalName)
            throws KnowledgeBaseException {
        StoreCollection probe = new StoreCollection(null, physicalName, null, 0);
        Optional<VectorRecord> sentinel = adapter.fetch(probe, KnowledgeBaseCatalog.SENTINEL_DOC_ID);
        boolean hasSentinel = sentinel.isPresent() && sentinel.get().metadata() != null
                && sentinel.get().metadata().get("_kbId") != null;

        String suggestedKbId = hasSentinel
                ? sentinel.get().metadata().get("_kbId")
                : adapter.legacyKbId(physicalName).orElse(null);

        int dimension = 0;
        if (hasSentinel) {
            String raw = sentinel.get().metadata().get("_dimension");
            if (raw != null) {
                try {
                    dimension = Integer.parseInt(raw);
                } catch (NumberFormatException ignored) {
                    // 落到下面的 dimensionOf 兜底。
                }
            }
        }
        if (dimension <= 0) {
            dimension = adapter.dimensionOf(physicalName).orElse(0);
        }

        return new DiscoveredCollection(physicalName, suggestedKbId, dimension, hasSentinel);
    }

    /**
     * 认领一个未登记的物理集合为知识库（adopt，§4.11）：优先读哨兵记录还原 kbId；
     * 哨兵缺失（旧版无哨兵的历史集合）则按旧命名规则剥离前缀，把物理名残余部分当 kbId，
     * 并补写一条哨兵——不改物理名，只是把它纳入登记表管理。
     */
    public String adopt(String physicalName, String fallbackKbId) throws KnowledgeBaseException {
        stateLock.readLock().lock();
        try {
            VectorStoreAdapter adapter = requireAdapter();
            catalog.ensureBackfilled(adapter);

            // 探测阶段维度未知，用 0 占位——寻址/读哨兵不依赖维度，真正的维度在拿到哨兵
            // 之后按优先级解析（B6），不能像以前一样提前用 embeddingProvider.dimension() 定死。
            StoreCollection probe = new StoreCollection(null, physicalName, null, 0);
            Optional<VectorRecord> sentinel = adapter.fetch(probe, KnowledgeBaseCatalog.SENTINEL_DOC_ID);

            String kbId;
            boolean needsSentinel;
            if (sentinel.isPresent() && sentinel.get().metadata() != null && sentinel.get().metadata().get("_kbId") != null) {
                kbId = sentinel.get().metadata().get("_kbId");
                needsSentinel = false;
            } else {
                // kbId 省略时按 discover 同样的规则兜底猜一次 legacyKbId（§4.11：两处的
                // suggestedKbId 必须一致，否则前端在 discover 里看到的建议值到 adopt 时又
                // 换了一套逻辑，体验不一致）。两者都没有才真的要求用户显式指定。
                String resolvedFallback = (fallbackKbId == null || fallbackKbId.isBlank())
                        ? adapter.legacyKbId(physicalName).orElse(null)
                        : fallbackKbId;
                if (resolvedFallback == null || resolvedFallback.isBlank()) {
                    throw new KnowledgeBaseException("adopt_kbid_required",
                            "该集合没有哨兵记录，无法自动还原知识库标识，请显式指定 kbId", false);
                }
                kbId = resolvedFallback;
                needsSentinel = true;
            }

            if (catalog.contains(kbId)) {
                throw new KnowledgeBaseException("already_exists", "知识库 '" + kbId + "' 已存在", false);
            }

            int dimension = resolveAdoptDimension(sentinel, adapter, physicalName);
            StoreCollection collection = new StoreCollection(kbId, physicalName, null, dimension);
            catalog.register(collection);
            if (needsSentinel) {
                writeSentinel(adapter, collection);
            }
            return kbId;
        } finally {
            stateLock.readLock().unlock();
        }
    }

    /**
     * adopt 维度解析优先级（B6）：哨兵自带的 {@code _dimension} 最权威（建库当时的真实
     * 维度）> 适配器 {@code dimensionOf}（直接查物理集合，不依赖哨兵）> 当前 Embedding
     * 模型维度（最后兜底，仅用于"连哨兵也没有、适配器也不支持 dimensionOf"的旧集合）。
     */
    private int resolveAdoptDimension(Optional<VectorRecord> sentinel, VectorStoreAdapter adapter, String physicalName)
            throws KnowledgeBaseException {
        if (sentinel.isPresent() && sentinel.get().metadata() != null) {
            String raw = sentinel.get().metadata().get("_dimension");
            if (raw != null) {
                try {
                    return Integer.parseInt(raw);
                } catch (NumberFormatException ignored) {
                    // 落到下面的 dimensionOf/embeddingProvider 兜底。
                }
            }
        }
        java.util.OptionalInt viaAdapter = adapter.dimensionOf(physicalName);
        if (viaAdapter.isPresent()) {
            return viaAdapter.getAsInt();
        }
        return embeddingProvider.dimension();
    }
}
