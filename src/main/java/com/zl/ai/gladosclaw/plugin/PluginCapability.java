package com.zl.ai.gladosclaw.plugin;

import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.tools.ToolRegistry;

/**
 * 插件能力注册接口。
 * 每个插件（Java 原生或通过 Bridge 适配）都实现此接口来注册自己的能力。
 */
public interface PluginCapability {

    /**
     * 插件加载时调用，注册工具到 ToolRegistry。
     * @param registry 工具注册表
     */
    default void registerTools(ToolRegistry registry) {}

    /**
     * 带 owner 注册工具（P1-PLUGIN-01）。
     * 默认委托给 {@link #registerTools(ToolRegistry)}；
     * 实现类可覆写为按 owner 注册，使禁用/卸载时可批量反注册。
     *
     * @param registry 工具注册表
     * @param owner    注册者标识（pluginId）
     */
    default void registerTools(ToolRegistry registry, String owner) {
        registerTools(registry);
    }

    /**
     * 插件加载时调用，注册钩子到 HookDispatcher。
     * @param dispatcher 钩子调度器
     */
    default void registerHooks(HookDispatcher dispatcher) {}

    /** Media adapters participate in model selection and the normal generation task lifecycle. */
    default void registerMediaAdapters(com.zl.ai.gladosclaw.providers.media.MediaAdapterPlugins registry, String owner) {}

    /**
     * 插件卸载/禁用时调用，清理资源。
     */
    default void onDisable() {}

    /**
     * 返回插件清单。
     */
    PluginManifest getManifest();
}
