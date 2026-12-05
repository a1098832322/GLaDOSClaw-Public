package com.zl.ai.gladosclaw.knowledge;

import java.util.Map;

/** 一条向量记录：知识库 ID + 文档块 ID + 向量 + 元数据 + 原文。 */
public record VectorRecord(String kbId, String docId, float[] vector,
                            Map<String, String> metadata, String text) {
}
