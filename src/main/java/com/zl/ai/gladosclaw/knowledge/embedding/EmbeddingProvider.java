package com.zl.ai.gladosclaw.knowledge.embedding;

import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;

import java.util.List;

/** 向量化提供方接口。当前唯一协议：OpenAI 兼容 {@code POST /v1/embeddings}。 */
public interface EmbeddingProvider {

    String protocol();

    /** 批量向量化，保序；空列表返回空列表。 */
    List<float[]> embed(List<String> texts) throws KnowledgeBaseException;

    /** 向量维度：配置显式指定则直接返回，否则探测一次并缓存。 */
    int dimension() throws KnowledgeBaseException;

    /** 启动自检：连不上只记日志不抛，不阻断启动。 */
    void validate();
}
