package com.zl.ai.gladosclaw.evolution;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import lombok.Getter;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 进化调度器 - 独立于 AI 主动检查的周期性自我反思与进化。
 * <p>
 * 与 {@code HeartbeatService} 解耦：本调度器<b>只</b>调用非 Dreaming 的进化周期
 * （反馈适配、Prompt 优化、Reflection 2.0、会话清理），<b>不负责常规记忆整理，也不进行任何对话或团队交互</b>。
 * 因此在团队协作模式下也完全安全，不会触发 agent 之间互相聊天浪费 token。
 * </p>
 * <p>
 * DR-06：改为单次自重排调度，{@link #setIntervalMinutes(long)} 会取消并重排唯一
 * future（执行中则等本轮结束后按新值重排）；下次运行时间持久化，重启后有界补偿
 * （错过不无限补跑，最多尽快运行一次后恢复固定间隔）。
 * </p>
 */
public class EvolutionScheduler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("evolution");

    /** 停机错过执行后的补偿延迟：尽快运行一次，避免长时间空转。 */
    static final long CATCH_UP_DELAY_MS = 5_000L;

    /** 进化周期回调（通常为 {@code agentRuntime::runEvolutionCycle}） */
    private final Runnable onCycle;

    /** 工作空间（用于持久化运行时间）；可为空表示不持久化 */
    private final String workspace;

    /** 可控时钟（毫秒），测试可注入以便不真实等待。 */
    private final LongSupplier clock;

    /** 进化执行间隔（分钟），volatile 支持运行时动态调整 */
    private volatile long intervalMinutes;

    /** 服务是否启用 */
    @Getter
    private volatile boolean enabled;

    /** 运行状态标志 */
    @Getter
    private volatile boolean running;

    /** 是否有周期正在执行（用于 setIntervalMinutes 的生效时机） */
    private volatile boolean cycleInFlight;

    @Getter
    private volatile long lastRunAtMs;
    @Getter
    private volatile long nextRunAtMs;
    @Getter
    private volatile String lastStatus = "never_run";

    /** 可重入锁，保证线程安全的启动/停止/重排 */
    private final ReentrantLock lock = new ReentrantLock();

    /** 调度线程 */
    private ScheduledExecutorService scheduler;

    /** 唯一待执行的 future */
    private volatile ScheduledFuture<?> future;

    /**
     * @param onCycle         进化周期回调
     * @param intervalMinutes 执行间隔（分钟），至少 1
     * @param enabled         是否启用
     */
    public EvolutionScheduler(Runnable onCycle, long intervalMinutes, boolean enabled) {
        this(onCycle, intervalMinutes, enabled, null, System::currentTimeMillis);
    }

    /**
     * @param workspace 工作空间路径（用于持久化运行时间；null 表示不持久化）
     * @param clock     毫秒时钟，测试可注入
     */
    public EvolutionScheduler(Runnable onCycle, long intervalMinutes, boolean enabled,
                              String workspace, LongSupplier clock) {
        this.onCycle = onCycle;
        this.intervalMinutes = Math.max(1, intervalMinutes);
        this.enabled = enabled;
        this.workspace = workspace;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        EvolutionSchedulerState persisted = EvolutionSchedulerState.load(workspace);
        this.lastRunAtMs = persisted.getLastRunAtMs();
        this.nextRunAtMs = persisted.getNextRunAtMs();
        this.lastStatus = persisted.getLastStatus();
    }

    /**
     * 动态更新进化间隔（分钟）。运行中且当前无周期在执行时立即取消并重排；
     * 若正有周期在执行，则本轮结束后按新值重排。
     */
    public void setIntervalMinutes(long intervalMinutes) {
        if (intervalMinutes <= 0) return;
        lock.lock();
        try {
            long old = this.intervalMinutes;
            this.intervalMinutes = intervalMinutes;
            logger.info("Evolution interval updated", Map.of(
                    "old_minutes", old, "new_minutes", intervalMinutes));
            if (running && !cycleInFlight && scheduler != null && !scheduler.isShutdown()) {
                reschedule(intervalMinutes);
            }
        } finally {
            lock.unlock();
        }
    }

    /** 动态启用进化调度器（配合 {@link #setIntervalMinutes} 实现配置实时生效）。 */
    public void enable() {
        this.enabled = true;
        start();
    }

    /** 动态停用进化调度器。 */
    public void disable() {
        this.enabled = false;
        stop();
    }

    /**
     * 启动进化调度。首次延迟按持久化的下次运行时间计算：若已过期则尽快补偿一次
     * （有界，不无限补跑），否则等到计划时间。
     */
    public void start() {
        lock.lock();
        try {
            if (running) return;
            if (!enabled) {
                logger.info("Evolution scheduler not started (disabled)");
                return;
            }

            running = true;
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "evolution-scheduler");
                t.setDaemon(true);
                return t;
            });
            long delay = firstRunDelayMs();
            nextRunAtMs = clock.getAsLong() + delay;
            future = scheduler.schedule(this::runCycleAndReschedule, delay, TimeUnit.MILLISECONDS);
            persistState();

            logger.info("Evolution scheduler started", Map.of(
                    "interval_minutes", intervalMinutes, "first_delay_ms", delay));
        } finally {
            lock.unlock();
        }
    }

    /**
     * 首次运行延迟：从未运行 → 一个完整间隔；已过期 → 尽快补偿一次；未到期 → 剩余时间。
     */
    private long firstRunDelayMs() {
        long intervalMs = intervalMinutes * 60_000L;
        // A crash can occur after the next run was persisted but before lastRunAtMs
        // is updated. Prefer that durable reservation so restart does not postpone
        // or duplicate the already scheduled run.
        if (nextRunAtMs > 0) {
            long remaining = nextRunAtMs - clock.getAsLong();
            return remaining > 0 ? remaining : Math.min(CATCH_UP_DELAY_MS, intervalMs);
        }
        if (lastRunAtMs <= 0) {
            return intervalMs;
        }
        long dueAt = lastRunAtMs + intervalMs;
        long now = clock.getAsLong();
        if (now >= dueAt) {
            return Math.min(CATCH_UP_DELAY_MS, intervalMs);
        }
        return dueAt - now;
    }

    /**
     * 停止进化调度。
     */
    public void stop() {
        lock.lock();
        try {
            if (!running) return;
            running = false;
            if (future != null) {
                future.cancel(false);
                future = null;
            }
            if (scheduler != null) {
                scheduler.shutdownNow();
                scheduler = null;
            }
            nextRunAtMs = 0;
            persistState();
            logger.info("Evolution scheduler stopped");
        } finally {
            lock.unlock();
        }
    }

    /**
     * 执行一次进化周期并按当前间隔重排下一次；失败仅记录日志，不影响下一次调度。
     */
    private void runCycleAndReschedule() {
        cycleInFlight = true;
        try {
            if (enabled && running) {
                try {
                    onCycle.run();
                    lastStatus = "completed";
                    logger.debug("Evolution cycle completed");
                } catch (Exception e) {
                    lastStatus = "failed";
                    logger.error("Evolution cycle error", Map.of(
                            "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                } finally {
                    lastRunAtMs = clock.getAsLong();
                }
            }
        } finally {
            cycleInFlight = false;
            lock.lock();
            try {
                if (running && enabled && scheduler != null && !scheduler.isShutdown()) {
                    reschedule(intervalMinutes);
                } else {
                    persistState();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /** 取消当前 future 并按给定间隔登记唯一的下一次运行。调用方需持有 lock。 */
    private void reschedule(long intervalMinutes) {
        if (future != null) {
            future.cancel(false);
        }
        long intervalMs = Math.max(1, intervalMinutes) * 60_000L;
        nextRunAtMs = clock.getAsLong() + intervalMs;
        future = scheduler.schedule(this::runCycleAndReschedule, intervalMs, TimeUnit.MILLISECONDS);
        persistState();
    }

    private void persistState() {
        if (workspace == null || workspace.isBlank()) return;
        EvolutionSchedulerState state = new EvolutionSchedulerState();
        state.setLastRunAtMs(lastRunAtMs);
        state.setNextRunAtMs(nextRunAtMs);
        state.setLastStatus(lastStatus);
        state.save(workspace);
    }
}
