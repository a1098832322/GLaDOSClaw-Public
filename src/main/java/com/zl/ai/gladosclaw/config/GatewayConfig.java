package com.zl.ai.gladosclaw.config;

import lombok.Data;

/**
 * 网关配置类
 * 配置 Webhook 服务器的主机地址、端口、认证和安全策略
 */
@Data
public class GatewayConfig {
    /**
     * gateway 默认允许访问host
     */
    public static final String DEFAULT_ALLOW_HOST = "127.0.0.1";

    /**
     * gateway 默认端口
     */
    public static final int DEFAULT_PORT = 10086;

    private String host;
    private int port;
    private String username;
    private String password;
    private String passwordHash;
    private String corsOrigin;
    private int rateLimitPerMinute;

    /** 会话绝对过期时间（分钟），默认 12 小时 */
    private int sessionTimeoutMinutes = 720;

    /** 会话空闲过期时间（分钟），默认 1 小时 */
    private int sessionIdleTimeoutMinutes = 60;

    /**
     * 同时允许的流式聊天数。流式响应会长期占用 HTTP worker，必须显式限流，
     * 给认证、取消、状态查询和静态资源请求保留容量。
     */
    private int maxConcurrentStreams = 4;

    public GatewayConfig() {
        this.host = DEFAULT_ALLOW_HOST;
        this.port = DEFAULT_PORT;
        this.username = "";
        this.password = "";
        this.corsOrigin = "http://127.0.0.1:10086";
        this.rateLimitPerMinute = 0;
        this.sessionTimeoutMinutes = 720;
        this.sessionIdleTimeoutMinutes = 60;
        this.maxConcurrentStreams = 4;
    }

    /**
     * 检查是否启用了认证。
     * username 和 password 都非空时启用认证。
     */
    public boolean isAuthEnabled() {
        return username != null && !username.isEmpty()
                && ((passwordHash != null && !passwordHash.isEmpty())
                || (password != null && !password.isEmpty()));
    }

    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; }
    public boolean verifyPassword(String candidate) {
        if (passwordHash != null && !passwordHash.isBlank()) {
            return com.zl.ai.gladosclaw.web.PasswordHashing.verify(candidate, passwordHash);
        }
        boolean ok = java.util.Objects.equals(password, candidate);
        if (ok && password != null) passwordHash = com.zl.ai.gladosclaw.web.PasswordHashing.hash(password);
        return ok;
    }

    public void setPassword(String password) {
        this.password = password;
        this.passwordHash = null;
    }

    /**
     * 检查是否启用了速率限制。
     */
    public boolean isRateLimitEnabled() {
        return rateLimitPerMinute > 0;
    }

    /** Returns a bounded runtime value even when an older config contains an invalid value. */
    public int effectiveMaxConcurrentStreams() {
        return Math.max(1, Math.min(maxConcurrentStreams, 32));
    }
}
