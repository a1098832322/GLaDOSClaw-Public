package com.zl.ai.gladosclaw.evolution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 记忆整理（梦境/进化）运行状态的持久化快照（DR-04）。
 *
 * <p>替代 {@code MemoryEvolver} 的实例内存字段 {@code lastEvolutionTimeMs /
 * entryCountAtLastEvolution}：模型热重载重建 {@code MemoryEvolver} 时，
 * 冷却、水位与失败退避不再丢失，重启/换代不会重复整合或重置预算。</p>
 *
 * <p>字段语义：</p>
 * <ul>
 *   <li>{@code processedWatermarkMs}：最近一次成功全量整合已处理到的证据水位
 *       （该时刻之前创建的条目视为已处理）；只由 SUCCESS 推进。</li>
 *   <li>{@code nextAllowedAtMs}：下次允许全量整合的时间（有界退避：SUCCESS 24h，
 *       NO_CHANGES/NO_CANDIDATES 1h，FAILED 2^n 小时 cap 8h）。</li>
 *   <li>{@code lastSoulRunAtMs / lastProfileRunAtMs}：灵魂/画像各自冷却时间，
 *       供换代重建后的实例恢复冷却。</li>
 * </ul>
 */
public record EvolutionRunState(
        long lastAttemptAtMs,
        long lastSuccessAtMs,
        long nextAllowedAtMs,
        long processedWatermarkMs,
        String lastStatus,
        String lastMessage,
        int consecutiveFailures,
        long lastSoulRunAtMs,
        long lastProfileRunAtMs) {

    public static final int SCHEMA_VERSION = 1;
    public static final long SUCCESS_BACKOFF_MS = 24 * 60 * 60 * 1000L;
    public static final long SHORT_BACKOFF_MS = 60 * 60 * 1000L;
    public static final long MAX_FAILURE_BACKOFF_MS = 8 * 60 * 60 * 1000L;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.evolver");

    public static Path stateFile(String workspace) {
        return Paths.get(workspace, "memory", "dreaming", "evolution-state.json");
    }

    public static EvolutionRunState empty() {
        return new EvolutionRunState(0L, 0L, 0L, 0L, "never_run", "", 0, 0L, 0L);
    }

    /** 读取状态；文件缺失/损坏时返回默认（never_run）。 */
    public static EvolutionRunState load(String workspace) {
        try {
            Path file = stateFile(workspace);
            if (!java.nio.file.Files.exists(file)) return empty();
            var read = AtomicJsonStore.readVersioned(file, MAPPER, SCHEMA_VERSION, EvolutionRunState.class);
            return read.data() == null ? empty() : read.data();
        } catch (Exception e) {
            logger.warn("Failed to load evolution run state; using defaults", java.util.Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return empty();
        }
    }

    /** 原子写入状态；失败仅记日志（不阻塞进化本身）。 */
    public void save(String workspace) {
        try {
            AtomicJsonStore.writeVersioned(stateFile(workspace), MAPPER, SCHEMA_VERSION, this);
        } catch (Exception e) {
            logger.warn("Failed to persist evolution run state", java.util.Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** 是否已过冷却/退避期，允许运行全量整合。 */
    public boolean canRunNow() {
        return System.currentTimeMillis() >= nextAllowedAtMs;
    }

    /** 自上次已处理水位以来新增的记忆条目数（零候选/失败不推进水位）。 */
    public long countEntriesSinceWatermark(MemoryStore store) {
        if (store == null) return 0;
        long watermark = processedWatermarkMs;
        return store.getEntries().stream()
                .filter(entry -> evidenceTimestamp(entry) > watermark)
                .count();
    }

    /** Old entries become new evidence when deterministic recall adds a signal. */
    private static long evidenceTimestamp(com.zl.ai.gladosclaw.memory.MemoryEntry entry) {
        long created = entry.getCreatedAt() == null ? 0 : entry.getCreatedAt().toEpochMilli();
        long recalled = entry.getLastRecalledAt() == null ? 0 : entry.getLastRecalledAt().toEpochMilli();
        return Math.max(created, recalled);
    }

    // ==================== 状态迁移（不可变） ====================

    public EvolutionRunState withAttempt(long now) {
        return new EvolutionRunState(now, lastSuccessAtMs, nextAllowedAtMs, processedWatermarkMs,
                lastStatus, lastMessage, consecutiveFailures, lastSoulRunAtMs, lastProfileRunAtMs);
    }

    /** 成功：24h 冷却、重置连续失败、推进水位到当前时刻。 */
    public EvolutionRunState withSuccess(long now, String status, String message) {
        return new EvolutionRunState(now, now, now + SUCCESS_BACKOFF_MS, now,
                status, message, 0, lastSoulRunAtMs, lastProfileRunAtMs);
    }

    /** 失败：2^n 小时退避（cap 8h），不推进水位。 */
    public EvolutionRunState withFailure(long now, String status, String message) {
        int nextFailures = consecutiveFailures + 1;
        return new EvolutionRunState(now, lastSuccessAtMs, now + failureBackoffMillis(nextFailures),
                processedWatermarkMs, status, message, nextFailures, lastSoulRunAtMs, lastProfileRunAtMs);
    }

    /** 短退避（NO_CHANGES/NO_CANDIDATES）：1h，不推进水位，不增加连续失败。 */
    public EvolutionRunState withShortBackoff(long now, String status, String message) {
        return new EvolutionRunState(now, lastSuccessAtMs, now + SHORT_BACKOFF_MS,
                processedWatermarkMs, status, message, consecutiveFailures,
                lastSoulRunAtMs, lastProfileRunAtMs);
    }

    /** 冷却中跳过：不推进水位，nextAllowedAtMs 保持未来值。 */
    public EvolutionRunState withSkipped(long now, String status, String message) {
        return new EvolutionRunState(now, lastSuccessAtMs, nextAllowedAtMs,
                processedWatermarkMs, status, message, consecutiveFailures,
                lastSoulRunAtMs, lastProfileRunAtMs);
    }

    public EvolutionRunState withSoulRun(long now) {
        return new EvolutionRunState(lastAttemptAtMs, lastSuccessAtMs, nextAllowedAtMs,
                processedWatermarkMs, lastStatus, lastMessage, consecutiveFailures,
                now, lastProfileRunAtMs);
    }

    public EvolutionRunState withProfileRun(long now) {
        return new EvolutionRunState(lastAttemptAtMs, lastSuccessAtMs, nextAllowedAtMs,
                processedWatermarkMs, lastStatus, lastMessage, consecutiveFailures,
                lastSoulRunAtMs, now);
    }

    private static long failureBackoffMillis(int consecutiveFailures) {
        long hours = 1L << Math.min(consecutiveFailures, 3); // 2^1..2^3，cap 8h
        return Math.min(hours * 60 * 60 * 1000L, MAX_FAILURE_BACKOFF_MS);
    }

    // ==================== 灵魂/画像切片更新（进程内串行化） ====================

    /** 记录灵魂进化成功时刻（进程内读-改-写串行化，单网关场景足够）。 */
    public static synchronized void updateSoulRun(String workspace) {
        EvolutionRunState current = load(workspace);
        current.withSoulRun(System.currentTimeMillis()).save(workspace);
    }

    /** 记录用户画像更新成功时刻。 */
    public static synchronized void updateProfileRun(String workspace) {
        EvolutionRunState current = load(workspace);
        current.withProfileRun(System.currentTimeMillis()).save(workspace);
    }

}
