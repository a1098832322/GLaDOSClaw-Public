package com.zl.ai.gladosclaw.knowledge;

import java.util.Map;

/** 一份待入库的原始资料：标题 + 原文 + 来源元数据（source 等）。 */
public record IngestSource(String title, String text, Map<String, String> metadata) {

    public IngestSource(String title, String text) {
        this(title, text, Map.of());
    }
}
