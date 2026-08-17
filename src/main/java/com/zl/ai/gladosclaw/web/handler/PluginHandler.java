package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.plugin.PluginEntry;
import com.zl.ai.gladosclaw.plugin.PluginManager;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Map;

/**
 * 插件管理 REST API（/api/plugins）。
 */
public class PluginHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final PluginManager pluginManager;

    public PluginHandler(Config config, SecurityMiddleware security, PluginManager pluginManager) {
        this.config = config;
        this.security = security;
        this.pluginManager = pluginManager;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            String apiPath = "/api/plugins";
            if (apiPath.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleListPlugins(exchange, corsOrigin);
            } else if ((apiPath + "/scan").equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleScan(exchange, corsOrigin);
            } else if (path.startsWith(apiPath + "/")) {
                String rest = path.substring(apiPath.length() + 1);
                handlePluginAction(exchange, corsOrigin, rest, method);
            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Plugin API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson(e.getMessage()), corsOrigin);
        }
    }

    /** GET /api/plugins */
    private void handleListPlugins(HttpExchange exchange, String corsOrigin) throws IOException {
        Collection<PluginEntry> plugins = pluginManager.listAll();
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("nodeAvailable", pluginManager.isNodeAvailable());
        ArrayNode arr = result.putArray("plugins");
        for (PluginEntry p : plugins) {
            arr.add(buildPluginJson(p));
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /** POST /api/plugins/scan */
    private void handleScan(HttpExchange exchange, String corsOrigin) throws IOException {
        var newPlugins = pluginManager.scan();
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("newCount", newPlugins.size());
        result.put("totalCount", pluginManager.count());
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /** 处理 /api/plugins/{id}/{action} */
    private void handlePluginAction(HttpExchange exchange, String corsOrigin, String rest, String method) throws IOException {
        String[] parts = rest.split("/", 2);
        String pluginId = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
        String action = parts.length > 1 ? parts[1] : "";

        if (WebUtils.HTTP_METHOD_GET.equals(method) && action.isEmpty()) {
            // GET /api/plugins/{id}
            PluginEntry p = pluginManager.get(pluginId);
            if (p == null) { WebUtils.sendNotFound(exchange, corsOrigin); return; }
            WebUtils.sendJson(exchange, 200, buildPluginJson(p), corsOrigin);

        } else if ((WebUtils.HTTP_METHOD_PUT.equals(method) || WebUtils.HTTP_METHOD_POST.equals(method)) && "enable".equals(action)) {
            boolean ok = pluginManager.enable(pluginId);
            PluginEntry entry = pluginManager.get(pluginId);
            String errMsg = (entry != null && entry.getError() != null) ? entry.getError() : "Failed to enable";
            WebUtils.sendJson(exchange, ok ? 200 : 500,
                    ok ? WebUtils.successJson("插件已启用") : WebUtils.errorJson(errMsg), corsOrigin);

        } else if ((WebUtils.HTTP_METHOD_PUT.equals(method) || WebUtils.HTTP_METHOD_POST.equals(method)) && "disable".equals(action)) {
            boolean ok = pluginManager.disable(pluginId);
            WebUtils.sendJson(exchange, ok ? 200 : 500,
                    ok ? WebUtils.successJson("插件已禁用") : WebUtils.errorJson("禁用失败"), corsOrigin);

        } else if ((WebUtils.HTTP_METHOD_PUT.equals(method) || WebUtils.HTTP_METHOD_POST.equals(method)) && "reload".equals(action)) {
            boolean ok = pluginManager.reload(pluginId);
            WebUtils.sendJson(exchange, ok ? 200 : 500,
                    ok ? WebUtils.successJson("插件已重载") : WebUtils.errorJson("重载失败"), corsOrigin);

        } else if ((WebUtils.HTTP_METHOD_DELETE.equals(method) || WebUtils.HTTP_METHOD_POST.equals(method)) && action.isEmpty()) {
            boolean ok = pluginManager.uninstall(pluginId);
            WebUtils.sendJson(exchange, ok ? 200 : 404,
                    ok ? WebUtils.successJson("插件已卸载") : WebUtils.errorJson("插件未找到"), corsOrigin);

        } else {
            WebUtils.sendNotFound(exchange, corsOrigin);
        }
    }

    private ObjectNode buildPluginJson(PluginEntry p) {
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        node.put("id", p.getId());
        node.put("name", p.getDisplayName());
        node.put("version", p.getVersion());
        node.put("type", p.getTypeLabel());
        node.put("state", p.getState().name().toLowerCase());
        node.put("bridged", p.isBridged());
        node.put("active", p.isActive());
        if (p.getManifest() != null && p.getManifest().getDescription() != null) {
            node.put("description", p.getManifest().getDescription());
        }
        if (p.getError() != null) {
            node.put("error", p.getError());
        }
        return node;
    }
}
