package com.zl.ai.gladosclaw.session;

import com.zl.ai.gladosclaw.providers.Message;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 会话 - 表示一次对话
 */
public class Session {

    @Getter
    @Setter
    private String key;
    private List<Message> messages;
    private String summary;
    @Getter
    @Setter
    private volatile Instant created;
    @Getter
    @Setter
    private volatile Instant updated;
    private long revision;
    /** 工具调用记录列表，用于历史会话回放时重建工具调用卡片 */
    private List<ToolCallRecord> toolCallRecords;
    /** Unified compact execution projection; old session files deserialize with an empty list. */
    private List<ExecutionEventRecord> executionEvents;
    /** 会话级扩展元数据（专家身份、来源与分组）；老会话文件无此字段，按普通会话处理 */
    private SessionMetadata metadata;

    public Session() {
        this.messages = new ArrayList<>();
        this.toolCallRecords = new ArrayList<>();
        this.executionEvents = new ArrayList<>();
        this.created = Instant.now();
        this.updated = Instant.now();
        this.revision = 0;
    }

    public Session(String key) {
        this();
        this.key = key;
    }

    // Getters and Setters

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

    public synchronized long getRevision() { return revision; }
    public synchronized void setRevision(long revision) { this.revision = Math.max(0, revision); }

    public synchronized List<ToolCallRecord> getToolCallRecords() {
        return List.copyOf(toolCallRecords);
    }

    public synchronized void setToolCallRecords(List<ToolCallRecord> toolCallRecords) {
        this.toolCallRecords = toolCallRecords != null ? new ArrayList<>(toolCallRecords) : new ArrayList<>();
    }

    public synchronized List<ExecutionEventRecord> getExecutionEvents() {
        return List.copyOf(executionEvents == null ? List.of() : executionEvents);
    }

    /** 返回会话元数据的副本；无元数据时返回 {@code null}（老会话兼容语义）。 */
    public synchronized SessionMetadata getMetadata() {
        return metadata != null ? copyMetadata(metadata) : null;
    }

    public synchronized void setMetadata(SessionMetadata metadata) {
        this.metadata = metadata != null ? copyMetadata(metadata) : null;
    }

    /** 返回可变的内部元数据视图（仅在持有 {@code this} 锁的短临界区内修改）。 */
    public synchronized SessionMetadata metadata() {
        if (metadata == null) {
            metadata = new SessionMetadata();
        }
        return metadata;
    }

    private static SessionMetadata copyMetadata(SessionMetadata source) {
        SessionMetadata copy = new SessionMetadata();
        copy.setWorkspacePath(source.getWorkspacePath());
        copy.setSource(source.getSource());
        copy.setConversationGroup(source.getConversationGroup());
        copy.setExpertId(source.getExpertId());
        copy.setExpertNameSnapshot(source.getExpertNameSnapshot());
        copy.setExpertConfigVersion(source.getExpertConfigVersion());
        copy.setCreatedFrom(source.getCreatedFrom());
        copy.setTitle(source.getTitle());
        copy.setOriginChannel(source.getOriginChannel());
        copy.setOriginChatId(source.getOriginChatId());
        copy.setCapabilityPacks(source.getCapabilityPacks());
        copy.setDismissedCapabilityPacks(source.getDismissedCapabilityPacks());
        return copy;
    }

    public synchronized void setExecutionEvents(List<ExecutionEventRecord> executionEvents) {
        this.executionEvents = executionEvents != null ? new ArrayList<>(executionEvents) : new ArrayList<>();
    }

