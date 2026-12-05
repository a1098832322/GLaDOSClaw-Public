package com.zl.ai.gladosclaw.memory;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.SecretRedactor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 影子晋升评估（需求 §5.2 L2 / §5.3 影子评估阶段 / §11 后续门禁）。
 *
 * <p>对每个候选回答「若按当前策略会怎样」并记录理由，<b>但不写入任何长期记忆</b>。
 * 真实自动晋升按需求 §11 在影子评估与安全审查完成前不得启用，因此本类刻意：
 * <ul>
 *   <li>只读 {@link MemoryStore} 的快照，不引用 {@code promoteEntries} /
 *       {@code boundContentByIds} / {@code rebuildIndexNow} / {@code archiveEntries}
 *       或 {@code indexDirty} 中的任何一个；</li>
 *   <li>唯一的写操作是向 {@link ShadowAuditStore} 追加审计行——那是
 *       {@code memory/dreaming/} 下的独立文件，不参与 {@code snapshotHash()}；</li>
 *   <li>不持有 CAS 窗口，因此不可能与整合路径互相覆盖。</li>
 * </ul>
 *
 * <p>候选来源是 {@link MemoryStore#getPromotionCandidates()}，它已经执行了
 * {@link PromotionGate} 的全部硬门槛（来源可信度、会话类别、召回派生、未拒绝、未晋升）。
 * 本类在其之上再判敏感、冲突、稳定性证据、评分与规模上限。</p>
 */
public final class ShadowEvaluator {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.shadow");

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * 与现有长期记忆判为冲突的相似度阈值。
     *
     * <p>取 0.6 而不是更松/更紧的值：词元 Jaccard 对长度敏感，同一主题换一个取值
     * （如「浅色主题」对「深色主题」）实测约 0.69，用 0.7 会漏判。影子阶段的漏判与误判
     * 代价不对称——误判只会多请用户确认一次（{@code NEEDS_CONFIRMATION} 永不写入），
     * 漏判则会让互相矛盾的两条长期记忆静默共存，因此宁可偏敏感（§5.4）。</p>
     */
    static final double CONFLICT_SIMILARITY = 0.6;

    /** 单次评估的候选上限，避免大库把一次整理拖长。 */
    static final int MAX_EVALUATED = 200;

    /** 影子决策。 */
    public enum ShadowDecision {
        /** 全部规则通过：按当前策略会被自动晋升。 */
        WOULD_PROMOTE,
        /** 证据或评分不足：继续留在短期观察。 */
        KEEP_OBSERVING,
        /** 敏感内容或与现有长期记忆冲突：需要用户确认，绝不自动。 */
        NEEDS_CONFIRMATION,
        /** 触达规模/长度上限：本轮不做，等下一轮或由用户处理。 */
        BLOCKED
    }

    private final MemoryStore store;
    private final DreamingConfig.Automation automation;
    private final ShadowAuditStore audit;

    public ShadowEvaluator(MemoryStore store, DreamingConfig.Automation automation,
                           ShadowAuditStore audit) {
        this.store = store;
        this.automation = automation == null ? new DreamingConfig.Automation() : automation;
        this.audit = audit;
    }

    /** 单条候选的评估结果，同时用于审计记录与 API 展示。 */
    public record Evaluation(String entryId, ShadowDecision decision, String reason, double score,
                             Map<String, Double> scoreComponents, List<String> gatesPassed,
                             List<String> redactedKinds, List<String> conflictingEntryIds,
                             double conflictSimilarity, List<String> sessionKeys,
                             String contentHash, String contentPreview, int contentChars) {
    }

    /**
     * 评估当前候选并写入审计，返回本轮结果摘要。
     *
     * <p>从不写入记忆。异常只会记录日志，不影响调用方的整理流程（§8.2.8：不谎报成功，
     * 也不把影子失败升级成整理失败）。</p>
     */
    public Map<String, Object> evaluateAndRecord() {
        Map<String, Object> summary = new LinkedHashMap<>();
        List<Evaluation> evaluations = new ArrayList<>();
        try {
            evaluations = evaluate();
        } catch (RuntimeException e) {
            logger.warn("Shadow evaluation failed; memory state untouched", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }

        int wouldPromote = 0;
        int keepObserving = 0;
        int needsConfirmation = 0;
        int blocked = 0;
        for (Evaluation evaluation : evaluations) {
            switch (evaluation.decision()) {
                case WOULD_PROMOTE -> wouldPromote++;
                case KEEP_OBSERVING -> keepObserving++;
                case NEEDS_CONFIRMATION -> needsConfirmation++;
                case BLOCKED -> blocked++;
            }
            writeAudit(evaluation);
        }

        summary.put("evaluated", evaluations.size());
        summary.put("wouldPromote", wouldPromote);
        summary.put("keepObserving", keepObserving);
        summary.put("needsConfirmation", needsConfirmation);
        summary.put("blocked", blocked);
        summary.put("strategyVersion", automation.fingerprint());
        return summary;
    }

    /** 只评估不落盘，供测试与按需预览使用。 */
    public List<Evaluation> evaluate() {
        List<MemoryEntry> candidates = store.getPromotionCandidates();
        if (candidates.isEmpty()) return List.of();

        List<MemoryEntry> longTerm = store.getLongTermEntries();
        List<Evaluation> results = new ArrayList<>();
        // 按日上限：审计里最近 24 小时已经"会晋升"的条数计入额度
        long wouldPromoteLastDay = countRecentWouldPromote();
        int wouldPromoteThisRun = 0;

        for (MemoryEntry entry : candidates) {
            if (results.size() >= MAX_EVALUATED) break;
            Evaluation evaluation = evaluateOne(entry, longTerm, wouldPromoteLastDay, wouldPromoteThisRun);
            if (evaluation.decision() == ShadowDecision.WOULD_PROMOTE) {
                wouldPromoteThisRun++;
            }
            results.add(evaluation);
        }
        return results;
    }

    private Evaluation evaluateOne(MemoryEntry entry, List<MemoryEntry> longTerm,
                                   long wouldPromoteLastDay, int wouldPromoteThisRun) {
        String content = entry.getContent() == null ? "" : entry.getContent();
        List<String> gatesPassed = new ArrayList<>();
        gatesPassed.add("promotion_gate");   // 来源/会话类别/召回派生/未拒绝/未晋升
        Map<String, Double> components = scoreComponents(entry);
        double score = score(entry);
        List<String> sessionKeys = sessionKeys(entry);

        ShadowDecision decision;
        String reason;

        // 1) 敏感内容：命中即需确认，绝不自动（§6.3 fail-closed）
        List<String> redactedKinds = new ArrayList<>();
        boolean sensitive = detectSensitive(content, redactedKinds);
        if (sensitive) {
            decision = ShadowDecision.NEEDS_CONFIRMATION;
            reason = "sensitive_content";
        } else {
            // 2) 与现有长期记忆冲突：不得静默覆盖旧值（§5.4）
            // maxSimilarity 只把达到阈值的目标收进 conflicts，因此判空即可
            List<String> conflicts = new ArrayList<>();
            double similarity = maxSimilarity(content, longTerm, conflicts);
            if (!conflicts.isEmpty()) {
                return build(entry, ShadowDecision.NEEDS_CONFIRMATION, "conflict_with_long_term",
                        score, components, gatesPassed, redactedKinds, conflicts, similarity,
                        sessionKeys, content);
            }
            // 3) 规模与长度上限
            if (content.length() > automation.getMaxContentChars()) {
                decision = ShadowDecision.BLOCKED;
                reason = "content_too_long";
            } else if (wouldPromoteLastDay + wouldPromoteThisRun >= automation.getMaxPromotionsPerDay()) {
                decision = ShadowDecision.BLOCKED;
                reason = "daily_promotion_cap_reached";
            } else if (wouldPromoteThisRun >= automation.getMaxPromotionsPerRun()) {
                decision = ShadowDecision.BLOCKED;
                reason = "run_promotion_cap_reached";
            } else if (!hasStabilityEvidence(entry)) {
                // 4) 稳定性证据：复现次数、场景多样性、时间跨度或用户明确要求
                decision = ShadowDecision.KEEP_OBSERVING;
                reason = "insufficient_stability_evidence";
            } else if (entry.isUserConfirmed()) {
                // 用户明确要求记住：与 PromotionGate 的短路一致——它可以替代排序证据
                // （召回次数/场景数/评分），否则影子与真实门槛会分叉。
                // 注意敏感、冲突与规模上限已在前面的分支判过，用户意图不能绕过它们。
                decision = ShadowDecision.WOULD_PROMOTE;
                reason = "user_requested";
                gatesPassed.add("not_sensitive");
                gatesPassed.add("no_conflict");
                gatesPassed.add("user_requested");
            } else if (score < automation.getMinScore()) {
                // 5) 评分门槛
                decision = ShadowDecision.KEEP_OBSERVING;
                reason = "score_below_threshold";
            } else {
                decision = ShadowDecision.WOULD_PROMOTE;
                reason = "meets_automation_policy";
                gatesPassed.add("not_sensitive");
                gatesPassed.add("no_conflict");
                gatesPassed.add("stable_evidence");
                gatesPassed.add("score_above_threshold");
            }
            return build(entry, decision, reason, score, components, gatesPassed, redactedKinds,
                    conflicts, similarity, sessionKeys, content);
        }

        return build(entry, decision, reason, score, components, gatesPassed, redactedKinds,
                List.of(), 0.0, sessionKeys, content);
    }

    private Evaluation build(MemoryEntry entry, ShadowDecision decision, String reason, double score,
                             Map<String, Double> components, List<String> gatesPassed,
                             List<String> redactedKinds, List<String> conflicts, double similarity,
                             List<String> sessionKeys, String content) {
        return new Evaluation(entry.getId(), decision, reason, score, components,
                List.copyOf(gatesPassed), List.copyOf(redactedKinds), List.copyOf(conflicts),
                similarity, sessionKeys, sha256(content), preview(content), content.length());
    }

    /**
     * 稳定性证据：用户明确要求记住（视为满足，§5.1 第三层），否则需要召回次数、
     * 场景多样性与时间跨度同时达标。
     */
    private boolean hasStabilityEvidence(MemoryEntry entry) {
        if (entry.isUserConfirmed()) return true;
        if (entry.getRecallCount() < automation.getMinRecallCount()) return false;
        if (entry.getUniqueQueryCount() < automation.getMinUniqueQueries()) return false;
        Instant from = entry.getCreatedAt();
        Instant to = entry.getLastRecalledAt() == null ? entry.getLastAccessedAt() : entry.getLastRecalledAt();
        if (from == null || to == null) return automation.getMinStabilityDays() <= 0;
        return Duration.between(from, to).toDays() >= automation.getMinStabilityDays();
    }

    /** 复用 {@link PromotionGate} 的评分口径，保证影子与真实门槛不会分叉。 */
    private double score(MemoryEntry entry) {
        return new PromotionGate().score(entry);
    }

    /** 六项评分组成，便于审计解释"为什么是分"（§5.7）。 */
    private Map<String, Double> scoreComponents(MemoryEntry entry) {
        Map<String, Double> components = new LinkedHashMap<>();
        components.put("relevance", clamp(entry.getRelevanceScore()));
        components.put("frequency", clamp(entry.getRecallCount() / 10.0));
        components.put("diversity", clamp(entry.getUniqueQueryCount() / 5.0));
        components.put("recency", recency(entry.getLastRecalledAt()));
        components.put("consolidation", clamp(entry.getConsolidationCount() / 3.0));
        components.put("richness", clamp(entry.getTags() == null ? 0.0 : entry.getTags().size() / 5.0));
        return components;
    }

    private double recency(Instant recalledAt) {
        if (recalledAt == null) return 0.0;
        long ageDays = Math.max(0, Duration.between(recalledAt, Instant.now()).toDays());
        return 1.0 / (1.0 + ageDays / 30.0);
    }

    private static double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    /** 敏感内容判定：脱敏会改动它，或脱敏后仍像凭据，都算敏感（fail-closed）。 */
    private boolean detectSensitive(String content, List<String> redactedKinds) {
        if (content.isBlank()) return false;
        SecretRedactor.Redaction redaction = SecretRedactor.redactWithReport(content);
        redactedKinds.addAll(redaction.redactedKinds());
        if (redaction.changed()) return true;
        return SecretRedactor.stillLooksSensitive(content);
    }

    /**
     * 与现有长期记忆的最大相似度（确定性词元 Jaccard）。
     *
     * <p>只做确定性文本比较，不调用模型：冲突判定必须可解释、可复现。相似的条目 id
     * 收进 {@code conflicts}，供用户按组决策（§5.4）。</p>
     */
    private double maxSimilarity(String content, List<MemoryEntry> longTerm, List<String> conflicts) {
        Set<String> tokens = tokens(content);
        if (tokens.isEmpty()) return 0.0;
        double max = 0.0;
        for (MemoryEntry existing : longTerm) {
            String other = existing.getContent() == null ? "" : existing.getContent();
            if (other.equals(content)) continue;   // 完全相同不是冲突
            Set<String> otherTokens = tokens(other);
            if (otherTokens.isEmpty()) continue;
            double similarity = jaccard(tokens, otherTokens);
            if (similarity >= CONFLICT_SIMILARITY) {
                conflicts.add(existing.getId());
                max = Math.max(max, similarity);
            }
        }
        return max;
    }

    private static double jaccard(Set<String> left, Set<String> right) {
        Set<String> intersection = new LinkedHashSet<>(left);
        intersection.retainAll(right);
        Set<String> union = new LinkedHashSet<>(left);
        union.addAll(right);
        return union.isEmpty() ? 0.0 : (double) intersection.size() / union.size();
    }

    /**
     * 词元切分：英文/数字按词，中文按二元字组。
     *
     * <p>不引入分词依赖——冲突检测只需要稳定的近似相似度。</p>
     */
    private static Set<String> tokens(String content) {
        Set<String> tokens = new LinkedHashSet<>();
        if (content == null) return tokens;
        String normalized = content.toLowerCase(Locale.ROOT).trim();
        StringBuilder latin = new StringBuilder();
        List<Character> cjk = new ArrayList<>();
        for (char ch : normalized.toCharArray()) {
            if (Character.isLetterOrDigit(ch) && ch < 128) {
                latin.append(ch);
            } else {
                if (latin.length() > 0) {
                    tokens.add(latin.toString());
                    latin.setLength(0);
                }
                if (Character.isIdeographic(ch)) {
                    cjk.add(ch);
                }
            }
        }
        if (latin.length() > 0) tokens.add(latin.toString());
        for (int i = 0; i + 1 < cjk.size(); i++) {
            tokens.add("" + cjk.get(i) + cjk.get(i + 1));
        }
        if (cjk.size() == 1) tokens.add(String.valueOf(cjk.get(0)));
        return tokens;
    }

    private List<String> sessionKeys(MemoryEntry entry) {
        List<String> keys = new ArrayList<>();
        if (entry.getTags() == null) return keys;
        for (String tag : entry.getTags()) {
            if (tag != null && tag.startsWith("session_key:")) {
                keys.add(tag.substring("session_key:".length()));
            }
        }
        return keys;
    }

    private long countRecentWouldPromote() {
        if (audit == null) return 0;
        try {
            long since = Instant.now().minus(Duration.ofDays(1)).toEpochMilli();
            long count = 0;
            for (ObjectNode record : audit.recent(ShadowAuditStore.MAX_RECORDS)) {
                if (record.path("recordedAtMs").asLong(0) >= since
                        && ShadowDecision.WOULD_PROMOTE.name().equals(record.path("decision").asText(""))) {
                    count++;
                }
            }
            return count;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** 审计字段按 §5.7 逐项落地；永不写入记忆原文。 */
    private void writeAudit(Evaluation evaluation) {
        if (audit == null) return;
        try {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("schemaVersion", 1);
            node.put("recordedAt", Instant.now().toString());
            node.put("recordedAtMs", Instant.now().toEpochMilli());
            node.put("entryId", evaluation.entryId());
            node.put("operator", "auto:shadow");
            node.put("strategyVersion", automation.fingerprint());
            node.put("decision", evaluation.decision().name());
            node.put("reason", evaluation.reason());
            node.put("score", evaluation.score());
            ObjectNode components = node.putObject("scoreComponents");
            evaluation.scoreComponents().forEach(components::put);
            ObjectNode thresholds = node.putObject("thresholds");
            automation.thresholds().forEach((key, value) -> {
                if (value instanceof Integer i) {
                    thresholds.put(key, i.intValue());
                } else if (value instanceof Number n) {
                    thresholds.put(key, n.doubleValue());
                } else {
                    thresholds.put(key, String.valueOf(value));
                }
            });
            var gates = node.putArray("gatesPassed");
            evaluation.gatesPassed().forEach(gates::add);
            var kinds = node.putArray("sensitiveKinds");
            evaluation.redactedKinds().forEach(kinds::add);
            ObjectNode conflict = node.putObject("conflict");
            conflict.put("checked", true);
            conflict.put("similarity", evaluation.conflictSimilarity());
            var conflictIds = conflict.putArray("conflictingEntryIds");
            evaluation.conflictingEntryIds().forEach(conflictIds::add);
            var sessions = node.putArray("sessionKeys");
            evaluation.sessionKeys().forEach(sessions::add);
            node.put("contentHash", evaluation.contentHash());
            node.put("contentPreview", evaluation.contentPreview());
            node.put("contentChars", evaluation.contentChars());
            node.put("rollbackStatus", "not_applicable");
            audit.record(node);
        } catch (RuntimeException e) {
            logger.warn("Failed to build shadow audit record", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** 脱敏且限长的预览，绝不落原文（§5.7 / §6.3）。 */
    private static String preview(String content) {
        if (content == null || content.isBlank()) return "";
        String redacted = SecretRedactor.redact(content);
        if (SecretRedactor.stillLooksSensitive(redacted)) {
            return SecretRedactor.placeholderFor(content);
        }
        return redacted.length() <= ShadowAuditStore.PREVIEW_CHARS
                ? redacted : redacted.substring(0, ShadowAuditStore.PREVIEW_CHARS) + "…";
    }

    static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            return "";
        }
    }
}
