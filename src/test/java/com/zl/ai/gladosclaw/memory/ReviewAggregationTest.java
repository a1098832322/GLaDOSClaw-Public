package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.evolution.VariantManager;
import com.zl.ai.gladosclaw.evolution.reflection.RepairProposal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 需求 §15.1 ReviewAggregationTest：记忆、Prompt、工具三类正确汇总，聚合审批不跨类型执行。
 */
class ReviewAggregationTest {

    @TempDir Path tempDir;

    private MemoryStore storeWithCandidate() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry entry = new MemoryEntry("需求文档先看重点，再生成全文", 0.8, List.of("pref"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.setRecallCount(2);
        entry.setRecallQueryKeys(new java.util.LinkedHashSet<>(List.of("q1")));
        entry.setLastRecalledAt(Instant.now());
        entry.setRelevanceScore(0.9);
        store.appendEntries(List.of(entry));
        return store;
    }

    private static VariantManager.PromptVariantInfo variant(String id, String prompt) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("strategy", "self-reflection");
        return new VariantManager.PromptVariantInfo(id, prompt, 0.7, Instant.now(), metadata);
    }

    private static RepairProposal proposal(String id, String summary, RepairProposal.Status status) {
        RepairProposal proposal = new RepairProposal();
        proposal.setProposalId(id);
        proposal.setToolName("workspace.read_file");
        proposal.setSummary(summary);
        proposal.setEvidenceEventIds(List.of("e1", "e2", "e3"));
        proposal.setStatus(status);
        return proposal;
    }

    @Test
    void aggregatesThreeTypesWithCounts() {
        ReviewAggregator aggregator = new ReviewAggregator(storeWithCandidate());

        Map<String, Object> memory = ReviewAggregator.summaryOf(
                aggregator.memoryItems(),
                ReviewAggregator.promptItemsFrom(List.of(variant("p1", "优化工具调用失败时的参数说明"))),
                ReviewAggregator.toolItemsFrom(List.of(
                        proposal("t1", "参数边界不清", RepairProposal.Status.PENDING),
                        proposal("t2", "缺少示例", RepairProposal.Status.APPROVED))));
        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) memory.get("counts");

        assertEquals(1, counts.get("memory"));
        assertEquals(1, counts.get("prompt"));
        // §8.1.5：已批准的提案是「待应用」而不是「待决策」，单列且不进 total
        assertEquals(1, counts.get("tool"));
        assertEquals(1, counts.get("toolApproved"));
        assertEquals(3, counts.get("total"));
    }

    @Test
    void decisionTotalExcludesApprovedButUnappliedToolProposals() {
        Map<String, Object> summary = ReviewAggregator.summaryOf(
                List.of(),
                List.of(),
                ReviewAggregator.toolItemsFrom(List.of(
                        proposal("t1", "已批准待应用", RepairProposal.Status.APPROVED),
                        proposal("t2", "已批准待应用", RepairProposal.Status.APPROVED))));
        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) summary.get("counts");

        assertEquals(0, counts.get("tool"), "没有待审批提案时决策计数应为 0");
        assertEquals(2, counts.get("toolApproved"), "待应用提案仍需可见，只是不算决策项");
        assertEquals(0, counts.get("total"), "待应用不得进入需要用户决策的总数");
    }

    @Test
    void promotedMemoriesAreNotListedAsPending() {
        MemoryStore store = storeWithCandidate();
        String id = store.getEntries().get(0).getId();
        assertEquals(1, new ReviewAggregator(store).memoryItems().size());

        store.promoteEntries(store.getEntries());

        // §8.1.1：已晋升记忆不得再出现在待确认列表，也不得再计入待决策数量
        assertTrue(new ReviewAggregator(store).memoryItems().isEmpty(),
                "已晋升记忆不应再次进入待确认列表");
        assertTrue(store.getPromotionCandidates().isEmpty());
        assertEquals(1, store.getLongTermEntries().size(), "晋升后仍应在长期记忆里可见");
    }

    @Test
    void memoryItemsCarryEverythingThePageNeeds() {
        ReviewAggregator aggregator = new ReviewAggregator(storeWithCandidate());
        Map<String, Object> item = aggregator.memoryItems().get(0);

        assertEquals(ReviewAggregator.TYPE_MEMORY, item.get("type"));
        assertEquals("pending", item.get("status"));
        assertNotNull(item.get("id"));
        assertTrue(String.valueOf(item.get("title")).contains("需求文档先看重点"));
    }

    @Test
    void promptAndToolItemsDeclareWhatTheyActuallyChange() {
        Map<String, Object> prompt = ReviewAggregator
                .promptItemsFrom(List.of(variant("p1", "优化提示词"))).get(0);
        Map<String, Object> tool = ReviewAggregator
                .toolItemsFrom(List.of(proposal("t1", "修复建议", RepairProposal.Status.PENDING))).get(0);

        // §8.4 / §8.5：页面上必须能区分"改的是 Prompt 版本"还是"改的是工具行为"
        assertEquals("prompt_version", prompt.get("appliesTo"));
        assertEquals("tool_behavior", tool.get("appliesTo"));
        assertNotEquals(prompt.get("type"), tool.get("type"));
    }

    @Test
    void resolvedToolProposalsAreNotListed() {
        List<Map<String, Object>> items = ReviewAggregator.toolItemsFrom(List.of(
                proposal("t1", "待审", RepairProposal.Status.PENDING),
                proposal("t2", "已通过", RepairProposal.Status.APPROVED),
                proposal("t3", "已应用", RepairProposal.Status.APPLIED),
                proposal("t4", "已拒绝", RepairProposal.Status.REJECTED),
                proposal("t5", "已过期", RepairProposal.Status.EXPIRED)));

        assertEquals(2, items.size(), "已应用/已拒绝/已过期的提案不再占用待处理列表");
        // 列表里仍有 PENDING + APPROVED 两类，但只有 PENDING 计入决策数量（§8.1.5）
    }

    @Test
    void typeFilterNormalisationFallsBackToAll() {
        assertEquals(ReviewAggregator.TYPE_ALL, ReviewAggregator.normalizeType(null));
        assertEquals(ReviewAggregator.TYPE_ALL, ReviewAggregator.normalizeType("  "));
        assertEquals(ReviewAggregator.TYPE_ALL, ReviewAggregator.normalizeType("something-else"));
        assertEquals(ReviewAggregator.TYPE_MEMORY, ReviewAggregator.normalizeType("MEMORY"));
        assertEquals(ReviewAggregator.TYPE_PROMPT, ReviewAggregator.normalizeType("prompt"));
        assertEquals(ReviewAggregator.TYPE_TOOL, ReviewAggregator.normalizeType(" Tool "));
    }

    @Test
    void missingServicesDegradeToEmptyListsInsteadOfFailing() {
        ReviewAggregator aggregator = new ReviewAggregator(new MemoryStore(tempDir.toString()));
        Map<String, Object> summary = aggregator.summary(null, null);

        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) summary.get("counts");
        assertEquals(0, counts.get("prompt"));
        assertEquals(0, counts.get("tool"));
        assertEquals(0, counts.get("toolApproved"));
        assertEquals(0, counts.get("total"));
    }
}