    public synchronized void addExecutionEvent(ExecutionEventRecord event) {
        if (event == null) return;
        if (executionEvents == null) executionEvents = new ArrayList<>();
        if (event.getEventId() != null && executionEvents.stream()
                .anyMatch(existing -> event.getEventId().equals(existing.getEventId()))) {
            return;
        }
        if (event.getSequence() <= 0) {
            long next = executionEvents.stream().mapToLong(ExecutionEventRecord::getSequence).max().orElse(0L) + 1L;
            event.setSequence(next);
        }
        if ((event.getMessageId() == null || event.getMessageId().isBlank())
                && event.getMessageIndex() >= 0 && event.getMessageIndex() < messages.size()) {
            Message message = messages.get(event.getMessageIndex());
            if (message != null) event.setMessageId(message.getMessageId());
        }
        executionEvents.add(event);
        this.updated = Instant.now();
        this.revision++;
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

    /** 在原位置替换回复，保持消息身份和所有执行事件索引稳定。 */
    public synchronized void replaceMessage(String messageId, Message replacement) {
        for (int i = 0; i < messages.size(); i++) {
            if (messageId.equals(messages.get(i).getMessageId())) {
                replacement.setMessageId(messageId);
                messages.set(i, copyMessage(replacement));
                updated = Instant.now();
                revision++;
                return;
            }
        }
        throw new IllegalStateException("原回复已不存在，请刷新会话");
    }

    /**
     * 按稳定消息 ID 删除历史消息，并同步清理/重排关联的工具记录与执行事件索引。
     *
     * <p>前端展示的一个 assistant 气泡可能聚合多条 assistant/tool 记录，因此调用方
     * 会把该气泡对应的所有 messageId 一并提交。此方法只删除请求中的精确 ID，不推断
     * 或级联删除用户消息。</p>
     *
     * @return 实际删除的消息条数
     */
    public synchronized int removeMessagesByIds(Set<String> messageIds) {
        if (messageIds == null || messageIds.isEmpty() || messages == null || messages.isEmpty()) return 0;

        List<Message> retained = new ArrayList<>(messages.size());
        Map<Integer, Integer> retainedIndexes = new HashMap<>();
        Set<String> removedIds = new java.util.HashSet<>();
        for (int oldIndex = 0; oldIndex < messages.size(); oldIndex++) {
            Message message = messages.get(oldIndex);
            String messageId = message == null ? null : message.getMessageId();
            if (messageId != null && messageIds.contains(messageId)) {
                removedIds.add(messageId);
                continue;
            }
            retainedIndexes.put(oldIndex, retained.size());
            retained.add(message);
        }
        if (removedIds.isEmpty()) return 0;

        List<ToolCallRecord> retainedToolRecords = new ArrayList<>();
        if (toolCallRecords != null) {
            for (ToolCallRecord record : toolCallRecords) {
                if (record == null) continue;
                Integer newIndex = retainedIndexes.get(record.getMessageIndex());
                if (newIndex == null) continue;
                record.setMessageIndex(newIndex);
                retainedToolRecords.add(record);
            }
        }

        List<ExecutionEventRecord> retainedEvents = new ArrayList<>();
        if (executionEvents != null) {
            for (ExecutionEventRecord event : executionEvents) {
                if (event == null) continue;
                String eventMessageId = event.getMessageId();
                if (eventMessageId != null && removedIds.contains(eventMessageId)) continue;
                int oldIndex = event.getMessageIndex();
                if (oldIndex >= 0) {
                    Integer newIndex = retainedIndexes.get(oldIndex);
                    if (newIndex == null) continue;
                    event.setMessageIndex(newIndex);
                }
                retainedEvents.add(event);
            }
        }

        messages = retained;
        toolCallRecords = retainedToolRecords;
        executionEvents = retainedEvents;
        updated = Instant.now();
        revision++;
        return removedIds.size();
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
        copy.setMessageId(source.getMessageId());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setToolCallId(source.getToolCallId());
        copy.setThinkingContent(source.getThinkingContent());
        if (source.getModelInfo() != null) {
            com.zl.ai.gladosclaw.providers.ModelInfo sourceInfo = source.getModelInfo();
            com.zl.ai.gladosclaw.providers.ModelInfo info = new com.zl.ai.gladosclaw.providers.ModelInfo();
            info.setProviderId(sourceInfo.getProviderId());
            info.setProviderDisplayName(sourceInfo.getProviderDisplayName());
            info.setRequestedModel(sourceInfo.getRequestedModel());
            info.setEffectiveModelId(sourceInfo.getEffectiveModelId());
            info.setModelDisplayName(sourceInfo.getModelDisplayName());
            info.setModelSource(sourceInfo.getModelSource());
            info.setRoutingReason(sourceInfo.getRoutingReason());
            info.setIdentityConfidence(sourceInfo.getIdentityConfidence());
            info.setUnderlyingDisclosure(sourceInfo.getUnderlyingDisclosure());
            info.setGenerationAttemptId(sourceInfo.getGenerationAttemptId());
            copy.setModelInfo(info);
        }
        if (source.getImages() != null) copy.setImages(new ArrayList<>(source.getImages()));
        // 生图参考图是用户消息的独立附件字段；历史读取返回 detached 副本时也必须复制，
        // 否则实时内存里存在、接口/重启后却会丢失。
        if (source.getReferenceImages() != null) {
            copy.setReferenceImages(new ArrayList<>(source.getReferenceImages()));
        }
        if (source.getVideos() != null) copy.setVideos(new ArrayList<>(source.getVideos()));
        if (source.getVideoMetas() != null) {
            copy.setVideoMetas(source.getVideoMetas().stream().map(meta -> meta == null ? null
                    : new Message.VideoMeta(meta.getModel(), meta.getCost(), meta.getDurationSeconds(), meta.getFps()))
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new)));
        }
        copy.setVideoPrompt(source.getVideoPrompt());
        copy.setVideoStatus(source.getVideoStatus());
        copy.setVideoErrorCode(source.getVideoErrorCode());
        // 流式状态必须随副本带走：历史读取走 detached 副本，漏掉这里"中断/可继续"
        // 在接口层就会丢失，前端只能把部分内容当完整回复渲染。
        copy.setStreamStatus(source.getStreamStatus());
        copy.setStreamInterruptReason(source.getStreamInterruptReason());
        copy.setStreamContentHash(source.getStreamContentHash());
        copy.setContinuationAttempt(source.getContinuationAttempt());
        // 产品模式与生图提示词元数据（需求 §14 / FR-12）：历史读取走 detached 副本，
        // 漏掉这里会让"生图消息"在接口层退化成普通聊天消息，破坏模式隔离与徽标渲染。
        copy.setMode(source.getMode());
        copy.setImagePrompt(source.getImagePrompt());
        copy.setImagePromptOriginal(source.getImagePromptOriginal());
        copy.setImagePromptOptimized(source.getImagePromptOptimized());
        copy.setImageStatus(source.getImageStatus());
        copy.setImageErrorCode(source.getImageErrorCode());
        // 聊天提示词的优化元数据（PPO-06）：历史读取同样走 detached 副本，
        // 漏掉这里会让"这条消息用过 AI 优化"在接口层丢失，刷新后徽标与原文都没了。
        copy.setPromptOriginal(source.getPromptOriginal());
        copy.setPromptOptimized(source.getPromptOptimized());
        // 逐轮专家快照同样必须随副本带走：历史读取走 detached 副本，
        // 漏掉这里"旧轮次保留原版本"就无法在接口层被验证。
        if (source.getExpert() != null) {
            Message.ExpertSnapshot expert = source.getExpert();
            Message.ExpertSnapshot expertCopy = new Message.ExpertSnapshot();
            expertCopy.setExpertId(expert.getExpertId());
            expertCopy.setConfigVersion(expert.getConfigVersion());
            expertCopy.setModel(expert.getModel());
            expertCopy.setProvider(expert.getProvider());
            expertCopy.setAllowedTools(expert.getAllowedTools() == null
                    ? null : new ArrayList<>(expert.getAllowedTools()));
            copy.setExpert(expertCopy);
        }
        // 生成图元数据与 images 按下标对应：漏掉这里会让刷新后的历史丢掉模型/成本角标，
        // 前端只能把生成图当普通图片渲染。
        if (source.getImageMetas() != null) {
            List<Message.ImageMeta> metas = new ArrayList<>();
            for (Message.ImageMeta meta : source.getImageMetas()) {
                metas.add(meta == null ? null : new Message.ImageMeta(meta.getModel(), meta.getCost()));
            }
            copy.setImageMetas(metas);
        }
        // 思考结果快照必须随消息一起复制：历史读取走的是 detached 副本，
        // 漏掉这里会让"刷新后解释降级"在接口层就丢数据，而不是前端渲染问题。
        if (source.getReasoning() != null) {
            Message.ReasoningSnapshot sourceReasoning = source.getReasoning();
            copy.setReasoning(new Message.ReasoningSnapshot(sourceReasoning.getRequestedLevel(),
                    sourceReasoning.getEffectiveLevel(), sourceReasoning.getProtocol(),
                    sourceReasoning.getStatus(), sourceReasoning.getSource()));
        }
        copy.setReasoningStatus(source.getReasoningStatus());
        copy.setReasoningDetail(source.getReasoningDetail());
        if (source.getToolCalls() != null) {
            List<com.zl.ai.gladosclaw.providers.ToolCall> calls = new ArrayList<>();
            for (com.zl.ai.gladosclaw.providers.ToolCall call : source.getToolCalls()) {
                if (call == null) continue;
                com.zl.ai.gladosclaw.providers.ToolCall callCopy = new com.zl.ai.gladosclaw.providers.ToolCall(
                        call.getId(), call.getName(), call.getArguments() == null ? null : new HashMap<>(call.getArguments()));
                callCopy.setType(call.getType());
                if (!java.util.Objects.equals(call.getId(), call.getCallId())) callCopy.setCallId(call.getCallId());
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
            usageCopy.setCachedTokens(usage.getCachedTokens());
            usageCopy.setContextSegmentsSource(usage.getContextSegmentsSource());
            if (usage.getContextSegments() != null) {
                List<Message.TokenUsage.ContextSegment> segments = new ArrayList<>();
                for (Message.TokenUsage.ContextSegment segment : usage.getContextSegments()) {
                    if (segment == null) continue;
                    segments.add(new Message.TokenUsage.ContextSegment(segment.getKey(), segment.getTokens()));
                }
                usageCopy.setContextSegments(segments);
            }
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
