package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
/**
 * 工具配置类
 * 配置各种工具的参数，如网络搜索工具、技能市场等
 */
public class ToolsConfig {

    private WebToolsConfig web;
    private SkillsToolConfig skills;

    public ToolsConfig() {
        this.web = new WebToolsConfig();
        this.skills = new SkillsToolConfig();
    }

    /**
     * 获取 Brave API Key（用于网络搜索）
     */
    @JsonIgnore
    public String getBraveApi() {
        return web != null && web.getSearch() != null ? web.getSearch().getApiKey() : "";
    }

    /**
     * 生效的搜索提供方：显式 provider 优先；否则有 apiKey 视为 brave，否则 none。
     * 保证老配置（只有 apiKey）升级后行为不变。
     */
    @JsonIgnore
    public String effectiveSearchProvider() {
        if (web == null || web.getSearch() == null) {
            return "none";
        }
        String provider = web.getSearch().getProvider();
        if (provider != null && !provider.isBlank()) {
            return provider.trim();
        }
        String apiKey = web.getSearch().getApiKey();
        return apiKey != null && !apiKey.isBlank() ? "brave" : "none";
    }

    /**
     * 生效的抓取提供方：显式 provider 优先，缺失视为内置 builtin。
     */
    @JsonIgnore
    public String effectiveFetchProvider() {
        if (web == null || web.getFetch() == null) {
            return "builtin";
        }
        String provider = web.getFetch().getProvider();
        return provider != null && !provider.isBlank() ? provider.trim() : "builtin";
    }

    @Getter
    @Setter
    public static class WebToolsConfig {
        private WebSearchConfig search;
        private WebFetchConfig fetch;
        private PrivateNetworkConfig allowPrivateNetwork;

        public WebToolsConfig() {
            this.search = new WebSearchConfig();
            this.fetch = new WebFetchConfig();
            this.allowPrivateNetwork = new PrivateNetworkConfig();
        }

        /** 保持非空默认值，避免手写 JSON 显式 null 破坏调用方。 */
        public void setFetch(WebFetchConfig fetch) {
            this.fetch = fetch == null ? new WebFetchConfig() : fetch;
        }

        public void setAllowPrivateNetwork(PrivateNetworkConfig allowPrivateNetwork) {
            this.allowPrivateNetwork = allowPrivateNetwork == null
                    ? new PrivateNetworkConfig() : allowPrivateNetwork;
        }

    }

    @Getter
    @Setter
    public static class WebSearchConfig {
        /** 搜索提供方：brave | deepseek | <自定义 id> | none；空 = 按 apiKey 推断。 */
        private String provider;
        private String apiKey;
        private int maxResults;

        public WebSearchConfig() {
            this.provider = "";
            this.apiKey = "";
            this.maxResults = 5;
        }

    }

    @Getter
    @Setter
    /**
     * 外部/内置网页抓取配置。
     */
    public static class WebFetchConfig {
        /** 抓取提供方：builtin | deepseek | <自定义 id>；空 = builtin。 */
        private String provider;
        /** 外部抓取是否只允许公网 URL（默认 true，需求 §10.1）。 */
        private boolean allowOnlyPublicUrls;
        /** 返回正文最大字符数。 */
        private int maxChars;

        public WebFetchConfig() {
            this.provider = "";
            this.allowOnlyPublicUrls = true;
            this.maxChars = 50000;
        }

    }

    @Getter
    @Setter
    /**
     * 内网 API 接入白名单与策略（需求 §10.4）。
     */
    public static class PrivateNetworkConfig {
        /** 用户首次确认后自动置 true；false 时白名单不生效。 */
        private boolean enabled;
        /** 免确认白名单：精确 host:port（由确认框写入）。 */
        private List<String> hosts;
        /** 网段放行：仅允许手动编辑配置。 */
        private List<String> cidrs;
        /** 内网响应是否允许进入外部模型上下文。 */
        private boolean allowResponseToExternalModel;

        public PrivateNetworkConfig() {
            this.enabled = false;
            this.hosts = new ArrayList<>();
            this.cidrs = new ArrayList<>();
            this.allowResponseToExternalModel = true;
        }

        public void setHosts(List<String> hosts) {
            this.hosts = hosts == null ? new ArrayList<>() : new ArrayList<>(hosts);
        }

        public void setCidrs(List<String> cidrs) {
            this.cidrs = cidrs == null ? new ArrayList<>() : new ArrayList<>(cidrs);
        }

    }

    @Getter
    @Setter
    /**
     * 技能工具配置
     * 
     * 配置技能搜索的市场源和安全策略。
     */
    public static class SkillsToolConfig {

        /**
         * 可信技能市场源列表
         * 
         * 每个条目包含 name、repo、description、enabled 字段。
         * 默认包含内置的官方和社区市场源。
         * 用户可以添加自定义的可信源。
         */
        private List<RegistryConfig> registries;

        /**
         * 是否允许 GitHub 全网搜索
         * 
         * 默认为 false，只从可信市场源搜索。
         * 设为 true 后，当可信源中找不到匹配技能时，
         * 会降级到 GitHub 全网搜索（带安全警告）。
         */
        private boolean allowGlobalSearch;

        /**
         * GitHub Token（可选）
         * 
         * 用于提高 GitHub API 速率限制。
         * 未认证：每分钟 10 次搜索请求
         * 已认证：每分钟 30 次搜索请求
         */
        private String githubToken;

        public SkillsToolConfig() {
            this.registries = new ArrayList<>();
            this.allowGlobalSearch = false;
            this.githubToken = "";
        }

    }

    @Getter
    @Setter
    /**
     * 单个技能市场源配置
     */
    public static class RegistryConfig {
        private String name;
        private String repo;
        private String description;
        private boolean enabled;

        public RegistryConfig() {
            this.enabled = true;
        }

        public RegistryConfig(String name, String repo, String description) {
            this.name = name;
            this.repo = repo;
            this.description = description;
            this.enabled = true;
        }

    }
}
