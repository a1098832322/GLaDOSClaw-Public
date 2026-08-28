package com.zl.ai.gladosclaw.plugin;

import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.tools.Tool;
import com.zl.ai.gladosclaw.tools.ToolRegistry;

import java.util.List;
import java.util.Map;

/**
 * 将 PluginBridge 适配为 PluginCapability + Tool 接口。
 * 启动时通过 tool.list 发现工具，执行时通过 tool.execute 调用。
 */
public class BridgeToolAdapter implements PluginCapability {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("plugin");

    private final PluginEntry entry;
    private final PluginBridge bridge;

    BridgeToolAdapter(PluginEntry entry, PluginBridge bridge) {
        this.entry = entry;
        this.bridge = bridge;
    }

    /**
     * 为指定插件创建桥接适配器，返回 PluginCapability 或 null。
     */
    public static PluginCapability create(PluginEntry entry, long timeoutMs) {
        return create(entry, timeoutMs, "node");
    }

    public static PluginCapability create(PluginEntry entry, long timeoutMs, String nodeExecutable) {
        PluginBridge bridge = new PluginBridge(entry.getPluginDir(), timeoutMs, nodeExecutable);
        if (!bridge.start()) {
            String err = bridge.getLastError();
            entry.setError(err != null ? err : "启动失败");
            return null;
        }
        BridgeToolAdapter adapter = new BridgeToolAdapter(entry, bridge);
        entry.setBridgePid(bridge.getPid());
        return adapter;
    }

    @Override
    public void registerTools(ToolRegistry registry) {
        registerTools(registry, entry.getId());
    }

    @Override
    public void registerTools(ToolRegistry registry, String owner) {
        BridgeProtocol.Response resp = bridge.sendRequest(BridgeProtocol.METHOD_TOOL_LIST, null);
        if (resp == null || resp.isError()) return;

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tools = (List<Map<String, Object>>) resp.result.get("tools");
        if (tools == null) return;

        for (Map<String, Object> toolDef : tools) {
            String name = (String) toolDef.get("name");
            String desc = (String) toolDef.getOrDefault("description", "");
            @SuppressWarnings("unchecked")
            Map<String, Object> params = (Map<String, Object>) toolDef.getOrDefault("parameters",
                    Map.of("type", "object", "properties", Map.of()));

            Tool tool = new BridgeTool(entry.getId(), name, desc, params, bridge);
            // P1-PLUGIN-01：按 owner（pluginId）注册，禁用/卸载时可批量反注册
            if (!registry.register(tool, owner)) {
                logger.warn("Bridge tool registration rejected (name conflict): " + name
                        + " (plugin: " + entry.getId() + ")");
            } else {
                logger.info("Registered bridge tool: " + name + " (plugin: " + entry.getId() + ")");
            }
        }
    }

    @Override
    public void registerHooks(HookDispatcher dispatcher) {
        // 桥接钩子：向 Node.js 插件转发钩子事件
        BridgeHookAdapter adapter = new BridgeHookAdapter(entry.getId(), bridge);
        adapter.registerHooks(dispatcher);
    }

    @Override
    public void onDisable() {
        bridge.close();
    }

    @Override
    public PluginManifest getManifest() {
        return entry.getManifest();
    }

    /** 返回该插件共用的 Bridge，供通道适配器复用同一个 Node 进程。 */
    PluginBridge getBridge() {
        return bridge;
    }

    /**
     * 桥接工具实现，执行时通过 PluginBridge 发送 tool.execute 到 Node.js 插件。
     */
    static class BridgeTool implements Tool {
        private final String pluginId;
        private final String name;
        private final String description;
        private final Map<String, Object> parameters;
        private final PluginBridge bridge;

        BridgeTool(String pluginId, String name, String desc, Map<String, Object> params, PluginBridge bridge) {
            this.pluginId = pluginId;
            this.name = name;
            this.description = desc;
            this.parameters = params;
            this.bridge = bridge;
        }

        @Override
        public String name() { return name; }

        @Override
        public String description() { return description; }

        @Override
        public Map<String, Object> parameters() { return parameters; }

        @Override
        public String execute(Map<String, Object> args) {
            BridgeProtocol.Response resp = bridge.sendRequest(BridgeProtocol.METHOD_TOOL_EXEC,
                    Map.of("tool", name, "args", args));
            if (resp == null) return "Error: plugin bridge not responding";
            if (resp.isError()) return "Error: " + resp.error.message;
            if (resp.result == null) return "Error: empty result";
            // 优先返回 "content" 字段，否则序列化整个 result
            Object content = resp.result.get("content");
            if (content != null) return content.toString();
            try {
                return BridgeProtocol.MAPPER.writeValueAsString(resp.result);
            } catch (Exception e) {
                return resp.result.toString();
            }
        }
    }
}
