package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.memory.MemoryEvolver.ConsolidationOp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-DR-R02：操作式安全整合——解析、校验、污染传播与 append-only 回退。
 */
class MemoryEvolverOperationsTest {

    @TempDir Path tempDir;

    private MemoryEvolver newEvolver(MemoryStore store) {
        return new MemoryEvolver(store, null, "test-model");
    }

    private MemoryEntry entry(String id, String content, MemoryOrigin origin) {
        MemoryEntry entry = new MemoryEntry(content, 0.6, List.of("tag"), "session_summary", origin,
                MemorySessionKind.INTERACTIVE);
        entry.setId(id);
        return entry;
    }

    // ==================== 解析 ====================

    @Test
    void parsesAllFourOperationTypes() {
        MemoryEvolver evolver = newEvolver(new MemoryStore(tempDir.toString()));
        String output = """
                OP|DELETE|id-1|duplicate of id-2
                OP|REPLACE|id-2|0.7|a,b|replaced content
                OP|MERGE|id-3,id-4|0.8|merged|merged content
                OP|ADD|0.5|new|added content
                """;
        List<ConsolidationOp> ops = evolver.parseOperations(output);
        assertEquals(4, ops.size());
        assertEquals("DELETE", ops.get(0).type());
        assertEquals(List.of("id-1"), ops.get(0).targetIds());
        assertEquals("MERGE", ops.get(2).type());
        assertEquals(List.of("id-3", "id-4"), ops.get(2).targetIds());
        assertEquals("added content", ops.get(3).content());
    }

    @Test
    void unknownOperationsAndMalformedLinesAreRejected() {
        MemoryEvolver evolver = newEvolver(new MemoryStore(tempDir.toString()));
        String output = """
                OP|DESTROY|id-1|not a real op
                OP|ADD|not-a-number|tags|content
                OP|ADD|0.5|tags|valid content
                TOPIC|x|content
                """;
        List<ConsolidationOp> ops = evolver.parseOperations(output);
        assertEquals(1, ops.size());
        assertEquals("ADD", ops.get(0).type());
    }

    // ==================== 应用与校验 ====================

    @Test
    void danglingTargetIdRejectsWholeRewrite() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEvolver evolver = newEvolver(store);
        MemoryEntry pre = entry("id-1", "existing", MemoryOrigin.AGENT);
        store.appendEntries(List.of(pre));
        String snapshot = store.snapshotHash();

        MemoryEvolver.ConsolidationResult outcome = new MemoryEvolver.ConsolidationResult();
        evolver.applyOperations(
                List.of(new ConsolidationOp("DELETE", List.of("missing-id"), 0, List.of(), "", "reason")),
                List.of(pre), snapshot, outcome);

        assertTrue(outcome.message.contains("rewrite rejected"));
        assertTrue(outcome.message.contains("dangling"));
        // 拒绝后不丢旧记忆
        assertEquals(1, store.getEntries().size());
    }

    @Test
    void duplicateTargetIdRejectsRewrite() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEvolver evolver = newEvolver(store);
        MemoryEntry pre = entry("id-1", "existing", MemoryOrigin.AGENT);
        store.appendEntries(List.of(pre));

        MemoryEvolver.ConsolidationResult outcome = new MemoryEvolver.ConsolidationResult();
        evolver.applyOperations(
                List.of(new ConsolidationOp("DELETE", List.of("id-1"), 0, List.of(), "", "r1"),
                        new ConsolidationOp("REPLACE", List.of("id-1"), 0.5, List.of(), "c", "")),
                List.of(pre), store.snapshotHash(), outcome);

        assertTrue(outcome.message.contains("duplicate target"));
    }

    @Test
    void excessiveLossFractionRejectsRewrite() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEvolver evolver = newEvolver(store);
        List<MemoryEntry> preImage = List.of(
                entry("id-1", "one", MemoryOrigin.AGENT),
                entry("id-2", "two", MemoryOrigin.AGENT),
                entry("id-3", "three", MemoryOrigin.AGENT),
                entry("id-4", "four", MemoryOrigin.AGENT));
        store.appendEntries(preImage);

        // 删除 3/4 = 75% 丢失，超过 25% 上限
        MemoryEvolver.ConsolidationResult outcome = new MemoryEvolver.ConsolidationResult();
        evolver.applyOperations(
                List.of(new ConsolidationOp("DELETE", List.of("id-1"), 0, List.of(), "", "r"),
                        new ConsolidationOp("DELETE", List.of("id-2"), 0, List.of(), "", "r"),
                        new ConsolidationOp("DELETE", List.of("id-3"), 0, List.of(), "", "r")),
                preImage, store.snapshotHash(), outcome);

        assertTrue(outcome.message.contains("validation failed"));
        assertEquals(4, store.getEntries().size());
    }

    @Test
    void validMergeAppliesAndPropagatesTaint() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEvolver evolver = newEvolver(store);
        MemoryEntry trusted = entry("id-1", "fact A", MemoryOrigin.AGENT);
        MemoryEntry untrusted = entry("id-2", "web scraping", MemoryOrigin.UNTRUSTED);
        store.appendEntries(List.of(trusted, untrusted));

        MemoryEvolver.ConsolidationResult outcome = new MemoryEvolver.ConsolidationResult();
        evolver.applyOperations(
                List.of(new ConsolidationOp("MERGE", List.of("id-1", "id-2"), 0.7,
                        List.of("merged"), "merged fact", "")),
                List.of(trusted, untrusted), store.snapshotHash(), outcome);

        assertEquals(1, store.getEntries().size());
        MemoryEntry merged = store.getEntries().get(0);
        assertEquals("merged fact", merged.getContent());
        // 污染传播：引用了 UNTRUSTED 来源 → 结果不可信，不得晋升
        assertEquals(MemoryOrigin.UNTRUSTED, merged.getOrigin());
        assertTrue(memoryPromotionBlocked(store, merged));
    }

    @Test
    void preImageIsPersistedBeforeApply() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEvolver evolver = newEvolver(store);
        MemoryEntry pre = entry("id-1", "existing", MemoryOrigin.AGENT);
        store.appendEntries(List.of(pre));
        String snapshot = store.snapshotHash();

        evolver.applyOperations(
                List.of(new ConsolidationOp("ADD", List.of(), 0.5, List.of("n"), "new entry", "")),
                List.of(pre), snapshot, new MemoryEvolver.ConsolidationResult());

        java.nio.file.Path preImageFile = tempDir.resolve("memory/dreaming/pre-image.json");
        assertTrue(java.nio.file.Files.exists(preImageFile), "应用前必须持久化 pre-image");
    }

    private boolean memoryPromotionBlocked(MemoryStore store, MemoryEntry entry) {
        return !store.evaluatePromotion(entry).accepted();
    }
}
