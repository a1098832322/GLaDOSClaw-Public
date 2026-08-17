package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.AgentConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import com.zl.ai.gladosclaw.heartbeat.HeartbeatService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 处理 Agent 及模型配置 API（/api/config）。
 */
public class ConfigHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final ProvidersHandler providersHandler;
    private final AgentRuntime agentRuntime;
    private volatile HeartbeatService heartbeatService;

    /**
     * 构造 ConfigHandler，注入全局配置、安全中间件、ProvidersHandler 以及 AgentRuntime（用于模型热重载）。
     */
    public ConfigHandler(Config config, SecurityMiddleware security, ProvidersHandler providersHandler,
                         AgentRuntime agentRuntime) {
        this.config = config;
        this.security = security;
        this.providersHandler = providersHandler;
        this.agentRuntime = agentRuntime;
    }

    /** 注入心跳服务，使配置修改后能实时更新心跳间隔 */
    public void setHeartbeatService(HeartbeatService heartbeatService) {
        this.heartbeatService = heartbeatService;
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

            } else if (WebUtils.API_CONFIG_MODEL.equals(path) && (WebUtils.HTTP_METHOD_PUT.equals(method) || WebUtils.HTTP_METHOD_POST.equals(method))) {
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
                result.put("compressionEnabled",  agentConfig.isCompressionEnabled());
                result.put("teamEconomyMode",    agentConfig.isTeamEconomyMode());
                result.put("thinkingEnabled",    agentConfig.isThinkingEnabled());
                result.put("readTimeoutSeconds", agentConfig.getReadTimeoutSeconds());
                result.put("execTimeoutSeconds", agentConfig.getExecTimeoutSeconds());
                result.put("hookTimeoutSeconds", agentConfig.getHookTimeoutSeconds());
                result.put("pluginBridgeTimeoutSeconds", agentConfig.getPluginBridgeTimeoutSeconds());
                result.put("compressRetainCount", agentConfig.getCompressRetainCount());
                result.put("visionModel", agentConfig.getVisionModel());
                // 进化与反思配置
                var evo = agentConfig.getEvolution();
                result.put("feedbackEnabled", evo != null && evo.isFeedbackEnabled());
                result.put("promptOptimizationEnabled", evo != null && evo.isPromptOptimizationEnabled());
                result.put("reflectionEnabled", evo != null && evo.getReflection() != null
                        && evo.getReflection().isEnabled());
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
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if (WebUtils.API_CONFIG_AGENT.equals(path) && (WebUtils.HTTP_METHOD_PUT.equals(method) || WebUtils.HTTP_METHOD_POST.equals(method))) {
                String body = WebUtils.readRequestBodyLimited(exchange);
                JsonNode json = WebUtils.MAPPER.readTree(body);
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
                if (json.has("compressRetainCount")) {
                    agentConfig.setCompressRetainCount(json.get("compressRetainCount").asInt());
                    AgentConstants.RECENT_MESSAGES_TO_KEEP = json.get("compressRetainCount").asInt();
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
                }
                if (json.has("visionModel")) agentConfig.setVisionModel(json.get("visionModel").asText());
                if (json.has("commandBlacklistEnabled")) {
                    agentConfig.setCommandBlacklistEnabled(json.get("commandBlacklistEnabled").asBoolean());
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
                WebUtils.saveConfig(config, logger);
                // 配置保存后立即热重载，使参数无需重启即可生效
                if (agentRuntime != null) {
                    agentRuntime.reloadModel();
                    // 热更新 SecurityGuard
                    var sg = agentRuntime.getSecurityGuard();
                    if (sg != null && json.has("restrictToWorkspace")) {
                        sg.setRestrictToWorkspace(json.get("restrictToWorkspace").asBoolean());
                    }
                    if (sg != null && json.has("commandBlacklistEnabled")) {
                        sg.setCommandBlacklistEnabled(json.get("commandBlacklistEnabled").asBoolean());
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
                WebUtils.sendJson(exchange, 200, WebUtils.successJson("配置保存成功"), corsOrigin);

            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Config API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson(e.getMessage()), corsOrigin);
        }
    }
}
