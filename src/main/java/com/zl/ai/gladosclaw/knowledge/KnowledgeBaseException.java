package com.zl.ai.gladosclaw.knowledge;

/** 知识库/向量库/embedding 操作的受检失败，携带结构化 {@link KnowledgeBaseError}。 */
public class KnowledgeBaseException extends Exception {

    private final KnowledgeBaseError error;

    public KnowledgeBaseException(KnowledgeBaseError error) {
        super(error.message());
        this.error = error;
    }

    public KnowledgeBaseException(KnowledgeBaseError error, Throwable cause) {
        super(error.message(), cause);
        this.error = error;
    }

    public KnowledgeBaseException(String code, String message, boolean retryable) {
        this(new KnowledgeBaseError(code, message, retryable));
    }

    public KnowledgeBaseException(String code, String message, boolean retryable, Throwable cause) {
        this(new KnowledgeBaseError(code, message, retryable), cause);
    }

    public KnowledgeBaseError error() { return error; }

    /** 适配器不支持某能力（scroll/discover 等）时抛出，调用方按能力声明分支降级，不应到这里才发现。 */
    public static KnowledgeBaseException unsupported(String capability) {
        return new KnowledgeBaseException("store_capability_missing",
                "向量库不支持该能力: " + capability, false);
    }
}
