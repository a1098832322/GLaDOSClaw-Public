package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N-06/N-07：手动晋升的真实结果状态、服务端版本锁与晋升片段 token 约束。
 */
class MemoryPromotionStatusTest {
    @TempDir
    Path tempDir;

    private MemoryStore store;

    @AfterEach
    void releaseCoordinator() {
        MemoryEvolutionCoordinator.end(tempDir.toString());
    }

    private MemoryEvolver newEvolver(int maxSnippetTokens) {
        store = new MemoryStore(tempDir.toString());
        DreamingConfig.Deep deep = new DreamingConfig.Deep();
        if (maxSnippetTokens > 0) deep.setMaxPromotedSnippetTokens(maxSnippetTokens);
        return new MemoryEvolver(store, null, "test-model", null, deep);
    }

    /** 满足晋升门槛的候选：AGENT/INTERACTIVE、recallCount=10、5 个独立查询、5 个标签。 */
    private MemoryEntry addCandidate(String content) {
        MemoryEntry entry = new MemoryEntry(content, 0.8, List.of("t1", "t2", "t3", "t4", "t5"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.setRecallCount(10);
        entry.setRecallQueryKeys(java.util.Set.of("q1", "q2", "q3", "q4", "q5"));
        store.appendEntries(List.of(entry));
        return entry;
    }

    @Test
    void emptyStoreReportsNoCandidates() {
        MemoryEvolver evolver = newEvolver(0);
        MemoryEvolver.PromotionResult result = evolver.promoteCandidates(20, true, "");
        assertEquals(MemoryEvolver.PromotionStatus.NO_CANDIDATES, result.status());
        assertTrue(result.candidates().isEmpty());
    }

    @Test
    void previewWithoutApplyNeverMarksPromoted() {
        MemoryEvolver evolver = newEvolver(0);
        MemoryEntry entry = addCandidate("preview only");
        MemoryEvolver.PromotionResult result = evolver.promoteCandidates(20, false, "");
        assertEquals(MemoryEvolver.PromotionStatus.PREVIEW_ONLY, result.status());
        assertEquals(1, result.candidates().size());
        assertFalse(entry.isPromoted(), "预览不得写入晋升标记");
    }

    @Test
    void applyWithMatchingFingerprintMarksPromoted() {
        MemoryEvolver evolver = newEvolver(0);
        MemoryEntry entry = addCandidate("applied fact");
        String fingerprint = evolver.candidateFingerprint(store.getPromotionCandidates());
        MemoryEvolver.PromotionResult result = evolver.promoteCandidates(20, true, fingerprint);
        assertEquals(MemoryEvolver.PromotionStatus.APPLIED, result.status());
        assertTrue(entry.isPromoted());
    }

    @Test
    void staleFingerprintReturnsCandidatesChangedWithZeroWrites() {
        MemoryEvolver evolver = newEvolver(0);
        MemoryEntry entry = addCandidate("changed meanwhile");
        String fingerprint = evolver.candidateFingerprint(store.getPromotionCandidates());
        // 预览之后候选内容发生变化（此处直接改内存内容模拟另一个会话的写入）。
        entry.setContent(entry.getContent() + "（追加）");
        MemoryEvolver.PromotionResult result = evolver.promoteCandidates(20, true, fingerprint);
        assertEquals(MemoryEvolver.PromotionStatus.CANDIDATES_CHANGED, result.status());
        assertFalse(entry.isPromoted(), "指纹不匹配必须零写入");
    }

    @Test
    void busyCoordinatorReturnsSkippedBusyWithoutWrites() {
        MemoryEvolver evolver = newEvolver(0);
        MemoryEntry entry = addCandidate("busy case");
        String fingerprint = evolver.candidateFingerprint(store.getPromotionCandidates());
        assertTrue(MemoryEvolutionCoordinator.tryBegin(tempDir.toString()), "测试自身持有协调器");
        try {
            MemoryEvolver.PromotionResult result = evolver.promoteCandidates(20, true, fingerprint);
            assertEquals(MemoryEvolver.PromotionStatus.SKIPPED_BUSY, result.status());
            assertFalse(entry.isPromoted(), "忙碌时零写入");
        } finally {
            MemoryEvolutionCoordinator.end(tempDir.toString());
        }
    }

    @Test
    void fingerprintMatchesFrontendAlgorithm() {
        MemoryEvolver evolver = newEvolver(0);
        MemoryEntry first = addCandidate("第一条记忆内容");
        MemoryEntry second = addCandidate("second memory entry");
        String expected = java.util.stream.Stream.of(first, second)
                .map(entry -> String.join("\u001f",
                        entry.getId(),
                        entry.getContent(),
                        String.valueOf(entry.getImportance())))
                .sorted()
                .collect(Collectors.joining("\u001e"));
        // 指纹必须跨时间稳定：两次计算（含毫秒漂移）结果一致。
        String firstPass = evolver.candidateFingerprint(store.getPromotionCandidates());
        assertEquals(expected, firstPass);
        assertEquals(firstPass, evolver.candidateFingerprint(store.getPromotionCandidates()));
    }

    @Test
    void tinyTokenBoundTruncatesPromotedContent() {
        MemoryEvolver evolver = newEvolver(10); // 10 tokens ≈ 40 UTF-16 code units
        String longContent = "重要记忆内容需要被完整保留。".repeat(6) + "english tail content";
        MemoryEntry entry = addCandidate(longContent);
        String fingerprint = evolver.candidateFingerprint(store.getPromotionCandidates());
        MemoryEvolver.PromotionResult result = evolver.promoteCandidates(20, true, fingerprint);
        assertEquals(MemoryEvolver.PromotionStatus.APPLIED, result.status());
        assertTrue(entry.isPromoted());
        assertTrue(entry.getContent().length() <= 10 * 4 + 3,
                () -> "晋升内容应被截断，实际长度 " + entry.getContent().length());
        assertTrue(entry.getContent().endsWith("..."));
        // 持久化内容同样被约束（刷新后保持）
        MemoryStore reloaded = new MemoryStore(tempDir.toString());
        MemoryEntry persisted = reloaded.getEntries().stream()
                .filter(e -> e.getId().equals(entry.getId())).findFirst().orElseThrow();
        assertEquals(entry.getContent(), persisted.getContent());
    }

    @Test
    void defaultBoundKeepsShortContentIntact() {
        MemoryEvolver evolver = newEvolver(0); // 默认 160 tokens ≈ 640 chars
        String shortContent = "短内容不需要截断。";
        MemoryEntry entry = addCandidate(shortContent);
        String fingerprint = evolver.candidateFingerprint(store.getPromotionCandidates());
        assertEquals(MemoryEvolver.PromotionStatus.APPLIED, evolver.promoteCandidates(20, true, fingerprint).status());
        assertEquals(shortContent, entry.getContent());
    }

    @Test
    void writeFailureRecordsFailedHistoryInsteadOfSuccess() throws Exception {
        MemoryEvolver evolver = newEvolver(0);
        MemoryEntry entry = addCandidate("write failure case");
        MemoryStore spyStore = org.mockito.Mockito.spy(store);
        org.mockito.Mockito.doThrow(new IllegalStateException("disk exploded"))
                .when(spyStore).promoteEntries(org.mockito.ArgumentMatchers.anyList());
        MemoryEvolver failingEvolver = new MemoryEvolver(spyStore, null, "test-model", null, null);
        String fingerprint = evolver.candidateFingerprint(store.getPromotionCandidates());
        final MemoryEvolver.PromotionResult[] unexpected = {null};
        try {
            unexpected[0] = failingEvolver.promoteCandidates(20, true, fingerprint);
        } catch (IllegalStateException expected) {
            // 写入失败按异常向上抛出：期望路径
        }
        assertFalse(unexpected[0] != null,
                () -> "应抛出写入异常而不是返回 " + (unexpected[0] == null ? "" : unexpected[0].status()));
        assertFalse(entry.isPromoted(), "写入失败不得留下晋升标记");
        // runHistory 必须记录 failed 而非 success（N-06：finally 假 success 缺陷）。
        String history = Files.readString(Path.of(tempDir.toString(), "memory", "dreaming", "run-history.jsonl"));
        assertTrue(history.contains("\"status\":\"failed\""), history);
        assertFalse(history.contains("\"status\":\"success\""), history);
    }
}
