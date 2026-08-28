package com.zl.ai.gladosclaw.config;

import lombok.Data;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 消息通道配置类
 * 通道由 OpenClaw 插件提供，核心持久化启用状态和插件通道参数。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class ChannelsConfig {

    @JsonIgnore
    private final Map<String, ChannelState> entries = new LinkedHashMap<>();

    public ChannelState state(String channelId) {
        if (channelId == null || channelId.isBlank()) return new ChannelState();
        return entries.computeIfAbsent(channelId, ignored -> new ChannelState());
    }

    public boolean isEnabled(String channelId) {
        return entries.get(channelId) != null && entries.get(channelId).isEnabled();
    }

    public void setEnabled(String channelId, boolean enabled) {
        state(channelId).setEnabled(enabled);
    }

    public void updateSettings(String channelId, Map<String, Object> values) {
        if (channelId == null || channelId.isBlank() || values == null) return;
        ChannelState target = state(channelId);
        values.forEach((key, value) -> target.settings.put(key, mergeSetting(target.settings.get(key), value)));
    }

    private static Object mergeSetting(Object existing, Object incoming) {
        if (existing instanceof Map<?, ?> oldMap && incoming instanceof Map<?, ?> newMap) {
            Map<String, Object> merged = new LinkedHashMap<>();
            oldMap.forEach((k, v) -> merged.put(String.valueOf(k), v));
            newMap.forEach((k, v) -> merged.put(String.valueOf(k), mergeSetting(merged.get(String.valueOf(k)), v)));
            return merged;
        }
        return incoming;
    }

    /** Serializes channel ids directly under Config.channels (OpenClaw shape). */
    @JsonAnyGetter
    public Map<String, ChannelState> getEntries() { return entries; }

    /** Accepts dynamically named plugin channels without hard-coded platform fields. */
    @JsonAnySetter
    public void putEntry(String channelId, Object value) {
        if (channelId == null || channelId.isBlank()) return;
        if (value instanceof Map<?, ?> map) {
            ChannelState state = new ChannelState();
            map.forEach((k, v) -> state.settings.put(String.valueOf(k), v));
            Object enabled = state.settings.remove("enabled");
            if (enabled instanceof Boolean b) state.enabled = b;
            entries.put(channelId, state);
        }
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ChannelState {
        private boolean enabled;
        @JsonIgnore private final Map<String, Object> settings = new LinkedHashMap<>();

        @JsonAnyGetter public Map<String, Object> getSettings() { return settings; }
        @JsonAnySetter public void putSetting(String key, Object value) { settings.put(key, value); }
    }

}
