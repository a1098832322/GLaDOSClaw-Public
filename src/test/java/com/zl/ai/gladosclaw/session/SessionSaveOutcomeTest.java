package com.zl.ai.gladosclaw.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 会话持久化结果的结构化区分（ARCH-P1-04 / ARCH-P1-07）。
 *
 * <p>核心回归：CAS 冲突、锁占用与真实 IO 失败此前都被压成同一个 {@code false}，
 * 调用方无法判断该重试、该重读还是该告警。现在必须可区分。</p>
 */
class SessionSaveOutcomeTest {

    @TempDir
    Path tempDir;

    // ---------- 成功与 CAS 冲突 ----------

    @Test
    void matchingRevisionIsSaved() {
        SessionManager manager = new SessionManager(tempDir.toString());
        Session session = manager.getOrCreate("web:ok");
        session.addMessage("user", "hello");

        assertEquals(SessionManager.SaveOutcome.SAVED,
                manager.saveIfRevisionOutcome(session, session.getRevision()));
    }

    @Test
    void staleInMemoryRevisionReportsMismatch() {
        SessionManager manager = new SessionManager(tempDir.toString());
        Session session = manager.getOrCreate("web:stale");
        session.addMessage("user", "hello");

        assertEquals(SessionManager.SaveOutcome.REVISION_MISMATCH,
                manager.saveIfRevisionOutcome(session, session.getRevision() - 1));
    }

    @Test
    void newerPersistedRevisionReportsMismatch() {
        SessionManager first = new SessionManager(tempDir.toString());
        Session firstSession = first.getOrCreate("web:cross");
        firstSession.addMessage("user", "hello");
        first.save(firstSession);

        SessionManager second = new SessionManager(tempDir.toString());
        Session secondSession = second.getOrCreate("web:cross");
        long staleRevision = second.getRevision("web:cross");
        secondSession.addMessage("user", "more");

        // 另一个实例把持久化 revision 推进了
        firstSession.addMessage("user", "newer");
        first.save(firstSession);

        assertEquals(SessionManager.SaveOutcome.REVISION_MISMATCH,
                second.saveIfRevisionOutcome(secondSession, staleRevision));
    }

    @Test
    void nullSessionReportsMismatchRatherThanThrowing() {
        SessionManager manager = new SessionManager(tempDir.toString());

        assertEquals(SessionManager.SaveOutcome.REVISION_MISMATCH,
                manager.saveIfRevisionOutcome(null, 1L));
    }

    // ---------- 摘要 CAS ----------

    @Test
    void summaryOutcomeDistinguishesSuccessFromMismatch() {
        SessionManager first = new SessionManager(tempDir.toString());
        Session session = first.getOrCreate("web:summary");
        session.addMessage("user", "hello");
        first.save(session);
        long revision = first.getRevision("web:summary");

        SessionManager second = new SessionManager(tempDir.toString());
        assertEquals(SessionManager.SaveOutcome.REVISION_MISMATCH,
                second.applySummaryIfUnchangedOutcome("web:summary", revision - 1, "stale", 10));

        assertEquals(SessionManager.SaveOutcome.SAVED,
                first.applySummaryIfUnchangedOutcome("web:summary", revision, "fresh", 10));
    }

    @Test
    void summaryForUnknownSessionReportsMismatch() {
        SessionManager manager = new SessionManager(tempDir.toString());

        assertEquals(SessionManager.SaveOutcome.REVISION_MISMATCH,
                manager.applySummaryIfUnchangedOutcome("web:missing", 1L, "s", 10));
    }

    // ---------- 保存入口 ----------

    @Test
    void saveWithOutcomeReportsSuccess() {
        SessionManager manager = new SessionManager(tempDir.toString());
        Session session = manager.getOrCreate("web:save");
        session.addMessage("user", "hi");

        assertEquals(SessionManager.SaveOutcome.SAVED, manager.saveWithOutcome(session));
    }

    @Test
    void saveWithOutcomeReportsIoErrorWhenPathIsBlocked() throws Exception {
        // 让 lock 文件的父路径是一个普通文件 => 必然 IOException（而不是锁冲突）
        Path blocker = tempDir.resolve("blocker");
        Files.writeString(blocker, "not a directory");
        SessionManager manager = new SessionManager(blocker.resolve("nested").toString());
        Session session = manager.getOrCreate("web:io");
        session.addMessage("user", "hi");

        SessionManager.SaveOutcome outcome = manager.saveWithOutcome(session);

        assertEquals(SessionManager.SaveOutcome.IO_ERROR, outcome,
                "真实 IO 失败必须与 CAS 冲突区分开，且不可重试");
        assertFalse(outcome.isRetryable());
    }

    @Test
    void noStorageConfiguredIsTreatedAsSaved() {
        SessionManager manager = new SessionManager("");
        Session session = manager.getOrCreate("web:nostorage");

        assertEquals(SessionManager.SaveOutcome.SAVED, manager.saveWithOutcome(session));
    }

    // ---------- 语义辅助 ----------

    @Test
    void retryabilitySemantics() {
        assertTrue(SessionManager.SaveOutcome.SAVED.isSaved());
        assertFalse(SessionManager.SaveOutcome.REVISION_MISMATCH.isSaved());
        assertFalse(SessionManager.SaveOutcome.LOCK_UNAVAILABLE.isSaved());
        assertFalse(SessionManager.SaveOutcome.IO_ERROR.isSaved());

        assertTrue(SessionManager.SaveOutcome.REVISION_MISMATCH.isRetryable());
        assertTrue(SessionManager.SaveOutcome.LOCK_UNAVAILABLE.isRetryable());
        assertFalse(SessionManager.SaveOutcome.IO_ERROR.isRetryable());
        assertFalse(SessionManager.SaveOutcome.SAVED.isRetryable());
    }

    /** 兼容入口仍保持原有 boolean 语义。 */
    @Test
    void booleanCompatibilityEntryPointsStillWork() {
        SessionManager manager = new SessionManager(tempDir.toString());
        Session session = manager.getOrCreate("web:compat");
        session.addMessage("user", "hi");

        assertTrue(manager.saveIfRevision(session, session.getRevision()));
        assertFalse(manager.saveIfRevision(session, session.getRevision() - 1));
    }
}
