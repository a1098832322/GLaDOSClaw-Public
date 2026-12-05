package com.zl.ai.gladosclaw.cron;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import lombok.Getter;
import lombok.Setter;

/**
 * Task-level permission block (R-C4). Reuses the global three-tier
 * {@link AgentSecurityConfig.ApprovalMode} enum — never a second permission
 * system. {@code mode == null} means "inherit global" (zero behavior change for
 * old {@code jobs.json}).
 */
@Getter
@Setter
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CronPermission {

    /** null = inherit global; otherwise this mode can only tighten the global one. */
    private AgentSecurityConfig.ApprovalMode mode;
    /** Expiry; past this timestamp the permission is treated as absent. */
    private Long expiresAtMs;
    private String grantedBy;
    /** natural_language / console / api / default. */
    private String grantedSource;
    private Long grantedAtMs;
    /** Bumped on every change; used for optimistic concurrency and audit. */
    private int revision;
    /**
     * E1 迁移标记：旧 jobs.json 里的 {@code mode: "SMART"} 被映射为 {@code AUTO} 时置位。
     * 迁移是放宽方向，卡片徽章必须显示「自动（曾智能）」（完成定义第 30 项）。
     */
    private boolean migratedFromSmart;

    public CronPermission() {}

    public CronPermission(AgentSecurityConfig.ApprovalMode mode, Long expiresAtMs,
                          String grantedBy, String grantedSource, Long grantedAtMs, int revision) {
        this.mode = mode;
        this.expiresAtMs = expiresAtMs;
        this.grantedBy = grantedBy;
        this.grantedSource = grantedSource;
        this.grantedAtMs = grantedAtMs;
        this.revision = revision;
    }

    public boolean isExpired(long nowMs) {
        return expiresAtMs != null && expiresAtMs <= nowMs;
    }

    public CronPermission withRevision(int next) {
        CronPermission copy = new CronPermission(mode, expiresAtMs, grantedBy, grantedSource, grantedAtMs, next);
        copy.migratedFromSmart = migratedFromSmart;
        return copy;
    }
}
