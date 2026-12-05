package com.zl.ai.gladosclaw.bus;

import com.zl.ai.gladosclaw.agent.ModelSelection;
import com.zl.ai.gladosclaw.agent.ReasoningSelection;
import com.zl.ai.gladosclaw.agent.SecuritySelection;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 来自外部通道的入站消息
 */
public class InboundMessage {

    /** 指令常量：开启新会话 */
    public static final String COMMAND_NEW_SESSION = "new_session";

    @Getter
    @Setter
    private String channel;
    @Getter
    @Setter
    private String senderId;
    @Getter
    @Setter
    private String chatId;
    @Getter
    @Setter
    private String content;
    @Getter
    @Setter
    private List<String> media;
    @Getter
    @Setter
    private String command;
    @Getter
    private Map<String, String> metadata;

    /** Server-owned principal. Never populate this from model/tool arguments. */
    @Getter
    @Setter
    private String authenticatedActor;

    /**
     * DR-11：系统维护任务标记（服务端设置，如 "heartbeat"）。
     *
     * <p>由服务端维护入口（{@code AgentRuntime.processMaintenance}）设置，用于把该轮
     * 执行绑定到预定义的维护能力范围。请求体/外部通道构造的消息不会设置此字段，
     * 因此无法伪造系统维护身份。</p>
     */
    @Getter
    @Setter
    private String maintenanceTask;

    /** Optional server-validated reasoning preference for this single request. */
    @Getter
    @Setter
    private ReasoningSelection reasoningSelection;

    /** Optional server-validated security preference for this single request. */
    @Getter
    @Setter
    private SecuritySelection securitySelection;

    /**
     * 本轮对话模型覆盖（可选）。
     *
     * <p>只作用于当前这一轮顶层执行，不写回 config.json；为空时沿用环境默认模型。</p>
     */
    @Getter
    @Setter
    private ModelSelection modelSelection;

    /**
     * 消息到达总线的时间戳，用于链路追踪和超时判断
     */
    @Getter
    private final Instant receivedAt = Instant.now();

    public InboundMessage() {
    }

    public InboundMessage(String channel, String senderId, String chatId, String content) {
        this.channel = channel;
        this.senderId = senderId;
        this.chatId = chatId;
        this.content = content;
    }

    // Getter 和 Setter 方法

    /**
     * 获取会话键，由 channel 和 chatId 动态计算得出，保证始终与当前字段一致。
     * 调用方可通过 setSessionKey 覆盖（如 new_session 场景需要指定新的 sessionKey）。
     */
    public String getSessionKey() {
        if (sessionKeyOverride != null) {
            return sessionKeyOverride;
        }
        if (channel != null && chatId != null) {
            return channel + ":" + chatId;
        }
        return null;
    }

    /**
     * 覆盖自动计算的 sessionKey（用于 new_session 等需要指定特定会话键的场景）
     */
    public void setSessionKey(String sessionKey) {
        this.sessionKeyOverride = sessionKey;
    }

    /**
     * 判断是否通过 {@link #setSessionKey} 显式指定了会话键（区别于按 channel:chatId 自动推导）。
     */
    public boolean hasExplicitSessionKey() {
        return sessionKeyOverride != null && !sessionKeyOverride.isBlank();
    }

    private String sessionKeyOverride;

    public boolean isCommand() {
        return command != null && !command.isEmpty();
    }

    public void setMetadata(Map<String, String> metadata) {
        this.metadata = metadata;
    }

    @Override
    public String toString() {
        return "InboundMessage{" +
                "channel='" + channel + '\'' +
                ", senderId='" + senderId + '\'' +
                ", chatId='" + chatId + '\'' +
                ", content='" + (content != null && content.length() > 50 ? content.substring(0, 50) + "..." : content) + '\'' +
                ", sessionKey='" + getSessionKey() + '\'' +
                ", receivedAt=" + receivedAt +
                '}';
    }
}
