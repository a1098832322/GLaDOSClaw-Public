package com.zl.ai.gladosclaw.knowledge.adapter;

/**
 * 向量库主键类型（§4.2）。{@code STRING} 的适配器把 {@code docId} 原样当主键；
 * {@code UUID} 的适配器（Qdrant、Weaviate）只收 UUID，须用确定性映射
 * （如 {@code UUID.nameUUIDFromBytes}）生成主键，原始 {@code docId} 另存进
 * {@code _docId} 字段保证可逆。
 */
public enum IdKind {
    STRING,
    UUID
}
