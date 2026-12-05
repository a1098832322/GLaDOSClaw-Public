package com.zl.ai.gladosclaw.config;

import lombok.Data;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;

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

    /** 默认受信代理身份头（与 Cloudflare Access / 通用反代模板对齐）。 */
    public static final String DEFAULT_TRUSTED_IDENTITY_HEADER = "X-Auth-Request-User";

    private String host;
    private int port;
    private String username;
    private String password;
    @Getter
    @Setter
    private String passwordHash;

    /** 展示名称；留空时界面回退到 username（单账号模式没有 TeamUser 承载它）。 */
    private String displayName;

    /** 一次性恢复码哈希（只存哈希）：忘记密码时凭恢复码自助重置，用后即作废。 */
    private String passwordRecoveryHash;

    /** 恢复码生成时间（epoch 毫秒），仅用于界面展示与审计，不参与校验。 */
    private Long passwordRecoveryCreatedAt;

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

    /**
     * 受信代理地址列表（IP 或 IPv4 CIDR，如 10.0.0.0/8）。
     * 空 = 受信代理身份功能关闭（保守默认）。只有来自这些地址的请求，
     * 其身份头才会被采信；客户端直连伪造身份头一律忽略（FR-TM-R01）。
     */
    private List<String> trustedProxies = new ArrayList<>();

    /** 受信代理注入的身份头名称。 */
    private String trustedIdentityHeader = DEFAULT_TRUSTED_IDENTITY_HEADER;

    public GatewayConfig() {
        this.host = DEFAULT_ALLOW_HOST;
        this.port = DEFAULT_PORT;
        this.username = "";
        this.password = "";
        // 由监听地址常量组合而成，避免与 host/port 的默认值各自漂移（QUAL-P2-12）
        this.corsOrigin = "http://" + DEFAULT_ALLOW_HOST + ":" + DEFAULT_PORT;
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

    public boolean verifyPassword(String candidate) {
        // 空值不能成为合法凭据，即使旧配置同时保存了空 password/passwordHash。
        if (candidate == null || candidate.isBlank()) return false;
        if (passwordHash != null && !passwordHash.isBlank()) {
            return com.zl.ai.gladosclaw.web.PasswordHashing.verify(candidate, passwordHash);
        }
        if (password == null || password.isBlank()) return false;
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
