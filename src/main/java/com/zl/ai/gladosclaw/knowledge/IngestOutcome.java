package com.zl.ai.gladosclaw.knowledge;

import java.util.Locale;

/**
 * 单份文档入库的结构化结果（FR-D04）：调用方据此区分"真的写成功了"与"只写进去一半"。
 *
 * <p>为什么必须逐文档返回而不是只给一个分段数：向量库和本地关键词索引/Catalog 是三个各自
 * 独立持久化的东西，没有跨它们的事务。一次写入可能是"向量成功、关键词索引失败"，此时如果
 * 只回一个"成功 N 段"，用户会以为数据完整，之后检索缺片段却查不出原因。{@link Status#PARTIAL}
 * 就是为这种场景准备的：数据确实写进去了，但必须如实告诉调用方哪一步没做完。</p>
 *
 * @param documentId   稳定文档身份；无法计算时（如来源校验失败）为 {@code null}
 * @param sourceKey    与 {@link KnowledgeBaseCatalog.DocumentEntry#sourceKey()} 同域的来源键
 * @param title        实际使用的展示标题（可能来自正文首行回退）
 * @param relativePath 规范化后的相对路径
 * @param chunks       本次写入（或已存在）的分段数
 * @param status       结果状态；线上字面量见 {@link #wireStatus()}
 * @param errorCode    失败/冲突时的结构化错误码，成功时为 {@code null}
 * @param message      可直接展示给用户的中文说明，成功时可省略
 */
public record IngestOutcome(String documentId, String sourceKey, String title, String relativePath,
                            int chunks, Status status, String errorCode, String message) {

    public enum Status { CREATED, SKIPPED_UNCHANGED, CONFLICT, FAILED, PARTIAL }

    /** 线上状态字面量（FR-D04 的 created/skipped_unchanged/... 契约）。 */
    public String wireStatus() {
        return status.name().toLowerCase(Locale.ROOT);
    }

    /** 只有"完整写完"或"内容未变无需写"才算成功；{@link Status#PARTIAL} 明确不算。 */
    public boolean success() {
        return status == Status.CREATED || status == Status.SKIPPED_UNCHANGED;
    }

    public static IngestOutcome created(String documentId, String sourceKey, String title,
                                        String relativePath, int chunks) {
        return new IngestOutcome(documentId, sourceKey, title, relativePath, chunks, Status.CREATED, null, null);
    }

    public static IngestOutcome skippedUnchanged(String documentId, String sourceKey, String title,
                                                 String relativePath, int chunks) {
        return new IngestOutcome(documentId, sourceKey, title, relativePath, chunks,
                Status.SKIPPED_UNCHANGED, null, null);
    }

    public static IngestOutcome conflict(String documentId, String sourceKey, String title,
                                         String relativePath, int chunks, String message) {
        return new IngestOutcome(documentId, sourceKey, title, relativePath, chunks,
                Status.CONFLICT, "content_conflict", message);
    }

    public static IngestOutcome partial(String documentId, String sourceKey, String title,
                                        String relativePath, int chunks, String message) {
        return new IngestOutcome(documentId, sourceKey, title, relativePath, chunks,
                Status.PARTIAL, "partial_write", message);
    }

    public static IngestOutcome failed(String documentId, String sourceKey, String title,
                                       String relativePath, String errorCode, String message) {
        return new IngestOutcome(documentId, sourceKey, title, relativePath, 0,
                Status.FAILED, errorCode, message);
    }
}
