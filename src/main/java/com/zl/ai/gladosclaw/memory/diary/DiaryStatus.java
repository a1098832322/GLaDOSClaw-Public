package com.zl.ai.gladosclaw.memory.diary;

/**
 * 对话日记状态（需求 §5.8）。
 *
 * <p>枚举本身只表达机器可判定的状态；面向用户的中文文案由前端映射，
 * 避免把展示文案固化在服务端协议里。</p>
 */
public enum DiaryStatus {
    /** 尚未生成：今天还没有对话日记。 */
    NOT_GENERATED,
    /** 生成中：正在回顾今天的主对话。 */
    GENERATING,
    /** 已完成：日记已更新。 */
    COMPLETED,
    /** 部分完成：部分会话未能整理。 */
    PARTIAL,
    /** 无可整理内容：今天还没有可归档的主对话。 */
    NO_CONTENT,
    /** 失败：日记生成失败，可重试。 */
    FAILED,
    /** 被排除：用户已排除此会话。 */
    EXCLUDED;

    public static DiaryStatus fromName(String name) {
        if (name == null || name.isBlank()) return NOT_GENERATED;
        try {
            return valueOf(name.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return NOT_GENERATED;
        }
    }

    /** 是否为终态（不再变化，除非用户再次触发整理）。 */
    public boolean isTerminal() {
        return this != GENERATING;
    }
}
