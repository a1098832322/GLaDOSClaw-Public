package com.zl.ai.gladosclaw.session;

import com.zl.ai.gladosclaw.providers.Message;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * 会话 - 表示一次对话
 */
public class Session {
    
    private String key;
    private List<Message> messages;
    private String summary;
    private Instant created;
    private Instant updated;
    private long revision;
    /** 工具调用记录列表，用于历史会话回放时重建工具调用卡片 */
    private List<ToolCallRecord> toolCallRecords;
    
    public Session() {
        this.messages = new ArrayList<>();
        this.toolCallRecords = new ArrayList<>();
        this.created = Instant.now();
        this.updated = Instant.now();
        this.revision = 0;
    }
    
    public Session(String key) {
        this();
        this.key = key;
    }
    
    // Getters and Setters
    public String getKey() {
        return key;
    }
    
    public void setKey(String key) {
        this.key = key;
    }
    
    public synchronized List<Message> getMessages() {
        return messages.stream().map(Session::copyMessage).toList();
    }
    
    public synchronized void setMessages(List<Message> messages) {
        this.messages = messages != null ? messages.stream().map(Session::copyMessage).collect(java.util.stream.Collectors.toCollection(ArrayList::new)) : new ArrayList<>();
        this.revision++;
    }
    
    public synchronized String getSummary() {
        return summary;
    }
    
    public synchronized void setSummary(String summary) {
        this.summary = summary;
        this.revision++;
    }
    
    public Instant getCreated() {
        return created;
    }
    
    public void setCreated(Instant created) {
        this.created = created;
    }
    
    public Instant getUpdated() {
        return updated;
    }
    
    public void setUpdated(Instant updated) {
        this.updated = updated;
    }

    public synchronized long getRevision() { return revision; }
    public synchronized void setRevision(long revision) { this.revision = Math.max(0, revision); }
    
    public synchronized List<ToolCallRecord> getToolCallRecords() {
        return List.copyOf(toolCallRecords);
    }

    public synchronized void setToolCallRecords(List<ToolCallRecord> toolCallRecords) {
        this.toolCallRecords = toolCallRecords != null ? new ArrayList<>(toolCallRecords) : new ArrayList<>();
    }

    /**
     * 添加一条工具调用记录。
     * afterAssistantIndex 由调用方传入，表示该工具调用发生在第几条 assistant 消息之后。
     */
    public synchronized void addToolCallRecord(ToolCallRecord record) {
        if (this.toolCallRecords == null) {
            this.toolCallRecords = new ArrayList<>();
        }
        this.toolCallRecords.add(record);
        this.updated = Instant.now();
        this.revision++;
    }

    /**
     * 统计当前 messages 中 assistant 消息的数量（用于计算 afterAssistantIndex）
     */
    public synchronized int countAssistantMessages() {
        if (messages == null) return 0;
        return (int) messages.stream().filter(m -> "assistant".equals(m.getRole())).count();
    }

    /**
     * 向会话添加一条简单消息
     */
    public synchronized void addMessage(String role, String content) {
        Message msg = new Message(role, content);
        this.messages.add(msg);
        this.updated = Instant.now();
        this.revision++;
    }
    
    /**
     * 向会话添加完整消息（包含工具调用）
     */
    public synchronized void addFullMessage(Message message) {
        // Preserve the historical identity contract for this insertion API;
        // all reads still return detached snapshots.
        this.messages.add(message);
        this.updated = Instant.now();
        this.revision++;
    }
    
    /**
     * 获取消息历史记录的副本
     */
    public synchronized List<Message> getHistory() {
        return messages.stream().map(Session::copyMessage).collect(java.util.stream.Collectors.toCollection(ArrayList::new));
    }

    private static Message copyMessage(Message source) {
        if (source == null) return null;
        Message copy = new Message(source.getRole(), source.getContent());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setToolCallId(source.getToolCallId());
        copy.setThinkingContent(source.getThinkingContent());
        if (source.getImages() != null) copy.setImages(new ArrayList<>(source.getImages()));
        if (source.getToolCalls() != null) {
            List<com.zl.ai.gladosclaw.providers.ToolCall> calls = new ArrayList<>();
            for (com.zl.ai.gladosclaw.providers.ToolCall call : source.getToolCalls()) {
                if (call == null) continue;
                com.zl.ai.gladosclaw.providers.ToolCall callCopy = new com.zl.ai.gladosclaw.providers.ToolCall(
                        call.getId(), call.getName(), call.getArguments() == null ? null : new HashMap<>(call.getArguments()));
                callCopy.setType(call.getType());
                if (call.getFunction() != null) {
                    callCopy.setFunction(new com.zl.ai.gladosclaw.providers.ToolCall.FunctionCall(
                            call.getFunction().getName(), call.getFunction().getArguments()));
                }
                calls.add(callCopy);
            }
            copy.setToolCalls(calls);
        }
        if (source.getTokenUsage() != null) {
            Message.TokenUsage usage = source.getTokenUsage();
            Message.TokenUsage usageCopy = new Message.TokenUsage(
                    usage.getPromptTokens(), usage.getCompletionTokens(), usage.getTotalTokens(),
                    usage.getModelContextWindow(), usage.getContextSource());
            usageCopy.setContextWindowSource(usage.getContextWindowSource());
            copy.setTokenUsage(usageCopy);
        }
        return copy;
    }
    
    /**
     * 截断历史记录，仅保留最后 N 条消息。
     * 
     * 截断时会确保不破坏 tool_calls / tool 消息的配对关系：
     * - 如果截断点恰好落在 assistant(tool_calls) 之后、tool(result) 之前，
     *   会向前调整截断点以包含完整的 assistant 消息。
     * - 如果截断后开头是 tool 消息，会跳过这些孤立的 tool 消息。
     */
    public synchronized void truncateHistory(int keepLast) {
        if (messages.size() <= keepLast) {
            return;
        }
        
        int startIndex = messages.size() - keepLast;
        startIndex = adjustStartIndexForToolMessageIntegrity(startIndex);
        
        messages = new ArrayList<>(messages.subList(startIndex, messages.size()));
        this.updated = Instant.now();
        this.revision++;
    }
    
    /**
     * 调整截断起始索引，确保不破坏 tool_calls / tool 消息的配对关系。
     * 
     * 策略：
     * 1. 如果起始位置是 tool 消息，向前查找其对应的 assistant(tool_calls) 消息并包含它
     * 2. 如果向前找不到对应的 assistant 消息，则向后跳过所有孤立的 tool 消息
     */
    private int adjustStartIndexForToolMessageIntegrity(int startIndex) {
        if (startIndex <= 0 || startIndex >= messages.size()) {
            return startIndex;
        }
        
        Message startMessage = messages.get(startIndex);
        if (!"tool".equals(startMessage.getRole())) {
            return startIndex;
        }
        
        // 向前查找最近的 assistant(tool_calls) 消息
        for (int i = startIndex - 1; i >= 0; i--) {
            Message candidate = messages.get(i);
            if ("assistant".equals(candidate.getRole()) 
                    && candidate.getToolCalls() != null 
                    && !candidate.getToolCalls().isEmpty()) {
                return i;
            }
            // 如果遇到非 tool 且非目标 assistant 的消息，停止向前查找
            if (!"tool".equals(candidate.getRole())) {
                break;
            }
        }
        
        // 向前找不到配对的 assistant，向后跳过所有孤立的 tool 消息
        int adjusted = startIndex;
        while (adjusted < messages.size() && "tool".equals(messages.get(adjusted).getRole())) {
            adjusted++;
        }
        return adjusted;
    }
}
