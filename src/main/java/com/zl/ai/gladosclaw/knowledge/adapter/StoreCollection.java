package com.zl.ai.gladosclaw.knowledge.adapter;

/**
 * 知识库在向量库里的物理定位（§4.3）。{@code physicalName} 由
 * {@code PhysicalNamePolicy} 按适配器 {@link NamingRule} 解析、{@code KnowledgeBaseCatalog}
 * 落盘登记，适配器只按它原文寻址（不再自行拼名）；{@code namespace} 仅
 * {@link Layout#NAMESPACE_PER_KB} 的适配器（Pinecone）使用，其余留 {@code null}。
 */
public record StoreCollection(String kbId, String physicalName, String namespace, int dimension) {
}
