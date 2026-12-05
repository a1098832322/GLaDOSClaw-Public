package com.zl.ai.gladosclaw.knowledge;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 索引同步检查的定时调度器。
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li>单线程守护线程，不占用 Web 请求线程；</li>
 *   <li>启动后延迟 60 秒才做第一次检查，避开启动高峰；</li>
 *   <li>检查过程抛出的任何异常都在任务内部吞掉并记日志，绝不让调度线程死掉；</li>
 *   <li>间隔可在运行时调整（前端保存配置后调用 {@link #reschedule}）。</li>
 * </ul>
 */
public class SyncCheckScheduler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("knowledge");

    /** 启动后首次检查的延迟，避免和启动流程抢资源。 */
    private static final long INITIAL_DELAY_SECONDS = 60L;

    private final KnowledgeBaseSyncChecker checker;
    private final SyncCheckConfig configRef;

    private final ScheduledExecutorService executor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "kb-sync-check");
                t.setDaemon(true);
                return t;
            });

    private final AtomicReference<ScheduledFuture<?>> future = new AtomicReference<>();
    private final AtomicReference<SyncCheckResult> lastResult = new AtomicReference<>();
    private volatile long lastRunAt = 0L;

    public SyncCheckScheduler(KnowledgeBaseSyncChecker checker, SyncCheckConfig config) {
        this.checker = checker;
        this.configRef = config;
    }

    /** 按当前配置启动调度。配置关闭或间隔为 0 时不排期。 */
    public synchronized void start() {
        if (configRef == null || !configRef.isEnabled()) {
            logger.info("[sync-check] 未启用，跳过调度");
            return;
        }
        long interval = configRef.intervalMillis();
        if (interval <= 0) {
            logger.info("[sync-check] 间隔为 0，仅支持手动检查");
            return;
        }
        cancel();
        ScheduledFuture<?> f = executor.scheduleWithFixedDelay(
                this::runSafely, INITIAL_DELAY_SECONDS, interval / 1000L, TimeUnit.SECONDS);
        future.set(f);
        logger.info("[sync-check] 已排期，首次 "
                + INITIAL_DELAY_SECONDS + " 秒后，之后每 " + configRef.intervalLabel());
    }

    /** 配置变化后重新排期。 */
    public synchronized void reschedule() {
        logger.info("[sync-check] 配置变更，重新排期");
        start();
    }

    /** 停止调度。 */
    public synchronized void stop() {
        cancel();
    }

    private void cancel() {
        ScheduledFuture<?> f = future.getAndSet(null);
        if (f != null && !f.isCancelled()) {
            f.cancel(false);
        }
    }

    /** 立即执行一次检查（手动触发路径）。 */
    public SyncCheckResult runNow() {
        return runSafely();
    }

    /** 包一层异常保护，确保调度线程不会因为单次失败而终止。 */
    private SyncCheckResult runSafely() {
        try {
            SyncCheckResult result = checker.check();
            lastResult.set(result);
            lastRunAt = System.currentTimeMillis();

            if (result.isHealthy()) {
                logger.info("[sync-check] " + KnowledgeBaseSyncChecker.summarize(result));
            } else {
                String summary = "[sync-check] " + KnowledgeBaseSyncChecker.summarize(result);
                if (configRef != null && configRef.isAlertOnMismatch()) {
                    logger.warn(summary);
                } else {
                    logger.info(summary);
                }
                for (SyncCheckResult.Issue issue : result.getIssues()) {
                    logger.warn("[sync-check] [" + issue.getType() + "] "
                            + issue.getKbId() + "：" + issue.getDetail());
                }
            }
            return result;
        } catch (Throwable t) {
            // 任何异常都不能让定时任务中断
            logger.warn("[sync-check] 检查异常：" + t.getMessage());
            return null;
        }
    }

    public SyncCheckResult lastResult() { return lastResult.get(); }

    public long lastRunAt() { return lastRunAt; }

    /** 关闭线程池，用于服务停止。 */
    public void shutdown() {
        cancel();
        executor.shutdownNow();
    }
}
