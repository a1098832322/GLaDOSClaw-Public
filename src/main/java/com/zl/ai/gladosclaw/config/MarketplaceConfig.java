package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;

/** 配置 SKILL 市场来源。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class MarketplaceConfig {

    public static final String CLAWHUB = "clawhub";
    public static final String CUSTOM = "custom";

    @Getter
    private String source = CUSTOM;
    @Getter
    private String customUrl = "";

    public void setSource(String source) {
        this.source = CLAWHUB.equalsIgnoreCase(source) ? CLAWHUB : CUSTOM;
    }

    public void setCustomUrl(String customUrl) {
        this.customUrl = customUrl == null ? "" : customUrl.trim();
    }
}
