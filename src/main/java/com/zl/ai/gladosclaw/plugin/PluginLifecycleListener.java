package com.zl.ai.gladosclaw.plugin;

/** Generic plugin lifecycle callback. Consumers decide which plugin capabilities they care about. */
public interface PluginLifecycleListener {
    default void onPluginEnabled(PluginEntry entry) {}
    default void onPluginDisabled(PluginEntry entry) {}
    default void onPluginRefreshed(PluginEntry entry) {}
}
