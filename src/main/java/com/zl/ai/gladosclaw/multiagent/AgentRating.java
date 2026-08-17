package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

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
        public long timestamp;

        public RatingEntry() {}

        public RatingEntry(String fromAgentId, String fromName, String toAgentId,
                           double score, String comment, String context) {
            this.id = UUID.randomUUID().toString().substring(0, 8);
            this.fromAgentId = fromAgentId;
            this.fromName = fromName;
            this.toAgentId = toAgentId;
            this.score = Math.max(0, Math.min(10, round2(score)));
            this.comment = comment;
            this.context = context;
            this.timestamp = System.currentTimeMillis();
        }

        private static double round2(double v) {
            return Math.round(v * 100.0) / 100.0;
        }
    }

    /** 添加一条评分 */
    public void addEntry(String fromId, String fromName, String toId,
                         double score, String comment, String context) {
        entries.add(new RatingEntry(fromId, fromName, toId, score, comment, context));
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

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    // ---- 持久化 ----

    static AgentRating load(File file) {
        if (!file.exists()) return new AgentRating();
        try {
            return MAPPER.readValue(file, AgentRating.class);
        } catch (IOException e) {
            return new AgentRating();
        }
    }

    void save(File file) throws IOException {
        file.getParentFile().mkdirs();
        MAPPER.writeValue(file, this);
    }
}
