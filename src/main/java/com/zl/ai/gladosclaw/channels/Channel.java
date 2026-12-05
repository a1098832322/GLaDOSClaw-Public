package com.zl.ai.gladosclaw.channels;

import com.zl.ai.gladosclaw.bus.OutboundMessage;
import com.zl.ai.gladosclaw.providers.LLMProvider;

/**
 * 消息通道接口（Telegram、Discord等）
 *
 */
public interface Channel {
    
    /**
     * 获取通道名称
     */
    String name();
    
    /**
     * 启动通道
     */
    void start();
    
    /**
     * 停止通道
     */
    void stop();
    
    /**
     * 通过此通道发送消息
     */
    void send(OutboundMessage message);
    
    /**
     * 检查通道是否正在运行
     */
    boolean isRunning();
    
    /**
     * 检查发送者是否被允许
     */
    boolean isAllowed(String senderId);

    /**
     * 渠道类型标识（FR-CH-R01）。
     *
     * 如 telegram / discord / qq；插件渠道为插件通道 ID。
     * 默认退化为渠道名，保证既有实现不因契约扩展失效。
     */
    default String channelType() {
        return name();
    }

    /**
     * 脱敏后的运行身份（FR-CH-R01）。
     *
     * 账号/机器人标识（如 @bot_username 或 account:default）。
     * 绝不包含 token、密钥等凭据。未知时返回空字符串。
     */
    default String identity() {
        return "";
    }

    /**
     * 结构化健康状态（FR-CH-R01）。
     *
     * 包含健康与否、运行状态和最近一次失败的脱敏原因。
     * 默认按 isRunning 给出保守结果。
     */
    default ChannelHealth health() {
        return isRunning() ? ChannelHealth.running() : ChannelHealth.stopped();
    }

    /**
     * 是否支持流式输出。
     *
     * 支持流式的通道可以在 LLM 生成过程中逐步将内容推送给用户，
     * 而不是等待完整回复后一次性发送。默认不支持。
     */
    default boolean supportsStreaming() {
        return false;
    }

    /**
     * 媒体能力画像（FR-BOT-M03）。
     *
     * <p>默认只支持文本，与扩展前的行为完全一致：未实现能力协商的通道不会被
     * 挂上附件，纯文本路径零回归。</p>
     */
    default ChannelCapabilities capabilities() {
        return ChannelCapabilities.textOnly();
    }

    /**
     * 创建流式输出回调。
     *
     * 仅在 {@link #supportsStreaming()} 返回 true 时有效。
     * 返回的 {@link LLMProvider.StreamCallback} 由 AgentRuntime 传给 ReActExecutor，
     * 通道实现负责在回调中将 LLM 生成的 chunk 实时推送给用户。
     *
     * @param chatId 目标会话 ID
     * @return 流式回调实例；返回 null 时退化为普通阻塞式调用
     */
    default LLMProvider.StreamCallback createStreamingCallback(String chatId) {
        return null;
    }
}