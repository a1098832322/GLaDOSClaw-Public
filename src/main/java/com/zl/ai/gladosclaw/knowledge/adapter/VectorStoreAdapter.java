package com.zl.ai.gladosclaw.knowledge.adapter;

import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.knowledge.VectorHit;
import com.zl.ai.gladosclaw.knowledge.VectorRecord;
import com.zl.ai.gladosclaw.knowledge.VectorStoreConfig;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.function.Consumer;

/**
 * 向量库适配器 SPI v2（§4.3，对标 {@code ImageProtocolAdapter}）：把"与某家向量库
 * 怎么说话"整体隔离在单一实现里。
 *
 * <p>与 v1 的关键差异：批量 upsert（逐条 HTTP 在云库上慢且易限流）、入参改为
 * {@link StoreCollection}（物理名/命名空间由 {@code KnowledgeBaseCatalog} 与
 * {@code PhysicalNamePolicy} 决定，适配器<b>不再自行拼名/推导名字</b>，只按
 * {@link StoreCollection#physicalName()} 寻址）、过滤条件改为 {@link VectorFilter} AST、
 * {@code scroll}/{@code listCollections} 降级为可选能力（default 抛
 * {@link KnowledgeBaseException#unsupported}）。</p>
 *
 * <p>硬约定（不变）：适配器<b>不做</b>分段合法性等业务校验，<b>不做</b>模型回退；
 * 维度一致性校验是适配器职责（{@link #ensureCollection}），因为这是"向量库层面的
 * 硬约束"而非业务规则。</p>
 *
 * <p>分数契约（§4.6）：{@link #search} 返回的 {@link VectorHit#score()} 一律是
 * <b>余弦相似度</b>（{@code cos ∈ [-1,1]}），原生距离/变换分的换算在适配器内完成，
 * Service 不关心具体公式。</p>
 */
public interface VectorStoreAdapter extends AutoCloseable {

    /** 本适配器的能力声明，供调用方按能力分支（§4.2）。 */
    VectorStoreCapabilities capabilities();

    /** 幂等初始化（只组装客户端配置，不发网络请求）。 */
    void initialize(VectorStoreConfig cfg);

    /** 连通性 + 鉴权 + 版本探测，返回成功与否及耗时。 */
    StoreProbe probe();

    /** 确保 requested.physicalName() 指向的集合存在且维度匹配，返回真实物理定位。 */
    StoreCollection ensureCollection(StoreCollection requested) throws KnowledgeBaseException;

    /**
     * 幂等确保某元数据字段可用于过滤（建 payload 索引）。默认不支持。
     * @return true 表示该字段当前可过滤；false 表示无法确认（调用方据此决定是否报能力不足）
     */
    default boolean ensureFilterIndex(StoreCollection collection, String field) throws KnowledgeBaseException {
        return false;
    }

    /** 批量写入；{@code batch.size()} 不超过 {@link VectorStoreCapabilities#maxBatchSize()}，切批由 Service 负责。 */
    void upsert(StoreCollection collection, List<VectorRecord> batch) throws KnowledgeBaseException;

    void delete(StoreCollection collection, Collection<String> docIds) throws KnowledgeBaseException;

    /** 删除整个知识库（集合或命名空间）。 */
    void drop(StoreCollection collection) throws KnowledgeBaseException;

    List<VectorHit> search(StoreCollection collection, float[] query, int topK, VectorFilter filter)
            throws KnowledgeBaseException;

    /** 部分云库只给近似值，用 {@link OptionalLong} 区分"不支持精确计数"与"确实为 0"。 */
    OptionalLong count(StoreCollection collection) throws KnowledgeBaseException;

    /** 读取单条记录（哨兵记录回查、单条回查用）。 */
    Optional<VectorRecord> fetch(StoreCollection collection, String docId) throws KnowledgeBaseException;

    /** 批量翻页读取全部记录；不支持翻页的适配器（如 DashVector）抛 unsupported。 */
    default void scroll(StoreCollection collection, int batch, Consumer<List<VectorRecord>> onBatch)
            throws KnowledgeBaseException {
        throw KnowledgeBaseException.unsupported("scroll");
    }

    /**
     * 列出带前缀的物理集合名（已过滤，不含不相关集合），用于目录回灌/discover。
     * 不支持列集合的适配器（如 Pinecone 命名空间模式）抛 unsupported。
     */
    default List<String> listCollections() throws KnowledgeBaseException {
        throw KnowledgeBaseException.unsupported("discover");
    }

    /**
     * 从物理集合名猜测它在旧版本（无哨兵记录/无 Catalog 之前）里对应的 kbId，供升级后的
     * 自动回灌识别历史集合。默认不支持（返回空）——只有维护旧命名规则的适配器才需要覆盖。
     */
    default Optional<String> legacyKbId(String physicalName) {
        return Optional.empty();
    }

    /**
     * 直接查询物理集合的向量维度（不依赖哨兵记录），供回灌旧集合时使用。默认不支持。
     */
    default OptionalInt dimensionOf(String physicalName) throws KnowledgeBaseException {
        return OptionalInt.empty();
    }

    @Override
    void close();
}
