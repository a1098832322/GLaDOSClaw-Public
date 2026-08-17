package com.zl.ai.gladosclaw.plugin;

import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.tools.ToolRegistry;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 插件生命周期管理器（单例）。
 * 负责插件的发现、加载、启用、禁用、热重载和卸载。
 */
public class PluginManager {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("plugin");

    private final PluginLoader loader;
    private final ToolRegistry toolRegistry;
    private final HookDispatcher hookDispatcher;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Map<String, PluginEntry> plugins = new ConcurrentHashMap<>();
    private volatile boolean initialized;

    /** Node.js 桥接超时（毫秒） */
    private volatile long bridgeTimeoutMs = 30_000;

    public PluginManager(String workspace, ToolRegistry toolRegistry, HookDispatcher hookDispatcher) {
        this.loader = new PluginLoader(workspace);
        this.toolRegistry = toolRegistry;
        this.hookDispatcher = hookDispatcher;
    }

    // ---- 初始化 ----

    /** 启动时扫描并加载所有插件 */
    public void initialize() {
        if (initialized) return;
        lock.writeLock().lock();
        try {
            if (initialized) return;
            // 确保插件目录存在
            ensurePluginDirs();
            List<PluginEntry> discovered = loader.discover();
            for (PluginEntry entry : discovered) {
                plugins.put(entry.getId(), entry);
                loader.load(entry);
                // 自动启用设为 onStartup 的插件
                if (entry.getManifest() != null && entry.getManifest().isAutoStart()) {
                    enable(entry.getId());
                }
            }
            initialized = true;
            logger.info("PluginManager initialized", Map.of(
                    "total", plugins.size(),
                    "enabled", plugins.values().stream().filter(PluginEntry::isActive).count()));
        } finally {
            lock.writeLock().unlock();
        }
    }

    // ---- 生命周期操作 ----

    /** 启用插件 */
    public boolean enable(String id) {
        PluginEntry entry = get(id);
        if (entry == null) return false;

        lock.writeLock().lock();
        try {
            if (entry.getState() == PluginEntry.State.ENABLED) return true;
            if (entry.getState() == PluginEntry.State.ERROR) {
                logger.warn("Cannot enable plugin in error state, attempting reload", Map.of("id", id));
                entry.setError(null);
                loader.load(entry);
                if (entry.getState() == PluginEntry.State.ERROR) return false;
            }

            PluginCapability capability = entry.getCapability();
            if (capability == null) {
                // 桥接插件：通过 PluginBridge 创建适配器
                if (PluginLoader.isNodePlugin(entry.getPluginDir())) {
                    capability = BridgeToolAdapter.create(entry, bridgeTimeoutMs);
                    if (capability == null) {
                        entry.setState(PluginEntry.State.ERROR);
                        // error 已在 BridgeToolAdapter.create() 中设置
                        return false;
                    }
                    entry.setBridged(true);
                } else {
                    entry.setState(PluginEntry.State.ERROR);
                    entry.setError("未知的插件类型：既无 PluginCapability 也不是 Node.js 插件（需要 package.json + dist/index.js）");
                    return false;
                }
                entry.setCapability(capability);
            }

            capability.registerTools(toolRegistry);
            capability.registerHooks(hookDispatcher);
            entry.setState(PluginEntry.State.ENABLED);
            logger.info("Plugin enabled", Map.of("id", id));
            return true;
        } catch (Exception e) {
            entry.setState(PluginEntry.State.ERROR);
            entry.setError(e.getMessage());
            logger.error("Failed to enable plugin", Map.of("id", id, "error", e.getMessage()));
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** 禁用插件 */
    public boolean disable(String id) {
        PluginEntry entry = get(id);
        if (entry == null) return false;

        lock.writeLock().lock();
        try {
            if (entry.getCapability() != null) {
                entry.getCapability().onDisable();
            }
            entry.setState(PluginEntry.State.DISABLED);
            logger.info("Plugin disabled", Map.of("id", id));
            return true;
        } catch (Exception e) {
            logger.error("Failed to disable plugin", Map.of("id", id, "error", e.getMessage()));
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** 热重载插件 */
    public boolean reload(String id) {
        disable(id);
        PluginEntry entry = get(id);
        if (entry != null) {
            entry.setCapability(null);
            loader.load(entry);
        }
        return enable(id);
    }

    /** 卸载插件 */
    public boolean uninstall(String id) {
        disable(id);
        return plugins.remove(id) != null;
    }

    /** 重新扫描目录并加载新插件 */
    public List<PluginEntry> scan() {
        List<PluginEntry> newEntries = loader.rediscover(plugins.values());
        for (PluginEntry entry : newEntries) {
            plugins.put(entry.getId(), entry);
            loader.load(entry);
        }
        return newEntries;
    }

    // ---- 查询 ----

    public PluginEntry get(String id) {
        return plugins.get(id);
    }

    public Collection<PluginEntry> listAll() {
        return Collections.unmodifiableCollection(plugins.values());
    }

    public List<PluginEntry> listEnabled() {
        return plugins.values().stream()
                .filter(PluginEntry::isActive)
                .toList();
    }

    public int count() {
        return plugins.size();
    }

    public boolean isInitialized() {
        return initialized;
    }

    // ---- 配置 ----

    public void setBridgeTimeoutMs(long ms) {
        this.bridgeTimeoutMs = ms;
    }

    public long getBridgeTimeoutMs() {
        return bridgeTimeoutMs;
    }

    public PluginLoader getLoader() {
        return loader;
    }

    /** 检查 Node.js 是否可用 */
    public boolean isNodeAvailable() {
        try {
            ProcessBuilder pb = new ProcessBuilder("node", "--version");
            Process p = pb.start();
            int exitCode = p.waitFor();
            return exitCode == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void ensurePluginDirs() {
        try {
            java.nio.file.Files.createDirectories(loader.getWorkspacePluginDir());
            logger.info("Plugin directory ensured", Map.of("path", loader.getWorkspacePluginDir().toString()));
        } catch (java.io.IOException e) {
            logger.warn("Failed to create plugin directory: " + e.getMessage());
        }
    }
}
