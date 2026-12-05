package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 需求 §7 / §8.3 / §12.2：记忆库分类与用户动作。
 *
 * <p>关键约束：用户确认可以替代排序证据，但绝不替代结构门槛。</p>
 */
class MemoryLibraryTest {

    @TempDir Path tempDir;

    private MemoryStore newStore() {
        return new MemoryStore(tempDir.toString());
    }

    /** 一条来源可信、交互会话、有召回证据的记忆。 */
    private static MemoryEntry candidate(MemoryStore store, String content) {
        MemoryEntry entry = new MemoryEntry(content, 0.8, List.of("pref"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.setRecallCount(3);
        entry.setRecallQueryKeys(new java.util.LinkedHashSet<>(List.of("q1", "q2")));
        entry.setLastRecalledAt(java.time.Instant.now());
        entry.setRelevanceScore(0.8);
        store.appendEntries(List.of(entry));
        return store.getEntries().stream()
                .filter(item -> content.equals(item.getContent())).findFirst().orElseThrow();
    }

    @Test
    void librarySeparatesShortTermLongTermAndArchived() {
        MemoryStore store = newStore();
        MemoryEntry shortTerm = candidate(store, "短期：需求文档先看重点");
        MemoryEntry longTerm = candidate(store, "长期：网关只绑回环地址");
        MemoryEntry archived = candidate(store, "归档：旧部署约定");

        store.promoteEntries(List.of(longTerm));
        store.archiveEntries(List.of(store.findEntry(archived.getId())));

        assertEquals(List.of("短期：需求文档先看重点"), store.getShortTermEntries().stream()
                .map(MemoryEntry::getContent).toList());
        assertEquals(List.of("长期：网关只绑回环地址"), store.getLongTermEntries().stream()
                .map(MemoryEntry::getContent).toList());
        assertEquals(List.of("归档：旧部署约定"), store.getArchivedEntries().stream()
                .map(MemoryEntry::getContent).toList());
        assertNotNull(store.findEntry(shortTerm.getId()));
        // 归档条目仍可按 id 找回（用于恢复与审计）
        assertNotNull(store.findEntry(archived.getId()));
    }

    @Test
    void userConfirmationReplacesRankingEvidence() {
        MemoryStore store = newStore();
        // 没有任何召回证据：按门槛会被拒
        MemoryEntry entry = new MemoryEntry("用户直接确认的偏好", 0.7, List.of("pref"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        store.appendEntries(List.of(entry));
        String id = store.getEntries().get(0).getId();

        assertFalse(store.evaluatePromotion(store.findEntry(id)).accepted(),
                "没有召回证据时不应通过排序门槛");
        assertTrue(store.confirmEntry(id));
        assertTrue(store.evaluatePromotion(store.findEntry(id)).accepted(),
                "用户确认后应当可以进入晋升流程");
        assertTrue(store.getPromotionCandidates().stream().anyMatch(e -> id.equals(e.getId())));
    }

    @Test
    void userConfirmationNeverBypassesStructuralGates() {
        MemoryStore store = newStore();
        MemoryEntry untrusted = new MemoryEntry("来自不可信来源", 0.9, List.of("x"),
                "channel_import", MemoryOrigin.UNTRUSTED, MemorySessionKind.INTERACTIVE);
        MemoryEntry nonInteractive = new MemoryEntry("定时任务产出", 0.9, List.of("x"),
                "cron", MemoryOrigin.AGENT, MemorySessionKind.CRON);
        MemoryEntry recallDerived = new MemoryEntry("由召回内容派生", 0.9, List.of("x"),
                "recall", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        recallDerived.setRecallDerived(true);
        store.appendEntries(List.of(untrusted, nonInteractive, recallDerived));

        for (MemoryEntry entry : store.getEntries()) {
            store.confirmEntry(entry.getId());
        }

        assertTrue(store.getPromotionCandidates().isEmpty(),
                "确认不能绕过来源可信度、会话类别与召回派生的结构门槛");
    }

    @Test
    void ignoringACandidateRemovesItFromCandidatesAndShortTerm() {
        MemoryStore store = newStore();
        MemoryEntry entry = candidate(store, "用户不想要的候选");
        String id = entry.getId();
        assertTrue(store.getPromotionCandidates().stream().anyMatch(e -> id.equals(e.getId())));

        assertTrue(store.rejectEntry(id, "不适合长期保留"));

        assertFalse(store.getPromotionCandidates().stream().anyMatch(e -> id.equals(e.getId())));
        assertFalse(store.getShortTermEntries().stream().anyMatch(e -> id.equals(e.getId())));
        // 条目仍在库中可审计，拒绝原因保留
        MemoryEntry stored = store.findEntry(id);
        assertTrue(stored.isRejected());
        assertEquals("不适合长期保留", stored.getRejectionReason());
        // 候选原因统计里单列，不混进"未通过门槛"
        @SuppressWarnings("unchecked")
        Map<String, Integer> reasons = (Map<String, Integer>) store.candidateStats().get("reasons");
        assertEquals(1, reasons.get("user_rejected"));
    }

    @Test
    void editingKeepsTheEntryAndMarksItUserConfirmed() {
        MemoryStore store = newStore();
        MemoryEntry entry = candidate(store, "原始内容");
        String id = entry.getId();

        assertTrue(store.editEntry(id, "用户改写后的内容", 0.95, List.of("user-edited")));

        MemoryEntry edited = store.findEntry(id);
        assertEquals("用户改写后的内容", edited.getContent());
        assertEquals(0.95, edited.getImportance(), 1e-9);
        assertEquals(List.of("user-edited"), edited.getTags());
        assertEquals(MemoryOrigin.OWNER, edited.getOrigin(), "用户核对过的内容按用户确认记录");
        assertTrue(edited.isUserConfirmed());
    }

    @Test
    void confirmedCandidateCanBePromotedThroughTheNormalFlow() {
        MemoryStore store = newStore();
        MemoryEntry entry = candidate(store, "确认后晋升的偏好");
        String id = entry.getId();
        MemoryEvolver evolver = new MemoryEvolver(store, null, "test-model");

        // 未确认时先预览：候选已在集合里（本用例的条目本身通过门槛）
        MemoryEvolver.PromotionResult preview = evolver.promoteCandidateIds(List.of(id), false, "");
        assertEquals(MemoryEvolver.PromotionStatus.PREVIEW_ONLY, preview.status());
        assertEquals(1, preview.candidates().size());

        MemoryEvolver.PromotionResult applied = evolver.promoteCandidateIds(List.of(id), true, "");
        assertEquals(MemoryEvolver.PromotionStatus.APPLIED, applied.status());
        assertTrue(store.findEntry(id).isPromoted());
    }

    @Test
    void promotingByIdCannotReachEntriesOutsideTheCandidateSet() {
        MemoryStore store = newStore();
        MemoryEntry untrusted = new MemoryEntry("不可信来源", 0.9, List.of("x"),
                "channel_import", MemoryOrigin.UNTRUSTED, MemorySessionKind.INTERACTIVE);
        store.appendEntries(List.of(untrusted));
        String id = store.getEntries().get(0).getId();
        MemoryEvolver evolver = new MemoryEvolver(store, null, "test-model");

        MemoryEvolver.PromotionResult outcome = evolver.promoteCandidateIds(List.of(id), true, "");

        assertEquals(MemoryEvolver.PromotionStatus.NO_CANDIDATES, outcome.status(),
                "指定 id 不能绕过候选门槛");
        assertFalse(store.findEntry(id).isPromoted());
    }

    @Test
    void entrySourcesReportWhatIsActuallyRecorded() {
        MemoryStore store = newStore();
        MemoryEntry entry = new MemoryEntry("带来源标签的记忆", 0.8,
                List.of("pref", "session_key:web:1757000000000"), "session_summary",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        store.appendEntries(List.of(entry));
        String id = store.getEntries().get(0).getId();

        Map<String, Object> sources = store.entrySources(id);

        assertEquals("session_summary", sources.get("source"));
        assertEquals("AGENT", sources.get("origin"));
        assertEquals(List.of("web:1757000000000"), sources.get("sessionKeys"));
        // 没有记录的字段不臆造
        assertTrue(store.entrySources("does-not-exist").isEmpty());
    }
}
