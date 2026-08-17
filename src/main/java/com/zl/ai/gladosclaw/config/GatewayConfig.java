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
    private String corsOrigin;
    private int rateLimitPerMinute;

    public GatewayConfig() {
        this.host = DEFAULT_ALLOW_HOST;
        this.port = DEFAULT_PORT;
        this.username = "admin";
        this.password = "glados";
        this.corsOrigin = "*";
        this.rateLimitPerMinute = 0;
    }

    /**
     * 检查是否启用了认证。
     * username 和 password 都非空时启用认证。
     */
    public boolean isAuthEnabled() {
        return username != null && !username.isEmpty()
                && password != null && !password.isEmpty();
    }

    /**
     * 检查是否启用了速率限制。
     */
    public boolean isRateLimitEnabled() {
        return rateLimitPerMinute > 0;
    }
}
