package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** File boundary for versioned team engineering plans. */
public final class EngineeringPlanStore {
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final Path teamsDir;

    public EngineeringPlanStore(String teamsDir) { this.teamsDir = Path.of(teamsDir).toAbsolutePath().normalize(); }

    public synchronized EngineeringPlan load(String teamId) {
        Path path = path(teamId);
        EngineeringPlan plan = AtomicJsonStore.readJsonOrNull(path, MAPPER, EngineeringPlan.class);
        if (plan != null && plan.planId == null) plan.planId = teamId + "-plan";
        return plan;
    }

    public synchronized EngineeringPlan save(String teamId, EngineeringPlan plan) throws IOException {
        if (plan == null) throw new IllegalArgumentException("plan is required");
        if (!plan.validate().isEmpty()) throw new IllegalArgumentException(String.join("; ", plan.validate()));
        Path path = path(teamId);
        Files.createDirectories(teamsDir);
        AtomicJsonStore.write(path, MAPPER.writeValueAsString(plan));
        return plan;
    }

    private Path path(String teamId) {
        // 与 WebUtils.SAFE_ID_PATTERN 保持一致：团队 ID 允许中文，
        // 否则中文团队在 teamToJson → load 处会让整个团队列表返回 400。
        if (!com.zl.ai.gladosclaw.web.WebUtils.isValidIdentifier(teamId)) throw new IllegalArgumentException("非法 teamId");
        Path path = teamsDir.resolve(teamId + "-plan.json").normalize();
        if (!path.startsWith(teamsDir)) throw new IllegalArgumentException("计划路径越界");
        return path;
    }
}
