package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelReferenceGuard;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.util.*;

/**
 * 处理 LLM 提供商 API（/api/providers）。
 * 支持完整的 CRUD：列表、查询、创建、更新、删除。
 */
@RequiredArgsConstructor
public class ProvidersHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final AgentRuntime agentRuntime;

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
                } else if (WebUtils.HTTP_METHOD_PUT.equals(method)) {
                    handleUpdateProvider(exchange, name, corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
                }
            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
        } catch (Exception e) {
            logger.error("Providers API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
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
        try {
            applyMediaAdapterDefault(json, newProvider);
            applyStreamRecoveryFields(json, newProvider);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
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

        config.getProviders().updateProvider(name, current -> {
            if (json.has("apiKey") && !WebUtils.isSecretMasked(json.get("apiKey").asText())) {
                current.setApiKey(json.get("apiKey").asText());
            }
            if (json.has("apiBase")) current.setApiBase(json.get("apiBase").asText());
            if (json.has("displayName")) {
                String displayName = json.get("displayName").asText().trim();
                current.setDisplayName(displayName.isEmpty() ? null : displayName);
            }
            applyMediaAdapterDefault(json, current);
            applyStreamRecoveryFields(json, current);
        });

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

        // 删除 Provider 会同时删除其模型，因此所有指向这些模型的配置引用
        // （主对话、子 Agent、识图、安全审计 AI、梦境、梦境 Lane 2）都必须先切换，
        // 避免配置保存后留下悬挂模型名。
        List<ModelReferenceGuard.Reference> protectedReferences =
                ModelReferenceGuard.referencesToProvider(config, name);
        if (!protectedReferences.isEmpty()) {
            ObjectNode error = WebUtils.errorJson("不能删除提供商 '" + name
                    + "'：以下已配置模型仍在使用它：" + ModelReferenceGuard.describeAll(protectedReferences)
                    + "。请先切换或清空这些字段（" + ModelReferenceGuard.fieldsOf(protectedReferences) + "）。");
            ArrayNode references = error.putArray("associatedModels");
            protectedReferences.forEach(reference -> references.add(reference.describe()));
            WebUtils.sendJson(exchange, 400, error, corsOrigin);
            return;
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
        provider.put("mediaAdapterId", pc.getMediaAdapterId() == null ? "" : pc.getMediaAdapterId());
        provider.put("displayName", pc.getDisplayName() != null ? pc.getDisplayName() : "");
        provider.put("apiBase", pc.getApiBase() != null
                ? pc.getApiBase() : ProvidersConfig.getDefaultApiBase(name));
        provider.put("apiKey", WebUtils.maskSecret(pc.getApiKey()));
        provider.put("authorized", pc.isValid());
        // 流式恢复配置（需求 §9）：回显解析后的有效值，便于页面确认"配置确实生效"
        var recovery = pc.resolveStreamRecovery();
        provider.put("streamRecoveryMode", recovery.mode().wireValue());
        provider.put("streamMaxRetries", recovery.maxRetries());
        provider.put("networkMaxRetries", recovery.networkMaxRetries());
        provider.put("networkRetryBaseDelayMs", recovery.networkBaseDelayMs());
        provider.put("networkRetryMaxDelayMs", recovery.networkMaxDelayMs());
        provider.put("streamRetryBaseDelayMs", recovery.baseDelayMs());
        provider.put("streamRetryMaxDelayMs", recovery.maxDelayMs());
        provider.put("streamRetryJitter", recovery.jitter());
        provider.put("streamRecoveryMaxDurationMs", recovery.maxDurationMs());
        provider.put("streamTransport", recovery.transport().wireValue());
        provider.put("streamIdleTimeoutMs", recovery.idleTimeoutMs());
        provider.put("allowTextContinuation", recovery.allowTextContinuation());
        provider.put("continuationMaxAttempts", recovery.continuationMaxAttempts());
        // 流式恢复长期统计（需求 §12.4/§14.3）：原始计数 + 友好摘要，供判断重试是否真的降低中断率
        var streamStats = com.zl.ai.gladosclaw.providers.StreamRecoveryMetrics.snapshotFor(name);
        if (!streamStats.isEmpty()) {
            provider.set("streamStats", WebUtils.MAPPER.valueToTree(streamStats));
        }
        provider.set("streamStatsSummary", WebUtils.MAPPER.valueToTree(
                com.zl.ai.gladosclaw.providers.StreamRecoveryMetrics.summaryFor(name)));
        providers.add(provider);
    }

    /**
     * 解析并应用 Provider 级流式恢复字段（需求 §9）。
     *
     * <p>未知 mode/transport 与越界数值直接拒绝保存，不做静默降级（需求 §9.4）。</p>
     */
    private void applyMediaAdapterDefault(JsonNode json, ProvidersConfig.ProviderConfig provider) {
        if (!json.has("mediaAdapterId")) return;
        String id = json.path("mediaAdapterId").asText("");
        if (!id.isBlank()) new com.zl.ai.gladosclaw.providers.media.MediaAdapterCatalog(config.getModels(),
                agentRuntime != null && agentRuntime.getPluginManager() != null ? agentRuntime.getPluginManager().getMediaAdapters()
                        : new com.zl.ai.gladosclaw.providers.media.MediaAdapterPlugins()).get(id);
        provider.setMediaAdapterId(id.isBlank() ? null : id);
    }

    private static void applyStreamRecoveryFields(JsonNode json, ProvidersConfig.ProviderConfig target) {
        if (json.has("streamRecoveryMode")) {
            target.setStreamRecoveryMode(json.get("streamRecoveryMode").asText());
        }
        if (json.has("networkMaxRetries")) target.setNetworkMaxRetries(json.get("networkMaxRetries").asInt());
        if (json.has("networkRetryBaseDelayMs")) target.setNetworkRetryBaseDelayMs(json.get("networkRetryBaseDelayMs").asLong());
        if (json.has("networkRetryMaxDelayMs")) target.setNetworkRetryMaxDelayMs(json.get("networkRetryMaxDelayMs").asLong());
        if (json.has("streamMaxRetries")) {
            target.setStreamMaxRetries(json.get("streamMaxRetries").asInt());
        }
        if (json.has("streamRetryBaseDelayMs")) {
            target.setStreamRetryBaseDelayMs(json.get("streamRetryBaseDelayMs").asLong());
        }
        if (json.has("streamRetryMaxDelayMs")) {
            target.setStreamRetryMaxDelayMs(json.get("streamRetryMaxDelayMs").asLong());
        }
        if (json.has("streamRetryJitter")) {
            target.setStreamRetryJitter(json.get("streamRetryJitter").asBoolean());
        }
        if (json.has("streamRecoveryMaxDurationMs")) {
            target.setStreamRecoveryMaxDurationMs(json.get("streamRecoveryMaxDurationMs").asLong());
        }
        if (json.has("streamTransport")) {
            target.setStreamTransport(json.get("streamTransport").asText());
        }
        if (json.has("streamIdleTimeoutMs")) {
            target.setStreamIdleTimeoutMs(json.get("streamIdleTimeoutMs").asLong());
        }
        if (json.has("allowTextContinuation")) {
            target.setAllowTextContinuation(json.get("allowTextContinuation").asBoolean());
        }
        if (json.has("continuationMaxAttempts")) {
            target.setContinuationMaxAttempts(json.get("continuationMaxAttempts").asInt());
        }
        target.streamRecoveryViolation().ifPresent(violation -> {
            throw new IllegalArgumentException(violation);
        });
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
