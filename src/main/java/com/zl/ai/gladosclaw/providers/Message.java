package com.zl.ai.gladosclaw.providers;

import java.util.List;
import java.util.Objects;

/**
 * LLM 消息表示，支持多模态内容（文本+图片）
 */
public class Message {

    private String role;
    private String content;
    private long createdAt = System.currentTimeMillis();  // 消息创建时间戳（毫秒）
    private List<String> images;  // 图片路径列表，支持多模态
    private List<ToolCall> toolCalls;
    private String toolCallId;
    /** 本条消息对应的 Token 消耗（assistant 消息存储 LLM 响应 usage，user 消息存储 input token 估算） */
    private TokenUsage tokenUsage;
    /** 模型思考/推理过程内容（仅 assistant 消息，用于历史回放时展示） */
    private String thinkingContent;

    /**
     * Token 消耗统计（内嵌于 Message，随会话持久化）。
     *
     * <p>语义说明：本统计始终对应<b>单次 LLM 调用</b>（即单次请求的 usage），
     * 不是"本轮累计"。累计值由前端按 TOKEN_USAGE SSE 事件自行累加。</p>
     *
     * <p>{@link #contextSource} 用于标记数据来源，取值见
     * {@link #SOURCE_PROVIDER_ACTUAL} / {@link #SOURCE_ESTIMATED} / {@link #SOURCE_UNKNOWN}。
     * 旧会话反序列化后该字段可能为 null，输出层应视为 {@link #SOURCE_UNKNOWN}。</p>
     */
    public static class TokenUsage {
        /** Provider 响应返回的 usage，优先级最高 */
        public static final String SOURCE_PROVIDER_ACTUAL = "provider_actual";
        /** 本地估算值，展示时必须标注"约/本地估算" */
        public static final String SOURCE_ESTIMATED = "estimated";
        /** 无法确认来源，UI 不得伪装成准确统计 */
        public static final String SOURCE_UNKNOWN = "unknown";

        private int promptTokens;
        private int completionTokens;
        private int totalTokens;
        private int modelContextWindow;
        private String contextSource;
        private String contextWindowSource;

        public TokenUsage() {}

        public TokenUsage(int promptTokens, int completionTokens, int totalTokens) {
            this(promptTokens, completionTokens, totalTokens, 0, SOURCE_PROVIDER_ACTUAL);
        }

        public TokenUsage(int promptTokens, int completionTokens, int totalTokens, int modelContextWindow) {
            this(promptTokens, completionTokens, totalTokens, modelContextWindow, SOURCE_PROVIDER_ACTUAL);
        }

        public TokenUsage(int promptTokens, int completionTokens, int totalTokens, int modelContextWindow,
                          String contextSource) {
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
            this.totalTokens = totalTokens;
            this.modelContextWindow = modelContextWindow;
            this.contextSource = contextSource != null ? contextSource : SOURCE_UNKNOWN;
            this.contextWindowSource = "fallback";
        }

        public int getPromptTokens() { return promptTokens; }
        public void setPromptTokens(int promptTokens) { this.promptTokens = promptTokens; }
        public int getCompletionTokens() { return completionTokens; }
        public void setCompletionTokens(int completionTokens) { this.completionTokens = completionTokens; }
        public int getTotalTokens() { return totalTokens; }
        public void setTotalTokens(int totalTokens) { this.totalTokens = totalTokens; }
        public int getModelContextWindow() { return modelContextWindow; }
        public void setModelContextWindow(int modelContextWindow) { this.modelContextWindow = modelContextWindow; }
        public String getContextSource() { return contextSource; }
        public void setContextSource(String contextSource) { this.contextSource = contextSource; }
        public String getContextWindowSource() { return contextWindowSource; }
        public void setContextWindowSource(String contextWindowSource) { this.contextWindowSource = contextWindowSource; }
    }
    
    public Message() {
    }
    
    public Message(String role, String content) {
        this.role = role;
        this.content = content;
    }
    
    // Getter 和 Setter 方法
    public String getRole() {
        return role;
    }
    
    public void setRole(String role) {
        this.role = role;
    }
    
    public String getContent() {
        return content;
    }
    
    public void setContent(String content) {
        this.content = content;
    }
    
    public List<String> getImages() {
        return images;
    }
    
    public void setImages(List<String> images) {
        this.images = images;
    }
    
    /**
     * 检查消息是否包含图片
     */
    public boolean hasImages() {
        return images != null && !images.isEmpty();
    }
    
    public List<ToolCall> getToolCalls() {
        return toolCalls;
    }
    
    public void setToolCalls(List<ToolCall> toolCalls) {
        this.toolCalls = toolCalls;
    }
    
    public String getToolCallId() {
        return toolCallId;
    }

    public void setToolCallId(String toolCallId) {
        this.toolCallId = toolCallId;
    }

    public TokenUsage getTokenUsage() {
        return tokenUsage;
    }

    public void setTokenUsage(TokenUsage tokenUsage) {
        this.tokenUsage = tokenUsage;
    }

    public String getThinkingContent() {
        return thinkingContent;
    }

    public void setThinkingContent(String thinkingContent) {
        this.thinkingContent = thinkingContent;
    }

    public long getCreatedAt() { return createdAt; }
    public void setCreatedAt(long createdAt) { this.createdAt = createdAt; }

    // Builder 方法
    public static Message system(String content) {
        return new Message("system", content);
    }
    
    public static Message user(String content) {
        return new Message("user", content);
    }
    
    /**
     * 创建带图片的用户消息
     */
    public static Message user(String content, List<String> images) {
        Message msg = new Message("user", content);
        msg.setImages(images);
        return msg;
    }
    
    public static Message assistant(String content) {
        return new Message("assistant", content);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof Message message)) return false;
        return createdAt == message.createdAt
                && Objects.equals(role, message.role)
                && Objects.equals(content, message.content)
                && Objects.equals(images, message.images)
                && Objects.equals(toolCalls, message.toolCalls)
                && Objects.equals(toolCallId, message.toolCallId)
                && Objects.equals(thinkingContent, message.thinkingContent);
    }

    @Override
    public int hashCode() {
        return Objects.hash(role, content, createdAt, images, toolCalls, toolCallId, thinkingContent);
    }
    
    public static Message tool(String toolCallId, String content) {
        Message msg = new Message("tool", content);
        msg.setToolCallId(toolCallId);
        return msg;
    }
}
