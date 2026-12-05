package com.zl.ai.gladosclaw.marketplace;

import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;

/** Normalized item returned by a marketplace provider. */
public class MarketplaceItem {
    @Getter
    @Setter
    private String kind;
    @Getter
    @Setter
    private String id;
    @Getter
    @Setter
    private String name;
    @Getter
    @Setter
    private String version;
    @Getter
    @Setter
    private String description;
    @Getter
    @Setter
    private String author;
    @Getter
    @Setter
    private String downloadUrl;
    @Getter
    @Setter
    private String checksum;
    /** 来源：native 市场为 clawhub，第三方托管（如 skills.sh）为其来源名。 */
    @Getter
    private String source = "";
    @Getter
    private List<String> tags = new ArrayList<>();

    public void setSource(String source) { this.source = source == null ? "" : source; }

    /**
     * 条目是否由第三方来源托管（非 ClawHub 原生）。
     * 第三方条目通常只出现在搜索里，市场不为其提供打包下载。
     */
    public boolean isExternal() {
        return !source.isBlank() && !"clawhub".equalsIgnoreCase(source.trim());
    }

    public void setTags(List<String> tags) { this.tags = tags == null ? new ArrayList<>() : new ArrayList<>(tags); }
}
