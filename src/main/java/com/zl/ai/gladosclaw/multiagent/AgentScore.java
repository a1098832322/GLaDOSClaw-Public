package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Agent 全局得分记录。
 * 持久化到 {@code <workspace>/agent-scores.json}。
 */
public class AgentScore {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public static final double DEFAULT_SCORE = 10.0;

    /** agentId -> ScoreRecord */
    public Map<String, ScoreRecord> scores = new LinkedHashMap<>();

    public static class ScoreRecord {
        /** teamId -> 该团队最终得分 */
        public Map<String, Double> teamScores = new LinkedHashMap<>();
        /** 历史加入团队数量 */
        public int teamCount;
        /** 全局平均得分 */
        public double averageScore = DEFAULT_SCORE;
    }

    /** 获取或创建 agent 的得分记录 */
    public ScoreRecord getOrCreate(String agentId) {
        return scores.computeIfAbsent(agentId, k -> new ScoreRecord());
    }

    /** 获取 agent 平均得分 */
    public double getAverageScore(String agentId) {
        ScoreRecord r = scores.get(agentId);
        return r != null ? r.averageScore : DEFAULT_SCORE;
    }

    /**
     * 结算 agent 在某团队中的最终得分，并重新计算全局平均分。
     */
    public void settleTeamScore(String agentId, String teamId, double score) {
        ScoreRecord r = getOrCreate(agentId);
        r.teamScores.put(teamId, round2(score));
        r.teamCount = r.teamScores.size();
        double sum = 0;
        for (double v : r.teamScores.values()) sum += v;
        r.averageScore = r.teamScores.isEmpty() ? DEFAULT_SCORE : round2(sum / r.teamScores.size());
    }

    /** 获取 agent 在指定团队的得分 */
    public double getTeamScore(String agentId, String teamId) {
        ScoreRecord r = scores.get(agentId);
        if (r == null) return DEFAULT_SCORE;
        return r.teamScores.getOrDefault(teamId, r.averageScore);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    // ---- 持久化 ----

    static AgentScore load(File file) {
        if (!file.exists()) return new AgentScore();
        AgentScore score = AtomicJsonStore.readJsonOrNull(file.toPath(), MAPPER, AgentScore.class);
        return score != null ? score : new AgentScore();
    }

    void save(File file) throws IOException {
        AtomicJsonStore.write(file.toPath(), MAPPER.writeValueAsString(this));
    }
}
