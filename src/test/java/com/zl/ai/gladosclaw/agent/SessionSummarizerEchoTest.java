package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.TurnDigest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-DR-R01：纯回响摘要的识别（回响候选被结构性阻止晋升）。 */
class SessionSummarizerEchoTest {

    @TempDir Path directory;

    @Test
    void pureRecalledEchoIsDetected() {
        assertTrue(SessionSummarizer.isPureRecalledEcho(
                "[recalled] 用户偏好使用深色主题。\n[recalled] 部署方式为 Docker Compose。"));
    }

    @Test
    void mixedSummaryIsNotPureEcho() {
        assertFalse(SessionSummarizer.isPureRecalledEcho(
                "[recalled] 用户偏好使用深色主题。\n用户今天提出了新的发布计划：周五上线。"));
    }

    @Test
    void unmarkedContentIsNotEcho() {
        assertFalse(SessionSummarizer.isPureRecalledEcho("用户提供了新的 API 地址。"));
    }

    @Test
    void blankAndHeaderOnlyContentIsNotEcho() {
        assertFalse(SessionSummarizer.isPureRecalledEcho(null));
        assertFalse(SessionSummarizer.isPureRecalledEcho("  \n# 标题\n---\n"));
    }

    @Test
    void messageCountAloneDoesNotTriggerCompression() {
        assertFalse(SessionSummarizer.shouldSummarizeHistory(
                600, 50_000, 100_000, 60, 40, false));
    }

    @Test
    void tokenUsageTriggersCompressionAtConfiguredPercentage() {
        assertTrue(SessionSummarizer.shouldSummarizeHistory(
                12, 61_000, 100_000, 60, 40, false));
    }

    @Test
    void urgentContextUsageBypassesSummaryCooldown() {
        assertTrue(SessionSummarizer.shouldSummarizeHistory(
                40, 86_000, 100_000, 60, 40, true));
    }

    @Test
    void repeatedUrgentCheckNeedsProgressAfterLastSummary() {
        assertFalse(SessionSummarizer.hasSummaryProgress(42, 86_500, 100_000, 40, 86_000));
        assertTrue(SessionSummarizer.hasSummaryProgress(48, 86_500, 100_000, 40, 86_000));
        assertTrue(SessionSummarizer.hasSummaryProgress(42, 96_500, 100_000, 40, 86_000));
    }

    @Test
    void turnDigestBelowThresholdDoesNotTruncateHistory() {
        try (SessionManager sessions = new SessionManager(directory.resolve("below").toString())) {
            String key = "desktop:below";
            addMessages(sessions, key, 2);
            SessionSummarizer summarizer = newSummarizer(sessions, 2, 90);

            summarizer.applyTurnDigest(key, digest("不应写入"));

            assertEquals(4, sessions.getHistory(key).size());
            assertNull(sessions.getSummary(key));
            summarizer.shutdown();
        }
    }

    @Test
    void turnDigestAtThresholdPersistsContextAndKeepsRecentMessages() {
        try (SessionManager sessions = new SessionManager(directory.resolve("at-threshold").toString())) {
            String key = "desktop:threshold";
            addMessages(sessions, key, 6);
            SessionSummarizer summarizer = newSummarizer(sessions, 2, 1);

            summarizer.applyTurnDigest(key, digest("保留决定、事实和待办"));

            assertEquals("保留决定、事实和待办", sessions.getSummary(key));
            assertEquals(2, sessions.getHistory(key).size());
            assertEquals("user-6", sessions.getHistory(key).get(0).getContent());
            assertEquals("assistant-6", sessions.getHistory(key).get(1).getContent());
            summarizer.shutdown();
        }
    }

    @Test
    void turnDigestRevisionConflictDoesNotOverwriteNewHistory() {
        try (RevisionMismatchSessionManager sessions = new RevisionMismatchSessionManager(
                directory.resolve("conflict").toString())) {
            String key = "desktop:conflict";
            addMessages(sessions, key, 6);
            SessionSummarizer summarizer = newSummarizer(sessions, 2, 1);

            summarizer.applyTurnDigest(key, digest("过期机器上下文"));

            assertNull(sessions.getSummary(key));
            assertEquals(12, sessions.getHistory(key).size());
            assertEquals(SessionManager.SaveOutcome.REVISION_MISMATCH, sessions.lastOutcome);
            summarizer.shutdown();
        }
    }

    private static TurnDigest digest(String context) {
        return new TurnDigest(context, List.of("决定"), List.of("事实"), List.of("约束"), List.of("待办"));
    }

    private static SessionSummarizer newSummarizer(SessionManager sessions, int retainCount,
                                                   int tokenPercentage) {
        return new SessionSummarizer(sessions, null, "test", 1_000, null, null,
                retainCount, "BALANCED", tokenPercentage);
    }

    private static void addMessages(SessionManager sessions, String key, int rounds) {
        for (int i = 1; i <= rounds; i++) {
            sessions.addFullMessage(key, Message.user("user-" + i));
            sessions.addFullMessage(key, Message.assistant("assistant-" + i));
        }
    }

    private static final class RevisionMismatchSessionManager extends SessionManager {
        private SaveOutcome lastOutcome;

        private RevisionMismatchSessionManager(String storagePath) {
            super(storagePath);
        }

        @Override
        public SaveOutcome applySummaryIfUnchangedOutcome(String sessionKey, long expectedRevision,
                                                           String summary, int keepLast) {
            lastOutcome = SaveOutcome.REVISION_MISMATCH;
            return lastOutcome;
        }
    }

}
