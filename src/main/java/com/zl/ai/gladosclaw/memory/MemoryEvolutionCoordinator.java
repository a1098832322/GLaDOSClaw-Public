package com.zl.ai.gladosclaw.memory;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 按工作空间共享的记忆整合运行协调器（DR-02）。
 *
 * <p>模型热重载会重建 {@link MemoryEvolver} 实例，而旧的 {@code sweepInFlight}
 * 是实例级标志，新旧实例并存时互不知晓，可能同时运行整合。本协调器以工作空间
 * 为键全局互斥，保证同一工作空间至多一个有效整合任务（无论来自
 * DreamingScheduler 定时、普通进化周期还是手动晋升入口）。</p>
 */
public final class MemoryEvolutionCoordinator {

    private static final ConcurrentHashMap<String, AtomicBoolean> RUNNING = new ConcurrentHashMap<>();

    private MemoryEvolutionCoordinator() {
    }

    /** 尝试取得工作空间的整合闸门；已有人在跑时返回 false。 */
    public static boolean tryBegin(String workspace) {
        if (workspace == null || workspace.isBlank()) return false;
        return RUNNING.computeIfAbsent(workspace, key -> new AtomicBoolean())
                .compareAndSet(false, true);
    }

    /** 释放整合闸门（幂等）。 */
    public static void end(String workspace) {
        if (workspace == null || workspace.isBlank()) return;
        AtomicBoolean flag = RUNNING.get(workspace);
        if (flag != null) flag.set(false);
    }

    /** 查询工作空间当前是否有整合任务在跑。 */
    public static boolean isRunning(String workspace) {
        if (workspace == null || workspace.isBlank()) return false;
        AtomicBoolean flag = RUNNING.get(workspace);
        return flag != null && flag.get();
    }
}
