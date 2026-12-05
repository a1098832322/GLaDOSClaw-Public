package com.zl.ai.gladosclaw.channels;

/**
 * 渠道结构化健康状态（FR-CH-R01）。
 *
 * @param healthy   渠道当前是否可正常收发
 * @param state     running / stopped / error
 * @param lastError 最近一次失败的脱敏原因（不含凭据/内部路径）；正常时为 null
 */
public record ChannelHealth(boolean healthy, String state, String lastError) {

    public static ChannelHealth running() {
        return new ChannelHealth(true, "running", null);
    }

    public static ChannelHealth stopped() {
        return new ChannelHealth(false, "stopped", null);
    }

    public static ChannelHealth error(String lastError) {
        return new ChannelHealth(false, "error", sanitize(lastError));
    }

    /** 错误信息脱敏：绝不透出 token/密钥等凭据片段。 */
    static String sanitize(String message) {
        if (message == null || message.isBlank()) return null;
        String value = message.replace('\n', ' ').replace('\r', ' ');
        // 常见凭据参数兜底脱敏（即使错误信息里带了 token 也不落日志/状态页）
        value = value.replaceAll("(?i)(token|secret|password|api[_-]?key)=[^&\\s\"]+", "$1=***");
        return value.length() > 300 ? value.substring(0, 300) + "…" : value;
    }
}
