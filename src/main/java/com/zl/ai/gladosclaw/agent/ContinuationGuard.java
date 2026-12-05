package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;

import java.util.List;

/**
 * "继续生成"的前置校验（需求 §7.5）。
 *
 * <p>服务端必须在执行前确认：部分消息属于本会话、不是工具不确定状态、之后没有新的
 * 用户消息、且没有未处理的工具调用。抽成静态类以便直接单测这些边界——它们是防止
 * "继续生成"变成越权重放或重复副作用的关键闸门。</p>
 */
final class ContinuationGuard {

    /** 拒绝原因。 */
    enum Rejection {
        /** 部分消息不存在或不属于该会话（调用方按 400 处理）。 */
        NOT_FOUND,
        /** 目标不是 assistant 消息（400）。 */
        NOT_ASSISTANT,
        /** 工具调用过程中中断，状态不确定（409）。 */
        TOOL_AMBIGUOUS,
        /** 该消息不是中断的部分回复（409）。 */
        NOT_PARTIAL,
        /** 之后已有新的用户消息，旧的部分回复失效（409）。 */
        SUPERSEDED,
        /** 部分回复里还有未完成的工具调用（409）。 */
        TOOL_PENDING,
        /** 客户端持有的部分内容哈希与服务端不一致（409，内容被并发修改）。 */
        CONTENT_MISMATCH
    }

    /** 校验结果。 */
    record Decision(Rejection rejection, String message) {
        boolean allowed() {
            return rejection == null;
        }

        static Decision allow() {
            return new Decision(null, null);
        }
    }

    private ContinuationGuard() {}

    /** 校验指定部分消息当前是否允许继续生成。 */
    static Decision check(List<Message> messages, String partialMessageId) {
        return check(messages, partialMessageId, null);
    }

    /**
     * 校验指定部分消息当前是否允许继续生成；携带内容哈希时校验客户端持有的部分内容
     * 与服务端一致（需求 §9.2 方案 C：防止旧内容/被替换/并发修改后继续）。
     */
    static Decision check(List<Message> messages, String partialMessageId, String partialContentHash) {
        if (messages == null || partialMessageId == null || partialMessageId.isBlank()) {
            return new Decision(Rejection.NOT_FOUND, "部分消息不存在或不属于该会话");
        }
        Message target = null;
        int targetIndex = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (partialMessageId.equals(messages.get(i).getMessageId())) {
                target = messages.get(i);
                targetIndex = i;
                break;
            }
        }
        if (target == null) {
            return new Decision(Rejection.NOT_FOUND, "部分消息不存在或不属于该会话");
        }
        if (!"assistant".equals(target.getRole())) {
            return new Decision(Rejection.NOT_ASSISTANT, "只能继续 assistant 的部分回复");
        }
        String status = target.getStreamStatus();
        if (Message.STREAM_STATUS_TOOL_AMBIGUOUS.equals(status)) {
            return new Decision(Rejection.TOOL_AMBIGUOUS,
                    "连接在工具调用过程中中断，为避免重复执行操作，本轮不支持继续生成");
        }
        if (!Message.STREAM_STATUS_PARTIAL_INTERRUPTED.equals(status)) {
            return new Decision(Rejection.NOT_PARTIAL, "该消息不是中断的部分回复，无法继续生成");
        }
        String storedHash = target.getStreamContentHash();
        if (partialContentHash != null && !partialContentHash.isBlank()
                && storedHash != null && !storedHash.isBlank()
                && !storedHash.equals(partialContentHash)) {
            return new Decision(Rejection.CONTENT_MISMATCH,
                    "部分回复内容已变化（可能被并发修改或已失效），请重新加载后再继续");
        }
        for (int i = targetIndex + 1; i < messages.size(); i++) {
            if ("user".equals(messages.get(i).getRole())) {
                return new Decision(Rejection.SUPERSEDED,
                        "该部分回复之后已有新的用户消息，继续生成已失效");
            }
        }
        for (int i = targetIndex; i < messages.size(); i++) {
            Message message = messages.get(i);
            if (message.getToolCalls() != null && !message.getToolCalls().isEmpty()
                    && !Message.STREAM_STATUS_COMPLETED.equals(message.getStreamStatus())) {
                return new Decision(Rejection.TOOL_PENDING,
                        "该部分回复包含未完成的工具调用，无法继续生成");
            }
        }
        return Decision.allow();
    }
}
