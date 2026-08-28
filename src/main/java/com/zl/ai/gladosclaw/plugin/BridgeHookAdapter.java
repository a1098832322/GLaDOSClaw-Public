package com.zl.ai.gladosclaw.plugin;

import com.zl.ai.gladosclaw.hooks.*;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.util.Map;

/**
 * 将 PluginBridge 适配为 GLaDOS Hook 系统。
 * 注册钩子监听器，当事件触发时转发到 Node.js 插件。
 */
public class BridgeHookAdapter {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("plugin");

    private final String pluginId;
    private final PluginBridge bridge;

    public BridgeHookAdapter(String pluginId, PluginBridge bridge) {
        this.pluginId = pluginId;
        this.bridge = bridge;
    }

    /** 注册插件钩子到 HookDispatcher（HookRegistry 当前为不可变，后续迭代中接入） */
    public void registerHooks(HookDispatcher dispatcher) {
        // HookRegistry 是不可变的，未来支持动态注册后再实现
        Map<HookEvent, java.util.List<HookEntry>> hooks = new java.util.EnumMap<>(HookEvent.class);
        HookEntry entry = new HookEntry(HookMatcher.of("*"), java.util.List.of(new BridgeHookHandler()));
        for (HookEvent event : HookEvent.values()) hooks.put(event, java.util.List.of(entry));
        dispatcher.getRegistry().registerOwner(pluginId, hooks);
        logger.info("Bridge hooks registered", Map.of("plugin", pluginId));
    }

    /**
     * 桥接钩子处理器，通过 PluginBridge 向 Node.js 插件转发钩子事件。
     */
    private class BridgeHookHandler implements HookHandler {
        @Override
        public HookDecision invoke(HookContext context) {
            if (!bridge.isRunning()) return HookDecision.allow(); // fail-open

            Map<String, Object> params = Map.of(
                    "event", context.getEvent().name(),
                    "sessionKey", context.getSessionKey() != null ? context.getSessionKey() : "",
                    "toolName", context.getToolName() != null ? context.getToolName() : ""
            );

            BridgeProtocol.Response resp = bridge.sendRequest(BridgeProtocol.METHOD_HOOK_INVOKE, params);
            if (resp == null || resp.isError()) return HookDecision.allow();

            if (resp.result != null) {
                String action = (String) resp.result.getOrDefault("action", "allow");
                String reason = (String) resp.result.get("reason");
                if ("deny".equals(action)) {
                    return HookDecision.deny(reason != null ? reason : "Blocked by plugin " + pluginId);
                }
            }
            return HookDecision.allow();
        }
    }
}
