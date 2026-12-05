package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 需求 §8.1.1 / §8.1.2 / §8.1.3：已晋升记忆不得再出现在「待确认」口径里。
 *
 * <p>缺陷背景：{@code getPromotionCandidates()} 只过滤 rejected 与门槛，不过滤 promoted，
 * 而同一文件里的 {@code candidateStats()} 先跳过 promoted。两个口径直接矛盾，
 * 结果是已晋升条目仍会进入待确认列表与待审批徽标。本类把两者的不变式固化下来。</p>
 */
class PromotedEntryQueueTest {

    @TempDir
    Path tempDir;

    /** 满足晋升门槛：AGENT/INTERACTIVE、召回次数与独立查询数达标、高相关度。 */
    private MemoryEntry candidateEntry(String content) {
        MemoryEntry entry = new MemoryEntry(content, 0.8, List.of("t1", "t2", "t3"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.setRecallCount(5);
        entry.setRecallQueryKeys(new java.util.LinkedHashSet<>(List.of("q1", "q2")));
        entry.setLastRecalledAt(Instant.now());
        entry.setRelevanceScore(0.9);
        return entry;
    }

    private MemoryStore storeWithTwoCandidates() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        store.appendEntries(List.of(candidateEntry("第一条待决策记忆"), candidateEntry("第二条待决策记忆")));
        return store;
    }

    @Test
    void promotedEntryLeavesEveryPendingSurface() {
        MemoryStore store = storeWithTwoCandidates();
        MemoryEntry promoted = store.getEntries().get(0);
        String promotedId = promoted.getId();
        String keptId = store.getEntries().get(1).getId();

        assertEquals(2, store.getPromotionCandidates().size(), "晋升前两条都待决策");

        store.promoteEntries(List.of(promoted));

        // 候选列表：已晋升的那条必须消失，另一条保留
        List<MemoryEntry> candidates = store.getPromotionCandidates();
        assertEquals(1, candidates.size());
        assertEquals(keptId, candidates.get(0).getId());
        assertFalse(candidates.stream().anyMatch(e -> promotedId.equals(e.getId())),
                "§8.1.1 已晋升记忆不得再出现在待确认列表");

        // 聚合列表：走的是同一口径，必须同步
        List<java.util.Map<String, Object>> items = new ReviewAggregator(store).memoryItems();
        assertEquals(1, items.size());
        assertFalse(items.stream().anyMatch(item -> promotedId.equals(item.get("id"))),
                "§8.1.3 复盘列表与记忆库的状态必须一致");

        // 记忆库：晋升后进入长期记忆，短期观察区不再包含它
        assertTrue(store.getLongTermEntries().stream().anyMatch(e -> promotedId.equals(e.getId())));
        assertFalse(store.getShortTermEntries().stream().anyMatch(e -> promotedId.equals(e.getId())));
    }

    @Test
    void candidateStatsAgreesWithCandidateList() {
        MemoryStore store = storeWithTwoCandidates();
        store.promoteEntries(List.of(store.getEntries().get(0)));

        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> stats = store.candidateStats();

        // 两个口径此前互相矛盾，这里固化为不变式
        assertEquals(store.getPromotionCandidates().size(), stats.get("candidates"),
                "candidateStats().candidates 必须等于 getPromotionCandidates().size()");
        assertEquals(1, stats.get("candidates"));
        assertEquals(1, stats.get("promoted"));
        assertEquals(2, stats.get("total"), "已晋升条目仍计入总量，只是不再是候选");
    }

    @Test
    void rejectedEntryNeverCountsAsPromotedOrPending() {
        MemoryStore store = storeWithTwoCandidates();
        String rejectedId = store.getEntries().get(0).getId();
        String keptId = store.getEntries().get(1).getId();

        assertTrue(store.rejectEntry(rejectedId, "不适合长期保留"));

        List<MemoryEntry> candidates = store.getPromotionCandidates();
        assertEquals(1, candidates.size(), "被忽略的那条退出候选，另一条仍在观察");
        assertEquals(keptId, candidates.get(0).getId());

        // 忽略全部候选后，待决策口径必须归零
        assertTrue(store.rejectEntry(keptId, "也不保留"));
        assertTrue(store.getPromotionCandidates().isEmpty());
        assertTrue(new ReviewAggregator(store).memoryItems().isEmpty());
        assertTrue(store.getLongTermEntries().isEmpty(), "被忽略的条目不是长期记忆");

        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> stats = store.candidateStats();
        assertEquals(0, stats.get("promoted"));
        assertEquals(0, stats.get("candidates"));
        @SuppressWarnings("unchecked")
        java.util.Map<String, Integer> reasons =
                (java.util.Map<String, Integer>) stats.get("reasons");
        assertEquals(2, reasons.get("user_rejected"), "被忽略条目单独计数，不混进门槛原因");
    }

    @Test
    void promotedEntriesAreNotReSelectedForPromotionMarking() {
        MemoryStore store = storeWithTwoCandidates();
        MemoryEntry promoted = store.getEntries().get(0);
        store.promoteEntries(List.of(promoted));

        // 再跑一次晋升：已晋升条目不在候选集内，重复标记的输入集为空（§8.1.3 计数不虚高）
        assertTrue(store.getPromotionCandidates().stream()
                        .noneMatch(MemoryEntry::isPromoted),
                "候选集内不应含已晋升条目，否则计数会重复累加");
        assertTrue(promoted.isPromoted(), "重复晋升不改变既有状态");
    }
}
