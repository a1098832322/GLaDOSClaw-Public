package com.zl.ai.gladosclaw.evolution;

import com.zl.ai.gladosclaw.memory.MemoryEvolver;

/**
 * 当前 Provider 代下的进化组件快照。
 *
 * <p>DR-01/02：后台任务在租约保护期内使用本快照中的实例；快照过期（Provider 热重载）
 * 后旧实例仍可安全运行至租约释放，新任务自动取得新代。</p>
 */
public record EvolutionSnapshot(
        MemoryEvolver memoryEvolver,
        SoulEvolver soulEvolver,
        UserProfileManager userProfileManager,
        String model) {
}
