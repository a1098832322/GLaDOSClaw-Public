package com.zl.ai.gladosclaw.bus;

import lombok.Getter;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

@Getter
/**
 * 出站媒体附件（FR-BOT-M01）。
 *
 * <p>这是核心层与插件 BOT 通道之间的<b>协议无关</b>媒体契约：核心只描述"要发什么"，
 * 具体平台如何把附件转换成图片消息、文件消息、上传 token 或卡片，由插件适配层决定。
 * 因此本类不得出现 {@code QQImage}、{@code TelegramDocument} 之类的平台名称。</p>
 *
 * <p>实例是不可变的；构造走 {@link #builder()}，非法字段在构造时收敛为安全默认值，
 * 真正的安全判定（大小、MIME、数量、路径越界、敏感路径）由
 * {@code OutboundMediaPolicy} 在发送前统一执行——本类不做授权决策。</p>
 */
public final class OutboundAttachment {

    /** 附件形态；v1 至少支持 {@link #IMAGE} 与 {@link #FILE}。 */
    public enum Kind {
        IMAGE, FILE, AUDIO, VIDEO;

        /** 桥接协议使用的线格式值（小写）。 */
        public String wireValue() { return name().toLowerCase(Locale.ROOT); }

        /** 解析线格式值；未知值返回 {@code null} 由调用方按不支持处理。 */
        public static Kind fromWire(String value) {
            if (value == null || value.isBlank()) return null;
            for (Kind kind : values()) {
                if (kind.wireValue().equals(value.trim().toLowerCase(Locale.ROOT))) return kind;
            }
            return null;
        }
    }

    private final Kind kind;
    private final String fileName;
    private final String mimeType;
    private final long sizeBytes;
    private final String dataUrl;
    private final String workspacePath;
    private final String caption;
    private final String sha256;

    private OutboundAttachment(Builder builder) {
        this.kind = builder.kind == null ? Kind.FILE : builder.kind;
        this.fileName = trimToEmpty(builder.fileName);
        this.mimeType = trimToEmpty(builder.mimeType).toLowerCase(Locale.ROOT);
        this.sizeBytes = Math.max(0L, builder.sizeBytes);
        this.dataUrl = blankToNull(builder.dataUrl);
        this.workspacePath = blankToNull(builder.workspacePath);
        this.caption = blankToNull(builder.caption);
        this.sha256 = blankToNull(builder.sha256);
    }

    public static Builder builder() { return new Builder(); }

    /** 便捷构造：受控工作空间内的图片引用。 */
    public static OutboundAttachment image(String fileName, String mimeType, String workspacePath) {
        return builder().kind(Kind.IMAGE).fileName(fileName).mimeType(mimeType)
                .workspacePath(workspacePath).build();
    }

    /** 便捷构造：受控工作空间内的普通文件引用。 */
    public static OutboundAttachment file(String fileName, String mimeType, String workspacePath) {
        return builder().kind(Kind.FILE).fileName(fileName).mimeType(mimeType)
                .workspacePath(workspacePath).build();
    }

    /** 是否携带内联内容（data URL）。 */
    public boolean hasInlineData() { return dataUrl != null; }

    /** 是否携带受控工作空间路径引用。 */
    public boolean hasWorkspacePath() { return workspacePath != null; }

    /** 既没有内联内容也没有路径引用的附件无法发送。 */
    public boolean isSendable() { return hasInlineData() || hasWorkspacePath(); }

    /** 展示名（无文件名时按类型退化），不含任何服务器路径。 */
    public String displayName() {
        if (!fileName.isBlank()) return fileName;
        return kind.wireValue() + "-attachment";
    }

    /**
     * 桥接协议线格式。只输出非空字段，且<b>绝不</b>包含宿主绝对路径以外的任何凭据。
     * 与 Jackson 直接序列化不同，这里显式控制过界字段，避免将来新增内部字段被意外外发。
     */
    public Map<String, Object> toWireMap() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("kind", kind.wireValue());
        wire.put("fileName", displayName());
        if (!mimeType.isBlank()) wire.put("mimeType", mimeType);
        if (sizeBytes > 0) wire.put("sizeBytes", sizeBytes);
        if (dataUrl != null) wire.put("dataUrl", dataUrl);
        if (workspacePath != null) wire.put("workspacePath", workspacePath);
        if (caption != null) wire.put("caption", caption);
        if (sha256 != null) wire.put("sha256", sha256);
        return wire;
    }

    /** 日志/审计用的脱敏摘要：不含 data URL 内容与完整路径。 */
    public String describe() {
        return kind.wireValue() + ":" + displayName() + ":" + (mimeType.isBlank() ? "unknown" : mimeType)
                + ":" + sizeBytes + "B";
    }

    @Override
    public String toString() {
        return "OutboundAttachment{" + describe() + ", inline=" + hasInlineData()
                + ", workspacePath=" + hasWorkspacePath() + '}';
    }

    private static String trimToEmpty(String value) { return value == null ? "" : value.trim(); }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public static final class Builder {
        private Kind kind;
        private String fileName;
        private String mimeType;
        private long sizeBytes;
        private String dataUrl;
        private String workspacePath;
        private String caption;
        private String sha256;

        private Builder() { }

        public Builder kind(Kind kind) { this.kind = kind; return this; }
        public Builder fileName(String fileName) { this.fileName = fileName; return this; }
        public Builder mimeType(String mimeType) { this.mimeType = mimeType; return this; }
        public Builder sizeBytes(long sizeBytes) { this.sizeBytes = sizeBytes; return this; }
        public Builder dataUrl(String dataUrl) { this.dataUrl = dataUrl; return this; }
        public Builder workspacePath(String workspacePath) { this.workspacePath = workspacePath; return this; }
        public Builder caption(String caption) { this.caption = caption; return this; }
        public Builder sha256(String sha256) { this.sha256 = sha256; return this; }

        public OutboundAttachment build() { return new OutboundAttachment(this); }
    }
}
