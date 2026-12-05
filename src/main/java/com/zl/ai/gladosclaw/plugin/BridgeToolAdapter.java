package com.zl.ai.gladosclaw.plugin;

import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.tools.Tool;
import com.zl.ai.gladosclaw.tools.ToolCapability;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.tools.SecurityApprovalAware;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;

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

            ToolCapability capability = pluginCapability(toolDef);
            Tool tool = new BridgeTool(entry.getId(), name, desc, params, bridge, capability);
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
    public void registerMediaAdapters(com.zl.ai.gladosclaw.providers.media.MediaAdapterPlugins registry, String owner) {
        BridgeProtocol.Response response = bridge.sendRequest("media.list", Map.of());
        if (response == null || response.isError() || response.result == null) return;
        Object packages = response.result.get("packages");
        if (!(packages instanceof java.util.List<?> list)) return;
        for (Object value : list) {
            var pack = com.zl.ai.gladosclaw.providers.media.MediaAdapterCatalog.copy(value,
                    com.zl.ai.gladosclaw.providers.media.MediaAdapterPack.class);
            registry.register(owner, new com.zl.ai.gladosclaw.providers.media.MediaAdapterPlugin() {
                public com.zl.ai.gladosclaw.providers.media.MediaAdapterPack describe() { return pack; }
                private com.fasterxml.jackson.databind.JsonNode call(String method, String operation,
                        com.fasterxml.jackson.databind.JsonNode context, Connection connection) throws java.io.IOException {
                    Map<String, Object> args = new java.util.LinkedHashMap<>();
                    args.put("adapter", pack.getId()); args.put("operation", operation); args.put("context", context);
                    if (connection != null) args.put("connection", connection);
                    var result = bridge.sendRequest("media." + method, args);
                    if (result == null || result.isError() || result.result == null)
                        throw new java.io.IOException("媒体插件调用失败：" + method);
                    return com.zl.ai.gladosclaw.providers.media.MediaAdapterCatalog.JSON.valueToTree(result.result.get("value"));
                }
                public com.fasterxml.jackson.databind.JsonNode prepare(String op, com.fasterxml.jackson.databind.JsonNode context) throws Exception { return call("prepare", op, context, null); }
                public com.fasterxml.jackson.databind.JsonNode submit(String op, com.fasterxml.jackson.databind.JsonNode context, Connection connection, com.zl.ai.gladosclaw.runtime.CancellationToken token) throws Exception { token.throwIfCancelled(); return call("submit", op, context, connection); }
                public com.fasterxml.jackson.databind.JsonNode query(String op, com.fasterxml.jackson.databind.JsonNode context, Connection connection, com.zl.ai.gladosclaw.runtime.CancellationToken token) throws Exception { token.throwIfCancelled(); return call("query", op, context, connection); }
                public com.fasterxml.jackson.databind.JsonNode outputs(String op, com.fasterxml.jackson.databind.JsonNode context, Connection connection, com.zl.ai.gladosclaw.runtime.CancellationToken token) throws Exception { token.throwIfCancelled(); return call("outputs", op, context, connection); }
                public void cancel(String op, com.fasterxml.jackson.databind.JsonNode context, Connection connection) throws Exception { call("cancel", op, context, connection); }
            });
        }
    }

    private static ToolCapability pluginCapability(Map<String, Object> definition) {
        // The bridge protocol is intentionally conservative when older plugins
        // do not publish the optional capability fields.
        return ToolCapability.forPlugin(new ToolCapability.MapView() {
            @Override public List<String> capabilities() {
                Object value = definition.get("capabilities");
                if (!(value instanceof List<?> list)) return List.of("external");
                return list.stream().filter(String.class::isInstance).map(String.class::cast).toList();
            }
            @Override public ToolCapability.SideEffectType sideEffectType() {
                try { return ToolCapability.SideEffectType.valueOf(String.valueOf(
                        definition.getOrDefault("sideEffectType", "EXTERNAL"))); }
                catch (IllegalArgumentException ignored) { return ToolCapability.SideEffectType.EXTERNAL; }
            }
            @Override public boolean supportsCancellation() { return Boolean.TRUE.equals(definition.get("supportsCancellation")); }
            @Override public boolean supportsIdempotency() { return Boolean.TRUE.equals(definition.get("supportsIdempotency")); }
            @Override public boolean requiresSandbox() { return !Boolean.FALSE.equals(definition.get("requiresSandbox")); }
            @Override public ToolCapability.NetworkBehavior networkBehavior() {
                try { return ToolCapability.NetworkBehavior.valueOf(String.valueOf(
                        definition.getOrDefault("networkBehavior", "EXTERNAL"))); }
                catch (IllegalArgumentException ignored) { return ToolCapability.NetworkBehavior.EXTERNAL; }
            }
            @Override public boolean declared() {
                return definition.containsKey("capabilities") || definition.containsKey("sideEffectType");
            }
        });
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
    static class BridgeTool implements Tool, SecurityApprovalAware {
        private final String pluginId;
        private final String name;
        private final String description;
        private final Map<String, Object> parameters;
        private final PluginBridge bridge;
        private final ToolCapability capability;
        private volatile SecurityApprovalService approvalService;
        private final ThreadLocal<String> sessionKey = new ThreadLocal<>();
        private final ThreadLocal<AgentExecutionContext> executionContext = new ThreadLocal<>();

        BridgeTool(String pluginId, String name, String desc, Map<String, Object> params,
                   PluginBridge bridge, ToolCapability capability) {
            this.pluginId = pluginId;
            this.name = name;
            this.description = desc;
            this.parameters = params;
            this.bridge = bridge;
            this.capability = capability == null ? ToolCapability.forPlugin(null) : capability;
        }

        @Override
        public String name() { return name; }

        @Override
        public String description() { return description; }

        @Override
        public Map<String, Object> parameters() { return parameters; }

        @Override
        public String execute(Map<String, Object> args) {
            OperationDescriptor operation = OperationDescriptor.builder(
                            "plugin:" + pluginId + ":" + name,
                            capability.sideEffectType() == ToolCapability.SideEffectType.READ_ONLY
                                    ? OperationDescriptor.OperationKind.NETWORK_REQUEST
                                    : OperationDescriptor.OperationKind.UNKNOWN)
                    .externalSideEffect(capability.sideEffectType() != ToolCapability.SideEffectType.READ_ONLY)
                    .risk(OperationDescriptor.Risk.NORMAL)
                    .effectScope("plugin:" + pluginId)
                    .authority(executionContext.get(), sessionKey.get())
                    .build();
            String authorizationError = OperationApproval.check(null, approvalService,
                    sessionKey.get(), executionContext.get(), operation,
                    "插件工具 " + name + " 请求执行外部能力",
                    "plugin " + pluginId + " " + name, "plugin:" + pluginId);
            if (authorizationError != null) return "Error: " + authorizationError;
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

        @Override public void setApprovalService(SecurityApprovalService service) { approvalService = service; }
        @Override public void setApprovalSessionKey(String value) { if (value == null) sessionKey.remove(); else sessionKey.set(value); }
        @Override public void setApprovalExecutionContext(AgentExecutionContext value) {
            if (value == null) executionContext.remove(); else executionContext.set(value);
        }
        @Override public void clearApprovalContext() { sessionKey.remove(); executionContext.remove(); }
    }
}
