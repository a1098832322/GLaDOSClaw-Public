package com.zl.ai.gladosclaw.knowledge;

/**
 * 一份带受控来源身份的待入库文档（§4.6/FR-D02）。
 *
 * <p>为什么不让客户端直接给 {@code documentId} 或任意 metadata：文档身份决定"删除/替换/过滤"
 * 的作用范围，是可被滥用的授权边界（越权 scopeId 就能写进别的库、别的文档）。这里刻意只保留
 * 一个<b>受控</b>的 {@link Source}（kind + 服务端发放的 scopeId + 浏览器返回的相对路径），
 * 真正的 {@code documentId} 由服务端用 {@link DocumentIdentity#documentId} 算出来；本类型
 * 也刻意<b>没有</b>自由 metadata 字段，避免以后有人顺手把客户端数据塞进分段元数据。</p>
 *
 * @param title  展示标题（可为空，空时回退正文首行，见 {@link DocumentTitles#resolve}）
 * @param text   正文
 * @param source 受控来源描述
 * @param mode   {@link Mode#APPEND}（默认，内容变化时报冲突）/ {@link Mode#REPLACE}（用户已确认替换）
 */
public record IngestDocument(String title, String text, Source source, Mode mode) {

    /** 受控来源描述：服务端只接受 kind=browser_file，且 scopeId 必须属于当前知识库。 */
    public record Source(String kind, String scopeId, String relativePath) {}

    /** append=内容变化时报冲突；replace=用户已确认替换。 */
    public enum Mode { APPEND, REPLACE }

    public static final String KIND_BROWSER_FILE = "browser_file";

    public IngestDocument(String title, String text, Source source) {
        this(title, text, source, Mode.APPEND);
    }
}
