package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Durable scoring contract for one completed team-work generation. */
public class TeamScoreRound {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public String roundId;
    public String teamId;
    public long generation;
    public List<String> participantIds = new ArrayList<>();
    /** 本轮需要收到「至少一条来自其他成员的有效评分」的目标集合；默认等于 participantIds。 */
    public List<String> targetParticipantIds = new ArrayList<>();
    /** 有评分资格的成员（服务端生成，模型不自猜）。null = 旧 schema 缺字段（回退 participantIds）；
     *  显式空集合 = 有意零资格。 */
    public List<String> eligibleRaterIds;
    /** 已发送评分任务的成员快照。 */
    public List<String> notificationSentTo = new ArrayList<>();
    public long openedAtMs;
    public long deadlineAtMs;
    /** OPEN or SETTLED. A settled round may be explicitly recomputed after user feedback. */
    public String status = "OPEN";
    public long settledAtMs;
    public boolean notificationSent;
    /** COVERAGE / DEADLINE / USER_RECOMPUTE；结算时写入。 */
    public String settlementReason = "";
    public int settlementVersion = 0;
    /** 每成员结算构成（原始分、缺失来源、权重构成），供页面拆分展示（VT-06）。 */
    public java.util.Map<String, ScoreBreakdown> scoreBreakdown = new java.util.LinkedHashMap<>();

    /** 单成员结算构成：最终分 = performance*0.30 + peer*0.30 + authority*0.40。 */
    public static class ScoreBreakdown {
        public double performanceScore;
        public double peerScore;
        /** RATED 或 NEUTRAL_MISSING。 */
        public String peerScoreSource = "";
        public double authorityScore;
        /** RATED 或 NEUTRAL_MISSING。 */
        public String authorityScoreSource = "";
        public double finalScore;
    }

    public boolean isOpen() { return "OPEN".equals(status); }
    public boolean isDue(long now) { return isOpen() && deadlineAtMs > 0 && now >= deadlineAtMs; }

    /** 被评分目标集合：为空时回退到 participantIds（兼容旧回合）。 */
    public List<String> effectiveTargets() {
        if (targetParticipantIds != null && !targetParticipantIds.isEmpty()) return List.copyOf(targetParticipantIds);
        return List.copyOf(participantIds == null ? List.of() : participantIds);
    }

    /** 有评分资格的成员集合：null（旧 schema 缺字段）回退 participantIds；显式空集合保持为空。 */
    public List<String> effectiveRaterIds() {
        if (eligibleRaterIds == null) {
            return List.copyOf(participantIds == null ? List.of() : participantIds);
        }
        return List.copyOf(eligibleRaterIds);
    }

    public void normalizeParticipants() {
        participantIds = new ArrayList<>(new LinkedHashSet<>(participantIds == null ? List.of() : participantIds));
        targetParticipantIds = new ArrayList<>(new LinkedHashSet<>(targetParticipantIds == null ? List.of() : targetParticipantIds));
        // eligibleRaterIds 保留 null（区分旧 schema 缺字段与有意零资格），非 null 才去重。
        if (eligibleRaterIds != null) {
            eligibleRaterIds = new ArrayList<>(new LinkedHashSet<>(eligibleRaterIds));
        }
        notificationSentTo = new ArrayList<>(new LinkedHashSet<>(notificationSentTo == null ? List.of() : notificationSentTo));
    }

    static TeamScoreRound load(File file) {
        if (!file.exists()) return null;
        TeamScoreRound round = AtomicJsonStore.readJsonOrNull(file.toPath(), MAPPER, TeamScoreRound.class);
        if (round != null) round.normalizeParticipants();
        return round;
    }

    void save(File file) throws IOException {
        AtomicJsonStore.write(file.toPath(), MAPPER.writeValueAsString(this));
    }
    /** 面向用户的结算原因文案；日志与接口仍使用原始原因码。 */
    public static String settlementReasonLabel(String reason) {
        if (reason == null) return "已完成结算";
        return switch (reason) {
            case "COVERAGE" -> "评分覆盖条件已满足";
            case "DEADLINE" -> "评分截止时间已到";
            case "USER_RECOMPUTE" -> "用户补充评分后重新计算";
            default -> "已完成结算";
        };
    }

}
