package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * PreTurn 同步压缩在「逼近硬窗口且压缩失败」时的防线：
 * 不能把必然 400 的请求发给 Provider，也不能在未逼近窗口时误拦正常对话。
 */
@DisplayName("PreTurn 压缩失败降级与窗口保护")
class MessageRouterCompactBeforeTurnTest {

    @TempDir Path workspace;

    @Test
    @DisplayName("上下文 >95% 且压缩失败时抛中文可读错误，不再发必然 400 的请求")
    void failedCompactionAbove95PercentThrowsReadableError() {
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            String key = "web:near-limit";
            sessions.addFullMessage(key, Message.user("hi"));
            SessionSummarizer summarizer = mock(SessionSummarizer.class);
            stubProbe(summarizer, key, 96_000);
            when(summarizer.compactBlocking(eq(key), eq(SessionSummarizer.Trigger.PRE_TURN), isNull()))
                    .thenReturn(SessionSummarizer.CompactionResult.failed(
                            "TIMEOUT", "压缩超过 120 秒", 96_000, 20, System.currentTimeMillis()));
            MessageRouter router = router(sessions, summarizer, syncConfig());

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> router.compactBeforeTurn(key, null, null, null));

            assertTrue(failure.getMessage().contains("上下文已接近模型窗口上限"));
            assertTrue(failure.getMessage().contains("96.0k"));
            assertTrue(failure.getMessage().contains("压缩超过 120 秒"));
        }
    }

    @Test
    @DisplayName("未逼近 95% 窗口时压缩失败只降级，不拦截本轮")
    void failedCompactionBelow95PercentDegrades() {
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            String key = "web:below-limit";
            sessions.addFullMessage(key, Message.user("hi"));
            SessionSummarizer summarizer = mock(SessionSummarizer.class);
            stubProbe(summarizer, key, 80_000);
            when(summarizer.compactBlocking(eq(key), eq(SessionSummarizer.Trigger.PRE_TURN), isNull()))
                    .thenReturn(SessionSummarizer.CompactionResult.failed(
                            "EMPTY_SUMMARY", "摘要模型未返回内容", 80_000, 20, System.currentTimeMillis()));
            MessageRouter router = router(sessions, summarizer, syncConfig());

            SessionSummarizer.CompactionResult result = assertDoesNotThrow(
                    () -> router.compactBeforeTurn(key, null, null, null));

            assertFalse(result.applied());
            assertEquals("EMPTY_SUMMARY", result.reason());
        }
    }

    @Test
    @DisplayName("压缩成功时即使上下文逼近窗口也不拦截")
    void successfulCompactionNeverThrows() {
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            String key = "web:compacted";
            sessions.addFullMessage(key, Message.user("hi"));
            SessionSummarizer summarizer = mock(SessionSummarizer.class);
            stubProbe(summarizer, key, 98_000);
            when(summarizer.compactBlocking(eq(key), eq(SessionSummarizer.Trigger.PRE_TURN), isNull()))
                    .thenReturn(new SessionSummarizer.CompactionResult(
                            true, "APPLIED", 98_000, 18_000, 20, 4, 1500, null));
            MessageRouter router = router(sessions, summarizer, syncConfig());

            SessionSummarizer.CompactionResult result = assertDoesNotThrow(
                    () -> router.compactBeforeTurn(key, null, null, null));
            assertTrue(result.applied());
        }
    }

    @Test
    @DisplayName("async 回退模式完全跳过 PreTurn 压缩，连探测都不做")
    void asyncModeSkipsPreTurnEntirely() {
        try (SessionManager sessions = new SessionManager(workspace.toString())) {
            String key = "web:async";
            sessions.addFullMessage(key, Message.user("hi"));
            SessionSummarizer summarizer = mock(SessionSummarizer.class);
            Config config = syncConfig();
            config.getAgent().setCompressionMode("async");

            assertNull(router(sessions, summarizer, config)
                    .compactBeforeTurn(key, null, null, null));
            verifyNoInteractions(summarizer);
        }
    }

    private static void stubProbe(SessionSummarizer summarizer, String key, int tokens) {
        when(summarizer.probe(eq(key), eq(SessionSummarizer.Trigger.PRE_TURN)))
                .thenReturn(new SessionSummarizer.CompactionProbe(
                        true, "THRESHOLD", tokens, 100_000, 60_000, 20));
    }

    private static Config syncConfig() {
        Config config = Config.defaultConfig();
        config.getAgent().setCompressionEnabled(true);
        config.getAgent().setCompressionMode("sync");
        return config;
    }

    private static MessageRouter router(SessionManager sessions, SessionSummarizer summarizer,
                                        Config config) {
        ProviderManager providerManager = mock(ProviderManager.class);
        when(providerManager.getSummarizer()).thenReturn(summarizer);
        return new MessageRouter(providerManager, mock(MessageBus.class), sessions,
                mock(ContextBuilder.class), config, mock(ActiveExecutionRegistry.class));
    }
}
