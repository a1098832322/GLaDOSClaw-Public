package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 团队内 Agent 评分记录。
 * 持久化到 {@code <teamsDir>/<teamId>-ratings.json}。
 */
public class AgentRating {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /** 所有评分条目 */
    public List<RatingEntry> entries = new ArrayList<>();

    public static class RatingEntry {
        public String id;
        public String fromAgentId;   // "captain" / "user" / agentId
        public String fromName;
        public String toAgentId;
        public double score;         // 0-10，保留两位小数
        public String comment;
        public String context;
        /** Frozen score round this entry belongs to; null is a legacy historical entry. */
        public String roundId;
        public long timestamp;

        public RatingEntry() {}

        public RatingEntry(String fromAgentId, String fromName, String toAgentId,
                           double score, String comment, String context) {
            this(fromAgentId, fromName, toAgentId, score, comment, context, null);
        }

        public RatingEntry(String fromAgentId, String fromName, String toAgentId,
                           double score, String comment, String context, String roundId) {
            this.id = UUID.randomUUID().toString().substring(0, 8);
            this.fromAgentId = fromAgentId;
            this.fromName = fromName;
            this.toAgentId = toAgentId;
            this.score = Math.max(0, Math.min(10, round2(score)));
            this.comment = comment;
            this.context = context;
            this.roundId = roundId;
            this.timestamp = System.currentTimeMillis();
        }

        private static double round2(double v) {
            return Math.round(v * 100.0) / 100.0;
        }
    }

    /** 添加一条评分 */
    public void addEntry(String fromId, String fromName, String toId,
                         double score, String comment, String context) {
        addEntry(fromId, fromName, toId, score, comment, context, null);
    }

    public void addEntry(String fromId, String fromName, String toId,
                         double score, String comment, String context, String roundId) {
        entries.add(new RatingEntry(fromId, fromName, toId, score, comment, context, roundId));
    }

    /** 获取指定 agent 收到的所有评分 */
    public List<RatingEntry> getRatingsFor(String agentId) {
        return entries.stream()
                .filter(e -> agentId.equals(e.toAgentId))
                .collect(java.util.stream.Collectors.toList());
    }

    /** 获取指定 agent 收到的平均分，无评分返回 0 */
    public double getAverageFor(String agentId) {
        var list = getRatingsFor(agentId);
        if (list.isEmpty()) return 0;
        double sum = 0;
        for (var e : list) sum += e.score;
        return round2(sum / list.size());
    }

    public List<RatingEntry> getRatingsForRound(String agentId, String roundId) {
        return entries.stream()
                .filter(e -> agentId.equals(e.toAgentId) && java.util.Objects.equals(roundId, e.roundId))
                .collect(java.util.stream.Collectors.toList());
    }

    public double getAverageFor(String agentId, String roundId) {
        List<RatingEntry> list = getRatingsForRound(agentId, roundId);
        if (list.isEmpty()) return 0;
        return round2(list.stream().mapToDouble(entry -> entry.score).average().orElse(0));
    }

    /** 该目标在本轮是否有任何有效评分（用于区分「缺失」与「真实 0 分」）。 */
    public boolean hasRatingFor(String agentId, String roundId) {
        return !getRatingsForRound(agentId, roundId).isEmpty();
    }

    /** 统计来自指定评分方的数量（队长/captain 评分是否已完成） */
    public boolean hasRatingFrom(String fromAgentId) {
        return entries.stream().anyMatch(e -> fromAgentId.equals(e.fromAgentId));
    }

    /** 统计指定评分方对指定 agent 的最新评分 */
    public RatingEntry getLatestFrom(String fromAgentId, String toAgentId) {
        return entries.stream()
                .filter(e -> fromAgentId.equals(e.fromAgentId) && toAgentId.equals(e.toAgentId))
                .reduce((first, second) -> second)
                .orElse(null);
    }

    public RatingEntry getLatestFrom(String fromAgentId, String toAgentId, String roundId) {
        return entries.stream()
                .filter(e -> fromAgentId.equals(e.fromAgentId) && toAgentId.equals(e.toAgentId)
                        && java.util.Objects.equals(roundId, e.roundId))
                .reduce((first, second) -> second)
                .orElse(null);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    // ---- 持久化 ----

    static AgentRating load(File file) {
        if (!file.exists()) return new AgentRating();
        AgentRating rating = AtomicJsonStore.readJsonOrNull(file.toPath(), MAPPER, AgentRating.class);
        return rating != null ? rating : new AgentRating();
    }

    void save(File file) throws IOException {
        AtomicJsonStore.write(file.toPath(), MAPPER.writeValueAsString(this));
    }
}
