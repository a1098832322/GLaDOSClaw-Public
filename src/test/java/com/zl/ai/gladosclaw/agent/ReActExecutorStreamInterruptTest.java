package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMStreamException;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.providers.StreamProgressSnapshot;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.ExecutionEventRecord;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 流式中断后的部分结果保留（需求 §7.4/§10.5/§11.3）。
 *
 * <p>验证三件事：已输出内容会被落成 {@code partial_interrupted} 的 assistant 消息、
 * 前端收到 STREAM_INTERRUPTED 事件、部分内容绝不被当成完整成功。</p>
 */
@DisplayName("流式中断的部分结果保留")
class ReActExecutorStreamInterruptTest {

    @TempDir
    Path workspace;

    private final List<StreamEvent> events = new ArrayList<>();

    private LLMProvider.EnhancedStreamCallback capturingCallback() {
        return new LLMProvider.EnhancedStreamCallback() {
            @Override
            public void onChunk(String content) {
                // 内容忽略，仅捕获结构化事件
            }

            @Override
            public void onEvent(StreamEvent event) {
                events.add(event);
            }
        };
    }

    private ReActExecutor newExecutor(LLMProvider provider, SessionManager sessions) {
        return new ReActExecutor(provider, new ToolRegistry(), sessions,
                "test-model", "test-provider", 5, 16384);
    }

    private StreamEvent interruptedEvent() {
        return events.stream()
                .filter(event -> event.getType() == StreamEvent.EventType.STREAM_INTERRUPTED)
                .findFirst()
                .orElseThrow(() -> new AssertionError("未收到 STREAM_INTERRUPTED 事件：" + events));
    }

