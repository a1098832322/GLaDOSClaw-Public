package com.zl.ai.gladosclaw.providers;

import java.util.List;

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
     */
    public static class TokenUsage {
        private int promptTokens;
        private int completionTokens;
        private int totalTokens;
        private int modelContextWindow;

        public TokenUsage() {}

        public TokenUsage(int promptTokens, int completionTokens, int totalTokens) {
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
            this.totalTokens = totalTokens;
        }

        public TokenUsage(int promptTokens, int completionTokens, int totalTokens, int modelContextWindow) {
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
            this.totalTokens = totalTokens;
            this.modelContextWindow = modelContextWindow;
        }

        public int getPromptTokens() { return promptTokens; }
        public void setPromptTokens(int promptTokens) { this.promptTokens = promptTokens; }
        public int getCompletionTokens() { return completionTokens; }
        public void setCompletionTokens(int completionTokens) { this.completionTokens = completionTokens; }
        public int getTotalTokens() { return totalTokens; }
        public void setTotalTokens(int totalTokens) { this.totalTokens = totalTokens; }
        public int getModelContextWindow() { return modelContextWindow; }
        public void setModelContextWindow(int modelContextWindow) { this.modelContextWindow = modelContextWindow; }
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
    
    public static Message tool(String toolCallId, String content) {
        Message msg = new Message("tool", content);
        msg.setToolCallId(toolCallId);
        return msg;
    }
}