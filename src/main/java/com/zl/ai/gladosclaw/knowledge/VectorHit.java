package com.zl.ai.gladosclaw.knowledge;

import java.util.Map;

/** 一条检索命中结果：文档块 ID + 相似度分数 + 元数据 + 原文。 */
public record VectorHit(String docId, float score, Map<String, String> metadata, String text) {
}
