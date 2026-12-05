package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.LLMException;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 主对话自动压缩同步化（PreTurn）的行为契约。
 *
 * <p>重点盯四件事：压缩完成前不返回、压缩后的历史真的被截断、失败一律降级为原历史、
 * 同会话并发调用 join 同一份结果而不是各自重跑。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=SessionSummarizerSyncCompactionTest</pre>
 */
@DisplayName("PreTurn 同步压缩契约测试")
class SessionSummarizerSyncCompactionTest {

    @TempDir Path directory;

    @Test
    @DisplayName("达到阈值时同步压缩写摘要并截断历史，保留最近 N 条")
    void preTurnCompactionAppliesAndTruncates() {
        try (SessionManager sessions = new SessionManager(directory.resolve("applied").toString())) {
            String key = "desktop:applied";
            addMessages(sessions, key, 8);
            StubProvider provider = new StubProvider("压缩后的上下文摘要");
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 4, 1);

            SessionSummarizer.CompactionProbe probe =
                    summarizer.probe(key, SessionSummarizer.Trigger.PRE_TURN);
            assertTrue(probe.shouldCompact());
            assertEquals("THRESHOLD", probe.reason());

            SessionSummarizer.CompactionResult result = summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN);

            assertTrue(result.applied());
            assertEquals("APPLIED", result.reason());
            assertEquals("压缩后的上下文摘要", sessions.getSummary(key));
            assertEquals(4, sessions.getHistory(key).size());
            assertEquals("assistant-8", sessions.getHistory(key).get(3).getContent());
            assertEquals(16, result.beforeMessages());
            assertEquals(4, result.afterMessages());
            assertEquals(1, provider.calls.get());
            summarizer.shutdown();
        }
    }

    @Test
    @DisplayName("未达阈值时零模型调用，历史完全不变")
    void belowThresholdSkipsWithoutCallingModel() {
        try (SessionManager sessions = new SessionManager(directory.resolve("skip").toString())) {
            String key = "desktop:skip";
            addMessages(sessions, key, 3);
            StubProvider provider = new StubProvider("不该生成");
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 4, 100);

            SessionSummarizer.CompactionProbe probe =
                    summarizer.probe(key, SessionSummarizer.Trigger.PRE_TURN);
            assertFalse(probe.shouldCompact());
            assertEquals("NOT_NEEDED", probe.reason());

            SessionSummarizer.CompactionResult result = summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN);

            assertFalse(result.applied());
            assertEquals("NOT_NEEDED", result.reason());
            assertEquals(0, provider.calls.get());
            assertEquals(6, sessions.getHistory(key).size());
            summarizer.shutdown();
        }
    }

    @Test
    @DisplayName("手动压缩跳过阈值检查")
    void manualCompactionBypassesThreshold() {
        try (SessionManager sessions = new SessionManager(directory.resolve("manual").toString())) {
            String key = "desktop:manual";
            addMessages(sessions, key, 4);
            StubProvider provider = new StubProvider("手动压缩摘要");
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 2, 100);

            SessionSummarizer.CompactionProbe probe =
                    summarizer.probe(key, SessionSummarizer.Trigger.MANUAL);
            assertTrue(probe.shouldCompact());
            assertEquals("MANUAL", probe.reason());

            SessionSummarizer.CompactionResult result = summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.MANUAL);

            assertTrue(result.applied());
            assertEquals("手动压缩摘要", sessions.getSummary(key));
            assertEquals(2, sessions.getHistory(key).size());
            summarizer.shutdown();
        }
    }

    @Test
    @DisplayName("同会话并发调用 join 同一份压缩，只调用一次摘要模型")
    void concurrentCallersJoinOneCompaction() throws Exception {
        try (SessionManager sessions = new SessionManager(directory.resolve("join").toString())) {
            String key = "desktop:join";
            addMessages(sessions, key, 8);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            StubProvider provider = new StubProvider("共享摘要", entered, release);
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 4, 1);

            AtomicReference<SessionSummarizer.CompactionResult> first = new AtomicReference<>();
            AtomicReference<SessionSummarizer.CompactionResult> second = new AtomicReference<>();
            Thread t1 = new Thread(() -> first.set(summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN)), "compaction-1");
            Thread t2 = new Thread(() -> second.set(summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN)), "compaction-2");
            t1.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            t2.start();
            Thread.sleep(80); // 确保第二个调用者确实看到 in-flight
            release.countDown();
            t1.join(10_000);
            t2.join(10_000);

            assertNotNull(first.get());
            assertNotNull(second.get());
            assertTrue(first.get().applied());
            assertTrue(second.get().applied());
            assertEquals(1, provider.calls.get());
            assertEquals(4, sessions.getHistory(key).size());
            summarizer.shutdown();
        }
    }

    @Test
    @DisplayName("摘要为空视为失败，绝不把历史截断成空摘要")
    void blankSummaryLeavesHistoryUntouched() {
        try (SessionManager sessions = new SessionManager(directory.resolve("blank").toString())) {
            String key = "desktop:blank";
            addMessages(sessions, key, 8);
            StubProvider provider = new StubProvider("   ");
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 4, 1);

            SessionSummarizer.CompactionResult result = summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN);

            assertFalse(result.applied());
            assertEquals("EMPTY_SUMMARY", result.reason());
            assertEquals(16, sessions.getHistory(key).size());
            summarizer.shutdown();
        }
    }

    @Test
    @DisplayName("已取消的轮次不发起压缩模型调用")
    void cancelledTurnDoesNotCallModel() {
        try (SessionManager sessions = new SessionManager(directory.resolve("cancelled").toString())) {
            String key = "desktop:cancelled";
            addMessages(sessions, key, 8);
            StubProvider provider = new StubProvider("不该生成");
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 4, 1);
            CancellationToken token = new CancellationToken();
            token.cancel();

            SessionSummarizer.CompactionResult result = summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN, token);

            assertFalse(result.applied());
            assertEquals("CANCELLED", result.reason());
            assertEquals(0, provider.calls.get());
            assertEquals(16, sessions.getHistory(key).size());
            summarizer.shutdown();
        }
    }

    @Test
    @DisplayName("revision 冲突重读历史重试一次，仍冲突则降级为原历史")
    void revisionMismatchRetriesOnceThenDegrades() {
        try (AlwaysMismatchSessionManager sessions = new AlwaysMismatchSessionManager(
                directory.resolve("conflict").toString())) {
            String key = "desktop:conflict";
            addMessages(sessions, key, 8);
            StubProvider provider = new StubProvider("过期摘要");
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 4, 1);

            SessionSummarizer.CompactionResult result = summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN);

            assertFalse(result.applied());
            assertEquals("REVISION_CONFLICT", result.reason());
            assertEquals(2, provider.calls.get());
            assertEquals(16, sessions.getHistory(key).size());
            summarizer.shutdown();
        }
    }

    @Test
    @DisplayName("sync 模式用 Provider 真实 usage 判阈值，async 回退模式保持字符估算")
    void syncModeUsesRealUsageAsyncModeKeepsLegacyEstimate() {
        try (SessionManager sessions = new SessionManager(directory.resolve("usage").toString())) {
            String key = "desktop:usage";
            for (int i = 1; i <= 4; i++) {
                sessions.addFullMessage(key, Message.user("user-" + i));
                Message assistant = Message.assistant("assistant-" + i);
                // getHistory() 返回 detached 副本，usage 必须在写入会话前挂在原始消息上。
                if (i == 4) {
                    assistant.setTokenUsage(new Message.TokenUsage(70_000, 0, 70_000, 100_000));
                }
                sessions.addFullMessage(key, assistant);
            }
            StubProvider provider = new StubProvider("不该生成");
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 2, 60);

            assertTrue(summarizer.probe(key, SessionSummarizer.Trigger.PRE_TURN).shouldCompact(),
                    "真实 usage 70k 应超过 100k 窗口的 60% 阈值");
            summarizer.configureMode(false);
            assertFalse(summarizer.probe(key, SessionSummarizer.Trigger.PRE_TURN).shouldCompact(),
                    "async 回退必须保持改造前的字符估算口径");
            assertEquals(0, provider.calls.get());
            summarizer.shutdown();
        }
    }

    @Test
    @DisplayName("压缩超时后迟到结果不得再写回历史")
    void timeoutDoesNotApplyLateResult() throws Exception {
        try (SessionManager sessions = new SessionManager(directory.resolve("timeout").toString())) {
            String key = "desktop:timeout";
            addMessages(sessions, key, 8);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            StubProvider provider = new StubProvider("迟到摘要", entered, release);
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 4, 1);
            summarizer.configureTimeoutSeconds(1);

            SessionSummarizer.CompactionResult result = summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN);
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            assertFalse(result.applied());
            assertEquals("TIMEOUT", result.reason());
            assertEquals(16, sessions.getHistory(key).size());
            release.countDown();
            Thread.sleep(150); // 等摘要线程真正走到写回分支
            assertEquals(16, sessions.getHistory(key).size());
            assertTrue(sessions.getSummary(key) == null || sessions.getSummary(key).isBlank());
            summarizer.shutdown();
        }
    }

    // ===== 摘要请求自身超窗：Codex compact.rs §3.5「删最旧再试」 =====

    @Test
    @DisplayName("上游报 context_length_exceeded 时逐条删最旧历史，最终写入摘要")
    void providerOverflowDropsOldestMessagesThenSucceeds() {
        try (SessionManager sessions = new SessionManager(
                directory.resolve("overflow-provider").toString())) {
            String key = "desktop:overflow-provider";
            addMessages(sessions, key, 8);
            OverflowProvider provider = new OverflowProvider(2, "删旧后的摘要");
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 4, 1);

            SessionSummarizer.CompactionResult result = summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN);

            assertTrue(result.applied(), result.reason() + ": " + result.errorMessage());
            assertEquals("删旧后的摘要", sessions.getSummary(key));
            assertEquals(4, sessions.getHistory(key).size());
            assertEquals(3, provider.calls.get(), "两次超窗失败 + 一次成功");
            assertTrue(provider.prompts.get(0).contains("user-1"));
            assertFalse(provider.prompts.get(2).contains("user-1"), "第 3 次请求应已删掉最旧的一条 user");
            assertTrue(provider.prompts.get(2).contains("user-2"), "只删最旧的两条，后续历史仍应保留");
            assertTrue(provider.prompts.get(2).length() < provider.prompts.get(0).length());
            summarizer.shutdown();
        }
    }

    @Test
    @DisplayName("前置输入预算超窗时先删最旧，不发起注定失败的模型请求")
    void preflightBudgetTrimsBeforeCallingProvider() {
        try (SessionManager sessions = new SessionManager(
                directory.resolve("overflow-budget").toString())) {
            String key = "desktop:overflow-budget";
            String longText = "context ".repeat(400); // ≈ 800 tokens / 条
            for (int i = 1; i <= 8; i++) {
                sessions.addFullMessage(key, Message.user("user-" + i + " " + longText));
                sessions.addFullMessage(key, Message.assistant("assistant-" + i + " " + longText));
            }
            OverflowProvider provider = new OverflowProvider(0, "预算内摘要");
            SessionSummarizer summarizer = new SessionSummarizer(sessions, provider, "test", 10_000,
                    null, null, 2, "CONCISE", 90);
            summarizer.configureMode(true);

            SessionSummarizer.CompactionResult result = summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN);

            assertTrue(result.applied(), result.reason() + ": " + result.errorMessage());
            assertEquals(1, provider.calls.get(), "裁剪在发请求前完成，只调用一次模型");
            assertFalse(provider.prompts.get(0).contains("user-1"), "最旧消息应被裁掉");
            assertEquals(2, sessions.getHistory(key).size());
            summarizer.shutdown();
        }
    }

    @Test
    @DisplayName("删到重试上限仍超窗时返回 SUMMARY_OVERFLOW，历史原样保留")
    void overflowExhaustedLeavesHistoryUntouched() {
        try (SessionManager sessions = new SessionManager(
                directory.resolve("overflow-exhausted").toString())) {
            String key = "desktop:overflow-exhausted";
            addMessages(sessions, key, 8);
            OverflowProvider provider = new OverflowProvider(Integer.MAX_VALUE, "不该成功");
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 4, 1);

            SessionSummarizer.CompactionResult result = summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN);

            assertFalse(result.applied());
            assertEquals("SUMMARY_OVERFLOW", result.reason());
            assertTrue(result.errorMessage().contains("丢弃"));
            assertEquals(16, sessions.getHistory(key).size());
            assertTrue(sessions.getSummary(key) == null || sessions.getSummary(key).isBlank());
            assertTrue(provider.calls.get() > 1, "应确实重试过，而不是一次就放弃");
            summarizer.shutdown();
        }
    }

    @Test
    @DisplayName("旧摘要过大时先裁旧摘要，优先保住本轮新增历史")
    void oversizedExistingSummaryIsTrimmedBeforeDroppingMessages() {
        try (SessionManager sessions = new SessionManager(
                directory.resolve("overflow-existing").toString())) {
            String key = "desktop:overflow-existing";
            addMessages(sessions, key, 8);
            sessions.addFullMessage(key, Message.user("trigger ".repeat(5_000)));
            sessions.setSummary(key, "old ".repeat(25_000)); // ≈ 25k tokens，超过输入预算的 1/4
            OverflowProvider provider = new OverflowProvider(1, "新摘要");
            SessionSummarizer summarizer = new SessionSummarizer(sessions, provider, "test", 100_000,
                    null, null, 4, "BALANCED", 1);
            summarizer.configureMode(true);

            SessionSummarizer.CompactionResult result = summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN);

            assertTrue(result.applied(), result.reason() + ": " + result.errorMessage());
            assertEquals(2, provider.calls.get());
            assertTrue(provider.prompts.get(0).contains("user-1"));
            assertTrue(provider.prompts.get(1).contains("user-1"), "裁旧摘要不应丢掉历史消息");
            assertTrue(provider.prompts.get(1).length() < provider.prompts.get(0).length(),
                    "第二次请求的旧摘要应更短");
            summarizer.shutdown();
        }
    }

    // ===== 压缩摘要请求的可取消性 =====

    @Test
    @DisplayName("同步压缩的摘要请求带独立 runId，用户中断时定向取消在途请求")
    void userAbortCancelsInFlightSummaryRequest() throws Exception {
        try (SessionManager sessions = new SessionManager(
                directory.resolve("cancel-provider").toString())) {
            String key = "desktop:cancel-provider";
            addMessages(sessions, key, 8);
            CountDownLatch entered = new CountDownLatch(1);
            CancellableStubProvider provider = new CancellableStubProvider("不该写回", entered);
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 4, 1);
            CancellationToken token = new CancellationToken();
            AtomicReference<SessionSummarizer.CompactionResult> result = new AtomicReference<>();
            Thread worker = new Thread(() -> result.set(summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN, token)), "compaction-cancel");
            worker.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(token.cancel());
            worker.join(10_000);

            assertNotNull(result.get());
            assertEquals("CANCELLED", result.get().reason());
            assertEquals(1, provider.runIds.size(), "摘要请求必须携带 execution_run_id");
            assertTrue(provider.runIds.get(0).startsWith("compaction-"));
            assertEquals(provider.runIds.get(0), provider.cancelledRunIds.get(0),
                    "取消的必须正是这一次摘要请求");
            assertEquals(16, sessions.getHistory(key).size());
            summarizer.shutdown();
        }
    }

    @Test
    @DisplayName("压缩整体超时也会取消在途摘要请求，不再让线程池干等到 Provider 超时")
    void timeoutCancelsInFlightSummaryRequest() throws Exception {
        try (SessionManager sessions = new SessionManager(
                directory.resolve("timeout-cancel").toString())) {
            String key = "desktop:timeout-cancel";
            addMessages(sessions, key, 8);
            CancellableStubProvider provider = new CancellableStubProvider("迟到摘要", null);
            SessionSummarizer summarizer = newSummarizer(sessions, provider, 4, 1);
            summarizer.configureTimeoutSeconds(1);

            SessionSummarizer.CompactionResult result = summarizer.compactBlocking(
                    key, SessionSummarizer.Trigger.PRE_TURN);

            assertFalse(result.applied());
            assertEquals("TIMEOUT", result.reason());
            assertEquals(1, provider.cancelledRunIds.size());
            assertEquals(16, sessions.getHistory(key).size());
            summarizer.shutdown();
        }
    }

    private static SessionSummarizer newSummarizer(SessionManager sessions, LLMProvider provider,
                                                   int retainCount, int tokenPercentage) {
        SessionSummarizer summarizer = new SessionSummarizer(sessions, provider, "test", 1_000,
                null, null, retainCount, "BALANCED", tokenPercentage);
        summarizer.configureMode(true);
        return summarizer;
    }

    private static void addMessages(SessionManager sessions, String key, int rounds) {
        for (int i = 1; i <= rounds; i++) {
            sessions.addFullMessage(key, Message.user("user-" + i));
            sessions.addFullMessage(key, Message.assistant("assistant-" + i));
        }
    }

    private static final class AlwaysMismatchSessionManager extends SessionManager {
        private AlwaysMismatchSessionManager(String storagePath) {
            super(storagePath);
        }

        @Override
        public SaveOutcome applySummaryIfUnchangedOutcome(String sessionKey, long expectedRevision,
                                                          String summary, int keepLast) {
            return SaveOutcome.REVISION_MISMATCH;
        }
    }

    private static final class StubProvider implements LLMProvider {
        private final String summary;
        private final AtomicInteger calls = new AtomicInteger();
        private final CountDownLatch entered;
        private final CountDownLatch release;

        private StubProvider(String summary) {
            this(summary, null, null);
        }

        private StubProvider(String summary, CountDownLatch entered, CountDownLatch release) {
            this.summary = summary;
            this.entered = entered;
            this.release = release;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model,
                                Map<String, Object> options) {
            calls.incrementAndGet();
            if (entered != null) entered.countDown();
            if (release != null) {
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return new LLMResponse("");
                }
            }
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

    /** 前 N 次模拟上游上下文超限，并记录每次摘要 prompt，用于验证「删最旧再试」。 */
    private static final class OverflowProvider implements LLMProvider {
        private final int failFirst;
        private final String summary;
        private final AtomicInteger calls = new AtomicInteger();
        private final List<String> prompts = new CopyOnWriteArrayList<>();

        private OverflowProvider(int failFirst, String summary) {
            this.failFirst = failFirst;
            this.summary = summary;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model,
                                Map<String, Object> options) {
            String prompt = messages.isEmpty() ? "" : String.valueOf(messages.get(0).getContent());
            prompts.add(prompt);
            if (calls.getAndIncrement() < failFirst) {
                throw new LLMException(
                        "HTTP 400: context_length_exceeded: prompt is too long, reduce the length",
                        "LLM_HTTP_400");
            }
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

    /** 可取消的摘要 Provider：chat 会一直等到 cancel(runId) 被调用，用于验证定向取消。 */
    private static final class CancellableStubProvider implements LLMProvider, LLMProvider.Cancellable {
        private final String summary;
        private final CountDownLatch entered;
        private final CountDownLatch cancelled = new CountDownLatch(1);
        private final List<String> runIds = new CopyOnWriteArrayList<>();
        private final List<String> cancelledRunIds = new CopyOnWriteArrayList<>();

        private CancellableStubProvider(String summary, CountDownLatch entered) {
            this.summary = summary;
            this.entered = entered;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model,
                                Map<String, Object> options) {
            if (options != null && options.get("execution_run_id") != null) {
                runIds.add(String.valueOf(options.get("execution_run_id")));
            }
            if (entered != null) entered.countDown();
            try {
                cancelled.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new LLMResponse(summary);
        }

        @Override
        public boolean cancel(String runId) {
            if (runId == null) return false;
            cancelledRunIds.add(runId);
            cancelled.countDown();
            return true;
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
