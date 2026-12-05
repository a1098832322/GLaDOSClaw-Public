package com.zl.ai.gladosclaw.memory;

import java.util.function.Predicate;

/**
 * 记忆召回（Agent 上下文注入 / Lane 2 检索）时的 actor 可见性过滤
 * （验收报告 §4.1 / §8.1 P0 关闭项）。
 *
 * <p>{@code null} 表示不隔离：单用户部署、或无认证身份的本地/系统上下文，
 * 行为与历史完全一致（全量记忆）。非 {@code null} 时：</p>
 *
 * <ul>
 *   <li>结构化记忆与 trigger 召回只注入 {@link #canSee(MemoryEntry)} 为真的条目；</li>
 *   <li>会话摘要只注入 {@link #canSeeSession(String)} 为真的来源会话；</li>
 *   <li>跨用户的全局聚合（MEMORY.md 索引 / 主题文件）跳过；</li>
 *   <li>{@link #failClosed()} 为真（团队隔离生效但身份不可解析）时注入空记忆，
 *       绝不退化成全量。</li>
 * </ul>
 *
 * <p>本类型只携带 JDK 类型，供 {@code agent} 包与 {@code memory} 包之间传递，
 * 不引入对 web/团队策略的依赖——可见性判定由上层（{@code MemoryActorScope}）构建。</p>
 */
public record MemoryRecallFilter(boolean failClosed,
                                 Predicate<MemoryEntry> entryVisible,
                                 Predicate<String> sessionVisible) {

    /** 单条记忆是否对当前调用可见。 */
    public boolean canSee(MemoryEntry entry) {
        return entryVisible == null || entryVisible.test(entry);
    }

    /** 来源会话是否对当前调用可见。 */
    public boolean canSeeSession(String sessionKey) {
        return sessionVisible == null || sessionVisible.test(sessionKey);
    }
}
