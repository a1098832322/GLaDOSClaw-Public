package com.zl.ai.gladosclaw.knowledge;

/** 知识库相关操作的结构化错误。 */
public record KnowledgeBaseError(String code, String message, boolean retryable) {

    public static KnowledgeBaseError of(String code, String message, boolean retryable) {
        return new KnowledgeBaseError(code, message, retryable);
    }
}
