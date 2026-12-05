package com.zl.ai.gladosclaw.agent.context;

import com.zl.ai.gladosclaw.multiagent.ExpertIdentityService;

/**
 * 请求级专家身份作用域（§10.3 执行快照）。
 *
 * <p>主对话请求开始时由 {@code AgentRuntime} 安装、结束时清除；
 * {@link ExpertIdentitySection} 在构建系统提示词时读取。
 * 同一执行树内的重试与并发工具调用沿用安装时的快照，
 * 专家配置在执行中变化不影响本轮（下一轮新请求才生效）。</p>
 */
public final class ExpertIdentityScope {

    private static final ThreadLocal<ExpertIdentityService.ExpertView> CURRENT = new ThreadLocal<>();

    private ExpertIdentityScope() {}

    /** try-with-resources 句柄：块结束时自动恢复安装前的状态（异常路径不串身份）。 */
    public static final class Reclaim implements AutoCloseable {
        private final ExpertIdentityService.ExpertView previous;

        private Reclaim(ExpertIdentityService.ExpertView previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /** 安装本轮专家身份快照；{@code view == null} 表示普通助手。 */
    public static Reclaim install(ExpertIdentityService.ExpertView view) {
        Reclaim reclaim = new Reclaim(CURRENT.get());
        if (view == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(view);
        }
        return reclaim;
    }

    /** 当前专家身份快照；普通助手返回 {@code null}。 */
    public static ExpertIdentityService.ExpertView current() {
        return CURRENT.get();
    }

    /** 清除本轮快照（必须在请求 finally 中调用，防止线程复用串身份）。 */
    public static void clear() {
        CURRENT.remove();
    }
}
