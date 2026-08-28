package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ContextBuilder 上下文构建测试。
 *
 * <p>请求层不再做前缀压缩（已统一由 SessionSummarizer 负责），这里聚焦验证：
 * <ul>
 *   <li>{@code sanitizeHistory} 会丢弃会话开头残留的孤立 tool 消息（如会话摘要截断遗留）；</li>
 *   <li>正常历史（含工具调用配对）构建后所有 tool 消息都有前置 assistant(tool_calls) 声明。</li>
 * </ul>
 */
class ContextBuilderTest {

    @TempDir
    Path tempDir;

    /**
     * 会话被 SessionSummarizer 截断时，切点可能落在 assistant(tool_calls) 与 tool 结果之间，
     * 使会话开头残留一条无 assistant 声明的 tool 消息。发送给 LLM 会报
     * "No tool call found for function call output with call_id ..." 400 错误，
     * 必须由 sanitizeHistory 丢弃。
     */
    @Test
    @DisplayName("sanitizeHistory: 会话开头残留的孤立 tool 消息会被丢弃")
    void sanitizeHistory_DropsLeadingOrphanedToolMessage() {
        ContextBuilder builder = new ContextBuilder(tempDir.toString());

        List<Message> history = new ArrayList<>();
        // 模拟摘要截断遗留：开头是一条无 assistant 声明的 tool 消息
        history.add(Message.tool("fc_orphan", "file content"));
        // 正常的 assistant(tool_calls) + tool 配对
        Message assistantWithCall = Message.assistant("");
        assistantWithCall.setToolCalls(List.of(new ToolCall("fc_ok", "read_file", Map.of("path", "/tmp/x"))));
        history.add(assistantWithCall);
        history.add(Message.tool("fc_ok", "file content"));
        history.add(Message.user("当前问题"));

        List<Message> messages = builder.buildMessages(
                history, null, "请重试当前会话中未完成的任务", null, "cli", "direct");

        assertToolPairingValid(messages);
        for (Message m : messages) {
            assertNotEquals("fc_orphan", m.getToolCallId(), "孤立 tool 消息应被 sanitizeHistory 丢弃");
        }
    }

    /** 长会话（超过原压缩阈值 30 条）不再被请求层裁剪，但消息配对必须保持完整 */
    @Test
    @DisplayName("长历史构建后 tool 消息配对完整")
    void longHistory_KeepsToolPairing() {
        ContextBuilder builder = new ContextBuilder(tempDir.toString());

        List<Message> history = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            history.add(Message.user("question " + i));
            history.add(Message.assistant("answer " + i));
            Message withCall = Message.assistant("");
            withCall.setToolCalls(List.of(new ToolCall("fc_" + i, "read_file", Map.of("path", "/tmp/" + i))));
            history.add(withCall);
            history.add(Message.tool("fc_" + i, "content " + i));
        }

        List<Message> messages = builder.buildMessages(
                history, null, "当前问题", null, "cli", "direct");

        assertToolPairingValid(messages);
    }

    @Test
    @DisplayName("预算规划后的执行上下文允许 ReAct 追加模型与工具消息")
    void buildMessages_ReturnsMutableExecutionContext() {
        ContextBuilder builder = new ContextBuilder(tempDir.toString());

        List<Message> messages = builder.buildMessages(
                List.of(Message.user("history")), null, "current", null, "web", "chat");

        assertDoesNotThrow(() -> messages.add(Message.assistant("response")));
    }

    /** 校验每条 tool 消息的 call_id 都被之前的 assistant(tool_calls) 声明过 */
    private void assertToolPairingValid(List<Message> messages) {
        Set<String> declared = new HashSet<>();
        for (Message m : messages) {
            if ("assistant".equals(m.getRole()) && m.getToolCalls() != null) {
                for (ToolCall tc : m.getToolCalls()) {
                    declared.add(tc.getId());
                }
            } else if ("tool".equals(m.getRole())) {
                assertTrue(declared.contains(m.getToolCallId()),
                        "孤立 tool 消息（无前置 assistant tool_calls 声明）: call_id=" + m.getToolCallId());
            }
        }
    }
}
