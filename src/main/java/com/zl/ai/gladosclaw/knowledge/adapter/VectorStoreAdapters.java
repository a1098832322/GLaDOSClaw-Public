package com.zl.ai.gladosclaw.knowledge.adapter;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 向量库适配器静态注册表（对标 {@code ImageProtocolAdapters}）：集中声明"系统认得
 * 哪些向量库类型"。本轮（P0）只注册 {@code qdrant}。
 *
 * <p>硬约定：未知 {@code type} 查不到时返回 {@link Optional#empty()}，<b>不抛异常、
 * 不阻断启动</b>——调用方（{@code KnowledgeBaseService}）据此进入"不支持的向量库类型"
 * 降级状态，而不是让整个进程起不来。</p>
 */
public final class VectorStoreAdapters {

    private static final Map<String, VectorStoreDescriptor> REGISTRY = new LinkedHashMap<>();

    static {
        register(qdrantDescriptor());
    }

    private VectorStoreAdapters() {
    }

    private static void register(VectorStoreDescriptor descriptor) {
        REGISTRY.put(descriptor.type(), descriptor);
    }

    /** 按类型字符串查描述符；未知类型返回空，不抛异常。 */
    public static Optional<VectorStoreDescriptor> find(String type) {
        if (type == null) return Optional.empty();
        return Optional.ofNullable(REGISTRY.get(type));
    }

    /** 全部已注册类型，供 {@code GET /store/types} 直接序列化。 */
    public static Collection<VectorStoreDescriptor> all() {
        return List.copyOf(REGISTRY.values());
    }

    private static VectorStoreDescriptor qdrantDescriptor() {
        VectorStoreCapabilities capabilities = new VectorStoreCapabilities(
                IdKind.UUID,
                Layout.COLLECTION_PER_KB,
                NamingRule.lenient(),
                true,
                true,
                true,
                Set.of(FilterOp.EQ, FilterOp.IN, FilterOp.AND),
                true,
                100,
                100,
                65536);

        List<StoreFieldSpec> fields = List.of(
                StoreFieldSpec.url("url", "服务地址", true,
                        "Qdrant REST API 地址，支持 http/https，例如 http://localhost:6333"),
                StoreFieldSpec.secret("apiKey", "API Key", false,
                        "Qdrant Cloud 需要；自建且未开鉴权可留空"),
                StoreFieldSpec.text("collectionPrefix", "集合名前缀", false,
                        "物理集合名前缀，用于与库内其它集合隔离，默认 glados_"));

        return new VectorStoreDescriptor(
                "qdrant",
                "Qdrant",
                StoreGroup.SELF_HOSTED,
                fields,
                capabilities,
                QdrantStoreAdapter::new);
    }
}
