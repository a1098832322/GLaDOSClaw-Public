package com.zl.ai.gladosclaw.knowledge.adapter;

/**
 * 知识库在向量库里的落位方式（§4.2）。多数库一库一知识库对应一个物理集合
 * （{@code COLLECTION_PER_KB}）；命名空间隔离的库（Pinecone 免费版索引数极少）
 * 则所有知识库共享同一个物理索引，靠命名空间区分（{@code NAMESPACE_PER_KB}）。
 */
public enum Layout {
    COLLECTION_PER_KB,
    NAMESPACE_PER_KB
}
