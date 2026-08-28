package com.zl.ai.gladosclaw.plugin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;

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
    private String id;
    /** 插件显示名称 */
    private String name;
    /** 插件描述 */
    private String description;
    /** 版本号 */
    private String version;
    /** 配置 JSON Schema */
    private Map<String, Object> configSchema;
    /** Per-channel setup metadata and JSON Schemas from OpenClaw's channelConfigs. */
    private Map<String, ChannelConfig> channelConfigs;
    /** 激活策略 */
    private Activation activation;
    /** 能力契约 */
    private Contracts contracts;
    /** 插件种类（memory / context-engine 等独占型） */
    private String kind;
    /** 通道 ID 列表 */
    private List<String> channels;
    /** Provider ID 列表 */
    private List<String> providers;
    /** 工具元数据 */
    private Map<String, ToolMeta> toolMetadata;
    /** 安装/设置描述符 */
    private Setup setup;
    /** Provider 配置后自动启用 */
    @JsonProperty("autoEnableWhenConfiguredProviders")
    private List<String> autoEnableWhenConfiguredProviders;

    // ---- 内嵌类 ----

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Activation {
        @JsonProperty("onStartup")
        private boolean onStartup;
        public boolean isOnStartup() { return onStartup; }
        public void setOnStartup(boolean v) { this.onStartup = v; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Contracts {
        private List<String> tools;
        @JsonProperty("webSearchProviders")
        private List<String> webSearchProviders;
        @JsonProperty("embeddingsProviders")
        private List<String> embeddingsProviders;
        @JsonProperty("speechProviders")
        private List<String> speechProviders;
        public List<String> getTools() { return tools; }
        public void setTools(List<String> v) { this.tools = v; }
        public List<String> getWebSearchProviders() { return webSearchProviders; }
        public void setWebSearchProviders(List<String> v) { this.webSearchProviders = v; }
        public List<String> getEmbeddingsProviders() { return embeddingsProviders; }
        public void setEmbeddingsProviders(List<String> v) { this.embeddingsProviders = v; }
        public List<String> getSpeechProviders() { return speechProviders; }
        public void setSpeechProviders(List<String> v) { this.speechProviders = v; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ToolMeta {
        private boolean optional;
        public boolean isOptional() { return optional; }
        public void setOptional(boolean v) { this.optional = v; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Setup {
        private String title;
        private String description;
        @JsonProperty("setupCommand")
        private String setupCommand;
        public String getTitle() { return title; }
        public void setTitle(String v) { this.title = v; }
        public String getDescription() { return description; }
        public void setDescription(String v) { this.description = v; }
        public String getSetupCommand() { return setupCommand; }
        public void setSetupCommand(String v) { this.setupCommand = v; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ChannelConfig {
        private String label;
        private String description;
        private Map<String, Object> schema;

        public String getLabel() { return label; }
        public void setLabel(String v) { this.label = v; }
        public String getDescription() { return description; }
        public void setDescription(String v) { this.description = v; }
        public Map<String, Object> getSchema() { return schema; }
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

    public String getId() { return id; }
    public void setId(String v) { this.id = v; }
    public String getName() { return name; }
    public void setName(String v) { this.name = v; }
    public String getDescription() { return description; }
    public void setDescription(String v) { this.description = v; }
    public String getVersion() { return version; }
    public void setVersion(String v) { this.version = v; }
    public Map<String, Object> getConfigSchema() { return configSchema; }
    public void setConfigSchema(Map<String, Object> v) { this.configSchema = v; }
    public Map<String, ChannelConfig> getChannelConfigs() { return channelConfigs; }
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
    public Activation getActivation() { return activation; }
    public void setActivation(Activation v) { this.activation = v; }
    public Contracts getContracts() { return contracts; }
    public void setContracts(Contracts v) { this.contracts = v; }
    public String getKind() { return kind; }
    public void setKind(String v) { this.kind = v; }
    public List<String> getChannels() { return channels; }
    public void setChannels(List<String> v) { this.channels = v; }
    public List<String> getProviders() { return providers; }
    public void setProviders(List<String> v) { this.providers = v; }
    public Map<String, ToolMeta> getToolMetadata() { return toolMetadata; }
    public void setToolMetadata(Map<String, ToolMeta> v) { this.toolMetadata = v; }
    public Setup getSetup() { return setup; }
    public void setSetup(Setup v) { this.setup = v; }
    public List<String> getAutoEnableWhenConfiguredProviders() { return autoEnableWhenConfiguredProviders; }
    public void setAutoEnableWhenConfiguredProviders(List<String> v) { this.autoEnableWhenConfiguredProviders = v; }
}
