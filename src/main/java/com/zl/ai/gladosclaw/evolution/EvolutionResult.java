package com.zl.ai.gladosclaw.evolution;

import java.util.Map;

/**
 * 记忆整理（梦境/进化）一次运行的结构化结果。
 *
 * <p>DR-05：统一返回结构化 {@link Status} 与各相位计数，替代"写日记即成功"的
 * 粗糙判断。调度器、普通进化入口、手动入口与状态 API 均消费同一结果，
 * 保证日志、状态与页面一致。</p>
 */
public record EvolutionResult(
        Status status,
        boolean fullEvolutionRan,
        int deduped,
        int candidates,
        int topicsWritten,
        int replaced,
        int appendedFallback,
        String message,
        Map<String, Long> phaseDurationsMs) {

    public enum Status {
        /** 三相位全部成功且应用了整合。 */
        SUCCESS,
        /** 冷却已过但自上次处理水位以来没有新增证据。 */
        NO_CHANGES,
        /** 冷却/退避中，本轮未运行全量整合。 */
        SKIPPED_COOLDOWN,
        /** 同一工作空间已有整合任务在跑，本轮跳过。 */
        SKIPPED_BUSY,
        /** 全量整合运行但没有任何候选通过晋升门槛。 */
        NO_CANDIDATES,
        /** 部分相位失败但非全败。 */
        PARTIAL_FAILURE,
        /** LLM/整合失败。 */
        FAILED,
        /** Provider 未配置，无法运行。 */
        NO_PROVIDER
    }

    public static EvolutionResult success(int deduped, int candidates, int topicsWritten,
                                          int replaced, int appendedFallback, String message,
                                          Map<String, Long> phaseDurationsMs) {
        return new EvolutionResult(Status.SUCCESS, true, deduped, candidates, topicsWritten,
                replaced, appendedFallback, message, phaseDurationsMs);
    }

    public static EvolutionResult noChanges(String message) {
        return new EvolutionResult(Status.NO_CHANGES, false, 0, 0, 0, 0, 0, message, Map.of());
    }

    public static EvolutionResult skippedCooldown(String message) {
        return new EvolutionResult(Status.SKIPPED_COOLDOWN, false, 0, 0, 0, 0, 0, message, Map.of());
    }

    public static EvolutionResult skippedBusy() {
        return new EvolutionResult(Status.SKIPPED_BUSY, false, 0, 0, 0, 0, 0,
                "another evolution run already in flight for this workspace", Map.of());
    }

    public static EvolutionResult noCandidates(String message) {
        return new EvolutionResult(Status.NO_CANDIDATES, true, 0, 0, 0, 0, 0, message, Map.of());
    }

    public static EvolutionResult partialFailure(String message, Map<String, Long> phaseDurationsMs) {
        return new EvolutionResult(Status.PARTIAL_FAILURE, true, 0, 0, 0, 0, 0, message, phaseDurationsMs);
    }

    public static EvolutionResult failed(String message) {
        return new EvolutionResult(Status.FAILED, true, 0, 0, 0, 0, 0, message, Map.of());
    }

    public static EvolutionResult noProvider() {
        return new EvolutionResult(Status.NO_PROVIDER, false, 0, 0, 0, 0, 0,
                "LLM provider is not configured", Map.of());
    }
}
