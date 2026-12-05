package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * "继续生成"前置校验（需求 §7.5/§7.8/§10.5）：越权、失效与工具不确定场景必须被拦住。
 */
@DisplayName("继续生成前置校验")
class ContinuationGuardTest {

    private static Message user(String content) {
        return new Message("user", content);
    }

    private static Message partial(String content, String status) {
        Message message = new Message("assistant", content);
        message.setStreamStatus(status);
        return message;
    }

    @Test
    @DisplayName("正常部分回复允许继续")
    void allowsContinuablePartial() {
        Message target = partial("已生成一半", Message.STREAM_STATUS_PARTIAL_INTERRUPTED);
        List<Message> messages = List.of(user("画个图"), target);
        assertTrue(ContinuationGuard.check(messages, target.getMessageId()).allowed());
    }

    @Test
    @DisplayName("消息不存在或不是 assistant 消息 → 拒绝（参数类）")
    void rejectsMissingOrWrongRole() {
        Message target = partial("内容", Message.STREAM_STATUS_PARTIAL_INTERRUPTED);
        assertEquals(ContinuationGuard.Rejection.NOT_FOUND,
                ContinuationGuard.check(List.of(target), "does-not-exist").rejection());
        Message userMessage = user("用户消息");
        assertEquals(ContinuationGuard.Rejection.NOT_ASSISTANT,
                ContinuationGuard.check(List.of(userMessage), userMessage.getMessageId()).rejection());
        assertEquals(ContinuationGuard.Rejection.NOT_FOUND,
                ContinuationGuard.check(List.of(target), "").rejection());
    }

    @Test
    @DisplayName("工具不确定状态禁止继续（需求 §7.8/§11.4）")
    void rejectsToolAmbiguous() {
        Message target = partial("工具调用中", Message.STREAM_STATUS_TOOL_AMBIGUOUS);
        var decision = ContinuationGuard.check(List.of(target), target.getMessageId());
        assertEquals(ContinuationGuard.Rejection.TOOL_AMBIGUOUS, decision.rejection());
        assertTrue(decision.message().contains("工具调用"), decision.message());
    }

    @Test
    @DisplayName("正常完成或已取消的消息不能继续")
    void rejectsNonPartialStatuses() {
        for (String status : new String[]{Message.STREAM_STATUS_COMPLETED, Message.STREAM_STATUS_CANCELLED, null}) {
            Message target = partial("内容", status);
            assertEquals(ContinuationGuard.Rejection.NOT_PARTIAL,
                    ContinuationGuard.check(List.of(target), target.getMessageId()).rejection(),
                    "状态 " + status + " 不应允许继续");
        }
    }

    @Test
    @DisplayName("之后出现新的用户消息 → 旧的部分回复失效（需求 §7.5）")
    void rejectsSupersededPartial() {
        Message target = partial("旧的部分回复", Message.STREAM_STATUS_PARTIAL_INTERRUPTED);
        List<Message> messages = new ArrayList<>(List.of(target, user("新的问题")));
        assertEquals(ContinuationGuard.Rejection.SUPERSEDED,
                ContinuationGuard.check(messages, target.getMessageId()).rejection());
    }

    @Test
    @DisplayName("内容哈希不一致 → 拒绝继续（§9.2 方案 C：防旧内容/被替换/并发修改）")
    void rejectsContentHashMismatch() {
        Message target = partial("已生成一半", Message.STREAM_STATUS_PARTIAL_INTERRUPTED);
        target.setStreamContentHash("hash-1");
        // 客户端持有的哈希与服务端不一致：拒绝
        assertEquals(ContinuationGuard.Rejection.CONTENT_MISMATCH,
                ContinuationGuard.check(List.of(target), target.getMessageId(), "hash-2").rejection());
        // 一致时放行
        assertTrue(ContinuationGuard.check(List.of(target), target.getMessageId(), "hash-1").allowed());
        // 客户端未携带哈希（旧客户端）：维持原行为，不阻断
        assertTrue(ContinuationGuard.check(List.of(target), target.getMessageId(), null).allowed());
        assertTrue(ContinuationGuard.check(List.of(target), target.getMessageId(), "").allowed());
    }

    @Test
    @DisplayName("部分回复里有未完成的工具调用 → 拒绝（防止重复副作用）")
    void rejectsPendingToolCalls() {
        Message target = partial("调用工具中", Message.STREAM_STATUS_PARTIAL_INTERRUPTED);
        ToolCall call = new ToolCall("call-1", "exec", Map.of("command", "ls"));
        target.setToolCalls(List.of(call));
        assertEquals(ContinuationGuard.Rejection.TOOL_PENDING,
                ContinuationGuard.check(List.of(target), target.getMessageId()).rejection());

        // 工具调用已完成（消息为 completed）则不再阻止后续校验
        target.setStreamStatus(Message.STREAM_STATUS_COMPLETED);
        assertEquals(ContinuationGuard.Rejection.NOT_PARTIAL,
                ContinuationGuard.check(List.of(target), target.getMessageId()).rejection());
    }
}
