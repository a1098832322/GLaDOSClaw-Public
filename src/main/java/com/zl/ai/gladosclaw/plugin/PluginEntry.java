package com.zl.ai.gladosclaw.plugin;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import com.zl.ai.gladosclaw.extension.ExtensionHealth;

/**
 * 插件运行时条目，保存一个已发现插件的完整状态。
 */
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

    private final String id;
    private final Path pluginDir;
    private volatile PluginManifest manifest;
    private volatile PluginCapability capability;
    private volatile Map<String, Object> config;
    private volatile State state = State.DISCOVERED;
    private volatile Instant loadTime;
    private volatile String error;
    /** 是否为 Node.js 桥接插件 */
    private volatile boolean bridged;
    /** 桥接子进程 PID（仅 bridged 插件） */
    private volatile long bridgePid;
    private volatile ExtensionHealth health = ExtensionHealth.unknown();

    public PluginEntry(String id, Path pluginDir) {
        this.id = id;
        this.pluginDir = pluginDir;
    }

    // ---- Getters/Setters ----

    public String getId() { return id; }
    public Path getPluginDir() { return pluginDir; }
    public PluginManifest getManifest() { return manifest; }
    public void setManifest(PluginManifest v) { this.manifest = v; }
    public PluginCapability getCapability() { return capability; }
    public void setCapability(PluginCapability v) { this.capability = v; }
    public Map<String, Object> getConfig() { return config; }
    public void setConfig(Map<String, Object> v) { this.config = v; }
    public State getState() { return state; }
    public void setState(State v) { this.state = v; }
    public Instant getLoadTime() { return loadTime; }
    public void setLoadTime(Instant v) { this.loadTime = v; }
    public String getError() { return error; }
    public void setError(String v) { this.error = v; }
    public boolean isBridged() { return bridged; }
    public void setBridged(boolean v) { this.bridged = v; }
    public long getBridgePid() { return bridgePid; }
    public void setBridgePid(long v) { this.bridgePid = v; }
    public ExtensionHealth getHealth() { return health; }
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
