package com.zl.ai.gladosclaw.bus;

import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.List;

/**
 * 发送到外部通道的出站消息
 */
public class OutboundMessage {

    /**
     * 消息类型枚举，用于指导各通道选择合适的发送格式
     */
    public enum MessageType {
        /** 纯文本消息 */
        TEXT,
        /** Markdown 格式消息（部分通道支持） */
        MARKDOWN,
        /** 富文本卡片消息（钉钉/飞书等支持） */
        CARD
    }

    @Getter
    @Setter
    private String channel;
    @Getter
    @Setter
    private String chatId;
    @Getter
    @Setter
    private String content;

    /**
     * 关联的会话键，便于链路追踪，与触发此出站消息的入站消息保持一致
     */
    @Getter
    @Setter
    private String sessionKey;

    /**
     * 消息类型，默认为纯文本
     */
    @Getter
    @Setter
    private MessageType messageType = MessageType.TEXT;

    /**
     * 随文本一并发送的媒体附件（FR-BOT-M01）。
     *
     * <p>为空表示纯文本消息，与历史行为完全一致。附件已经过
     * {@code OutboundMediaPolicy} 校验，通道只负责传输。</p>
     */
    private List<OutboundAttachment> attachments = List.of();

    /**
     * 消息创建时间戳，用于链路追踪和超时判断
     */
    @Getter
    private final Instant createdAt = Instant.now();

    public OutboundMessage() {
    }

    /**
     * 标准构造器，兼容现有所有调用方
     */
    public OutboundMessage(String channel, String chatId, String content) {
        this.channel = channel;
        this.chatId = chatId;
        this.content = content;
    }

    /**
     * 带会话键的构造器，用于需要链路追踪的场景
     */
    public OutboundMessage(String channel, String chatId, String content, String sessionKey) {
        this.channel = channel;
        this.chatId = chatId;
        this.content = content;
        this.sessionKey = sessionKey;
    }

    // Getter 和 Setter 方法

    /** 随文本一并发送的媒体附件；永不为 {@code null}。 */
    public List<OutboundAttachment> getAttachments() {
        return attachments == null ? List.of() : attachments;
    }

    public void setAttachments(List<OutboundAttachment> attachments) {
        this.attachments = attachments == null ? List.of() : List.copyOf(attachments);
    }

    /** 是否携带至少一个附件。 */
    public boolean hasAttachments() {
        return !getAttachments().isEmpty();
    }

    @Override
    public String toString() {
        return "OutboundMessage{" +
                "channel='" + channel + '\'' +
                ", chatId='" + chatId + '\'' +
                ", sessionKey='" + sessionKey + '\'' +
                ", messageType=" + messageType +
                ", contentLength=" + (content != null ? content.length() : 0) +
                ", attachments=" + getAttachments().size() +
                ", createdAt=" + createdAt +
                '}';
    }
}
