package com.zl.ai.gladosclaw.memory;

import java.time.Duration;
import java.time.Instant;

/**
 * Deterministic promotion gate. Trust and session checks are hard gates;
 * ranking signals are evaluated only after those checks pass.
 */
public final class PromotionGate {
    private final double minScore;
    private final int minRecallCount;
    private final int minUniqueQueries;

    public PromotionGate() {
        this(0.35, 1, 1);
    }

    public PromotionGate(double minScore, int minRecallCount, int minUniqueQueries) {
        this.minScore = Math.max(0.0, Math.min(1.0, minScore));
        this.minRecallCount = Math.max(0, minRecallCount);
        this.minUniqueQueries = Math.max(0, minUniqueQueries);
    }

    public Decision evaluate(MemoryEntry entry) {
        if (entry == null) return Decision.rejected("missing_candidate");
        if (entry.getOrigin() == MemoryOrigin.UNTRUSTED || entry.getOrigin() == MemoryOrigin.SYSTEM) {
            return Decision.rejected("untrusted_or_system_origin");
        }
        if (entry.getSessionKind() != MemorySessionKind.INTERACTIVE) {
            return Decision.rejected("non_interactive_session");
        }
        if (entry.isRecallDerived()) {
            return Decision.rejected("recalled_content");
        }

        // 用户明确确认（需求 §13.3）：可以替代下面的排序证据（召回次数/场景数/评分），
        // 但绝不能替代上面的结构门槛——来源可信度、会话类别与召回派生先判，先否决。
        if (entry.isUserConfirmed()) {
            return Decision.accepted(1.0);
        }

        if (entry.getRecallCount() < minRecallCount) {
            return Decision.rejected("recall_count_below_threshold");
        }
        if (entry.getUniqueQueryCount() < minUniqueQueries) {
            return Decision.rejected("unique_queries_below_threshold");
        }

        double score = score(entry);
        return score >= minScore
                ? Decision.accepted(score)
                : Decision.rejected("score_below_threshold", score);
    }

    /** Six deterministic signals from data already maintained by MemoryEntry. */
    public double score(MemoryEntry entry) {
        double relevance = clamp(entry.getRelevanceScore());
        double frequency = clamp(entry.getRecallCount() / 10.0);
        double diversity = clamp(entry.getUniqueQueryCount() / 5.0);
        double recency = recency(entry.getLastRecalledAt());
        double consolidation = clamp(entry.getConsolidationCount() / 3.0);
        double richness = clamp(entry.getTags() == null ? 0.0 : entry.getTags().size() / 5.0);
        return relevance * 0.30
                + frequency * 0.24
                + diversity * 0.15
                + recency * 0.15
                + consolidation * 0.10
                + richness * 0.06;
    }

    private double recency(Instant recalledAt) {
        if (recalledAt == null) return 0.0;
        long ageDays = Math.max(0, Duration.between(recalledAt, Instant.now()).toDays());
        return 1.0 / (1.0 + ageDays / 30.0);
    }

    private static double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    public record Decision(boolean accepted, double score, String reason) {
        static Decision accepted(double score) { return new Decision(true, score, "accepted"); }
        static Decision rejected(String reason) { return new Decision(false, 0.0, reason); }
        static Decision rejected(String reason, double score) { return new Decision(false, score, reason); }
    }
}
