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

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    @Test
    @DisplayName("会话选择的工作空间会进入 AI 系统提示词")
    void selectedConversationWorkspace_IsShownToModel() {
        ContextBuilder builder = new ContextBuilder(tempDir.toString());
        Path selected = tempDir.resolve("project");
        assertDoesNotThrow(() -> java.nio.file.Files.createDirectories(selected));
        assertDoesNotThrow(() -> java.nio.file.Files.writeString(selected.resolve("AGENTS.md"), "selected project guidance"));

        List<Message> messages = builder.buildMessages(
                List.of(), null, "查看项目文件", null, "web", "chat", "web:test", false, null,
                selected.toString());

        String systemPrompt = messages.get(0).getContent();
        assertTrue(systemPrompt.contains("当前对话工作空间位于: " + selected.toAbsolutePath()),
                "AI 必须看到用户为本会话选择的工作空间");
        assertTrue(systemPrompt.contains("不要把系统数据工作空间误认为项目目录"));
        assertTrue(systemPrompt.contains("selected project guidance"),
                "会话工作空间中的引导文件必须进入系统提示词");
    }

    /**
     * 并行工具调用只留下一半结果（另一条被预算/摘要裁剪，或上一轮在结果写回前中断）时，
     * 网关会以 400 "No tool output found for function call fc_..." 拒绝整段请求，
     * 且该会话此后每轮都失败。请求构建必须补齐缺失结果的占位消息。
     */
    @Test
    @DisplayName("声明了 tool_calls 但结果缺失时，构建请求会补齐占位结果")
    void missingToolResult_IsBackfilledBeforeRequest() {
        ContextBuilder builder = new ContextBuilder(tempDir.toString());

        List<Message> history = new ArrayList<>();
        history.add(Message.user("同时跑两个命令"));
        Message assistant = Message.assistant("");
        assistant.setToolCalls(List.of(
                new ToolCall("fc_a", "exec", Map.of("command", "ls")),
                new ToolCall("fc_b", "exec", Map.of("command", "pwd"))));
        history.add(assistant);
        history.add(Message.tool("fc_a", "a 的输出"));
        history.add(Message.user("继续"));

        List<Message> messages = builder.buildMessages(history, null, "继续", null, "web", "chat");

        assertToolPairingValid(messages);
        assertTrue(messages.stream().anyMatch(m -> "tool".equals(m.getRole())
                        && "fc_b".equals(m.getToolCallId())
                        && m.getContent() != null && m.getContent().contains("工具结果不可用")),
                "缺失结果的 tool_call 必须补占位消息，而不是被静默丢弃");
    }

    /**
     * 分段构成必须把"对话内容"算进 messages 段，而不是混进系统提示词：
     * 面板上这两行是给用户判断"是历史太长还是工具太多"用的，混了就没有意义。
     */
    @Test
    @DisplayName("分段构成：当前消息计入对话段，系统段只含提示词")
    void composition_SeparatesMessagesFromSystemPrompt() {
        ContextBuilder builder = new ContextBuilder(tempDir.toString());

        ContextBuilder.BuiltContext built = builder.buildMessagesWithComposition(
                List.of(Message.user("之前的问题"), Message.assistant("之前的回答")),
                null, "本次的问题", null, "cli", "direct", null, false, null, null);

        ContextComposition composition = built.composition();
        assertTrue(composition.rawTokens(ContextComposition.MESSAGES) > 0, "对话段必须包含历史与当前消息");
        assertTrue(composition.rawTokens(ContextComposition.SYSTEM) > 0, "系统提示词段不能为空");
        assertEquals(0, composition.rawTokens(ContextComposition.MCP), "未接入 MCP 时不得凭空出现 MCP 段");

        List<Message.TokenUsage.ContextSegment> segments = composition.normalize(24000);
        int sum = segments.stream().mapToInt(Message.TokenUsage.ContextSegment::getTokens).sum();
        assertEquals(24000, sum);
    }

    /** 校验 tool_calls 与 tool 消息双向配对：无孤儿结果，也无缺失结果 */
    private void assertToolPairingValid(List<Message> messages) {
        Set<String> declared = new HashSet<>();
        Set<String> answered = new HashSet<>();
        for (Message m : messages) {
            if ("assistant".equals(m.getRole()) && m.getToolCalls() != null) {
                for (ToolCall tc : m.getToolCalls()) {
                    declared.add(tc.getId());
                }
            } else if ("tool".equals(m.getRole())) {
                assertTrue(declared.contains(m.getToolCallId()),
                        "孤立 tool 消息（无前置 assistant tool_calls 声明）: call_id=" + m.getToolCallId());
                answered.add(m.getToolCallId());
            }
        }
        // 反方向：声明的调用必须有结果，否则网关报 No tool output found for function call
        for (String id : declared) {
            assertTrue(answered.contains(id), "缺少结果的 tool_call: call_id=" + id);
        }
    }
}
