package com.zl.ai.gladosclaw.providers.imagetask;

import com.zl.ai.gladosclaw.runtime.CancellationToken;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 异步生图全局资源闸门（需求 §9.3「资源与反滥用」）：
 *
 * <ul>
 *   <li><b>有界并发</b>：全局同时进行的异步生图任务数不超过
 *       {@link ImageTaskLimits#MAX_CONCURRENT_TASKS}；提交前获取槽位，
 *       任务结束（成功、失败、取消）立即释放。</li>
 *   <li><b>同一任务单活动轮询者</b>：取得 task ID 后按任务 ID 登记，
 *       同一任务 ID 已有活动轮询者时 fail closed，绝不并发轮询或重复提交。</li>
 * </ul>
 *
 * <p>闸门是进程级共享资源，默认使用 {@link #shared()} 单例；测试可注入独立实例。
 * 管理员配置只能收紧并发上限，不允许无上限放宽（需求 §9.3）。</p>
 */
public final class ImageTaskGate {

    private static final ImageTaskGate SHARED = new ImageTaskGate(ImageTaskLimits.MAX_CONCURRENT_TASKS);

    private final Semaphore permits;
    private final Set<String> activeTaskIds = ConcurrentHashMap.newKeySet();

    public ImageTaskGate() {
        this(ImageTaskLimits.MAX_CONCURRENT_TASKS);
    }

    public ImageTaskGate(int maxConcurrentTasks) {
        this.permits = new Semaphore(Math.max(1, maxConcurrentTasks));
    }

    /** 进程级共享闸门。 */
    public static ImageTaskGate shared() {
        return SHARED;
    }

    /**
     * 获取一个任务槽位；饱和时阻塞等待，等待期间可被取消令牌立即唤醒。
     *
     * @throws InterruptedException 等待期间被取消或中断（调用方按任务取消处理）
     */
    public Handle acquire(CancellationToken token) throws InterruptedException {
        while (true) {
            if (token != null && token.isCancelled()) {
                throw new InterruptedException("生图任务已被用户取消");
            }
            if (permits.tryAcquire(200, TimeUnit.MILLISECONDS)) {
                return permits::release;
            }
        }
    }

    /**
     * 登记一个活动轮询任务；同一 task ID 已有活动轮询者时返回 false（fail closed）。
     */
    public boolean tryRegisterTask(String taskId) {
        return taskId != null && !taskId.isBlank() && activeTaskIds.add(taskId);
    }

    /** 轮询结束（成功、失败或取消）后解除登记。 */
    public void releaseTask(String taskId) {
        if (taskId != null) activeTaskIds.remove(taskId);
    }

    /** 当前活动轮询任务数（观测用）。 */
    public int activeTaskCount() {
        return activeTaskIds.size();
    }

    /** 当前剩余任务槽位（观测用）。 */
    public int availablePermits() {
        return permits.availablePermits();
    }

    /** 任务槽位句柄；用完必须 {@link #close()} 释放，否则并发额度泄漏。 */
    public interface Handle extends AutoCloseable {
        @Override void close();
    }
}
