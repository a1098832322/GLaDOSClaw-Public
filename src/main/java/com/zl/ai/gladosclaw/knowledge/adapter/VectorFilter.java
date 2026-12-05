package com.zl.ai.gladosclaw.knowledge.adapter;

import java.util.List;

/**
 * 元数据过滤表达式 AST（§4.7）。核心层构造统一的 AST，每个适配器各自翻译为
 * 自家 DSL（Qdrant {@code must/match}、Milvus 表达式字符串、ES {@code bool.filter}……），
 * 新增运算（Or/Not）只需扩展这个 sealed interface，不改各层方法签名。
 */
public sealed interface VectorFilter {

    record Eq(String key, String value) implements VectorFilter {}

    record In(String key, List<String> values) implements VectorFilter {}

    record And(List<VectorFilter> all) implements VectorFilter {}
}
