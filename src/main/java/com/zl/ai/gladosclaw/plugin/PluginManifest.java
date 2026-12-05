package com.zl.ai.gladosclaw.plugin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Getter;
import lombok.Setter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * OpenClaw 兼容的插件清单，对应 openclaw.plugin.json。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class PluginManifest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 插件唯一标识（必填） */
    @Getter
    @Setter
    private String id;
    /** 插件显示名称 */
    @Getter
    @Setter
    private String name;
    /** 插件描述 */
    @Getter
    @Setter
    private String description;
    /** 版本号 */
    @Getter
    @Setter
    private String version;
    /** 配置 JSON Schema */
    @Getter
    private Map<String, Object> configSchema;
    /** Per-channel setup metadata and JSON Schemas from OpenClaw's channelConfigs. */
    @Getter
    private Map<String, ChannelConfig> channelConfigs;
    /** 激活策略 */
    @Getter
    @Setter
    private Activation activation;
    /** 能力契约 */
    @Getter
    @Setter
    private Contracts contracts;
    /** 插件种类（memory / context-engine 等独占型） */
    @Getter
    @Setter
    private String kind;
    /** 通道 ID 列表 */
    @Getter
    @Setter
    private List<String> channels;
    /** Provider ID 列表 */
    @Getter
    @Setter
    private List<String> providers;
    /** 工具元数据 */
    @Getter
    private Map<String, ToolMeta> toolMetadata;
    /** 安装/设置描述符 */
    @Getter
    @Setter
    private Setup setup;
    /** Provider 配置后自动启用 */
    @Getter
    @Setter
    @JsonProperty("autoEnableWhenConfiguredProviders")
    private List<String> autoEnableWhenConfiguredProviders;

    // ---- 内嵌类 ----

    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Activation {
        @JsonProperty("onStartup")
        private boolean onStartup;

    }

    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Contracts {
        private List<String> tools;
        @JsonProperty("webSearchProviders")
        private List<String> webSearchProviders;
        @JsonProperty("embeddingsProviders")
        private List<String> embeddingsProviders;
        @JsonProperty("speechProviders")
        private List<String> speechProviders;

    }

    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ToolMeta {
        private boolean optional;

    }

    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Setup {
        private String title;
        private String description;
        @JsonProperty("setupCommand")
        private String setupCommand;

    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ChannelConfig {
        @Getter
        @Setter
        private String label;
        @Getter
        @Setter
        private String description;
        @Getter
        private Map<String, Object> schema;

        public void setSchema(Map<String, Object> v) { this.schema = v; }
    }

    // ---- 工厂方法 ----

    public static PluginManifest load(Path manifestPath) throws IOException {
        String json = Files.readString(manifestPath);
        return MAPPER.readValue(json, PluginManifest.class);
    }

    // ---- 查询方法 ----

    /** 判断是否包含工具契约 */
    public boolean hasTools() {
        return contracts != null && contracts.tools != null && !contracts.tools.isEmpty();
    }

    /** 判断是否包含 Provider 契约 */
    public boolean hasProviders() {
        return providers != null && !providers.isEmpty();
    }

    /** 判断是否包含通道契约 */
    public boolean hasChannels() {
        return channels != null && !channels.isEmpty();
    }

    /** 获取插件类型标签 */
    public String getTypeLabel() {
        if (kind != null) return kind;
        boolean hasT = hasTools(), hasP = hasProviders(), hasC = hasChannels();
        if ((hasT ? 1 : 0) + (hasP ? 1 : 0) + (hasC ? 1 : 0) > 1) return "hybrid";
        if (hasT) return "tool";
        if (hasP) return "provider";
        if (hasC) return "channel";
        return "utility";
    }

    /** 是否在启动时自动加载 */
    public boolean isAutoStart() {
        return activation != null && activation.isOnStartup();
    }

    /** 校验必填字段 */
    public boolean isValid() {
        return id != null && !id.isBlank() && name != null && !name.isBlank();
    }

    // ---- Getters / Setters ----

    public void setConfigSchema(Map<String, Object> v) { this.configSchema = v; }

    public void setChannelConfigs(Map<String, ChannelConfig> v) { this.channelConfigs = v; }

    /**
     * Returns the schema declared for one channel, if the plugin manifest has
     * the official channelConfigs descriptor.
     */
    public Map<String, Object> getChannelConfigSchema(String channelId) {
        if (channelConfigs == null || channelId == null) return null;
        ChannelConfig descriptor = channelConfigs.get(channelId);
        return descriptor == null ? null : descriptor.getSchema();
    }

    public void setToolMetadata(Map<String, ToolMeta> v) { this.toolMetadata = v; }

}
