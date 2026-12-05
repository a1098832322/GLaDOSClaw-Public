package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class RetryTurnRuntimeTest {
    @TempDir Path workspace;
    static class Provider implements LLMProvider {
        List<Message> received;
        boolean fail;
        String partialBeforeFailure;
        CountDownLatch entered, release;
        public String getDefaultModel() { return "test-model"; }
        public String getName() { return "test-provider"; }
        public LLMResponse chat(List<Message> m, List<ToolDefinition> t, String model, Map<String,Object> o) { return new LLMResponse("回复"); }
        public LLMResponse chatStream(List<Message> m, List<ToolDefinition> t, String model, Map<String,Object> o, StreamCallback cb) {
            received = m;
            if (entered != null) {
                entered.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
            }
            if (partialBeforeFailure != null) cb.onChunk(partialBeforeFailure);
            if (fail) throw new IllegalStateException("upstream unavailable");
            cb.onChunk("新回复");
            return new LLMResponse("新回复");
        }
    }
    private AgentRuntime runtime(Provider provider) {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        config.getAgent().setModel("test-model");
        config.getAgent().setCompressionEnabled(false);
        var definition = new ModelsConfig.ModelDefinition(); definition.setProvider("test-provider"); definition.setModel("test-model");
        config.getModels().getDefinitions().put("test-model", definition);
        var pc = new ProvidersConfig.ProviderConfig(); pc.setApiKey("test-key"); pc.setApiBase("http://127.0.0.1:1");
        config.getProviders().addProvider("test-provider", pc);
        var runtime = new AgentRuntime(config, new MessageBus(), null); runtime.setProvider(provider);
        return runtime;
    }
    private Message seed(AgentRuntime r) {
        var s = r.getSessionManager().getOrCreate("web:retry");
        s.addFullMessage(Message.user("原始问题"));
        Message old = Message.assistant("原有部分正文"); old.setStreamStatus(Message.STREAM_STATUS_PARTIAL_INTERRUPTED);
        s.addFullMessage(old); return old;
    }
    @Test void retryKeepsOneUserAndReplacesSameAssistantAndInjectsOriginalQuestionOnce() throws Exception {
        Provider provider = new Provider(); var r = runtime(provider);
        try {
            var old = seed(r);
            r.processDirectStreamRetry("web:retry", old.getMessageId(), e -> {}, null, null, null, null);
            var messages = r.getSessionManager().getHistory("web:retry");
            assertEquals(2, messages.size());
            assertEquals(1, messages.stream().filter(m -> "user".equals(m.getRole())).count());
            assertEquals(old.getMessageId(), messages.get(1).getMessageId());
            assertEquals("新回复", messages.get(1).getContent());
            assertEquals(1, provider.received.stream().filter(m -> "user".equals(m.getRole()) && "原始问题".equals(m.getContent())).count());
            assertTrue(provider.received.stream().noneMatch(m -> "原有部分正文".equals(m.getContent())));
        } finally { r.stop(); r.getSessionManager().close(); }
    }
    @Test void continuationPersistsIntoTheSameAssistantRatherThanMutatingADetachedCopy() throws Exception {
        Provider provider = new Provider(); var r = runtime(provider);
        try {
            var old = seed(r);
            r.processDirectStreamContinuation("web:retry", old.getMessageId(), e -> {}, null, null, null, null);
            var messages = r.getSessionManager().getHistory("web:retry");
            assertEquals(2, messages.size());
            assertEquals(old.getMessageId(), messages.get(1).getMessageId());
            assertEquals("原有部分正文新回复", messages.get(1).getContent());
            assertEquals(Message.STREAM_STATUS_COMPLETED, messages.get(1).getStreamStatus());
        } finally { r.stop(); r.getSessionManager().close(); }
    }

    @Test void interruptedContinuationKeepsOldAndNewPartialTextInOneAssistant() throws Exception {
        Provider provider = new Provider(); provider.fail = true; provider.partialBeforeFailure = "新增片段";
        var r = runtime(provider);
        try {
            var old = seed(r);
            assertThrows(Exception.class, () -> r.processDirectStreamContinuation("web:retry", old.getMessageId(), e -> {}, null, null, null, null));
            var messages = r.getSessionManager().getHistory("web:retry");
            assertEquals(2, messages.size());
            assertEquals(old.getMessageId(), messages.get(1).getMessageId());
            assertEquals("原有部分正文新增片段", messages.get(1).getContent());
            assertEquals(Message.STREAM_STATUS_PARTIAL_INTERRUPTED, messages.get(1).getStreamStatus());
            assertEquals(ReActExecutor.contentHash(messages.get(1).getContent()), messages.get(1).getStreamContentHash());
        } finally { r.stop(); r.getSessionManager().close(); }
    }

    @Test void concurrentRetryIsRejectedBeforeFirstRequestLeavesTheQueue() throws Exception {
        Provider provider = new Provider(); var r = runtime(provider);
        var callers = Executors.newSingleThreadExecutor();
        var queued = new CountDownLatch(1); var release = new CountDownLatch(1);
        try {
            var old = seed(r);
            var field = AgentRuntime.class.getDeclaredField("sessionScheduler"); field.setAccessible(true);
            var scheduler = (SessionExecutionScheduler) field.get(r);
            scheduler.submit("web:retry", () -> { queued.countDown(); release.await(10, TimeUnit.SECONDS); return null; });
            assertTrue(queued.await(10, TimeUnit.SECONDS));
            var future = callers.submit(() -> r.processDirectStreamRetry("web:retry", old.getMessageId(), e -> {}, null, null, null, null));
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
                while (true) {
                    try { r.validateRetry("web:retry", old.getMessageId()); }
                    catch (IllegalStateException reserved) { break; }
                    Thread.onSpinWait();
                }
            });
            assertThrows(IllegalStateException.class, () -> r.processDirectStreamRetry("web:retry", old.getMessageId(), e -> {}, null, null, null, null));
            release.countDown();
            assertEquals("新回复", future.get(10, TimeUnit.SECONDS));
        } finally { release.countDown(); callers.shutdownNow(); r.stop(); r.getSessionManager().close(); }
    }

    @Test void failedRetryPreservesPreviousAnswerAndStableMessageId() throws Exception {
        Provider provider = new Provider(); provider.fail = true; var r = runtime(provider);
        try {
            var old = seed(r);
            assertThrows(Exception.class, () -> r.processDirectStreamRetry("web:retry", old.getMessageId(), e -> {}, null, null, null, null));
            var messages = r.getSessionManager().getHistory("web:retry");
            assertEquals(2, messages.size());
            assertEquals("原有部分正文", messages.get(1).getContent());
            assertEquals(old.getMessageId(), messages.get(1).getMessageId());
            assertEquals(TurnRegistry.STATE_FAILED, r.getTurnRegistry().current("web:retry").state());
        } finally { r.stop(); r.getSessionManager().close(); }
    }
    @Test void retryRejectsWhileAnotherExecutionOwnsTheSession() throws Exception {
        Provider provider = new Provider(); provider.entered = new CountDownLatch(1); provider.release = new CountDownLatch(1);
        var r = runtime(provider); var executor = Executors.newSingleThreadExecutor();
        try {
            var old = seed(r);
            var future = executor.submit(() -> { try { return r.processDirectStreamRetry("web:retry", old.getMessageId(), e -> {}, null,null,null,null); } catch (Exception e) { throw new RuntimeException(e); } });
            assertTrue(provider.entered.await(10, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> r.validateRetry("web:retry", old.getMessageId()));
            provider.release.countDown(); future.get(10, TimeUnit.SECONDS);
        } finally { provider.release.countDown(); executor.shutdownNow(); r.stop(); r.getSessionManager().close(); }
    }
}
