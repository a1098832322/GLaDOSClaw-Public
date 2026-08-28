package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.AgentConfig;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.UpdateConfig;
import com.zl.ai.gladosclaw.config.RuntimeEnvironmentDetector;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.skills.MarketplaceConfigManager;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import com.zl.ai.gladosclaw.evolution.EvolutionScheduler;
import com.zl.ai.gladosclaw.heartbeat.HeartbeatService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.zl.ai.gladosclaw.security.SandboxMode;

/**
 * 处理 Agent 及模型配置 API（/api/config）。
 */
public class ConfigHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final ProvidersHandler providersHandler;
    private final AgentRuntime agentRuntime;
    private final MarketplaceConfigManager marketplaceConfigManager;
    private volatile HeartbeatService heartbeatService;
    private volatile EvolutionScheduler evolutionScheduler;

    /**
     * 构造 ConfigHandler，注入全局配置、安全中间件、ProvidersHandler 以及 AgentRuntime（用于模型热重载）。
     */
    public ConfigHandler(Config config, SecurityMiddleware security, ProvidersHandler providersHandler,
                         AgentRuntime agentRuntime, MarketplaceConfigManager marketplaceConfigManager) {
        this.config = config;
        this.security = security;
        this.providersHandler = providersHandler;
        this.agentRuntime = agentRuntime;
        this.marketplaceConfigManager = marketplaceConfigManager;
    }

    /** 注入心跳服务，使配置修改后能实时更新心跳间隔 */
    public void setHeartbeatService(HeartbeatService heartbeatService) {
        this.heartbeatService = heartbeatService;
    }

    /** 注入进化调度器，使配置修改后能实时更新进化间隔与启停 */
    public void setEvolutionScheduler(EvolutionScheduler evolutionScheduler) {
        this.evolutionScheduler = evolutionScheduler;
    }

    /**
     * 入口路由：预检通过后，按路径分发到以下四种操作：
     * <ul>
     *   <li>GET  /api/config/model   —— 读取当前模型与 Provider</li>
     *   <li>PUT  /api/config/model   —— 更新模型与 Provider 并持久化</li>
     *   <li>GET  /api/config/agent   —— 读取 Agent 全量配置项</li>
     *   <li>PUT  /api/config/agent   —— 更新 Agent 配置并持久化</li>
     * </ul>
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (WebUtils.API_CONFIG_MODEL.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("model", config.getAgent().getModel());
                String savedProvider = config.getAgent().getProvider();
                String currentProvider = (savedProvider != null && !savedProvider.isEmpty())
                        ? savedProvider : providersHandler.getCurrentProvider();
                result.put("provider", currentProvider);
                result.put("visionModel", config.getAgent().getVisionModel());
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if (WebUtils.API_CONFIG_MODEL.equals(path) && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                String body = WebUtils.readRequestBodyLimited(exchange);
                JsonNode json = WebUtils.MAPPER.readTree(body);
                if (json.has("model")) {
                    String newModel = json.path("model").asText();
                    config.getAgent().setModel(newModel);
                    // 切换 model 时，自动从 ModelsConfig 同步对应的 provider，
                    // 避免 provider 与 model 手动错配（如 qwen3-max 被发到智谱的 api_base）
                    ModelsConfig.ModelDefinition modelDef =
                            config.getModels().getDefinitions().get(newModel);
                    if (modelDef != null) {
                        config.getAgent().setProvider(modelDef.getProvider());
                    }
                }
                // 允许显式覆盖 provider（优先级高于 model 自动推断，适用于自定义场景）
                if (json.has("provider")) config.getAgent().setProvider(json.path("provider").asText());
                if (json.has("visionModel")) config.getAgent().setVisionModel(json.path("visionModel").asText(""));
                WebUtils.saveConfig(config, logger);
                // 配置保存后立即热重载，使模型选择无需重启即可生效
                if (agentRuntime != null) {
                    agentRuntime.reloadModel();
                }
                WebUtils.sendJson(exchange, 200, WebUtils.successJson("模型配置已保存"), corsOrigin);

            } else if ("/api/config/runtime-check".equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleRuntimeCheck(exchange, corsOrigin);

            } else if (WebUtils.API_CONFIG_AGENT.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                AgentConfig agentConfig = config.getAgent();
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("workspace",           agentConfig.getWorkspace());
                result.put("model",               agentConfig.getModel());
                result.put("maxTokens",           agentConfig.getMaxTokens());
                result.put("temperature",         agentConfig.getTemperature());
                result.put("maxToolIterations",   agentConfig.getMaxToolIterations());
                result.put("heartbeatEnabled",          agentConfig.isHeartbeatEnabled());
                result.put("heartbeatIntervalMinutes",   agentConfig.getHeartbeatIntervalMinutes());
                result.put("restrictToWorkspace",       agentConfig.isRestrictToWorkspace());
                result.put("processSandboxDiagnostic", RuntimeEnvironmentDetector.processSandboxDiagnostic());
                result.set("security", WebUtils.MAPPER.valueToTree(agentConfig.getSecurity()));
                result.put("compressionEnabled",  agentConfig.isCompressionEnabled());
                result.put("teamEconomyMode",    agentConfig.isTeamEconomyMode());
                result.put("thinkingEnabled",    agentConfig.isThinkingEnabled());
                result.put("llmRequestIntervalMillis", agentConfig.getLlmRequestIntervalMillis());
                result.put("readTimeoutSeconds", agentConfig.getReadTimeoutSeconds());
                result.put("execTimeoutSeconds", agentConfig.getExecTimeoutSeconds());
                result.put("hookTimeoutSeconds", agentConfig.getHookTimeoutSeconds());
                result.put("pluginBridgeTimeoutSeconds", agentConfig.getPluginBridgeTimeoutSeconds());
                result.put("nodeExecutablePath", agentConfig.getNodeExecutablePath());
                result.put("pythonExecutablePath", agentConfig.getPythonExecutablePath());
                result.put("compressRetainCount", agentConfig.getCompressRetainCount());
                result.put("compressMessageThreshold", agentConfig.getCompressMessageThreshold());
                result.put("compressTokenPercentage", agentConfig.getCompressTokenPercentage());
                result.put("visionModel", agentConfig.getVisionModel());
                // 进化与反思配置
                var evo = agentConfig.getEvolution();
                result.put("feedbackEnabled", evo != null && evo.isFeedbackEnabled());
                result.put("promptOptimizationEnabled", evo != null && evo.isPromptOptimizationEnabled());
                result.put("reflectionEnabled", evo != null && evo.getReflection() != null
                        && evo.getReflection().isEnabled());
                result.put("evolutionIntervalHours", evo != null ? evo.getEvolutionIntervalHours() : 6);
                result.set("commandBlacklist",   WebUtils.MAPPER.valueToTree(agentConfig.getCommandBlacklist()));
                result.put("commandBlacklistEnabled", agentConfig.isCommandBlacklistEnabled());
                // Harness 框架配置
                var harness = agentConfig.getHarness();
                result.put("harnessEnabled", harness != null && harness.isEnabled());
                result.put("harnessAutoRouteEnabled", harness != null && harness.isAutoRouteEnabled());
                result.put("harnessAutoRouteConfidenceThreshold", harness != null
                        ? harness.getAutoRouteConfidenceThreshold() : 0.6);
                result.put("harnessDefaultArchitecture", harness != null && harness.getDefaultArchitecture() != null
                        ? harness.getDefaultArchitecture() : "");
                result.put("harnessWorkerPoolSize", harness != null ? harness.getWorkerPoolSize() : 4);
                result.put("harnessBudgetTokens", harness != null ? harness.getBudgetTokens() : 0);
                result.put("marketSelection", config.getMarketplace().getSource());
                String customMarketUrl = config.getMarketplace().getCustomUrl();
                if (customMarketUrl == null || customMarketUrl.isBlank()) {
                    customMarketUrl = marketplaceConfigManager.getConfiguredMarketplaceUrl();
                }
                result.put("customMarketplaceUrl", customMarketUrl);
                UpdateConfig updateConfig = config.getUpdate();
                result.put("updateUrl", updateConfig.getUpdateUrl() != null ? updateConfig.getUpdateUrl() : "");
                result.put("autoCheckEnabled", updateConfig.isAutoCheckEnabled());
                result.put("allowInsecureHttp", updateConfig.isAllowInsecureHttp());
                result.put("allowUnsignedUpdates", updateConfig.isAllowUnsignedUpdates());
                String feedbackServerUrl = config.getExternalServices().getFeedbackServerUrl();
                result.put("feedbackServerUrl", feedbackServerUrl != null ? feedbackServerUrl : "");
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if (WebUtils.API_CONFIG_AGENT.equals(path) && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                String body = WebUtils.readRequestBodyLimited(exchange);
                JsonNode json = WebUtils.MAPPER.readTree(body);
                String validationError = validateAgentUpdate(json);
                if (validationError != null) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson(validationError), corsOrigin);
                    return;
                }
                UpdateConfig requestedUpdateConfig = config.getUpdate();
                String effectiveUpdateUrl = json.has("updateUrl")
                        ? json.get("updateUrl").asText().trim()
                        : requestedUpdateConfig.getUpdateUrl();
                boolean allowInsecureHttp = json.has("allowInsecureHttp")
                        ? json.get("allowInsecureHttp").asBoolean()
                        : requestedUpdateConfig.isAllowInsecureHttp();
                if ((json.has("updateUrl") || json.has("allowInsecureHttp"))
                        && effectiveUpdateUrl != null && effectiveUpdateUrl.startsWith("http://") && !allowInsecureHttp) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson(
                            "更新地址必须使用 HTTPS；请改用 HTTPS 地址，或在「环境配置 > 外部服务配置」中关闭「强制使用 HTTPS 更新源」"),
                            corsOrigin);
                    return;
                }
                AgentConfig agentConfig = config.getAgent();
                List<String> newCommandBlacklist = null;
                if (json.has("model"))               agentConfig.setModel(json.get("model").asText());
                if (json.has("maxTokens"))           agentConfig.setMaxTokens(json.get("maxTokens").asInt());
                if (json.has("temperature"))         agentConfig.setTemperature(json.get("temperature").asDouble());
                if (json.has("maxToolIterations"))   agentConfig.setMaxToolIterations(json.get("maxToolIterations").asInt());
                if (json.has("heartbeatEnabled"))          agentConfig.setHeartbeatEnabled(json.get("heartbeatEnabled").asBoolean());
                if (json.has("heartbeatIntervalMinutes"))   agentConfig.setHeartbeatIntervalMinutes(json.get("heartbeatIntervalMinutes").asInt());
                if (json.has("restrictToWorkspace"))       agentConfig.setRestrictToWorkspace(json.get("restrictToWorkspace").asBoolean());
                if (json.has("compressionEnabled"))  agentConfig.setCompressionEnabled(json.get("compressionEnabled").asBoolean());
                if (json.has("teamEconomyMode"))    agentConfig.setTeamEconomyMode(json.get("teamEconomyMode").asBoolean());
                if (json.has("thinkingEnabled"))    agentConfig.setThinkingEnabled(json.get("thinkingEnabled").asBoolean());
                if (json.has("llmRequestIntervalMillis")) {
                    agentConfig.setLlmRequestIntervalMillis(json.get("llmRequestIntervalMillis").asLong());
                }
                if (json.has("commandBlacklist")) {
                    JsonNode blacklistNode = json.get("commandBlacklist");
                    if (blacklistNode.isArray()) {
                        newCommandBlacklist = new ArrayList<>();
                        for (JsonNode item : blacklistNode) {
                            String pattern = item.asText().trim();
                            if (!pattern.isEmpty()) {
                                newCommandBlacklist.add(pattern);
                            }
                        }
                        agentConfig.setCommandBlacklist(newCommandBlacklist);
                    }
                }
                if (json.has("readTimeoutSeconds")) {
                    agentConfig.setReadTimeoutSeconds(json.get("readTimeoutSeconds").asInt());
                }
                if (json.has("execTimeoutSeconds")) {
                    agentConfig.setExecTimeoutSeconds(json.get("execTimeoutSeconds").asInt());
                }
                if (json.has("hookTimeoutSeconds")) {
                    agentConfig.setHookTimeoutSeconds(json.get("hookTimeoutSeconds").asInt());
                }
                if (json.has("pluginBridgeTimeoutSeconds")) {
                    agentConfig.setPluginBridgeTimeoutSeconds(json.get("pluginBridgeTimeoutSeconds").asInt());
                }
                if (json.has("nodeExecutablePath")) {
                    agentConfig.setNodeExecutablePath(json.get("nodeExecutablePath").asText(""));
                }
                if (json.has("pythonExecutablePath")) {
                    agentConfig.setPythonExecutablePath(json.get("pythonExecutablePath").asText(""));
                }
                if (json.has("compressRetainCount")) {
                    agentConfig.setCompressRetainCount(json.get("compressRetainCount").asInt());
                    AgentConstants.RECENT_MESSAGES_TO_KEEP = json.get("compressRetainCount").asInt();
                }
                if (json.has("compressMessageThreshold")) {
                    agentConfig.setCompressMessageThreshold(json.get("compressMessageThreshold").asInt());
                }
                if (json.has("compressTokenPercentage")) {
                    agentConfig.setCompressTokenPercentage(json.get("compressTokenPercentage").asInt());
                }
                // 进化与反思配置
                var evo = agentConfig.getEvolution();
                if (evo != null) {
                    if (json.has("feedbackEnabled")) evo.setFeedbackEnabled(json.get("feedbackEnabled").asBoolean());
                    if (json.has("promptOptimizationEnabled")) evo.setPromptOptimizationEnabled(json.get("promptOptimizationEnabled").asBoolean());
                    if (json.has("reflectionEnabled")) {
                        var ref = evo.getReflection();
                        if (ref != null) ref.setEnabled(json.get("reflectionEnabled").asBoolean());
                    }
                    if (json.has("evolutionIntervalHours")) {
                        evo.setEvolutionIntervalHours(json.get("evolutionIntervalHours").asInt());
                    }
                }
                if (json.has("visionModel")) agentConfig.setVisionModel(json.get("visionModel").asText());
                if (json.has("commandBlacklistEnabled")) {
                    agentConfig.setCommandBlacklistEnabled(json.get("commandBlacklistEnabled").asBoolean());
                }
                // New nested security settings are applied after legacy fields so
                // the explicit new schema always wins during migration.
                if (json.has("security") && json.get("security").isObject()) {
                    applySecurityJson(agentConfig, json.get("security"));
                    newCommandBlacklist = agentConfig.getCommandBlacklist();
                }
                // Harness 框架配置
                var harness = agentConfig.getHarness();
                if (harness != null) {
                    if (json.has("harnessEnabled")) harness.setEnabled(json.get("harnessEnabled").asBoolean());
                    if (json.has("harnessAutoRouteEnabled")) harness.setAutoRouteEnabled(json.get("harnessAutoRouteEnabled").asBoolean());
                    if (json.has("harnessAutoRouteConfidenceThreshold")) harness.setAutoRouteConfidenceThreshold(json.get("harnessAutoRouteConfidenceThreshold").asDouble());
                    if (json.has("harnessDefaultArchitecture")) harness.setDefaultArchitecture(json.get("harnessDefaultArchitecture").asText());
                    if (json.has("harnessWorkerPoolSize")) harness.setWorkerPoolSize(json.get("harnessWorkerPoolSize").asInt());
                    if (json.has("harnessBudgetTokens")) harness.setBudgetTokens(json.get("harnessBudgetTokens").asLong());
                }
                if (json.has("marketSelection")) {
                    config.getMarketplace().setSource(json.get("marketSelection").asText());
                }
                if (json.has("customMarketplaceUrl")) {
                    String customUrl = json.get("customMarketplaceUrl").asText("").trim();
                    config.getMarketplace().setCustomUrl(customUrl);
                    marketplaceConfigManager.setMarketplaceUrl(customUrl);
                }
                UpdateConfig updateConfig = config.getUpdate();
                if (json.has("updateUrl")) {
                    String newUrl = json.get("updateUrl").asText().trim();
                    updateConfig.setUpdateUrl(newUrl);
                }
                if (json.has("autoCheckEnabled")) {
                    updateConfig.setAutoCheckEnabled(json.get("autoCheckEnabled").asBoolean());
                }
                if (json.has("allowInsecureHttp")) {
                    updateConfig.setAllowInsecureHttp(json.get("allowInsecureHttp").asBoolean());
                }
                if (json.has("allowUnsignedUpdates")) {
                    updateConfig.setAllowUnsignedUpdates(json.get("allowUnsignedUpdates").asBoolean());
                }
                if (json.has("feedbackServerUrl")) {
                    config.getExternalServices().setFeedbackServerUrl(
                            json.get("feedbackServerUrl").asText().trim().replaceAll("/+$", ""));
                }
                WebUtils.saveConfig(config, logger);
                // 配置保存后立即热重载，使参数无需重启即可生效
                if (agentRuntime != null) {
                    agentRuntime.reloadModel();
                    var currentSummarizer = agentRuntime.getSummarizer();
                    if (currentSummarizer != null) {
                        currentSummarizer.configureThresholds(agentConfig.getCompressMessageThreshold(),
                                agentConfig.getCompressTokenPercentage());
                    }
                    // 热更新 SecurityGuard
                    var sg = agentRuntime.getSecurityGuard();
                    if (sg != null && (json.has("restrictToWorkspace") || json.has("security"))) {
                        sg.setSandboxMode(agentConfig.getSecurity().getSandboxMode());
                        sg.setSandboxBackend(agentConfig.getSecurity().getSandboxBackend());
                        sg.setApplicationFallback(agentConfig.getSecurity().getApplicationFallback());
                        sg.setAllowWorkspaceOutsideAccess(agentConfig.getSecurity().isAllowWorkspaceOutsideAccess());
                        sg.setApprovalRequirements(agentConfig.getSecurity().isRequireApprovalForDangerFullAccess());
                        sg.setRequireApprovalForSensitiveOperations(
                                agentConfig.getSecurity().isRequireApprovalForSensitiveOperations());
                    }
                    if (sg != null && (json.has("commandBlacklistEnabled") || json.has("commandBlacklist")
                            || json.has("security"))) {
                        sg.setCommandBlacklistEnabled(agentConfig.isCommandBlacklistEnabled());
                    }
                    if (sg != null && newCommandBlacklist != null) {
                        sg.setCommandBlacklist(newCommandBlacklist);
                    }
                    // 热更新团队模式（MultiAgentService）相关配置
                    var mas = agentRuntime.getMultiAgentService();
                    if (mas != null) {
                        mas.reloadRuntimeConfig(agentConfig.getMaxToolIterations(),
                                agentConfig.getMaxTokens(),
                                agentConfig.isCompressionEnabled(),
                                agentConfig.isTeamEconomyMode());
                        mas.setCompressionThresholds(agentConfig.getCompressMessageThreshold(),
                                agentConfig.getCompressTokenPercentage());
                    }
                    // 热更新 ExecTool 超时
                    var et = agentRuntime.getExecTool();
                    if (et != null && json.has("execTimeoutSeconds")) {
                        et.setTimeoutSeconds(json.get("execTimeoutSeconds").asLong());
                    }
                    // 热更新 PluginBridge 超时
                    var pm = agentRuntime.getPluginManager();
                    if (pm != null && json.has("pluginBridgeTimeoutSeconds")) {
                        pm.setBridgeTimeoutMs(json.get("pluginBridgeTimeoutSeconds").asLong() * 1000L);
                    }
                    if (pm != null && json.has("nodeExecutablePath")) {
                        pm.setNodeExecutablePath(agentConfig.getNodeExecutablePath());
                    }
                    if (json.has("pythonExecutablePath")) {
                        agentRuntime.setPythonExecutablePath(agentConfig.getPythonExecutablePath());
                    }
                    // 热更新 Hook 默认超时
                    var hd = agentRuntime.getHookDispatcher();
                    if (hd != null && json.has("hookTimeoutSeconds")) {
                        hd.setDefaultTimeoutMs(json.get("hookTimeoutSeconds").asLong() * 1000L);
                    }
                }
                // 实时更新心跳配置（无需重启服务）
                if (heartbeatService != null) {
                    // 1. 更新间隔
                    heartbeatService.setIntervalSeconds(agentConfig.getHeartbeatIntervalMinutes() * 60);
                    // 2. 根据开关状态动态启停
                    if (agentConfig.isHeartbeatEnabled() && !heartbeatService.isEnabled()) {
                        heartbeatService.enable();
                        logger.info("Heartbeat service dynamically enabled via config change");
                    } else if (!agentConfig.isHeartbeatEnabled() && heartbeatService.isEnabled()) {
                        heartbeatService.disable();
                        logger.info("Heartbeat service dynamically disabled via config change");
                    }
                }
                // 实时更新进化调度配置（无需重启服务）
                if (evolutionScheduler != null) {
                    var evoConfig = agentConfig.getEvolution();
                    boolean anyEvolution = evoConfig != null && evoConfig.isAnyEvolutionEnabled();
                    evolutionScheduler.setIntervalMinutes(
                            (evoConfig != null ? evoConfig.getEvolutionIntervalHours() : 6) * 60L);
                    if (anyEvolution && !evolutionScheduler.isEnabled()) {
                        evolutionScheduler.enable();
                        logger.info("Evolution scheduler dynamically enabled via config change");
                    } else if (!anyEvolution && evolutionScheduler.isEnabled()) {
                        evolutionScheduler.disable();
                        logger.info("Evolution scheduler dynamically disabled via config change");
                    }
                }
                WebUtils.sendJson(exchange, 200, WebUtils.successJson("配置保存成功"), corsOrigin);

            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Config API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    private void applySecurityJson(AgentConfig agentConfig, JsonNode node) {
        AgentSecurityConfig securityConfig = agentConfig.getSecurity();
        if (node.has("sandboxMode")) {
            securityConfig.setSandboxMode(parseEnum(node.get("sandboxMode").asText(), SandboxMode.class,
                    securityConfig.getSandboxMode()));
        }
        if (node.has("sandboxBackend")) {
            securityConfig.setSandboxBackend(parseEnum(node.get("sandboxBackend").asText(),
                    AgentSecurityConfig.SandboxBackend.class, securityConfig.getSandboxBackend()));
        }
        if (node.has("applicationFallback")) {
            securityConfig.setApplicationFallback(parseEnum(node.get("applicationFallback").asText(),
                    AgentSecurityConfig.ApplicationFallback.class, securityConfig.getApplicationFallback()));
        }
        if (node.has("networkPolicy")) {
            securityConfig.setNetworkPolicy(parseEnum(node.get("networkPolicy").asText(),
                    AgentSecurityConfig.NetworkPolicy.class, securityConfig.getNetworkPolicy()));
        }
        if (node.has("requireApprovalForDangerFullAccess")) {
            securityConfig.setRequireApprovalForDangerFullAccess(node.get("requireApprovalForDangerFullAccess").asBoolean());
        }
        if (node.has("requireApprovalForSensitiveOperations")) {
            securityConfig.setRequireApprovalForSensitiveOperations(node.get("requireApprovalForSensitiveOperations").asBoolean());
        }
        if (node.has("allowWorkspaceOutsideAccess")) {
            securityConfig.setAllowWorkspaceOutsideAccess(node.get("allowWorkspaceOutsideAccess").asBoolean());
        }
        JsonNode guardNode = node.get("applicationGuard");
        if (guardNode != null && guardNode.isObject()) {
            var guard = securityConfig.getApplicationGuard();
            if (guardNode.has("commandBlacklistEnabled")) {
                guard.setCommandBlacklistEnabled(guardNode.get("commandBlacklistEnabled").asBoolean());
            }
            if (guardNode.has("commandBlacklist") && guardNode.get("commandBlacklist").isArray()) {
                List<String> rules = new ArrayList<>();
                for (JsonNode item : guardNode.get("commandBlacklist")) {
                    if (!item.asText().trim().isEmpty()) rules.add(item.asText().trim());
                }
                guard.setCommandBlacklist(rules);
            }
        }
        agentConfig.setSecurity(securityConfig);
    }

    private static <E extends Enum<E>> E parseEnum(String value, Class<E> type, E fallback) {
        try {
            return Enum.valueOf(type, value == null ? "" : value.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    /**
     * Validates every resource-related agent setting before any configuration is
     * changed, so malformed requests cannot partially update the running agent.
     */
    static String validateAgentUpdate(JsonNode json) {
        if (json == null || !json.isObject()) {
            return "配置请求必须是 JSON 对象";
        }

        String error = validateInteger(json, "maxTokens", 1, 1_000_000);
        if (error != null) return error;
        error = validateFiniteDouble(json, "temperature", 0.0, 2.0);
        if (error != null) return error;
        error = validateInteger(json, "maxToolIterations", 1, 10_000);
        if (error != null) return error;
        error = validateInteger(json, "heartbeatIntervalMinutes", 1, 525_600);
        if (error != null) return error;
        error = validateLong(json, "llmRequestIntervalMillis", 0, 60_000);
        if (error != null) return error;
        error = validateInteger(json, "readTimeoutSeconds", 1, 86_400);
        if (error != null) return error;
        error = validateInteger(json, "execTimeoutSeconds", 1, 86_400);
        if (error != null) return error;
        error = validateInteger(json, "hookTimeoutSeconds", 1, 86_400);
        if (error != null) return error;
        error = validateInteger(json, "pluginBridgeTimeoutSeconds", 1, 86_400);
        if (error != null) return error;
        error = validateInteger(json, "compressRetainCount", 1, 10_000);
        if (error != null) return error;
        error = validateInteger(json, "compressMessageThreshold", 4, 10_000);
        if (error != null) return error;
        error = validateInteger(json, "compressTokenPercentage", 1, 95);
        if (error != null) return error;
        error = validateInteger(json, "evolutionIntervalHours", 1, 8_760);
        if (error != null) return error;
        error = validateFiniteDouble(json, "harnessAutoRouteConfidenceThreshold", 0.0, 1.0);
        if (error != null) return error;
        error = validateInteger(json, "harnessWorkerPoolSize", 1, 256);
        if (error != null) return error;
        // Zero is the documented "unlimited" value; non-zero budgets are capped.
        error = validateLong(json, "harnessBudgetTokens", 0, 1_000_000_000L);
        if (error != null) return error;
        error = validateExecutablePath(json, "nodeExecutablePath");
        if (error != null) return error;
        return validateExecutablePath(json, "pythonExecutablePath");
    }

    private static String validateInteger(JsonNode json, String field, int min, int max) {
        if (!json.has(field)) return null;
        JsonNode value = json.get(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            return field + " 必须是整数";
        }
        int number = value.intValue();
        return number < min || number > max
                ? field + " 必须在 " + min + " 到 " + max + " 之间"
                : null;
    }

    private static String validateLong(JsonNode json, String field, long min, long max) {
        if (!json.has(field)) return null;
        JsonNode value = json.get(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            return field + " 必须是整数";
        }
        long number = value.longValue();
        return number < min || number > max
                ? field + " 必须在 " + min + " 到 " + max + " 之间"
                : null;
    }

    private static String validateFiniteDouble(JsonNode json, String field, double min, double max) {
        if (!json.has(field)) return null;
        JsonNode value = json.get(field);
        if (!value.isNumber()) {
            return field + " 必须是数值";
        }
        double number = value.doubleValue();
        if (!Double.isFinite(number) || number < min || number > max) {
            return field + " 必须在 " + min + " 到 " + max + " 之间";
        }
        return null;
    }

    private static String validateExecutablePath(JsonNode json, String field) {
        if (!json.has(field)) return null;
        JsonNode value = json.get(field);
        if (!value.isTextual()) return field + " 必须是字符串";
        String configured = value.textValue().trim();
        if (configured.isEmpty()) return null;
        try {
            Path executable = Path.of(configured);
            if (!executable.isAbsolute() || !Files.isRegularFile(executable) || !Files.isExecutable(executable)) {
                return field + " 必须为空或指向可执行的绝对文件路径";
            }
        } catch (InvalidPathException e) {
            return field + " 不是有效文件路径";
        }
        return null;
    }

    /** 只读检测用户配置的 Node.js/Python 可执行文件，不修改配置。 */
    private void handleRuntimeCheck(HttpExchange exchange, String corsOrigin) throws IOException {
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String node = json.path("nodeExecutablePath").asText(config.getAgent().getNodeExecutablePath());
        String python = json.path("pythonExecutablePath").asText(config.getAgent().getPythonExecutablePath());
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.set("node", checkRuntime(node, "node", "node"));
        result.set("python", checkRuntime(python, "python3", "python"));
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private ObjectNode checkRuntime(String configured, String defaultCommand, String displayName) {
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        String value = configured == null ? "" : configured.trim();
        String executable = value;
        if (!value.isBlank() && (value.contains("/") || value.contains("\\") || value.startsWith("~"))) {
            String[] names = "node".equals(defaultCommand) ? new String[]{"node"} : new String[]{"python3", "python"};
            executable = RuntimeEnvironmentDetector.resolveConfiguredExecutable(value, names);
            if (executable == null) {
                result.put("available", false);
                result.put("configured", value);
                result.put("message", displayName + "路径不存在、不可执行，或不是有效的可执行文件");
                return result;
            }
        } else if (executable.isBlank()) {
            executable = defaultCommand;
        }
        result.put("configured", value);
        result.put("executable", executable);
        try {
            Process process = new ProcessBuilder(executable, "--version")
                    .redirectErrorStream(true).start();
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                result.put("available", false);
                result.put("message", displayName + "检测超时");
                return result;
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            boolean available = process.exitValue() == 0;
            result.put("available", available);
            result.put("version", output.isBlank() ? "未知版本" : output);
            result.put("message", available ? displayName + "可用" : displayName + "执行失败");
        } catch (Exception e) {
            result.put("available", false);
            result.put("message", displayName + "不可用，无法启动");
        }
        return result;
    }
}
