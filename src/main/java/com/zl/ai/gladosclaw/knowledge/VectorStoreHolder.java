package com.zl.ai.gladosclaw.knowledge;

import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapter;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapters;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.util.Map;
import java.util.Optional;

/**
 * 当前生效向量库适配器的热替换容器（§4.10）。
 *
 * <p>职责收窄（A1 并发正确性修订）：本类<b>不再</b>是"整体切库"的编排者，只是一个
 * "构建新适配器 + 原子替换适配器引用/指纹"的哑原语——{@link #switchStore} 只做这一件
 * 事，并把旧适配器引用返回给调用方，<b>不负责关闭旧适配器</b>，也完全不知道
 * {@code KnowledgeBaseCatalog}/{@code KeywordIndexStore} 的存在。</p>
 *
 * <p>原因：旧设计里"切适配器"和"切 Catalog/KeywordIndexStore 分区"是两件分别加锁的
 * 事，导致一次店铺切换中间状态可能被另一个线程的 ingest/retrieve 窥见（例如已经换了
 * 新适配器但 Catalog 还是旧分区，或反过来）。现在整体切库的原子性由
 * {@code KnowledgeBaseService} 持有的唯一读写锁保证——{@code KnowledgeBaseService.switchStore}
 * 在写锁内调用本类的 {@link #switchStore}，紧接着在同一把写锁内把 catalog/
 * keywordIndexStore 一并替换，锁外才关闭旧适配器。</p>
 *
 * <p>{@link #current()}/{@link #fingerprint()} 仍然保留一把本类私有的小锁，只保证
 * "两个 volatile 字段"这一次读取的内部一致性（不会读到切换中途的半套状态），不等价于
 * Service 的大锁、也不参与大锁的互斥——这两个访问器是状态条/只读展示类场景在用
 * （见 {@code isReady()}/{@code vectorStore()}），刻意设计得很轻量，不应该因为阻塞在一次
 * 正在进行的 ingest/retrieve 后面而增加不必要的等待。</p>
 *
 * <p>未知 {@code type}：{@link #initialize} / {@link #switchStore} 都不抛异常——
 * 把 {@link #current()} 置为 {@code null}，调用方（Service）据此进入"不支持的向量库
 * 类型"降级状态，不阻断进程启动。</p>
 */
public class VectorStoreHolder {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("knowledge");

    /** 仅保护 current/fingerprint 这一对字段的内部一致性，与 Service 的大读写锁无关。 */
    private final Object fieldsLock = new Object();
    private volatile VectorStoreAdapter current;
    private volatile String fingerprint;

    public VectorStoreHolder(VectorStoreConfig initial) {
        applyInternal(initial);
    }

    /**
     * 测试专用构造：直接注入一个已就绪的适配器 + 指纹，跳过 {@code VectorStoreAdapters}
     * 注册表查找。生产代码永远走上面按配置构建的路径；单测需要用假适配器驱动
     * {@code KnowledgeBaseService}/{@code KnowledgeBaseHandler} 时用这个入口，避免往静态
     * 注册表里塞测试专用类型。公开是因为调用方分布在多个测试包（{@code knowledge}/
     * {@code tools}/{@code web.handler}），包私有范围覆盖不到；没有任何生产代码路径调用它。
     */
    public VectorStoreHolder(VectorStoreAdapter adapter, String fingerprint) {
        this.current = adapter;
        this.fingerprint = fingerprint;
    }

    /** 当前生效适配器；未配置/未知类型/初始化失败时为 {@code null}。 */
    public VectorStoreAdapter current() {
        synchronized (fieldsLock) {
            return current;
        }
    }

    /** 当前向量库指纹，供 {@code KnowledgeBaseCatalog}/{@code KeywordIndexStore} 分区键。 */
    public String fingerprint() {
        synchronized (fieldsLock) {
            return fingerprint;
        }
    }

    /** 在内部小锁保护下执行一次向量库操作；外部可用 {@code current()} 的快照替代，这里提供语义更明确的入口。 */
    public <T> T withReadLock(java.util.function.Function<VectorStoreAdapter, T> action) {
        synchronized (fieldsLock) {
            return action.apply(current);
        }
    }

    /**
     * 切换到新配置：type/url/apiKey/options 任意变化都会走一次完整重建。只做"构建 +
     * 原子替换 current/fingerprint"，<b>不关闭旧适配器</b>——旧适配器通过返回值交回调用方
     * （{@code KnowledgeBaseService.switchStore}），由它在释放自己的大写锁之后再关闭，
     * 避免耗时的 {@code close()} 拖长大锁持有时间。
     *
     * @return 旧的适配器引用（可能为 {@code null}），调用方负责决定何时/是否关闭它
     */
    public VectorStoreAdapter switchStore(VectorStoreConfig newConfig) {
        VectorStoreAdapter built = build(newConfig);
        VectorStoreAdapter old;
        synchronized (fieldsLock) {
            old = current;
            current = built;
            fingerprint = KnowledgeBaseCatalog.fingerprint(newConfig);
        }
        return old;
    }

    private void applyInternal(VectorStoreConfig cfg) {
        VectorStoreAdapter built = build(cfg);
        synchronized (fieldsLock) {
            current = built;
            fingerprint = KnowledgeBaseCatalog.fingerprint(cfg);
        }
    }

    private VectorStoreAdapter build(VectorStoreConfig cfg) {
        if (cfg == null || !cfg.isConfigured() || VectorStoreConfig.TYPE_NONE.equalsIgnoreCase(cfg.getType())) {
            return null;
        }
        Optional<com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreDescriptor> descriptor =
                VectorStoreAdapters.find(cfg.getType());
        if (descriptor.isEmpty()) {
            logger.warn("未知的向量库类型，向量库功能将不可用", Map.of("type", String.valueOf(cfg.getType())));
            return null;
        }
        try {
            VectorStoreAdapter adapter = descriptor.get().factory().get();
            adapter.initialize(cfg);
            return adapter;
        } catch (RuntimeException e) {
            logger.error("向量库适配器初始化失败，向量库功能将不可用", Map.of(
                    "type", cfg.getType(), "error", e.getMessage() == null ? "" : e.getMessage()));
            return null;
        }
    }
}