    @Test
    void incompleteModelToolCallsEmitFailureAndNeverBecomeCompletedHistory() throws Exception {
        LLMProvider provider = mock(LLMProvider.class);
        when(provider.chatStream(anyList(), anyList(), anyString(), anyMap(), any()))
                .thenAnswer(invocation -> {
                    LLMProvider.StreamCallback callback = invocation.getArgument(4);
                    String stream = """
                            data: {"choices":[{"delta":{"content":"Checking files."}}]}

                            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"good","function":{"name":"read_file","arguments":"{}"}},{"index":1,"id":"bad","function":{"arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

                            data: [DONE]

                            """;
                    try {
                        return new com.zl.ai.gladosclaw.providers.StreamResponseParser()
                                .parseStreamResponse(new okio.Buffer().writeUtf8(stream), callback);
                    } catch (LLMStreamException failure) {
                        throw new com.zl.ai.gladosclaw.providers.LLMException(
                                "Incomplete tool calls", failure, "LLM_INVALID_TOOL_CALLS");
                    }
                });
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            assertThrows(Exception.class, () -> newExecutor(provider, sessions).executeStream(
                    new ArrayList<>(List.of(Message.user("check files"))), "web:incomplete-calls",
                    capturingCallback(), null));
            StreamEvent interrupted = interruptedEvent();
            assertEquals("INVALID_TOOL_CALLS", interrupted.getMeta("reason"));
            assertEquals(Boolean.TRUE, interrupted.getMeta("continuable"));
            assertEquals(Boolean.FALSE, interrupted.getMeta("toolAmbiguous"));
            List<Message> history = sessions.getHistory("web:incomplete-calls");
            assertTrue(history.stream().anyMatch(m -> "Checking files.".equals(m.getContent())));
            assertFalse(history.stream().anyMatch(m -> Message.STREAM_STATUS_COMPLETED.equals(m.getStreamStatus())));
            assertTrue(history.stream().allMatch(m -> m.getToolCalls() == null || m.getToolCalls().isEmpty()),
                    "残缺批次中的有效和无效调用都不能进入待执行历史");
            assertTrue(sessions.getExecutionEvents("web:incomplete-calls").stream()
                    .noneMatch(e -> "tool".equals(e.getKind())), "整批校验失败后不能执行其中部分工具");
        }
    }

    @Test
    void completedToolDoesNotMakeLaterStreamFailureAmbiguous() throws Exception {
        assertToolEvidence(false, "SUCCEEDED", "done", false);
    }

    @Test
    void unfinishedToolRemainsAmbiguous() throws Exception {
        assertToolEvidence(true, "", "", true);
    }

    @Test
    void timedOutToolRemainsAmbiguous() throws Exception {
        assertToolEvidence(false, "FAILED", "错误: 命令超时", true);
    }

    private void assertToolEvidence(boolean noEnd, String status, String result, boolean ambiguous) throws Exception {
        SessionManager sessions = new SessionManager(workspace.toString());
        LLMProvider provider = mock(LLMProvider.class);
        when(provider.chatStream(anyList(), anyList(), anyString(), anyMap(), any()))
                .thenAnswer(invocation -> {
                    sessions.addExecutionEvent("web:evidence", new ExecutionEventRecord(
                            "tool-1", 0, "web:evidence", "run", 0, "tool", "start", "RUNNING", "exec", "", ""));
                    if (!noEnd) sessions.addExecutionEvent("web:evidence", new ExecutionEventRecord(
                            "tool-1", 0, "web:evidence", "run", 0, "tool", "end", status, "exec", "", result));
                    LLMProvider.StreamCallback callback = invocation.getArgument(4);
                    callback.onChunk("partial");
                    throw new LLMStreamException(LLMStreamException.Kind.INCOMPLETE, "connection closed");
                });
        assertThrows(Exception.class, () -> newExecutor(provider, sessions).executeStream(
                new ArrayList<>(List.of(Message.user("run"))), "web:evidence", capturingCallback(), null));
        assertEquals(ambiguous, interruptedEvent().getMeta("toolAmbiguous"));
        assertEquals(!ambiguous, interruptedEvent().getMeta("continuable"));
    }

    @Test
    @DisplayName("已输出文本后中断：保留部分消息、发中断事件、不伪装成完整成功")
    void preservesPartialOutputOnInterrupt() throws Exception {
        LLMProvider provider = mock(LLMProvider.class);
        when(provider.chatStream(anyList(), anyList(), anyString(), anyMap(), any()))
                .thenAnswer(invocation -> {
                    LLMProvider.StreamCallback callback = invocation.getArgument(4);
                    callback.onChunk("已经生成的前半段。");
                    // 首输出后断流：Provider 层不会自动重放，异常带进度快照
                    throw new LLMStreamException(LLMStreamException.Kind.INCOMPLETE,
                            "LLM stream incomplete: connection closed",
                            null, null, null,
                            new StreamProgressSnapshot(3, "已经生成的前半段。".length(), 0,
                                    false, false, StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT, 0L),
                            null);
                });

        SessionManager sessions = new SessionManager(workspace.toString());
        ReActExecutor executor = newExecutor(provider, sessions);

        assertThrows(Exception.class, () -> executor.executeStream(
                new ArrayList<>(List.of(Message.user("写一段话"))), "web:partial",
                capturingCallback(), null));

        // 1. 前端收到中断事件，且标记为可继续（纯文本、无工具调用）
        StreamEvent interrupted = interruptedEvent();
        assertEquals(Boolean.TRUE, interrupted.getMeta("continuable"));
        assertFalse(Boolean.TRUE.equals(interrupted.getMeta("toolAmbiguous")));
        assertEquals("INCOMPLETE", interrupted.getMeta("reason"));
        assertTrue(interrupted.toJson().contains("\"emittedTextLength\""));
        assertFalse(interrupted.toJson().contains("已经生成的前半段。"),
                "中断事件只带元数据，不带正文：" + interrupted.toJson());

        // 2. 部分内容被保留为 partial_interrupted 消息，而不是完整回复
        List<Message> history = sessions.getHistory("web:partial");
        Message partial = history.stream()
                .filter(message -> "assistant".equals(message.getRole()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未保留部分回复：" + history));
        assertEquals("已经生成的前半段。", partial.getContent());
        assertEquals(Message.STREAM_STATUS_PARTIAL_INTERRUPTED, partial.getStreamStatus());
        assertFalse(partial.getStreamContentHash().isBlank(), "必须带内容哈希供继续时校验");
        assertEquals(0, partial.getContinuationAttempt());

        // 3. 继续生成的前置校验通过
        assertTrue(ContinuationGuard.check(sessions.getHistory("web:partial"),
                partial.getMessageId()).allowed());
    }

    @Test
    @DisplayName("工具调用中断：标记 tool_ambiguous，继续被禁止")
    void marksToolAmbiguousWhenToolCallStarted() throws Exception {
        LLMProvider provider = mock(LLMProvider.class);
        when(provider.chatStream(anyList(), anyList(), anyString(), anyMap(), any()))
                .thenAnswer(invocation -> {
                    LLMProvider.StreamCallback callback = invocation.getArgument(4);
                    callback.onChunk("我先执行一个命令。");
                    throw new LLMStreamException(LLMStreamException.Kind.INCOMPLETE,
                            "LLM stream incomplete: connection closed",
                            null, null, null,
                            new StreamProgressSnapshot(5, 9, 0, true, false,
                                    StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT, 0L),
                            null);
                });

        SessionManager sessions = new SessionManager(workspace.toString());
        ReActExecutor executor = newExecutor(provider, sessions);
        assertThrows(Exception.class, () -> executor.executeStream(
                new ArrayList<>(List.of(Message.user("跑个命令"))), "web:tool",
                capturingCallback(), null));

        StreamEvent interrupted = interruptedEvent();
        assertEquals(Boolean.TRUE, interrupted.getMeta("toolAmbiguous"));
        assertEquals(Boolean.FALSE, interrupted.getMeta("continuable"),
                "工具不确定时不得允许继续（需求 §7.8/§11.4）");

        Message partial = sessions.getHistory("web:tool").stream()
                .filter(message -> "assistant".equals(message.getRole()))
                .findFirst()
                .orElseThrow();
        assertEquals(Message.STREAM_STATUS_TOOL_AMBIGUOUS, partial.getStreamStatus());
        assertEquals(ContinuationGuard.Rejection.TOOL_AMBIGUOUS,
                ContinuationGuard.check(sessions.getHistory("web:tool"),
                        partial.getMessageId()).rejection());
    }

    @Test
    @DisplayName("Provider 包装异常：LLMException(cause=LLMStreamException) 仍识别 tool_ambiguous（§9.2 方案 A）")
    void wrappedStreamFailureStillMarksToolAmbiguous() throws Exception {
        LLMProvider provider = mock(LLMProvider.class);
        when(provider.chatStream(anyList(), anyList(), anyString(), anyMap(), any()))
                .thenAnswer(invocation -> {
                    LLMProvider.StreamCallback callback = invocation.getArgument(4);
                    callback.onChunk("我先执行一个命令。");
                    // 生产路径：HTTPProvider 把 LLMStreamException 包装成 LLMException 再抛出
                    com.zl.ai.gladosclaw.providers.LLMStreamException inner =
                            new LLMStreamException(LLMStreamException.Kind.INCOMPLETE,
                                    "LLM stream incomplete: connection closed",
                                    null, null, null,
                                    new StreamProgressSnapshot(5, 9, 0, true, false,
                                            StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT, 0L),
                                    null);
                    throw new com.zl.ai.gladosclaw.providers.LLMException(
                            "LLM stream interrupted", inner, "LLM_STREAM_INTERRUPTED");
                });

        SessionManager sessions = new SessionManager(workspace.toString());
        ReActExecutor executor = newExecutor(provider, sessions);
        assertThrows(Exception.class, () -> executor.executeStream(
                new ArrayList<>(List.of(Message.user("跑个命令"))), "web:tool-wrapped",
                capturingCallback(), null));

        StreamEvent interrupted = interruptedEvent();
        assertEquals(Boolean.TRUE, interrupted.getMeta("toolAmbiguous"),
                "包装异常也必须识别工具不确定：" + interrupted.toJson());
        assertEquals(Boolean.FALSE, interrupted.getMeta("continuable"),
                "工具不确定时不得允许继续");

        Message partial = sessions.getHistory("web:tool-wrapped").stream()
                .filter(message -> "assistant".equals(message.getRole()))
                .findFirst()
                .orElseThrow();
        assertEquals(Message.STREAM_STATUS_TOOL_AMBIGUOUS, partial.getStreamStatus());
    }

    @Test
    @DisplayName("首输出前重连耗尽：持久化稳定失败占位，刷新后仍可重试本轮")
    void failedPlaceholderBeforeFirstOutput() throws Exception {
        LLMProvider provider = mock(LLMProvider.class);
        when(provider.chatStream(anyList(), anyList(), anyString(), anyMap(), any()))
                .thenAnswer(invocation -> {
                    // chatStream 未声明受检异常：用 answer 抛出，模拟首输出前断流
                    throw new LLMStreamException(LLMStreamException.Kind.INCOMPLETE,
                            "LLM stream incomplete: connection closed");
                });

        SessionManager sessions = new SessionManager(workspace.toString());
        ReActExecutor executor = newExecutor(provider, sessions);
        assertThrows(Exception.class, () -> executor.executeStream(
                new ArrayList<>(List.of(Message.user("写一段话"))), "web:empty",
                capturingCallback(), null));

        StreamEvent interrupted = interruptedEvent();
        assertEquals(Boolean.FALSE, interrupted.getMeta("continuable"));
        assertEquals(Boolean.FALSE, interrupted.getMeta("toolAmbiguous"));
        var assistants = sessions.getHistory("web:empty").stream()
                .filter(message -> "assistant".equals(message.getRole())).toList();
        assertEquals(1, assistants.size());
        Message failed = assistants.get(0);
        assertEquals("", failed.getContent());
        assertEquals("failed", failed.getStreamStatus());
        assertNotNull(failed.getMessageId());
        assertFalse(failed.getMessageId().isBlank());
        assertEquals(failed.getMessageId(), interrupted.getMeta("messageId"));
    }
}
