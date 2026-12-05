package com.zl.ai.gladosclaw.knowledge;

/**
 * 索引同步检查配置。
 *
 * <p>用于定期比对 catalog 登记、向量库实际点、关键词索引三方是否一致。
 * 默认只告警不修复，避免在校验本身出错时误删数据。</p>
 */
public class SyncCheckConfig {

    /** 是否启用自动检查。关闭后仍可手动触发。 */
    private boolean enabled = true;

    /** 间隔数值。0 表示仅手动触发，不做定时检查。 */
    private int intervalValue = 24;

    /** 间隔单位：MINUTES / HOURS。 */
    private String intervalUnit = "HOURS";

    /** 发现不一致时是否写警告日志。 */
    private boolean alertOnMismatch = true;

    /** 是否自动修复。默认关闭；当前版本仅保留字段，不执行自动修复。 */
    private boolean autoFix = false;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public int getIntervalValue() { return intervalValue; }
    public void setIntervalValue(int intervalValue) { this.intervalValue = intervalValue; }

    public String getIntervalUnit() { return intervalUnit; }
    public void setIntervalUnit(String intervalUnit) { this.intervalUnit = intervalUnit; }

    public boolean isAlertOnMismatch() { return alertOnMismatch; }
    public void setAlertOnMismatch(boolean alertOnMismatch) { this.alertOnMismatch = alertOnMismatch; }

    public boolean isAutoFix() { return autoFix; }
    public void setAutoFix(boolean autoFix) { this.autoFix = autoFix; }

    /** 把数值+单位换算成毫秒；0 或非法组合返回 0，表示不定时。 */
    public long intervalMillis() {
        if (intervalValue <= 0) return 0L;
        String unit = intervalUnit == null ? "" : intervalUnit.trim().toUpperCase();
        long base = "MINUTES".equals(unit) ? 60_000L : 3_600_000L;
        return base * intervalValue;
    }

    /** 给日志和界面用的可读描述，例如「24 小时」。 */
    public String intervalLabel() {
        if (intervalValue <= 0) return "仅手动";
        String unit = intervalUnit == null ? "" : intervalUnit.trim().toUpperCase();
        return intervalValue + ("MINUTES".equals(unit) ? " 分钟" : " 小时");
    }
}
