package com.zl.ai.gladosclaw.evolution;

import com.zl.ai.gladosclaw.memory.MemoryEvolver;

import java.util.function.Function;

/**
 * 后台进化/梦境任务解析"当前代"进化组件的入口。
 *
 * <p>DR-02：调度器不得长期持有某个 {@link MemoryEvolver} 实例（模型热重载会重建实例并
 * 关闭旧 Provider），而应每次运行通过本接口实时解析当前代组件。Provider 未配置或
 * 正处退役竞态时返回 {@code null}，调用方安全跳过本轮。</p>
 */
@FunctionalInterface
public interface EvolutionRunAccess {

    /**
     * 在 Provider 租约保护下对当前代进化组件快照执行操作。
     *
     * @param fn 接收当前代快照并返回结果；provider 不可用时返回 null
     */
    <T> T withEvolutionRun(Function<EvolutionSnapshot, T> fn);
}
