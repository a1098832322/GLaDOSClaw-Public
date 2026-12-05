package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MidTurn 压缩（P2）的行为契约。
 *
 * <p>盯住三件事：只在窗口逼近上限时动手、只重建本轮请求上下文而不写 session 历史、
 * 摘要失败/取消/开关关闭时都安全降级。{@code ToolCallPairing.repair} 保证裁剪后
 * assistant(tool_calls) 与 tool 结果不会变成网关拒绝的孤立消息。</p>
 */
@DisplayName("MidTurn 轮内压缩契约测试")
class MidTurnCompactorTest {

    @TempDir Path directory;

    @Test
    @DisplayName("未达阈值时零模型调用，原列表完全不变")
    void belowThresholdIsNoOp() {
        try (SessionManager sessions = new SessionManager(directory.resolve("skip").toString())) {
            RecordingProvider provider = new RecordingProvider("不该生成");
            MidTurnCompactor compactor = compactor(sessions, provider, 4_000, () -> true);
            List<Message> messages = messages(3);

            assertFalse(compactor.needsCompaction(messages));
            MidTurnCompactor.Result result = compactor.compactIfNeeded(messages, null, null);

            assertFalse(result.applied());
            assertEquals("NOT_NEEDED", result.reason());
            assertEquals(0, provider.calls.get());
            assertEquals(4, messages.size());
            assertTrue(messages.get(0).getContent().equals("SYSTEM"));
        }
    }

    @Test
    @DisplayName("窗口逼近上限时裁掉最旧消息并生成摘要，system 与最新消息必须保留")
    void overThresholdTrimsAndInjectsSummary() {
        try (SessionManager sessions = new SessionManager(directory.resolve("applied").toString())) {
            RecordingProvider provider = new RecordingProvider("中段摘要");
            MidTurnCompactor compactor = compactor(sessions, provider, 4_000, () -> true);
            List<Message> messages = messages(12);
            List<StreamEvent> events = new ArrayList<>();

            MidTurnCompactor.Result result = compactor.compactIfNeeded(messages, null, events::add);

            assertTrue(result.applied());
            assertEquals("APPLIED", result.reason());
            assertTrue(result.beforeTokens() > result.afterTokens());
            assertEquals(1, provider.calls.get());
            assertEquals(6, result.droppedMessages());
            assertEquals(6, result.summarizedMessages());

            List<Message> rebuilt = result.messages();
            assertEquals("system", rebuilt.get(0).getRole());
            assertTrue(rebuilt.get(0).getContent().startsWith("SYSTEM"));
            assertTrue(rebuilt.get(0).getContent().contains("本轮上下文压缩摘要"));
            assertTrue(rebuilt.get(0).getContent().contains("中段摘要"));
            assertTrue(rebuilt.stream().anyMatch(m -> m.getContent() != null
                    && m.getContent().contains("user-12")), "最新消息必须保留");
            assertFalse(rebuilt.stream().anyMatch(m -> m.getContent() != null
                    && m.getContent().contains("user-1 ")), "最旧消息应被裁掉");
            assertEquals(2, events.size());
            assertEquals("STARTED", events.get(0).getMeta("phase"));
            assertEquals("COMPLETED", events.get(1).getMeta("phase"));
            assertEquals("MID_TURN", events.get(1).getMeta("stage"));
            // 不改写 session 历史：MidTurn 只影响本轮请求上下文。
            assertEquals(0, sessions.getHistory("desktop:midturn").size());
        }
    }

