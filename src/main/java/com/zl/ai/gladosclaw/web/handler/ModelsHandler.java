package com.zl.ai.gladosclaw.web.handler;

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
import java.util.Map;

/**
 * 处理模型列表 API（/api/models）。
 */
public class ModelsHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final ProvidersHandler providersHandler;
    /** Agent 运行时（可选，用于模型更新后热重载，使 supportsThinking 等能力开关无需重启生效） */
    private final AgentRuntime agentRuntime;

    /**
     * 构造 ModelsHandler，注入全局配置、安全中间件及 ProvidersHandler（用于校验 Provider 是否已授权）。
     */
    public ModelsHandler(Config config, SecurityMiddleware security, ProvidersHandler providersHandler,
                         AgentRuntime agentRuntime) {
        this.config = config;
        this.security = security;
        this.providersHandler = providersHandler;
        this.agentRuntime = agentRuntime;
    }

    /**
     * 入口路由：预检通过后，按路径和 HTTP 方法分发到以下操作：
     * <ul>
     *   <li>GET    /api/models           —— 返回所有模型定义列表</li>
     *   <li>POST   /api/models           —— 添加新模型定义</li>
     *   <li>PUT    /api/models/{name}    —— 更新指定模型定义</li>
     *   <li>DELETE /api/models/{name}    —— 删除指定模型定义</li>
     * </ul>
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            // GET /api/models - 获取所有模型
            if (WebUtils.API_MODELS.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleGetModels(exchange, corsOrigin);
            }
            // POST /api/models - 添加模型
            else if (WebUtils.API_MODELS.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleAddModel(exchange, corsOrigin);
            }
            // PUT or DELETE /api/models/{name}
            else if (path.startsWith(WebUtils.API_MODELS + "/")) {
                String modelName = path.substring((WebUtils.API_MODELS + "/").length());
                if (modelName.isEmpty()) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Model name is required"), corsOrigin);
                    return;
                }
                
                if (WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                    handleDeleteModel(exchange, modelName, corsOrigin);
                } else if (WebUtils.HTTP_METHOD_PUT.equals(method)) {
                    handleUpdateModel(exchange, modelName, corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
                }
            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Models API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    /**
     * 处理 GET /api/models - 获取所有模型定义
     */
    private void handleGetModels(HttpExchange exchange, String corsOrigin) throws IOException {
        ArrayNode models = WebUtils.MAPPER.createArrayNode();
        ModelsConfig modelsConfig = config.getModels();

        for (Map.Entry<String, ModelsConfig.ModelDefinition> entry
                : modelsConfig.getDefinitions().entrySet()) {
            String modelName = entry.getKey();
            ModelsConfig.ModelDefinition def = entry.getValue();
            String providerName = def.getProvider();

            ProvidersConfig.ProviderConfig providerConfig =
                    providersHandler.getProviderByName(providerName);
            boolean authorized = providerConfig != null && providerConfig.isValid();

            ObjectNode modelNode = WebUtils.MAPPER.createObjectNode();
            modelNode.put("name", modelName);
            modelNode.put("provider", providerName);
            modelNode.put("model", def.getModel());
            modelNode.put("maxContextSize",
                    def.getMaxContextSize() != null ? def.getMaxContextSize() : 0);
            modelNode.put("description",
                    def.getDescription() != null ? def.getDescription() : "");
            modelNode.put("authorized", authorized);
            modelNode.put("supportsThinking", def.isSupportsThinking());
            modelNode.put("supportsVision", def.isSupportsVision());
            modelNode.put("maxConcurrency", def.getMaxConcurrency());
            modelNode.put("rpmLimit", def.getRpmLimit());
            models.add(modelNode);
        }
        WebUtils.sendJson(exchange, 200, models, corsOrigin);
    }

    /**
     * 处理 POST /api/models - 添加新模型
     */
    private void handleAddModel(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        com.fasterxml.jackson.databind.JsonNode json = WebUtils.MAPPER.readTree(body);

        String name = getRequiredField(json, "name");
        String provider = getRequiredField(json, "provider");
        String model = getRequiredField(json, "model");

        if (name == null || provider == null || model == null) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("Missing required fields: name, provider, model"), corsOrigin);
            return;
        }

        // 名称格式校验：只允许字母、数字、连字符、下划线和点号
        // 与前端失焦校验规则保持一致
        if (!name.matches("[a-zA-Z0-9._-]+")) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("模型名称只能包含字母、数字、连字符、下划线和点号"), corsOrigin);
            return;
        }

        // 检查名称是否已存在
        ModelsConfig modelsConfig = config.getModels();
        if (modelsConfig.getDefinitions().containsKey(name)) {
            WebUtils.sendJson(exchange, 409,
                    WebUtils.errorJson("Model '" + name + "' already exists"), corsOrigin);
            return;
        }

        // 验证 provider 是否存在
        ProvidersConfig.ProviderConfig providerConfig =
                providersHandler.getProviderByName(provider);
        if (providerConfig == null) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("Provider '" + provider + "' does not exist"), corsOrigin);
            return;
        }

        Integer maxContextSize = json.has("maxContextSize") ? json.get("maxContextSize").asInt() : null;
        int maxConcurrency;
        int rpmLimit;
        try {
            maxConcurrency = parseNonNegativeInt(json.get("maxConcurrency"), "maxConcurrency");
            rpmLimit = parseNonNegativeInt(json.get("rpmLimit"), "rpmLimit");
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }
        String description = json.has("description") ? json.get("description").asText() : "";
        boolean supportsThinking = json.has("supportsThinking") && json.get("supportsThinking").asBoolean();

        ModelsConfig.ModelDefinition newDef = new ModelsConfig.ModelDefinition(
                provider, model, maxContextSize);
        newDef.setDescription(description);
        newDef.setSupportsThinking(supportsThinking);
        newDef.setSupportsVision(json.has("supportsVision") && json.get("supportsVision").asBoolean());
        newDef.setMaxConcurrency(maxConcurrency);
        newDef.setRpmLimit(rpmLimit);

        modelsConfig.getDefinitions().put(name, newDef);
        WebUtils.saveConfig(config, logger);

        logger.info("Model added", Map.of("name", name, "provider", provider));
        WebUtils.sendJson(exchange, 201,
                WebUtils.successJson("模型 '" + name + "' 已添加"), corsOrigin);
    }

    /**
     * 处理 PUT /api/models/{name} - 更新模型
     */
    private void handleUpdateModel(HttpExchange exchange, String modelName, String corsOrigin)
            throws IOException {
        ModelsConfig modelsConfig = config.getModels();
        ModelsConfig.ModelDefinition existingDef = modelsConfig.getDefinitions().get(modelName);

        if (existingDef == null) {
            WebUtils.sendJson(exchange, 404,
                    WebUtils.errorJson("Model '" + modelName + "' not found"), corsOrigin);
            return;
        }

        String body = WebUtils.readRequestBodyLimited(exchange);
        com.fasterxml.jackson.databind.JsonNode json = WebUtils.MAPPER.readTree(body);

        // 允许更新的字段
        if (json.has("provider")) {
            String newProvider = json.get("provider").asText();
            ProvidersConfig.ProviderConfig providerConfig =
                    providersHandler.getProviderByName(newProvider);
            if (providerConfig == null) {
                WebUtils.sendJson(exchange, 400,
                        WebUtils.errorJson("Provider '" + newProvider + "' does not exist"), corsOrigin);
                return;
            }
            existingDef.setProvider(newProvider);
        }

        if (json.has("model")) {
            existingDef.setModel(json.get("model").asText());
        }

        if (json.has("maxContextSize")) {
            existingDef.setMaxContextSize(json.get("maxContextSize").asInt());
        }

        if (json.has("description")) {
            existingDef.setDescription(json.get("description").asText());
        }

        if (json.has("supportsThinking")) {
            existingDef.setSupportsThinking(json.get("supportsThinking").asBoolean());
        }
        if (json.has("supportsVision")) {
            existingDef.setSupportsVision(json.get("supportsVision").asBoolean());
        }

        try {
            if (json.has("maxConcurrency")) {
                existingDef.setMaxConcurrency(parseNonNegativeInt(json.get("maxConcurrency"), "maxConcurrency"));
            }
            if (json.has("rpmLimit")) {
                existingDef.setRpmLimit(parseNonNegativeInt(json.get("rpmLimit"), "rpmLimit"));
            }
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }

        WebUtils.saveConfig(config, logger);
        // 配置保存后立即热重载：supportsThinking 等能力开关烘焙进 ReActExecutor.thinkingEnabled，
        // 不 reload 则运行中的 executor 不会感知，导致开关调整不生效（需重启）。
        if (agentRuntime != null) {
            agentRuntime.reloadModel();
        }
        logger.info("Model updated", Map.of("name", modelName));
        WebUtils.sendJson(exchange, 200,
                WebUtils.successJson("模型 '" + modelName + "' 已更新"), corsOrigin);
    }

    /**
     * 处理 DELETE /api/models/{name} - 删除模型
     */
    private void handleDeleteModel(HttpExchange exchange, String modelName, String corsOrigin)
            throws IOException {
        ModelsConfig modelsConfig = config.getModels();

        // 检查是否是当前正在使用的模型
        String currentModel = config.getAgent().getModel();
        if (modelName.equals(currentModel)) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("Cannot delete the currently active model"), corsOrigin);
            return;
        }

        ModelsConfig.ModelDefinition removed = modelsConfig.getDefinitions().remove(modelName);
        if (removed == null) {
            WebUtils.sendJson(exchange, 404,
                    WebUtils.errorJson("Model '" + modelName + "' not found"), corsOrigin);
            return;
        }

        WebUtils.saveConfig(config, logger);
        logger.info("Model deleted", Map.of("name", modelName));
        WebUtils.sendJson(exchange, 200,
                WebUtils.successJson("模型 '" + modelName + "' 已删除"), corsOrigin);
    }

    /**
     * 从 JSON 节点中获取必填字段
     */
    private String getRequiredField(com.fasterxml.jackson.databind.JsonNode json, String fieldName) {
        if (!json.has(fieldName) || json.get(fieldName).asText().isEmpty()) {
            return null;
        }
        return json.get(fieldName).asText();
    }

    private static int parseNonNegativeInt(com.fasterxml.jackson.databind.JsonNode node, String field) {
        if (node == null || node.isNull()) return 0;
        if (!node.isIntegralNumber() || node.asLong() < 0 || node.asLong() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(field + " must be a non-negative integer");
        }
        return node.asInt();
    }

}
