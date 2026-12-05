package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;

/**
 * Desktop-only primary model failover policy.
 *
 * <p>候选数由「主模型 + {@link #getFallbackModels()}」决定，列表上限
 * {@link #MAX_FALLBACK_MODELS} 个；不再有额外的"单轮最多尝试 N 次"上限——
 * 那个上限会在用户配了 20 个备选时只试前 3 个就报"已尝试全部 3 个模型"，
 * 属于配置项与用户意图不一致（见 2026-11-14 回归修复）。
 * 整轮尝试的兜底是 {@link #getTotalTimeoutSeconds()}。</p>
 *
 * <p>旧版配置/请求里的 {@code maxAttempts} 会被忽略而不是报错，
 * 避免升级瞬间让已安装的客户端请求整体失败。</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DesktopModelRoutingConfig {

    public static final String AUTO = "__AUTO__";
    public static final int MAX_FALLBACK_MODELS = 20;

    @JsonProperty("enabled")
    /** 默认开启桌面故障转移；用户仍可在设置中关闭。 */
    private boolean enabled = true;

    @JsonProperty("primaryModel")
    private String primaryModel = "";

    @JsonProperty("fallbackModels")
    /** 没有显式备选时，按模型注册表选择可用对话模型。 */
    private List<String> fallbackModels = new ArrayList<>(List.of(AUTO));

    @JsonProperty("perModelTimeoutSeconds")
    private int perModelTimeoutSeconds = 30;

    @JsonProperty("totalTimeoutSeconds")
    private int totalTimeoutSeconds = 180;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public String getPrimaryModel() { return primaryModel == null ? "" : primaryModel.trim(); }
    public void setPrimaryModel(String primaryModel) {
        this.primaryModel = primaryModel == null ? "" : primaryModel.trim();
    }

    public List<String> getFallbackModels() {
        if (fallbackModels == null) fallbackModels = new ArrayList<>();
        List<String> result = new ArrayList<>(fallbackModels);
        String legacyPrimary = getPrimaryModel();
        if (!legacyPrimary.isBlank() && !result.contains(legacyPrimary)) result.add(0, legacyPrimary);
        return result;
    }
    public void setFallbackModels(List<String> fallbackModels) {
        this.fallbackModels = fallbackModels == null ? new ArrayList<>() : fallbackModels.stream()
                .filter(value -> value != null && !value.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
    }

    /** Returns a user-facing validation error, or {@code null} when valid. */
    public String validationError() {
        if (getFallbackModels().size() > MAX_FALLBACK_MODELS) {
            return "desktopRouting.fallbackModels 最多支持 " + MAX_FALLBACK_MODELS + " 个模型";
        }
        return null;
    }

    public int getPerModelTimeoutSeconds() { return Math.max(5, Math.min(3600, perModelTimeoutSeconds)); }
    public void setPerModelTimeoutSeconds(int value) { this.perModelTimeoutSeconds = Math.max(5, Math.min(3600, value)); }

    public int getTotalTimeoutSeconds() { return Math.max(10, Math.min(7200, totalTimeoutSeconds)); }
    public void setTotalTimeoutSeconds(int value) { this.totalTimeoutSeconds = Math.max(10, Math.min(7200, value)); }

    public DesktopModelRoutingConfig copy() {
        DesktopModelRoutingConfig copy = new DesktopModelRoutingConfig();
        copy.setEnabled(enabled);
        copy.setPrimaryModel(primaryModel);
        copy.setFallbackModels(getFallbackModels());
        copy.setPerModelTimeoutSeconds(perModelTimeoutSeconds);
        copy.setTotalTimeoutSeconds(totalTimeoutSeconds);
        return copy;
    }
}
