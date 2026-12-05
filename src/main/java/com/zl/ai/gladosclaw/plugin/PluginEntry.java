package com.zl.ai.gladosclaw.plugin;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import com.zl.ai.gladosclaw.extension.ExtensionHealth;
import lombok.RequiredArgsConstructor;
import lombok.Getter;
import lombok.Setter;

/**
 * 插件运行时条目，保存一个已发现插件的完整状态。
 */
@RequiredArgsConstructor
public class PluginEntry {

    public enum State {
        /** 已发现但尚未加载 */
        DISCOVERED,
        /** 清单已校验 */
        VALIDATED,
        /** 已加载到内存（能力已注册） */
        LOADED,
        /** 已启用（正在运行） */
        ENABLED,
        /** 已禁用（能力已注销） */
        DISABLED,
        /** 加载或运行时出错 */
        ERROR
    }

    @Getter
    private final String id;
    @Getter
    private final Path pluginDir;
    @Getter
    @Setter
    private volatile PluginManifest manifest;
    @Getter
    @Setter
    private volatile PluginCapability capability;
    @Getter
    private volatile Map<String, Object> config;
    @Getter
    @Setter
    private volatile State state = State.DISCOVERED;
    @Getter
    @Setter
    private volatile Instant loadTime;
    @Getter
    @Setter
    private volatile String error;
    /** 是否为 Node.js 桥接插件 */
    @Getter
    @Setter
    private volatile boolean bridged;
    /** 桥接子进程 PID（仅 bridged 插件） */
    @Getter
    @Setter
    private volatile long bridgePid;
    @Getter
    private volatile ExtensionHealth health = ExtensionHealth.unknown();

    // ---- Getters/Setters ----

    public void setConfig(Map<String, Object> v) { this.config = v; }

    public void setHealth(ExtensionHealth health) { this.health = health == null ? ExtensionHealth.unknown() : health; }

    /** 获取显示名称 */
    public String getDisplayName() {
        return manifest != null && manifest.getName() != null ? manifest.getName() : id;
    }

    /** 获取类型标签 */
    public String getTypeLabel() {
        return manifest != null ? manifest.getTypeLabel() : "unknown";
    }

    /** 获取版本 */
    public String getVersion() {
        return manifest != null && manifest.getVersion() != null ? manifest.getVersion() : "0.0.0";
    }

    /** 是否处于活跃状态 */
    public boolean isActive() {
        return state == State.ENABLED;
    }
}
