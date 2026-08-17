package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.util.*;

/**
 * 处理 LLM 提供商 API（/api/providers）。
 * 支持完整的 CRUD：列表、查询、创建、更新、删除。
 */
public class ProvidersHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final AgentRuntime agentRuntime;

    public ProvidersHandler(Config config, SecurityMiddleware security, AgentRuntime agentRuntime) {
        this.config = config;
        this.security = security;
        this.agentRuntime = agentRuntime;
    }

    /**
     * 入口路由：按路径和 HTTP 方法分发操作。
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            // GET /api/providers - 列出所有提供商
            if (WebUtils.API_PROVIDERS.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleGetProviders(exchange, corsOrigin);
            }
            // POST /api/providers - 添加新提供商
            else if (WebUtils.API_PROVIDERS.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleAddProvider(exchange, corsOrigin);
            }
            // PUT /api/providers/{name} - 更新提供商
            // DELETE /api/providers/{name} - 删除提供商
            else if (path.startsWith(WebUtils.API_PROVIDERS + WebUtils.PATH_SEPARATOR)) {
                String name = path.substring(WebUtils.API_PROVIDERS.length() + 1);
                if (name.isEmpty()) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Provider name is required"), corsOrigin);
                    return;
                }

                if (WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                    handleDeleteProvider(exchange, name, corsOrigin);
                } else if (WebUtils.HTTP_METHOD_PUT.equals(method) || WebUtils.HTTP_METHOD_POST.equals(method)) {
                    handleUpdateProvider(exchange, name, corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
                }
            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Providers API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson(e.getMessage()), corsOrigin);
        }
    }

    /**
     * GET /api/providers — 列出所有提供商（动态迭代 Map）。
     */
    private void handleGetProviders(HttpExchange exchange, String corsOrigin) throws IOException {
        ArrayNode providers = WebUtils.MAPPER.createArrayNode();
        ProvidersConfig pc = config.getProviders();

        for (String name : pc.getProviderNames()) {
            ProvidersConfig.ProviderConfig p = pc.getByName(name);
            if (p != null) {
                addProviderInfo(providers, name, p);
            }
        }
        WebUtils.sendJson(exchange, 200, providers, corsOrigin);
    }

    /**
     * POST /api/providers — 添加新提供商。
     */
    private void handleAddProvider(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);

        String name = json.has("name") ? json.get("name").asText().trim() : "";
        if (name.isEmpty()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Provider name is required"), corsOrigin);
            return;
        }

        // 名称校验：只能包含字母、数字、连字符、下划线
        if (!name.matches("^[a-zA-Z0-9_-]+$")) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("Provider name can only contain letters, numbers, hyphens and underscores"), corsOrigin);
            return;
        }

        ProvidersConfig pc = config.getProviders();

        // 检查是否已存在
        if (pc.getByName(name) != null) {
            WebUtils.sendJson(exchange, 409,
                    WebUtils.errorJson("Provider '" + name + "' already exists"), corsOrigin);
            return;
        }

        String apiBase = json.has("apiBase") ? json.get("apiBase").asText().trim()
                : ProvidersConfig.getDefaultApiBase(name);
        String apiKey = json.has("apiKey") ? json.get("apiKey").asText().trim() : "";
        String displayName = json.has("displayName") ? json.get("displayName").asText().trim() : "";

        ProvidersConfig.ProviderConfig newProvider = new ProvidersConfig.ProviderConfig(apiBase);
        if (!apiKey.isEmpty()) {
            newProvider.setApiKey(apiKey);
        }
        if (!displayName.isEmpty()) {
            newProvider.setDisplayName(displayName);
        }

        pc.addProvider(name, newProvider);
        WebUtils.saveConfig(config, logger);

        logger.info("Provider added", Map.of("name", name, "apiBase", apiBase));
        WebUtils.sendJson(exchange, 201,
                WebUtils.successJson("提供商 '" + name + "' 已添加"), corsOrigin);
    }

    /**
     * PUT /api/providers/{name} — 更新提供商配置。
     */
    private void handleUpdateProvider(HttpExchange exchange, String name, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);

        ProvidersConfig.ProviderConfig provider = getProviderByName(name);
        if (provider == null) {
            WebUtils.sendJson(exchange, 404,
                    WebUtils.errorJson("Provider '" + name + "' not found"), corsOrigin);
            return;
        }

        if (json.has("apiKey") && !WebUtils.isSecretMasked(json.get("apiKey").asText())) {
            provider.setApiKey(json.get("apiKey").asText());
        }
        if (json.has("apiBase")) {
            provider.setApiBase(json.get("apiBase").asText());
        }
        if (json.has("displayName")) {
            String displayName = json.get("displayName").asText().trim();
            provider.setDisplayName(displayName.isEmpty() ? null : displayName);
        }

        WebUtils.saveConfig(config, logger);

        // 热重载 Provider，使新配置立即生效
        if (agentRuntime != null) {
            agentRuntime.reloadModel();
        }
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("提供商已更新"), corsOrigin);
    }

    /**
     * DELETE /api/providers/{name} — 删除提供商及其关联的模型。
     */
    private void handleDeleteProvider(HttpExchange exchange, String name, String corsOrigin) throws IOException {
        ProvidersConfig pc = config.getProviders();

        // 不允许删除最后一个提供商
        if (pc.getProviderCount() <= 1) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("Cannot delete the last provider. At least one provider must remain."),
                    corsOrigin);
            return;
        }

        if (pc.getByName(name) == null) {
            WebUtils.sendJson(exchange, 404,
                    WebUtils.errorJson("Provider '" + name + "' not found"), corsOrigin);
            return;
        }

        // 检查是否当前激活的模型使用此提供商
        String activeModel = config.getAgent().getModel();
        if (activeModel != null && !activeModel.isEmpty()) {
            ModelsConfig.ModelDefinition activeDef = config.getModels().getDefinitions().get(activeModel);
            if (activeDef != null && name.equals(activeDef.getProvider())) {
                WebUtils.sendJson(exchange, 400,
                        WebUtils.errorJson("Cannot delete provider '" + name
                                + "' because the currently active model '" + activeModel
                                + "' is using it. Please switch to another model first."),
                        corsOrigin);
                return;
            }
        }

        // 删除关联的模型
        ModelsConfig modelsConfig = config.getModels();
        List<String> removedModels = new ArrayList<>();
        Iterator<Map.Entry<String, ModelsConfig.ModelDefinition>> iter =
                modelsConfig.getDefinitions().entrySet().iterator();
        while (iter.hasNext()) {
            Map.Entry<String, ModelsConfig.ModelDefinition> entry = iter.next();
            if (name.equals(entry.getValue().getProvider())) {
                removedModels.add(entry.getKey());
                iter.remove();
            }
        }

        // 删除提供商
        pc.removeProvider(name);
        WebUtils.saveConfig(config, logger);

        // 热重载
        if (agentRuntime != null) {
            agentRuntime.reloadModel();
        }

        String msg = "Provider '" + name + "' deleted successfully";
        if (!removedModels.isEmpty()) {
            msg += ". Also removed " + removedModels.size() + " associated model(s): "
                    + String.join(", ", removedModels);
        }

        logger.info("Provider deleted", Map.of("name", name, "removedModels", removedModels.toString()));
        WebUtils.sendJson(exchange, 200, WebUtils.successJson(msg), corsOrigin);
    }

    // ==================== 辅助方法 ====================

    /**
     * 向 providers 数组追加一个描述单个 Provider 的节点。
     */
    private void addProviderInfo(ArrayNode providers, String name, ProvidersConfig.ProviderConfig pc) {
        ObjectNode provider = WebUtils.MAPPER.createObjectNode();
        provider.put("name", name);
        provider.put("displayName", pc.getDisplayName() != null ? pc.getDisplayName() : "");
        provider.put("apiBase", pc.getApiBase() != null
                ? pc.getApiBase() : ProvidersConfig.getDefaultApiBase(name));
        provider.put("apiKey", WebUtils.maskSecret(pc.getApiKey()));
        provider.put("authorized", pc.isValid());
        providers.add(provider);
    }

    /**
     * 根据名称获取 Provider 配置（供 ModelsHandler / ConfigHandler 使用）。
     */
    public ProvidersConfig.ProviderConfig getProviderByName(String name) {
        return config.getProviders().getByName(name);
    }

    /**
     * 获取当前第一个有效 Provider 名称。
     */
    public String getCurrentProvider() {
        ProvidersConfig pc = config.getProviders();
        // 查找任意第一个有效的
        for (String name : pc.getProviderNames()) {
            ProvidersConfig.ProviderConfig p = pc.getByName(name);
            if (p != null && p.isValid()) return name;
        }
        return "";
    }

    /**
     * 判断 Provider 配置是否有效。
     */
    private boolean isValidProvider(ProvidersConfig.ProviderConfig provider) {
        return provider != null && provider.isValid();
    }
}