    @Test
    @DisplayName("摘要失败时降级为纯预算裁剪，仍然缩小请求上下文")
    void summaryFailureDegradesToTrimming() {
        try (SessionManager sessions = new SessionManager(directory.resolve("failed").toString())) {
            RecordingProvider provider = new RecordingProvider("   ");
            MidTurnCompactor compactor = compactor(sessions, provider, 4_000, () -> true);
            List<Message> messages = messages(12);

            MidTurnCompactor.Result result = compactor.compactIfNeeded(messages, null, null);

            assertTrue(result.applied());
            assertEquals("TRIMMED_ONLY", result.reason());
            assertTrue(result.afterTokens() < result.beforeTokens());
            assertFalse(result.messages().get(0).getContent().contains("本轮上下文压缩摘要"));
            assertTrue(result.messages().stream().anyMatch(m -> m.getContent() != null
                    && m.getContent().contains("user-12")));
        }
    }

    @Test
    @DisplayName("裁剪后的 tool_calls / tool 结果配对被修复，不留下孤立 tool 消息")
    void trimmedToolResultsStayPaired() {
        try (SessionManager sessions = new SessionManager(directory.resolve("paired").toString())) {
            RecordingProvider provider = new RecordingProvider("配对摘要");
            MidTurnCompactor compactor = compactor(sessions, provider, 4_000, () -> true);
            List<Message> messages = messages(12);
            // 在中间插入一条孤立 tool 结果（其发起方被预算裁掉）。
            Message orphan = new Message("tool", "孤立工具输出");
            orphan.setToolCallId("orphan-call");
            messages.add(4, orphan);

            MidTurnCompactor.Result result = compactor.compactIfNeeded(messages, null, null);

            assertTrue(result.applied());
            for (Message message : result.messages()) {
                assertFalse("tool".equals(message.getRole()) && "orphan-call".equals(message.getToolCallId()),
                        "孤立的 tool 结果必须被 ToolCallPairing.repair 丢弃或补齐");
            }
            assertEquals("system", result.messages().get(0).getRole());
        }
    }

    @Test
    @DisplayName("开关关闭或本轮已取消时不压缩，且不调用摘要模型")
    void disabledOrCancelledSkipsCompaction() {
        try (SessionManager sessions = new SessionManager(directory.resolve("off").toString())) {
            RecordingProvider provider = new RecordingProvider("不该生成");
            AtomicBoolean enabled = new AtomicBoolean(false);
            MidTurnCompactor off = compactor(sessions, provider, 4_000, enabled::get);
            List<Message> messages = messages(12);

            assertFalse(off.needsCompaction(messages));
            assertFalse(off.compactIfNeeded(messages, null, null).applied());

            enabled.set(true);
            CancellationToken token = new CancellationToken();
            token.cancel();
            MidTurnCompactor.Result result = off.compactIfNeeded(messages, token, null);

            assertFalse(result.applied());
            assertEquals("CANCELLED", result.reason());
            assertEquals(0, provider.calls.get());
            assertEquals(13, messages.size());
        }
    }

    private MidTurnCompactor compactor(SessionManager sessions, RecordingProvider provider,
                                       int contextWindow, java.util.function.BooleanSupplier enabled) {
        SessionSummarizer summarizer = new SessionSummarizer(sessions, provider, "test", 100_000,
                null, null, 4, "BALANCED", 100);
        return new MidTurnCompactor(summarizer, contextWindow, 512, 50, enabled);
    }

    /** 每条消息约 500 tokens；13 条 ≈ 6500 tokens，超过 4000 窗口的 50% 阈值。 */
    private static List<Message> messages(int count) {
        List<Message> messages = new ArrayList<>();
        messages.add(Message.system("SYSTEM"));
        String payload = "x".repeat(2000);
        for (int i = 1; i <= count; i++) {
            messages.add(Message.user("user-" + i + " " + payload));
        }
        return messages;
    }

    private static final class RecordingProvider implements LLMProvider {
        private final String summary;
        private final AtomicInteger calls = new AtomicInteger();

        private RecordingProvider(String summary) {
            this.summary = summary;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model,
                                Map<String, Object> options) {
            calls.incrementAndGet();
            return new LLMResponse(summary);
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override public String getDefaultModel() { return "test"; }
        @Override public String getName() { return "test"; }
    }
}
