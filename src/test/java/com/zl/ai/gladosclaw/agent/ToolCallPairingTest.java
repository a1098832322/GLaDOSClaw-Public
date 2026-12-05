package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tool_calls / tool 结果配对修复测试。
 *
 * <p>网关（OpenAI 兼容）对配对是硬约束：声明了 tool_calls 却没有结果会返回
 * 400 "No tool output found for function call ..."；反之孤立的 tool 结果同样被拒。</p>
 */
class ToolCallPairingTest {

    private static Message assistantWithCalls(ToolCall... calls) {
        Message assistant = Message.assistant("");
        assistant.setToolCalls(List.of(calls));
        return assistant;
    }

    @Test
    @DisplayName("缺失结果的 tool_call 补占位消息，配对的调用保持原样")
    void missingResultGetsPlaceholder() {
        List<Message> history = new ArrayList<>();
        history.add(Message.user("跑两个命令"));
        history.add(assistantWithCalls(
                new ToolCall("fc_a", "exec", Map.of("command", "ls")),
                new ToolCall("fc_b", "exec", Map.of("command", "pwd"))));
        history.add(Message.tool("fc_a", "a 的真实输出"));
        history.add(Message.user("继续"));

        List<Message> repaired = ToolCallPairing.repair(history);

        List<Message> toolMessages = repaired.stream().filter(m -> "tool".equals(m.getRole())).toList();
        assertEquals(2, toolMessages.size());
        assertEquals("a 的真实输出", toolMessages.get(0).getContent(), "真实结果必须原样保留");
        assertEquals("fc_b", toolMessages.get(1).getToolCallId());
        assertTrue(toolMessages.get(1).getContent().contains("工具结果不可用"),
                "占位内容必须如实说明结果缺失，而不是伪造输出");
        // 占位结果要落在其 assistant 声明之后、后续消息之前
        assertEquals("assistant", repaired.get(1).getRole());
        assertEquals("tool", repaired.get(2).getRole());
        assertEquals("tool", repaired.get(3).getRole());
        assertEquals("user", repaired.get(4).getRole());
    }

    @Test
    @DisplayName("上一轮在工具执行前中断：末尾只有 assistant(tool_calls) 也补占位")
    void tailOrphanGetsPlaceholder() {
        List<Message> history = new ArrayList<>();
        history.add(Message.user("重启服务"));
        history.add(assistantWithCalls(new ToolCall("fc_x", "exec", Map.of("command", "systemctl restart"))));

        List<Message> repaired = ToolCallPairing.repair(history);

        assertEquals(3, repaired.size());
        assertEquals("tool", repaired.get(2).getRole());
        assertEquals("fc_x", repaired.get(2).getToolCallId());
    }

    @Test
    @DisplayName("没有对应 assistant 声明的孤立 tool 结果被丢弃")
    void orphanToolResultIsDropped() {
        List<Message> history = new ArrayList<>();
        history.add(Message.tool("fc_orphan", "被裁剪掉发起方后残留的结果"));
        history.add(Message.user("继续"));

        List<Message> repaired = ToolCallPairing.repair(history);

        assertEquals(1, repaired.size());
        assertEquals("user", repaired.get(0).getRole());
        assertFalse(repaired.stream().anyMatch(m -> "tool".equals(m.getRole())));
    }

    @Test
    @DisplayName("配对完整的历史原样返回")
    void validHistoryIsUnchanged() {
        List<Message> history = new ArrayList<>();
        history.add(Message.user("问题"));
        history.add(assistantWithCalls(new ToolCall("fc_1", "read_file", Map.of("path", "/tmp/a"))));
        history.add(Message.tool("fc_1", "文件内容"));
        history.add(Message.assistant("回答"));

        List<Message> repaired = ToolCallPairing.repair(history);

        assertEquals(history.size(), repaired.size());
        for (int i = 0; i < history.size(); i++) {
            assertEquals(history.get(i).getRole(), repaired.get(i).getRole());
            assertEquals(history.get(i).getToolCallId(), repaired.get(i).getToolCallId());
        }
    }

    @Test
    @DisplayName("被 user 消息打断的多工具结果会重排为连续 tool 消息")
    void interleavedMessageIsMovedAfterAllToolResults() {
        Message image = Message.user("（view_image 加载的图片：a.png）", List.of("/tmp/a.png"));
        List<Message> history = new ArrayList<>();
        history.add(assistantWithCalls(
                new ToolCall("fc_a", "view_image", Map.of()),
                new ToolCall("fc_b", "view_image", Map.of())));
        history.add(Message.tool("fc_a", "图片 A"));
        history.add(image);
        history.add(Message.tool("fc_b", "图片 B"));
        history.add(Message.assistant("继续分析"));

        List<Message> repaired = ToolCallPairing.repair(history);

        assertEquals("assistant", repaired.get(0).getRole());
        assertEquals("fc_a", repaired.get(1).getToolCallId());
        assertEquals("fc_b", repaired.get(2).getToolCallId());
        assertEquals("user", repaired.get(3).getRole());
        assertEquals(List.of("/tmp/a.png"), repaired.get(3).getImages());
        assertEquals("assistant", repaired.get(4).getRole());
    }

    @Test
    @DisplayName("没有 id 的 tool_call 会被补上 id 并配对，避免整段请求被拒")
    void callWithoutIdIsNormalized() {
        List<Message> history = new ArrayList<>();
        history.add(Message.user("问题"));
        history.add(assistantWithCalls(new ToolCall(null, "exec", Map.of("command", "ls"))));

        List<Message> repaired = ToolCallPairing.repair(history);

        Message toolMessage = repaired.stream().filter(m -> "tool".equals(m.getRole())).findFirst().orElseThrow();
        assertFalse(toolMessage.getToolCallId() == null || toolMessage.getToolCallId().isBlank());
        assertEquals(toolMessage.getToolCallId(), repaired.get(1).getToolCalls().get(0).getId(),
                "占位结果使用的是为调用补出来的同一个 id");
    }

    @Test
    void dropsNamelessHistoryCallsAndTheirResultsButKeepsValidPairs() {
        Message assistant = assistantWithCalls(new ToolCall("bad", null, Map.of()),
                new ToolCall("good", "exec", Map.of()));
        List<Message> repaired = ToolCallPairing.repair(List.of(assistant,
                Message.tool("bad", "invalid result"), Message.tool("good", "real result"), Message.user("continue")));
        assertEquals(3, repaired.size());
        assertEquals(List.of("good"), repaired.get(0).getToolCalls().stream().map(ToolCall::getId).toList());
        assertEquals("real result", repaired.get(1).getContent());
        assertEquals("user", repaired.get(2).getRole());
    }

    @Test
    void clearsAllNamelessCallsEvenWhenAssistantHasText() {
        Message assistant = assistantWithCalls(new ToolCall("bad", " ", Map.of()));
        assistant.setContent("Checking files.");
        List<Message> repaired = ToolCallPairing.repair(List.of(assistant, Message.tool("bad", "invalid result")));
        assertEquals(1, repaired.size());
        assertEquals("Checking files.", repaired.get(0).getContent());
        assertTrue(repaired.get(0).getToolCalls().isEmpty());
        assertEquals(1, ToolCallPairing.repair(repaired).size(), "重复修复不能再生成占位结果");
    }
}
