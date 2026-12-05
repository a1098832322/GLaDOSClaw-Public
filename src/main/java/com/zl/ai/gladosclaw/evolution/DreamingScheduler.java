package com.zl.ai.gladosclaw.evolution;

import com.cronutils.model.Cron;
import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.model.time.ExecutionTime;
import com.cronutils.parser.CronParser;
import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.memory.MemoryEvolver;
import com.zl.ai.gladosclaw.memory.RunHistoryStore;

import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 梦境 sweep 的唯一托管调度器（FR-DR-R09 / DR-02 / DR-05）。
 *
 * <p>按 {@code dreaming.frequency}（5 段 UNIX cron）触发一次完整 sweep；
 * Gateway 内只创建一个实例。每次运行通过 {@link EvolutionRunAccess} 实时解析
 * 当前 Provider 代的 {@link MemoryEvolver}（DR-02：模型热重载不再留下失联旧实例），
 * 并把真实 {@link EvolutionResult} 作为最近运行结果持久化（DR-05：重排下一次
 * 不再用 "scheduled" 覆盖上次结果）。</p>
 */
public class DreamingScheduler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("dreaming.scheduler");
    private static final CronParser CRON_PARSER =
            new CronParser(CronDefinitionBuilder.instanceDefinitionFor(CronType.UNIX));

    private final EvolutionRunAccess evolverAccess;
    private final String workspace;
    private final ScheduledExecutorService executor;
    private final AtomicBoolean sweepInFlight = new AtomicBoolean(false);
    private final RunHistoryStore runHistory;
    /**
     * 对话日记服务工厂（需求 §5.6 自动触发）。
     *
     * <p>用工厂而不是实例：模型热重载会重建 Provider，日记服务必须每次取当前代。
     * 为 {@code null} 时表示未接入日记（单元测试与纯记忆整理场景）。</p>
     */
    private final java.util.function.Supplier<com.zl.ai.gladosclaw.memory.diary.DailyDiaryService> diaryFactory;
    /**
     * 按 actor 构建日记服务的工厂（需求 §13.6）。
     *
     * <p>团队模式下自动日记要为每个用户各生成一份，必须能拿到"这个用户的"日记服务；
     * 为 {@code null} 时退化为不区分用户的单次生成（单元测试与单用户部署）。</p>
     */
    private final java.util.function.Function<String,
            com.zl.ai.gladosclaw.memory.diary.DailyDiaryService> scopedDiaryFactory;
    /**
     * 团队用户列表（需求 §13.6）。
     *
     * <p>调度器只持有 {@link DreamingConfig}，看不到全局团队配置；自动日记要按用户
     * 各生成一份，因此由 Gateway 注入这个只读视图。为空表示单用户部署。</p>
     */
    private final java.util.function.Supplier<java.util.List<String>> diaryActors;

    private volatile DreamingConfig config;
    private volatile ScheduledFuture<?> scheduledFuture;
    private volatile long lastRunAtMs;
    private volatile String lastRunStatus = "never_run";
    private volatile String schedulingState = "never_started";
    private volatile long lastSuccessAtMs;
    private volatile long nextScheduledAtMs;

    public DreamingScheduler(EvolutionRunAccess evolverAccess, DreamingConfig config, String workspace) {
        this(evolverAccess, config, workspace, null);
    }

    public DreamingScheduler(EvolutionRunAccess evolverAccess, DreamingConfig config, String workspace,
                             java.util.function.Supplier<com.zl.ai.gladosclaw.memory.diary.DailyDiaryService> diaryFactory) {
        this(evolverAccess, config, workspace, diaryFactory, null, null);
    }

    public DreamingScheduler(EvolutionRunAccess evolverAccess, DreamingConfig config, String workspace,
                             java.util.function.Supplier<com.zl.ai.gladosclaw.memory.diary.DailyDiaryService> diaryFactory,
                             java.util.function.Function<String,
                                     com.zl.ai.gladosclaw.memory.diary.DailyDiaryService> scopedDiaryFactory,
                             java.util.function.Supplier<java.util.List<String>> diaryActors) {
        this.evolverAccess = evolverAccess;
        this.config = config == null ? new DreamingConfig() : config;
        this.workspace = workspace;
        this.diaryFactory = diaryFactory;
        this.scopedDiaryFactory = scopedDiaryFactory;
        this.diaryActors = diaryActors;
        this.runHistory = new RunHistoryStore(workspace);
        this.executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "dreaming-scheduler");
            thread.setDaemon(true);
            return thread;
        });
        DreamingState persisted = DreamingState.load(workspace);
        this.lastRunAtMs = persisted.getLastRunAtMs();
        this.lastRunStatus = persisted.getLastRunStatus();
        this.schedulingState = persisted.getSchedulingState();
        this.lastSuccessAtMs = persisted.getLastSuccessAtMs();
        this.nextScheduledAtMs = persisted.getNextScheduledAtMs();
    }

    /** 启用托管调度；禁用（dreaming.enabled=false）时确保没有任何排程。 */
    public synchronized void start() {
        stop();
        if (config == null || !config.isEnabled()) {
            logger.info("Dreaming disabled; no managed sweep scheduled", Map.of());
            schedulingState = "disabled";
            persistState();
            return;
        }
        long initialDelayMs = Math.max(1_000L, nextRunDelayMs());
        // 单次调度：sweep 完成后在 finally 中重排下一次，保证"恰好一个托管任务"
        scheduledFuture = executor.schedule(this::runSweepSafely, initialDelayMs, TimeUnit.MILLISECONDS);
        nextScheduledAtMs = System.currentTimeMillis() + initialDelayMs;
        schedulingState = "scheduled";
        logger.info("Dreaming sweep scheduled", Map.of(
                "frequency", config.getFrequency(),
                "next_run_at_ms", nextScheduledAtMs));
        persistState();
    }

    public synchronized void stop() {
        if (scheduledFuture != null) {
            scheduledFuture.cancel(false);
            scheduledFuture = null;
        }
        nextScheduledAtMs = 0;
        schedulingState = "stopped";
        persistState();
    }

    /** 配置热更新：frequency/enabled 变化时重排而不重复创建。 */
    public synchronized void refreshConfig(DreamingConfig newConfig) {
        this.config = newConfig == null ? new DreamingConfig() : newConfig;
        // 调用方可能就地修改了同一个 DreamingConfig 实例，无法再通过 old/new
        // 字段比较发现变化。因此每次刷新都显式 stop/start，确保 disabled 清理
        // 旧任务，重新启用也一定登记下一次计划。
        start();
    }

    /** 执行一次完整 sweep（供调度与手动触发）。同一时刻最多一个 sweep。 */
    public void runSweepSafely() {
        if (config == null || !config.isEnabled()) {
            synchronized (this) {
                if (scheduledFuture != null) {
                    scheduledFuture.cancel(false);
                    scheduledFuture = null;
                }
                nextScheduledAtMs = 0;
                schedulingState = "disabled";
                persistState();
            }
            return;
        }
        if (!sweepInFlight.compareAndSet(false, true)) {
            logger.info("Dreaming sweep already in flight; skipping", Map.of());
            return;
        }
        long startedAt = System.currentTimeMillis();
        try {
            EvolutionResult result = evolverAccess.withEvolutionRun(ev -> {
                MemoryEvolver evolver = ev.memoryEvolver();
                return evolver == null ? null : evolver.evolve();
            });
            lastRunAtMs = startedAt;
            if (result != null && result.status() == EvolutionResult.Status.SUCCESS) {
                lastSuccessAtMs = startedAt;
            }
            lastRunStatus = result == null ? "no_provider" : result.status().name().toLowerCase();
            runHistory.record("dreaming-scheduler", lastRunStatus, startedAt,
                    System.currentTimeMillis(),
                    result == null ? "provider not configured" : result.message(),
                    counts(result));
            logger.info("Dreaming sweep finished", Map.of(
                    "status", lastRunStatus,
                    "run_id", "see run-history.jsonl"));
        } catch (Exception e) {
            lastRunStatus = "failed";
            logger.error("Dreaming sweep failed", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            runHistory.record("dreaming-scheduler", "failed", startedAt,
                    System.currentTimeMillis(),
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
                    Map.of());
        } finally {
            sweepInFlight.set(false);
            runDailyDiarySafely();
            persistState();
            start(); // 重排下一次准点触发（内部 stop 会取消已完成的 future）
        }
    }

    /**
     * 自动生成前一自然日的对话日记（需求 §5.6）。
     *
     * <p>在 sweep 之后执行：此时整合协调器已释放，日记生成可以正常取得工作空间锁。
     * 失败只记日志，不影响梦境整理本身的运行结果。</p>
     *
     * <p>团队模式下按每个已知用户各生成一份（需求 §13.6）：日记按用户隔离存储，
     * 后台链路没有 HTTP actor，因此必须显式枚举团队用户，否则自动生成只会落到
     * 一个无主的作用域里。没有已知用户（单用户部署）时保持原有的单次生成。</p>
     */
    private void runDailyDiarySafely() {
        if (diaryFactory == null && scopedDiaryFactory == null) return;
        if (config.getDiary() != null && !config.getDiary().isAutoGenerate()) {
            logger.info("Automatic daily diary generation disabled by config", Map.of());
            return;
        }
        try {
            for (String actor : automaticDiaryActors()) {
                com.zl.ai.gladosclaw.memory.diary.DailyDiaryService service =
                        actor == null ? diaryFactory.get() : scopedDiaryFactory.apply(actor);
                if (service == null) continue;
                var outcome = service.generate(service.previousDay(), false, actor);
                logger.info("Automatic daily diary generation finished", Map.of(
                        "status", outcome.status().name(),
                        "actor", actor == null ? "" : actor));
            }
        } catch (Exception e) {
            logger.warn("Automatic daily diary generation failed", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** 自动日记的目标用户；含 null 表示"不区分用户"的单用户部署。 */
    private java.util.List<String> automaticDiaryActors() {
        if (scopedDiaryFactory == null || diaryActors == null) {
            return java.util.Collections.singletonList(null);
        }
        java.util.List<String> actors = diaryActors.get();
        if (actors == null || actors.isEmpty()) {
            return java.util.Collections.singletonList(null);
        }
        return actors.stream()
                .filter(name -> name != null && !name.isBlank())
                .sorted()
                .toList();
    }

    private long nextRunDelayMs() {
        long next = nextCronExecutionMs();
        return Math.max(0, next - System.currentTimeMillis());
    }

    /** 由 cron 表达式计算下一次执行时间（毫秒，纯计算，非已登记任务）。 */
    private long nextCronExecutionMs() {
        try {
            Cron cron = CRON_PARSER.parse(config.getFrequency());
            ZoneId zone = resolveZone();
            ExecutionTime executionTime = ExecutionTime.forCron(cron);
            ZonedDateTime now = ZonedDateTime.now(zone);
            Duration untilNext = executionTime.timeToNextExecution(now).orElse(Duration.ofHours(1));
            return System.currentTimeMillis() + Math.max(1_000L, untilNext.toMillis());
        } catch (IllegalArgumentException e) {
            logger.warn("Invalid dreaming frequency; defaulting to 1h retry", Map.of(
                    "frequency", String.valueOf(config.getFrequency())));
            return System.currentTimeMillis() + 60 * 60_000L;
        }
    }

    /** MX-10：配置了 dreaming.timezone 时按该时区计算下一次，否则用系统时区。 */
    private ZoneId resolveZone() {
        String tz = config == null ? null : config.getTimezone();
        if (tz != null && !tz.isBlank()) {
            try {
                return ZoneId.of(tz);
            } catch (Exception ignored) {
                // 无效时区回退系统时区（保存路径已校验，这里只兜底）
            }
        }
        return ZoneId.systemDefault();
    }

    /** 已登记任务的真实计划执行时间；未排程时按 cron 计算展示。 */
    public long nextRunAtMs() {
        if (nextScheduledAtMs > 0) return nextScheduledAtMs;
        return nextCronExecutionMs();
    }

    /** 真实调度/相位状态快照（status --deep 与 Dreams UI 使用）。 */
    public Map<String, Object> statusSnapshot() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("enabled", config != null && config.isEnabled());
        status.put("frequency", config == null ? null : config.getFrequency());
        status.put("schedulingState", schedulingState);
        status.put("nextRunAtMs", config != null && config.isEnabled() ? nextRunAtMs() : null);
        status.put("lastRunAtMs", lastRunAtMs == 0 ? null : lastRunAtMs);
        status.put("lastRunStatus", lastRunStatus);
        status.put("lastSuccessAtMs", lastSuccessAtMs == 0 ? null : lastSuccessAtMs);
        status.put("sweepInFlight", sweepInFlight.get());
        Map<String, Object> evolverStatus = evolverAccess.withEvolutionRun(ev -> {
            MemoryEvolver evolver = ev.memoryEvolver();
            return evolver == null ? null : evolver.statusSnapshot();
        });
        if (evolverStatus == null) evolverStatus = Map.of();
        status.put("phase", Map.of(
                "light", "implemented",
                "rem", "implemented",
                "deep", String.valueOf(evolverStatus.getOrDefault("lastRunStatus", "never_run"))));
        status.put("evolver", evolverStatus);
        return status;
    }

    // ==================== 持久化（FR-X-R02 版本化 / DR-05 分离调度与结果） ====================

    private void persistState() {
        DreamingState state = new DreamingState();
        state.setLastRunAtMs(lastRunAtMs);
        state.setLastRunStatus(lastRunStatus);
        state.setUpdatedAt(java.time.Instant.now().toString());
        state.setSchedulingState(schedulingState);
        state.setLastSuccessAtMs(lastSuccessAtMs);
        state.setNextScheduledAtMs(nextScheduledAtMs);
        state.save(workspace);
    }

    private static Map<String, Long> counts(EvolutionResult result) {
        if (result == null) return Map.of();
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("deduped", (long) result.deduped());
        counts.put("candidates", (long) result.candidates());
        counts.put("topicsWritten", (long) result.topicsWritten());
        counts.put("replaced", (long) result.replaced());
        counts.put("appendedFallback", (long) result.appendedFallback());
        return counts;
    }
}
