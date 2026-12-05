package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.Session;

/** 仅允许重试当前最后一轮，任何工具信号都禁止隐式重放。 */
public final class RetryTurnGuard {
    private RetryTurnGuard() {}
    public record Target(Message user, Message assistant) {}

    public static Target check(Session session, String messageId) {
        if (messageId == null || messageId.isBlank()) throw new IllegalArgumentException("messageId 不能为空");
        var messages = session.getMessages();
        int userIndex = -1;
        for (int i = 0; i < messages.size(); i++) if ("user".equals(messages.get(i).getRole())) userIndex = i;
        if (userIndex < 0) throw new IllegalArgumentException("找不到原始用户消息");
        Message user = messages.get(userIndex);
        Message assistant = messages.size() > userIndex + 1 ? messages.get(messages.size() - 1) : null;
        if (assistant != null && (!"assistant".equals(assistant.getRole()) || !messageId.equals(assistant.getMessageId())))
            throw new IllegalStateException("该回复已被后续消息覆盖，请重试最新一轮");
        if (assistant == null && !messageId.equals(user.getMessageId())) throw new IllegalArgumentException("回复不存在");
        for (Message m : messages.subList(userIndex + 1, messages.size())) {
            if ("tool".equals(m.getRole()) || (m.getToolCalls() != null && !m.getToolCalls().isEmpty())
                    || Message.STREAM_STATUS_TOOL_AMBIGUOUS.equals(m.getStreamStatus()))
                throw new IllegalStateException("本轮已发生工具调用，不能重试本轮；请先核对工具状态");
        }
        final int index = userIndex;
        if (session.getToolCallRecords().stream().anyMatch(e -> e.getMessageIndex() >= index)
                || session.getExecutionEvents().stream().anyMatch(e -> e.getMessageIndex() >= index
                    && ("tool".equals(e.getKind()) || "skill".equals(e.getKind()))))
            throw new IllegalStateException("本轮已发生工具调用，不能重试本轮；请先核对工具状态");
        if (Message.MODE_IMAGE.equals(user.getMode()) || Message.MODE_IMAGE_EDIT.equals(user.getMode()))
            throw new IllegalStateException("生图轮次请使用生图页面重试");
        return new Target(user, assistant);
    }
}
