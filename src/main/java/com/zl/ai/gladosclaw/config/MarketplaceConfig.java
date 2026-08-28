package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** 配置 SKILL 市场来源。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class MarketplaceConfig {

    public static final String CLAWHUB = "clawhub";
    public static final String CUSTOM = "custom";

    private String source = CUSTOM;
    private String customUrl = "";

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = CLAWHUB.equalsIgnoreCase(source) ? CLAWHUB : CUSTOM;
    }

    public String getCustomUrl() {
        return customUrl;
    }

    public void setCustomUrl(String customUrl) {
        this.customUrl = customUrl == null ? "" : customUrl.trim();
    }
}
