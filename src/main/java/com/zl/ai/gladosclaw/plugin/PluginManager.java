package com.zl.ai.gladosclaw.plugin;

import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.extension.ExtensionHealth;
import lombok.Getter;
import lombok.Setter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 插件生命周期管理器（单例）。
 * 负责插件的发现、加载、启用、禁用、热重载和卸载。
 */
public class PluginManager {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("plugin");

    @Getter
    private final PluginLoader loader;
    @Getter
    private final com.zl.ai.gladosclaw.providers.media.MediaAdapterPlugins mediaAdapters = new com.zl.ai.gladosclaw.providers.media.MediaAdapterPlugins();
    private final ToolRegistry toolRegistry;
    private final HookDispatcher hookDispatcher;
    private final PluginStateStore stateStore;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Map<String, PluginEntry> plugins = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<PluginLifecycleListener> lifecycleListeners = new CopyOnWriteArrayList<>();
    @Getter
    private volatile boolean initialized;
    private volatile String nodeExecutablePath = "node";

    /** Node.js 桥接超时（毫秒） */
    @Getter
    @Setter
    private volatile long bridgeTimeoutMs = 30_000;

    public PluginManager(String workspace, ToolRegistry toolRegistry, HookDispatcher hookDispatcher) {
        this.loader = new PluginLoader(workspace);
        this.toolRegistry = toolRegistry;
        this.hookDispatcher = hookDispatcher;
        this.stateStore = new PluginStateStore(workspace);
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
                // A user choice overrides the manifest default. This keeps
                // manual enable/disable decisions across service restarts
                // without changing a third-party plugin package.
                Boolean override = stateStore.getEnabledOverride(entry.getId()).orElse(null);
                if (override != null ? override
                        : entry.getManifest() != null && entry.getManifest().isAutoStart()) {
                    enableInternal(entry.getId());
                } else if (override != null) {
                    disableInternal(entry.getId());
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
        boolean enabled = enableInternal(id);
        if (enabled) stateStore.setEnabled(id, true);
        if (enabled) notifyEnabled(get(id));
        return enabled;
    }

    private boolean enableInternal(String id) {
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
                    capability = BridgeToolAdapter.create(entry, bridgeTimeoutMs, resolveNodeExecutable());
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

            // P1-PLUGIN-01：按 owner（pluginId）注册，便于禁用/卸载时批量反注册
            capability.registerTools(toolRegistry, id);
            capability.registerHooks(hookDispatcher);
            capability.registerMediaAdapters(mediaAdapters, id);
            entry.setState(PluginEntry.State.ENABLED);
            entry.setHealth(ExtensionHealth.healthy("enabled"));
            logger.info("Plugin enabled", Map.of("id", id));
            return true;
        } catch (Exception e) {
            mediaAdapters.unregisterOwner(id);
            entry.setState(PluginEntry.State.ERROR);
            entry.setError(e.getMessage());
            entry.setHealth(ExtensionHealth.failed(e.getMessage()));
            logger.error("Failed to enable plugin", Map.of("id", id, "error", e.getMessage()));
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** 禁用插件 */
    public boolean disable(String id) {
        boolean disabled = disableInternal(id);
        if (disabled) stateStore.setEnabled(id, false);
        if (disabled) notifyDisabled(get(id));
        return disabled;
    }

    private boolean disableInternal(String id) {
        PluginEntry entry = get(id);
        if (entry == null) return false;

        lock.writeLock().lock();
        try {
            if (entry.getCapability() != null) {
                entry.getCapability().onDisable();
            }
            hookDispatcher.unregisterOwner(id);
            // P1-PLUGIN-01：禁用时可靠反注册该插件注册的所有工具，
            // 避免"界面已禁用、能力仍可被模型调用"的不一致状态
            toolRegistry.unregisterAllByOwner(id);
            mediaAdapters.unregisterOwner(id);
            entry.setState(PluginEntry.State.DISABLED);
            entry.setHealth(ExtensionHealth.stopped());
            logger.info("Plugin disabled", Map.of("id", id));
            return true;
        } catch (Exception e) {
            logger.error("Failed to disable plugin", Map.of("id", id, "error", e.getMessage()));
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 热重载插件。
     *
     * <p>整段 disable → load → enable 必须持有同一把写锁：三步各自加解锁会留下
     * 中间窗口，并发的 enable/delete 可以插进来，最终状态取决于调度顺序而不是
     * 用户的最后一次操作。因此这里直接调用不加锁的内部实现，由本方法统一持锁。</p>
     */
    public boolean reload(String id) {
        lock.writeLock().lock();
        try {
            boolean wasEnabled = disableInternal(id);
            PluginEntry entry = get(id);
            if (entry == null) return false;
            entry.setCapability(null);
            loader.load(entry);
            if (wasEnabled) return enableInternal(id);
            // 原本就未启用：重载只重新加载定义，不擅自改变启用状态。
            return entry.getState() != PluginEntry.State.ERROR;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** 卸载插件 */
    public boolean uninstall(String id) {
        disable(id);
        stateStore.remove(id);
        return plugins.remove(id) != null;
    }

    /** Removes a saved activation choice when an external handler deletes a plugin directory. */
    public void removePersistedState(String id) {
        stateStore.remove(id);
    }

    /** 重新扫描目录并加载新插件 */
    public List<PluginEntry> scan() {
        List<PluginEntry> newEntries = loader.rediscover(plugins.values());
        for (PluginEntry entry : newEntries) {
            plugins.put(entry.getId(), entry);
            loader.load(entry);
            notifyRefreshed(entry);
        }
        return newEntries;
    }

    /**
     * Refreshes entries after an on-disk installation or update. Unlike scan(),
     * this also reloads an existing plugin id whose files were replaced.
     */
    public List<PluginEntry> refresh() {
        lock.writeLock().lock();
        try {
            List<PluginEntry> discovered = loader.discover();
            for (PluginEntry entry : discovered) {
                PluginEntry previous = plugins.get(entry.getId());
                if (previous != null && previous.isActive()) {
                    disableInternal(entry.getId());
                }
                plugins.put(entry.getId(), entry);
                loader.load(entry);
                Boolean override = stateStore.getEnabledOverride(entry.getId()).orElse(null);
                if (override != null) {
                    if (override) enableInternal(entry.getId());
                    else disableInternal(entry.getId());
                }
                notifyRefreshed(entry);
            }
            return discovered;
        } finally {
            lock.writeLock().unlock();
        }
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

    // ---- 配置 ----

    /** Sets the Node.js executable or a bin directory containing node. */
    public void setNodeExecutablePath(String path) {
        this.nodeExecutablePath = path == null || path.isBlank() ? "node" : path.trim();
    }

    public String getNodeExecutablePath() {
        return resolveNodeExecutable();
    }

    public void addLifecycleListener(PluginLifecycleListener listener) {
        if (listener != null) lifecycleListeners.addIfAbsent(listener);
    }

    public void removeLifecycleListener(PluginLifecycleListener listener) {
        lifecycleListeners.remove(listener);
    }

    /** Exposes the already-created bridge to capability-specific registries. */
    public Optional<PluginBridge> bridgeFor(PluginEntry entry) {
        if (entry == null || !(entry.getCapability() instanceof BridgeToolAdapter adapter)) return Optional.empty();
        return Optional.of(adapter.getBridge());
    }

    private void notifyEnabled(PluginEntry entry) {
        if (entry == null) return;
        lifecycleListeners.forEach(listener -> { try { listener.onPluginEnabled(entry); } catch (Exception e) {
            logger.warn("Plugin lifecycle listener failed", Map.of("plugin", entry.getId(), "error", String.valueOf(e.getMessage())));
        }});
    }

    private void notifyDisabled(PluginEntry entry) {
        if (entry == null) return;
        lifecycleListeners.forEach(listener -> { try { listener.onPluginDisabled(entry); } catch (Exception e) {
            logger.warn("Plugin lifecycle listener failed", Map.of("plugin", entry.getId(), "error", String.valueOf(e.getMessage())));
        }});
    }

    private void notifyRefreshed(PluginEntry entry) {
        if (entry == null) return;
        lifecycleListeners.forEach(listener -> { try { listener.onPluginRefreshed(entry); } catch (Exception e) {
            logger.warn("Plugin lifecycle listener failed", Map.of("plugin", entry.getId(), "error", String.valueOf(e.getMessage())));
        }});
    }

    /** 检查 Node.js 是否可用 */
    public boolean isNodeAvailable() {
        try {
            ProcessBuilder pb = new ProcessBuilder(resolveNodeExecutable(), "--version");
            Process p = pb.start();
            int exitCode = p.waitFor();
            return exitCode == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private String resolveNodeExecutable() {
        String configured = nodeExecutablePath == null ? "" : nodeExecutablePath.trim();
        if (configured.isEmpty()) return "node";
        if (configured.startsWith("~/")) {
            configured = Paths.get(System.getProperty("user.home"), configured.substring(2)).toString();
        }
        return configured;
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
