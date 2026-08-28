package com.zl.ai.gladosclaw.evolution;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 进化调度器 - 独立于心跳的周期性自我反思与进化。
 * <p>
 * 与 {@code HeartbeatService} 解耦：本调度器<b>只</b>调用进化周期
 * （记忆进化、Prompt 优化、Reflection 2.0、会话清理），<b>不进行任何对话或团队交互</b>。
 * 因此在团队协作模式下也完全安全，不会触发 agent 之间互相聊天浪费 token。
 * </p>
 * <p>
 * 进化周期本身是本地自维护，天然不需要对话工具，这也正是将其从心跳中拆出的依据：
 * 心跳负责主 Agent 的 LLM 自省（可能带社交），进化负责本地记忆与行为的自维护（永不社交）。
 * </p>
 */
public class EvolutionScheduler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("evolution");

    /** 进化周期回调（通常为 {@code agentRuntime::runEvolutionCycle}） */
    private final Runnable onCycle;

    /** 进化执行间隔（分钟），volatile 支持运行时动态调整 */
    private volatile long intervalMinutes;

    /** 服务是否启用 */
    private volatile boolean enabled;

    /** 运行状态标志 */
    private volatile boolean running = false;

    /** 可重入锁，保证线程安全的启动/停止 */
    private final ReentrantLock lock = new ReentrantLock();

    /** 调度线程 */
    private ScheduledExecutorService scheduler;

    /**
     * @param onCycle        进化周期回调
     * @param intervalMinutes 执行间隔（分钟），至少 1
     * @param enabled        是否启用
     */
    public EvolutionScheduler(Runnable onCycle, long intervalMinutes, boolean enabled) {
        this.onCycle = onCycle;
        this.intervalMinutes = Math.max(1, intervalMinutes);
        this.enabled = enabled;
    }

    /**
     * 动态更新进化间隔（分钟），下次周期开始后生效。
     */
    public void setIntervalMinutes(long intervalMinutes) {
        if (intervalMinutes > 0) {
            long old = this.intervalMinutes;
            this.intervalMinutes = intervalMinutes;
            logger.info("Evolution interval updated", Map.of(
                    "old_minutes", old, "new_minutes", intervalMinutes));
        }
    }

    /** 动态启用心跳服务（配合 {@link #setIntervalMinutes} 实现配置实时生效）。 */
    public void enable() {
        this.enabled = true;
        start();
    }

    /** 动态停用进化调度器。 */
    public void disable() {
        this.enabled = false;
        stop();
    }

    /** 获取当前启用状态。 */
    public boolean isEnabled() {
        return enabled;
    }

    /** 检查调度器是否正在运行。 */
    public boolean isRunning() {
        return running;
    }

    /**
     * 启动进化调度。
     * <p>使用固定延迟，首次在满一个周期后执行；上一周期未完成时不会叠加触发。</p>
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
            scheduler.scheduleWithFixedDelay(this::runCycle,
                    intervalMinutes, intervalMinutes, TimeUnit.MINUTES);

            logger.info("Evolution scheduler started", Map.of("interval_minutes", intervalMinutes));
        } finally {
            lock.unlock();
        }
    }

    /**
     * 停止进化调度。
     */
    public void stop() {
        lock.lock();
        try {
            if (!running) return;
            running = false;
            if (scheduler != null) {
                scheduler.shutdownNow();
                scheduler = null;
            }
            logger.info("Evolution scheduler stopped");
        } finally {
            lock.unlock();
        }
    }

    /**
     * 执行一次进化周期，失败仅记录日志，不影响下一次调度。
     */
    private void runCycle() {
        if (!enabled || !running) return;
        try {
            onCycle.run();
            logger.debug("Evolution cycle completed");
        } catch (Exception e) {
            logger.error("Evolution cycle error", Map.of("error", e.getMessage()));
        }
    }
}
