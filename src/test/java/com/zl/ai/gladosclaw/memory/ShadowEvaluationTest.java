package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 需求 §5.2 L2 / §5.3 影子评估 / §8.2.1 / §8.2.4 / §8.2.6 / §8.2.7 / §11。
 *
 * <p>核心不变式：<b>影子评估绝不写入长期记忆</b>。本类既断言决策正确性，
 * 也用字节级比对证明记忆文件与晋升状态在评估前后完全未变。</p>
 */
class ShadowEvaluationTest {

    @TempDir
    Path tempDir;

    private MemoryStore store;

    private DreamingConfig.Automation automation() {
        DreamingConfig.Automation automation = new DreamingConfig.Automation();
        // 用保守档，但把稳定性跨度放宽到 0 天，便于构造"证据充足"的条目
        automation.setMinStabilityDays(0);
        return automation;
    }

    private MemoryStore newStore() {
        store = new MemoryStore(tempDir.toString());
        return store;
    }

    /** 证据充足的候选：AGENT/INTERACTIVE、召回次数、场景数、时间跨度都达标。 */
    private MemoryEntry stableCandidate(String content) {
        MemoryEntry entry = new MemoryEntry(content, 0.9, List.of("t1", "t2", "t3", "t4", "t5"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.setRecallCount(10);
        entry.setRecallQueryKeys(new java.util.LinkedHashSet<>(List.of("q1", "q2", "q3", "q4", "q5")));
        entry.setCreatedAt(Instant.now().minus(30, ChronoUnit.DAYS));
        entry.setLastRecalledAt(Instant.now());
        entry.setRelevanceScore(1.0);
        return entry;
    }

    private ShadowEvaluator evaluator(ShadowAuditStore audit) {
        return new ShadowEvaluator(store, automation(), audit);
    }

    private ShadowEvaluator.Evaluation evaluateSingle(MemoryEntry entry) {
        if (store == null) newStore();
        store.appendEntries(List.of(entry));
        List<ShadowEvaluator.Evaluation> results = evaluator(null).evaluate();
        return results.stream().filter(e -> e.entryId().equals(entry.getId())).findFirst().orElseThrow();
    }

    @Test
    void stableEvidenceMeetsPolicy() {
        ShadowEvaluator.Evaluation evaluation = evaluateSingle(stableCandidate("稳定的偏好事实"));

        assertEquals(ShadowEvaluator.ShadowDecision.WOULD_PROMOTE, evaluation.decision(),
                "证据与评分都达标时应判会晋升，理由：" + evaluation.reason());
        assertTrue(evaluation.gatesPassed().contains("promotion_gate"));
        assertTrue(evaluation.gatesPassed().contains("score_above_threshold"));
        assertTrue(evaluation.score() >= 0.75, "评分 " + evaluation.score());
    }

    @Test
    void insufficientEvidenceKeepsObserving() {
        MemoryEntry entry = stableCandidate("证据不足的事实");
        entry.setRecallCount(1);
        entry.setRecallQueryKeys(new java.util.LinkedHashSet<>(List.of("q1")));

        ShadowEvaluator.Evaluation evaluation = evaluateSingle(entry);

        assertEquals(ShadowEvaluator.ShadowDecision.KEEP_OBSERVING, evaluation.decision());
        assertEquals("insufficient_stability_evidence", evaluation.reason());
    }

    @Test
    void lowScoreKeepsObserving() {
        // 需要一条"过了 PromotionGate（≥0.35）但没过自动化门槛（<0.75）"的条目
        MemoryEntry entry = stableCandidate("评分不足的事实");
        entry.setRelevanceScore(0.5);
        entry.setRecallCount(5);
        entry.setRecallQueryKeys(new java.util.LinkedHashSet<>(List.of("q1", "q2", "q3")));

        ShadowEvaluator.Evaluation evaluation = evaluateSingle(entry);

        assertTrue(evaluation.score() >= 0.35, "该夹具必须能通过 PromotionGate：" + evaluation.score());
        assertTrue(evaluation.score() < 0.75, "该夹具必须低于自动化门槛：" + evaluation.score());
        assertEquals(ShadowEvaluator.ShadowDecision.KEEP_OBSERVING, evaluation.decision());
        assertEquals("score_below_threshold", evaluation.reason());
    }

    @Test
    void userConfirmedMemorySatisfiesStabilityEvidence() {
        MemoryEntry entry = stableCandidate("用户明确要求记住");
        entry.setRecallCount(0);
        entry.setRecallQueryKeys(new java.util.LinkedHashSet<>());
        entry.setUserConfirmed(true);
        entry.setRelevanceScore(1.0);

        ShadowEvaluator.Evaluation evaluation = evaluateSingle(entry);

        assertEquals(ShadowEvaluator.ShadowDecision.WOULD_PROMOTE, evaluation.decision(),
                "用户明确要求记住应作为独立稳定性证据（§5.1 第三层），理由：" + evaluation.reason());
    }

    @Test
    void sensitiveContentRequiresConfirmation() {
        ShadowEvaluator.Evaluation evaluation = evaluateSingle(
                stableCandidate("我的密钥是 sk-abcdefghijklmnopqrstuvwxyz012345，记住它"));

        assertEquals(ShadowEvaluator.ShadowDecision.NEEDS_CONFIRMATION, evaluation.decision(),
                "凭据形状的内容绝不能自动晋升（§6.3 fail-closed）");
        assertEquals("sensitive_content", evaluation.reason());
        assertFalse(evaluation.redactedKinds().isEmpty(), "应记录脱敏命中的类别");
    }

    @Test
    void conflictWithExistingLongTermMemoryRequiresConfirmation() {
        // 先放一条已晋升的长期记忆
        MemoryEntry existing = stableCandidate("用户偏好使用浅色主题界面");
        newStore().appendEntries(List.of(existing));
        store.promoteEntries(List.of(existing));

        // 内容高度重叠但不同：不得静默自动覆盖（§5.4 / §8.2.7）
        ShadowEvaluator.Evaluation evaluation = evaluateSingle(
                stableCandidate("用户偏好使用深色主题界面"));

        assertEquals(ShadowEvaluator.ShadowDecision.NEEDS_CONFIRMATION, evaluation.decision(),
                "与现有长期记忆冲突时应请用户决策");
        assertEquals("conflict_with_long_term", evaluation.reason());
        assertFalse(evaluation.conflictingEntryIds().isEmpty());
        assertTrue(evaluation.conflictSimilarity() >= ShadowEvaluator.CONFLICT_SIMILARITY);
    }

    @Test
    void contentOverLimitIsBlocked() {
        DreamingConfig.Automation tight = automation();
        tight.setMaxContentChars(DreamingConfig.Automation.MAX_CONTENT_CHARS_LOWER);
        store = new MemoryStore(tempDir.toString());
        MemoryEntry entry = stableCandidate("很长的内容".repeat(80));
        store.appendEntries(List.of(entry));

        List<ShadowEvaluator.Evaluation> results =
                new ShadowEvaluator(store, tight, null).evaluate();

        ShadowEvaluator.Evaluation evaluation = results.stream()
                .filter(e -> e.entryId().equals(entry.getId())).findFirst().orElseThrow();
        assertEquals(ShadowEvaluator.ShadowDecision.BLOCKED, evaluation.decision());
        assertEquals("content_too_long", evaluation.reason());
    }

    @Test
    void perRunCapBlocksExcessCandidates() {
        DreamingConfig.Automation tight = automation();
        tight.setMaxPromotionsPerRun(1);
        store = new MemoryStore(tempDir.toString());
        store.appendEntries(List.of(
                stableCandidate("第一条稳定事实"),
                stableCandidate("第二条稳定事实")));

        List<ShadowEvaluator.Evaluation> results =
                new ShadowEvaluator(store, tight, null).evaluate();

        long wouldPromote = results.stream()
                .filter(e -> e.decision() == ShadowEvaluator.ShadowDecision.WOULD_PROMOTE).count();
        long blocked = results.stream()
                .filter(e -> e.decision() == ShadowEvaluator.ShadowDecision.BLOCKED).count();
        assertEquals(1, wouldPromote, "单次上限为 1 时只能有一条会晋升");
        assertEquals(1, blocked);
        assertTrue(results.stream().anyMatch(e -> "run_promotion_cap_reached".equals(e.reason())));
    }

    @Test
    void structuralGateFailuresNeverReachTheEvaluator() {
        newStore();
        MemoryEntry untrusted = new MemoryEntry("来自不可信来源", 0.9, List.of("x"),
                "channel_import", MemoryOrigin.UNTRUSTED, MemorySessionKind.INTERACTIVE);
        MemoryEntry system = new MemoryEntry("系统生成内容", 0.9, List.of("x"),
                "heartbeat", MemoryOrigin.SYSTEM, MemorySessionKind.INTERACTIVE);
        MemoryEntry cron = new MemoryEntry("定时任务产出", 0.9, List.of("x"),
                "cron", MemoryOrigin.AGENT, MemorySessionKind.CRON);
        MemoryEntry recallDerived = new MemoryEntry("由召回内容派生", 0.9, List.of("x"),
                "recall", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        recallDerived.setRecallDerived(true);
        store.appendEntries(List.of(untrusted, system, cron, recallDerived));

        List<ShadowEvaluator.Evaluation> results = evaluator(null).evaluate();

        assertTrue(results.isEmpty(),
                "硬门槛不通过的条目不得进入评估，更不得被判会晋升（§8.2.6）");
    }

    @Test
    void evaluationNeverWritesMemoryOrPromotesAnything() throws Exception {
        newStore();
        MemoryEntry entry = stableCandidate("稳定事实不应被影子写入");
        store.appendEntries(List.of(entry));

        Path memoriesFile = Path.of(tempDir.toString(), "memory", "MEMORIES.json");
        Path indexFile = Path.of(tempDir.toString(), "memory", "MEMORY.md");
        String hashBefore = store.snapshotHash();
        byte[] memoriesBefore = Files.readAllBytes(memoriesFile);
        String indexBefore = Files.exists(indexFile) ? Files.readString(indexFile) : "";

        Map<String, Object> summary = evaluator(new ShadowAuditStore(tempDir.toString()))
                .evaluateAndRecord();

        assertEquals(1, summary.get("wouldPromote"), "该条目按策略会晋升");
        // 关键不变式：判定"会晋升"但没有发生任何写入
        assertFalse(entry.isPromoted(), "影子评估绝不能真的晋升条目");
        assertTrue(store.getLongTermEntries().isEmpty());
        assertEquals(hashBefore, store.snapshotHash(), "快照哈希不得变化（不参与 CAS）");
        assertArrayEquals(memoriesBefore, Files.readAllBytes(memoriesFile), "MEMORIES.json 不得变化");        assertEquals(indexBefore, Files.exists(indexFile) ? Files.readString(indexFile) : "",
                "MEMORY.md 不得变化");
    }

    @Test
    void auditRecordsCarryExplainabilityFieldsAndBoundPreview() throws Exception {
        newStore();
        MemoryEntry entry = stableCandidate("审计记录应可解释");
        store.appendEntries(List.of(entry));
        ShadowAuditStore audit = new ShadowAuditStore(tempDir.toString());

        evaluator(audit).evaluateAndRecord();

        List<com.fasterxml.jackson.databind.node.ObjectNode> records = audit.recent(10);
        assertEquals(1, records.size());
        var record = records.get(0);
        assertEquals("auto:shadow", record.path("operator").asText());
        assertEquals("WOULD_PROMOTE", record.path("decision").asText());
        assertEquals(entry.getId(), record.path("entryId").asText());
        assertFalse(record.path("strategyVersion").asText().isBlank(), "必须记录策略版本");
        assertFalse(record.path("contentHash").asText().isBlank(), "必须记录内容哈希");
        assertTrue(record.has("scoreComponents"), "必须记录评分组成");
        assertTrue(record.has("thresholds"), "必须记录当时阈值");
        assertTrue(record.has("gatesPassed"), "必须记录通过的门槛");
        assertTrue(record.has("conflict"), "必须记录冲突检查结果");
        assertEquals("not_applicable", record.path("rollbackStatus").asText());
        // §5.7：预览是"可安全展示的摘要"，必须有界（非敏感内容可保留，敏感内容见下一个用例）
        assertTrue(record.path("contentPreview").asText().length() <= ShadowAuditStore.PREVIEW_CHARS,
                "预览必须限长");
        assertEquals(entry.getContent().length(), record.path("contentChars").asInt(),
                "必须记录原始长度，便于解释为什么被截断");
    }

    @Test
    void auditPreviewIsBoundedForLongContent() throws Exception {
        newStore();
        store.appendEntries(List.of(stableCandidate("长内容".repeat(200))));
        ShadowAuditStore audit = new ShadowAuditStore(tempDir.toString());

        evaluator(audit).evaluateAndRecord();

        var record = audit.recent(1).get(0);
        assertTrue(record.path("contentPreview").asText().length() <= ShadowAuditStore.PREVIEW_CHARS + 1,
                "长内容预览必须截断");
        assertTrue(record.path("contentPreview").asText().endsWith("…"), "截断应可识别");
    }

    @Test
    void auditRedactsSensitiveContentInPreview() throws Exception {
        newStore();
        store.appendEntries(List.of(
                stableCandidate("我的密钥是 sk-abcdefghijklmnopqrstuvwxyz012345")));
        ShadowAuditStore audit = new ShadowAuditStore(tempDir.toString());

        evaluator(audit).evaluateAndRecord();

        String raw = Files.readString(audit.file());
        assertFalse(raw.contains("sk-abcdefghijklmnopqrstuvwxyz012345"),
                "审计预览必须脱敏：" + raw);
    }

    @Test
    void corruptAuditLinesDoNotBlockLaterRecords() throws Exception {
        newStore();
        ShadowAuditStore audit = new ShadowAuditStore(tempDir.toString());

        // 先制造一行损坏内容，模拟半截写入
        Files.createDirectories(audit.file().getParent());
        Files.writeString(audit.file(), "not-json\n");
        store.appendEntries(List.of(stableCandidate("损坏行之后的记录")));

        evaluator(audit).evaluateAndRecord();

        assertTrue(audit.recent(10).size() >= 1, "损坏行不应阻断后续审计");
        assertTrue(audit.countSince(0) >= 1);
    }

    @Test
    void shadowDisabledByOffMode() {
        DreamingConfig.Automation off = new DreamingConfig.Automation();
        off.setMode(DreamingConfig.Automation.MODE_OFF);

        assertFalse(off.shadowEnabled(), "off 模式不评估");
    }
}
