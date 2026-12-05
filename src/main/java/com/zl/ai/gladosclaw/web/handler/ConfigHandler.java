package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.GladosClaw;
import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.security.OperatorScopes;
import com.zl.ai.gladosclaw.share.ShareBundle;
import com.zl.ai.gladosclaw.share.ShareCipher;
import com.zl.ai.gladosclaw.share.ShareExporter;
import com.zl.ai.gladosclaw.share.ShareImporter;
import com.zl.ai.gladosclaw.share.ShareInspector;
import com.zl.ai.gladosclaw.share.ShareSelection;
import com.zl.ai.gladosclaw.share.ShareValidation;
import com.zl.ai.gladosclaw.config.AgentConfig;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ReasoningLevels;
import com.zl.ai.gladosclaw.config.UpdateConfig;
import com.zl.ai.gladosclaw.config.RuntimeEnvironmentDetector;
import com.zl.ai.gladosclaw.execution.ExecBackend;
import com.zl.ai.gladosclaw.execution.ExecutionEnvironmentRegistry;
import com.zl.ai.gladosclaw.execution.WslWorkingDirectoryMode;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.net.ProxySupport;
import com.zl.ai.gladosclaw.skills.MarketplaceConfigManager;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import com.zl.ai.gladosclaw.evolution.EvolutionScheduler;
import com.zl.ai.gladosclaw.evolution.EvolutionConfig;
import com.zl.ai.gladosclaw.heartbeat.HeartbeatService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import com.zl.ai.gladosclaw.security.CommandRuleMatcher;
import com.zl.ai.gladosclaw.security.SandboxMode;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import lombok.Setter;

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
    private final String configPath;
    @Setter
    private volatile HeartbeatService heartbeatService;
    @Setter
    private volatile EvolutionScheduler evolutionScheduler;
    @Setter
    private volatile com.zl.ai.gladosclaw.evolution.DreamingScheduler dreamingScheduler;
    private volatile long configRevision = System.currentTimeMillis();
    private final ExecutionEnvironmentRegistry executionEnvironmentRegistry = new ExecutionEnvironmentRegistry();

    /**
     * 构造 ConfigHandler，注入全局配置、安全中间件、ProvidersHandler 以及 AgentRuntime（用于模型热重载）。
     */
    public ConfigHandler(Config config, SecurityMiddleware security, ProvidersHandler providersHandler,
                         AgentRuntime agentRuntime, MarketplaceConfigManager marketplaceConfigManager) {
        this(config, security, providersHandler, agentRuntime, marketplaceConfigManager,
                ConfigLoader.getConfigPath());
    }

    ConfigHandler(Config config, SecurityMiddleware security, ProvidersHandler providersHandler,
                  AgentRuntime agentRuntime, MarketplaceConfigManager marketplaceConfigManager,
                  String configPath) {
        this.config = config;
        this.security = security;
        this.providersHandler = providersHandler;
        this.agentRuntime = agentRuntime;
        this.marketplaceConfigManager = marketplaceConfigManager;
        this.configPath = configPath == null || configPath.isBlank()
                ? ConfigLoader.getConfigPath() : configPath;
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
            if ("/api/runtime/execution-environment".equals(path)) {
                handleExecutionEnvironment(exchange, corsOrigin);
                return;
            }
            if ("/api/config/metadata".equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.set("fields", WebUtils.MAPPER.valueToTree(ConfigMetadataCatalog.catalog()));
                result.set("categories", WebUtils.MAPPER.valueToTree(ConfigMetadataCatalog.categories()));
                result.put("schemaVersion", 1);
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if ("/api/config/security/export".equals(path)
                    && WebUtils.HTTP_METHOD_GET.equals(method)) {
                ObjectNode result = safeSecuritySnapshot(config.getAgent().getSecurity(), "active");
                result.put("configRevision", configRevision);
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if ("/api/config/security/rollback".equals(path)
                    && WebUtils.HTTP_METHOD_GET.equals(method)) {
                Config backup = ConfigLoader.loadBackup(configPath);
                if (backup == null) {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("没有可用的配置备份"), corsOrigin);
                    return;
                }
                ObjectNode result = safeSecuritySnapshot(backup.getAgent().getSecurity(), "backup");
                result.put("configRevision", configRevision);
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if ("/api/config/security/rollback".equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleSecurityRollback(exchange, corsOrigin);

            } else if ("/api/config/share/export".equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleShareExport(exchange, corsOrigin);

            } else if ("/api/config/share/inspect".equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleShareInspect(exchange, corsOrigin);

            } else if ("/api/config/share/import".equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleShareImport(exchange, corsOrigin);

            } else if (WebUtils.API_CONFIG_MODEL.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("model", config.getAgent().getModel());
                String savedProvider = config.getAgent().getProvider();
                String currentProvider = (savedProvider != null && !savedProvider.isEmpty())
                        ? savedProvider : providersHandler.getCurrentProvider();
                result.put("provider", currentProvider);
                result.put("visionModel", config.getAgent().getVisionModel());
                result.put("subagentModel", config.getAgent().getSubagentModel());
                result.put("thinkingEnabled", config.getAgent().isThinkingEnabled());
                result.put("thinkingLevel", config.getAgent().getThinkingLevel());
                putNullableBoolean(result, "subagentThinkingEnabled", config.getAgent().getSubagentThinkingEnabled());
                result.put("subagentThinkingEnabledEffective", config.getAgent().isSubagentThinkingEnabledEffective());
                result.put("subagentThinkingLevel", config.getAgent().getSubagentThinkingLevel());
                result.put("subagentThinkingLevelEffective", config.getAgent().getEffectiveSubagentThinkingLevel());
                result.set("desktopModelRouting", WebUtils.MAPPER.valueToTree(
                        config.getAgent().getDesktopModelRouting()));
                // 实时返回当前激活模型的上下文窗口；前端分母已优先跟随本轮实际模型，
                // 此值仅作为旧会话数据缺窗口时的回退来源
                if (agentRuntime != null) {
                    com.zl.ai.gladosclaw.agent.ContextWindowInfo contextWindowInfo =
                            agentRuntime.getModelContextWindowInfo();
                    result.put("contextWindow", contextWindowInfo.tokens());
                    result.put("contextWindowSource", contextWindowInfo.source().wireValue());
                }
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if (WebUtils.API_CONFIG_MODEL.equals(path) && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                String body = WebUtils.readRequestBodyLimited(exchange);
                JsonNode json = WebUtils.MAPPER.readTree(body);
                String requestedSubagentModel = json.path("subagentModel").asText("").trim();
                if (!requestedSubagentModel.isBlank()
                        && !config.getModels().getDefinitions().containsKey(requestedSubagentModel)) {
                    WebUtils.sendJson(exchange, 400,
                            WebUtils.errorJson("子代理模型未登记：" + requestedSubagentModel), corsOrigin);
                    return;
                }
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
                if (json.has("subagentModel")) config.getAgent().setSubagentModel(requestedSubagentModel);
                if (json.has("desktopModelRouting")) {
                    try {
                        com.zl.ai.gladosclaw.config.DesktopModelRoutingConfig routing = WebUtils.MAPPER.treeToValue(
                                json.get("desktopModelRouting"),
                                com.zl.ai.gladosclaw.config.DesktopModelRoutingConfig.class);
                        String validationError = routing.validationError();
                        if (validationError != null) {
                            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(validationError), corsOrigin);
                            return;
                        }
                        config.getAgent().setDesktopModelRouting(routing);
                    } catch (Exception e) {
                        if (e instanceof IllegalArgumentException) {
                            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                            return;
                        }
                        WebUtils.sendJson(exchange, 400,
                                WebUtils.errorJson("desktopModelRouting 配置格式不正确"), corsOrigin);
                        return;
                    }
                }
                applyReasoningSettings(json, config.getAgent());
                saveConfig();
                // 配置保存后立即热重载，使模型选择无需重启即可生效
                if (agentRuntime != null) {
                    agentRuntime.reloadModel();
                }
                WebUtils.sendJson(exchange, 200, WebUtils.successJson("模型配置已保存"), corsOrigin);

            } else if ("/api/config/runtime-check".equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleRuntimeCheck(exchange, corsOrigin);

            } else if ("/api/config/proxy/test".equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                ProxySupport.TestResult result = ProxySupport.test();
                ObjectNode payload = WebUtils.MAPPER.createObjectNode();
                payload.put("ok", result.ok());
                payload.put("status", result.status());
                payload.put("message", result.message());
                WebUtils.sendJson(exchange, result.ok() ? 200 : 502, payload, corsOrigin);

            } else if (WebUtils.API_CONFIG_AGENT.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                AgentConfig agentConfig = config.getAgent();
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                // 返回展开后的绝对路径（~ → 用户主目录），
                // 工作空间页展示与“复制路径”拿到的都是可直接使用的路径。
                result.put("workspace",           config.getWorkspacePath());
                // Keep the old key for gateways serving an older workspace page.
                result.put("workspacePath",       config.getWorkspacePath());
                result.put("model",               agentConfig.getModel());
                result.put("maxTokens",           agentConfig.getMaxTokens());
                result.put("temperature",         agentConfig.getTemperature());
                result.put("maxToolIterations",   agentConfig.getMaxToolIterations());
                result.put("heartbeatEnabled",          agentConfig.isHeartbeatEnabled());
                result.put("heartbeatIntervalMinutes",   agentConfig.getHeartbeatIntervalMinutes());
                result.put("restrictToWorkspace",       agentConfig.isRestrictToWorkspace());
                result.put("processSandboxDiagnostic", RuntimeEnvironmentDetector.processSandboxDiagnostic());
                result.set("security", securityPayload(agentConfig.getSecurity()));
                result.put("approvalPolicyVersion", agentConfig.getSecurity().getApprovalPolicyVersion());
                result.put("approvalMigrationRequired", agentConfig.getSecurity().isApprovalMigrationRequired());
                result.put("approvalMigrationState", agentConfig.getSecurity().getApprovalMigrationState().name());
                result.set("metadata", WebUtils.MAPPER.valueToTree(ConfigMetadataCatalog.catalog()));
                result.put("configRevision", configRevision);
                result.put("compressionEnabled",  agentConfig.isCompressionEnabled());
                result.put("teamEconomyMode",    agentConfig.isTeamEconomyMode());
                result.put("thinkingEnabled",    agentConfig.isThinkingEnabled());
                result.put("thinkingLevel",       agentConfig.getThinkingLevel());
                putNullableBoolean(result, "subagentThinkingEnabled", agentConfig.getSubagentThinkingEnabled());
                result.put("subagentThinkingEnabledEffective", agentConfig.isSubagentThinkingEnabledEffective());
                result.put("subagentThinkingLevel", agentConfig.getSubagentThinkingLevel());
                result.put("subagentThinkingLevelEffective", agentConfig.getEffectiveSubagentThinkingLevel());
                result.put("llmRequestIntervalMillis", agentConfig.getLlmRequestIntervalMillis());
                result.put("readTimeoutSeconds", agentConfig.getReadTimeoutSeconds());
                result.put("execTimeoutSeconds", agentConfig.getExecTimeoutSeconds());
                result.put("hookTimeoutSeconds", agentConfig.getHookTimeoutSeconds());
                result.put("pluginBridgeTimeoutSeconds", agentConfig.getPluginBridgeTimeoutSeconds());
                result.put("subagentMaxExecutionMinutes", agentConfig.getSubagentMaxExecutionMinutes());
                result.put("nodeExecutablePath", agentConfig.getNodeExecutablePath());
                result.put("pythonExecutablePath", agentConfig.getPythonExecutablePath());
                result.put("compressRetainCount", agentConfig.getCompressRetainCount());
                result.put("compressIntensity", agentConfig.getCompressIntensity());
                result.put("compressTokenPercentage", agentConfig.getCompressTokenPercentage());
                result.put("compressionMode", agentConfig.getCompressionMode());
                result.put("compressionTimeoutSeconds", agentConfig.getCompressionTimeoutSeconds());
                result.put("compressionMidTurnEnabled", agentConfig.isCompressionMidTurnEnabled());
                result.put("execBackend", agentConfig.getExecBackend().name());
                result.put("wslDistribution", agentConfig.getWslDistribution());
                result.put("wslWorkingDirectoryMode", agentConfig.getWslWorkingDirectoryMode().name());
                result.put("visionModel", agentConfig.getVisionModel());
                result.put("subagentModel", agentConfig.getSubagentModel());
                result.put("imageAutoApproveCost", agentConfig.getImageAutoApproveCost());
                result.put("videoAutoApproveCost", agentConfig.getVideoAutoApproveCost());
                result.put("visionContextRetentionCount", agentConfig.getVisionContextRetentionCount());
                // 进化与反思配置
                var evo = agentConfig.getEvolution();
                result.put("feedbackEnabled", evo != null && evo.isFeedbackEnabled());
                result.put("promptOptimizationEnabled", evo != null && evo.isPromptOptimizationEnabled());
                result.put("reflectionEnabled", evo != null && evo.getReflection() != null
                        && evo.getReflection().isEnabled());
                result.put("evolutionIntervalHours", evo != null ? evo.getEvolutionIntervalHours()
                        : EvolutionConfig.DEFAULT_EVOLUTION_INTERVAL_HOURS);
                // Harness 框架配置
                var harness = agentConfig.getHarness();
                result.put("harnessEnabled", harness != null && harness.isEnabled());
                result.put("harnessAutoRouteEnabled", harness != null && harness.isAutoRouteEnabled());
                result.put("harnessAutoRouteConfidenceThreshold", harness != null
                        ? harness.getAutoRouteConfidenceThreshold() : 0.6);
                result.put("harnessDefaultArchitecture", harness != null && harness.getDefaultArchitecture() != null
                        ? harness.getDefaultArchitecture() : "");
                result.put("harnessWorkerPoolSize", harness != null ? harness.getWorkerPoolSize() : 4);
                result.put("harnessBudgetTokens", harness != null ? harness.getTeamBudgetTokens() : 0);
                result.put("harnessTeamBudgetTokens", harness != null ? harness.getTeamBudgetTokens() : 0);
                result.put("harnessResourceConflictPolicy", harness != null
                        ? harness.getResourceConflictPolicy() : "REJECT");
                result.put("harnessModelMaxRequests", harness != null ? harness.getModelMaxRequests() : 0);
                result.put("harnessModelTokenBudget", harness != null ? harness.getModelTokenBudget() : 0);
                result.put("harnessToolMaxCalls", harness != null ? harness.getToolMaxCalls() : 0);
                result.put("harnessToolExecutionBudgetMs", harness != null ? harness.getToolExecutionBudgetMs() : 0);
                result.put("harnessRetryMax", harness != null ? harness.getRetryMax() : 5);
                result.put("harnessModelRequestTimeoutMs", harness != null ? harness.getModelRequestTimeoutMs() : 0);
                result.put("harnessApprovalTimeoutMs", harness != null ? harness.getApprovalTimeoutMs() : 0);
                result.put("harnessApprovalTotalBudgetMs", harness != null ? harness.getApprovalTotalBudgetMs() : 0);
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
                ExecBackend effectiveExecBackend = json.has("execBackend")
                        ? ExecBackend.parse(json.get("execBackend").asText()) : config.getAgent().getExecBackend();
                if (effectiveExecBackend == ExecBackend.WSL
                        && System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows")) {
                    String requestedDistro = json.path("wslDistribution").asText(config.getAgent().getWslDistribution()).trim();
                    var environment = executionEnvironmentRegistry.get(config.getWorkspacePath(), false, false);
                    if (!environment.wsl().available()) {
                        ObjectNode error = WebUtils.MAPPER.createObjectNode();
                        error.put("error", "WSL 不可用"); error.put("code", "WSL_UNAVAILABLE");
                        WebUtils.sendJson(exchange, 400, error, corsOrigin); return;
                    }
                    if (!requestedDistro.isBlank() && environment.distro(requestedDistro) == null) {
                        ObjectNode error = WebUtils.MAPPER.createObjectNode();
                        error.put("error", "指定的 WSL 发行版不可用"); error.put("code", "DISTRO_UNAVAILABLE");
                        WebUtils.sendJson(exchange, 400, error, corsOrigin); return;
                    }
                    if (requestedDistro.isBlank() && environment.defaultDistro() == null) {
                        ObjectNode error = WebUtils.MAPPER.createObjectNode();
                        error.put("error", "没有可用的默认 WSL 发行版"); error.put("code", "NO_DEFAULT_DISTRO");
                        WebUtils.sendJson(exchange, 400, error, corsOrigin); return;
                    }
                }
                if (json.has("expectedConfigRevision")
                        && json.path("expectedConfigRevision").asLong(-1) != configRevision) {
                    ObjectNode conflict = WebUtils.MAPPER.createObjectNode();
                    conflict.put("error", "配置已被其他用户更新，请重新读取后合并");
                    conflict.put("configRevision", configRevision);
                    WebUtils.sendJson(exchange, 409, conflict, corsOrigin);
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
                String requestedSubagentModel = json.path("subagentModel").asText("").trim();
                if (!requestedSubagentModel.isBlank()
                        && !config.getModels().getDefinitions().containsKey(requestedSubagentModel)) {
                    WebUtils.sendJson(exchange, 400,
                            WebUtils.errorJson("子代理模型未登记：" + requestedSubagentModel), corsOrigin);
                    return;
                }
                AgentConfig agentConfig = config.getAgent();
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
                if (json.has("thinkingLevel"))      agentConfig.setThinkingLevel(json.get("thinkingLevel").asText(""));
                if (json.has("subagentThinkingEnabled")) {
                    JsonNode value = json.get("subagentThinkingEnabled");
                    agentConfig.setSubagentThinkingEnabled(value == null || value.isNull() ? null : value.asBoolean());
                }
                if (json.has("subagentThinkingLevel")) {
                    agentConfig.setSubagentThinkingLevel(json.get("subagentThinkingLevel").asText(""));
                }
                if (json.has("llmRequestIntervalMillis")) {
                    agentConfig.setLlmRequestIntervalMillis(json.get("llmRequestIntervalMillis").asLong());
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
                if (json.has("subagentMaxExecutionMinutes")) {
                    agentConfig.setSubagentMaxExecutionMinutes(json.get("subagentMaxExecutionMinutes").asInt());
                }
                if (json.has("nodeExecutablePath")) {
                    agentConfig.setNodeExecutablePath(json.get("nodeExecutablePath").asText(""));
                }
                if (json.has("pythonExecutablePath")) {
                    agentConfig.setPythonExecutablePath(json.get("pythonExecutablePath").asText(""));
                }
                if (json.has("execBackend")) agentConfig.setExecBackend(ExecBackend.parse(json.get("execBackend").asText()));
                if (json.has("wslDistribution")) agentConfig.setWslDistribution(json.get("wslDistribution").asText(""));
                if (json.has("wslWorkingDirectoryMode")) {
                    agentConfig.setWslWorkingDirectoryMode(WslWorkingDirectoryMode.parse(
                            json.get("wslWorkingDirectoryMode").asText()));
                }
                if (json.has("compressRetainCount")) {
                    agentConfig.setCompressRetainCount(json.get("compressRetainCount").asInt());
                    AgentConstants.RECENT_MESSAGES_TO_KEEP = json.get("compressRetainCount").asInt();
                }
                if (json.has("compressIntensity")) {
                    agentConfig.setCompressIntensity(json.get("compressIntensity").asText(""));
                }
                if (json.has("compressTokenPercentage")) {
                    agentConfig.setCompressTokenPercentage(json.get("compressTokenPercentage").asInt());
                }
                if (json.has("compressionMode")) {
                    agentConfig.setCompressionMode(json.get("compressionMode").asText("sync"));
                }
                if (json.has("compressionTimeoutSeconds")) {
                    agentConfig.setCompressionTimeoutSeconds(json.get("compressionTimeoutSeconds").asInt());
                }
                if (json.has("compressionMidTurnEnabled")) {
                    agentConfig.setCompressionMidTurnEnabled(json.get("compressionMidTurnEnabled").asBoolean());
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
                if (json.has("subagentModel")) agentConfig.setSubagentModel(requestedSubagentModel);
                if (json.has("imageAutoApproveCost")) {
                    agentConfig.setImageAutoApproveCost(json.get("imageAutoApproveCost").asDouble());
                }
                if (json.has("videoAutoApproveCost")) {
                    agentConfig.setVideoAutoApproveCost(json.get("videoAutoApproveCost").asDouble());
                }
                if (json.has("visionContextRetentionCount")) {
                    agentConfig.setVisionContextRetentionCount(json.get("visionContextRetentionCount").asInt());
                }
                // New nested security settings are applied after legacy fields so
                // the explicit new schema always wins during migration.
                boolean migratedSmartInRequest = json.has("security") && json.get("security").isObject()
                        && "SMART".equalsIgnoreCase(json.get("security").path("approvalMode").asText(""));
                if (json.has("security") && json.get("security").isObject()) {
                    applySecurityJson(agentConfig, json.get("security"));
                }
                // Harness 框架配置
                var harness = agentConfig.getHarness();
                if (harness != null) {
                    if (json.has("harnessEnabled")) harness.setEnabled(json.get("harnessEnabled").asBoolean());
                    if (json.has("harnessAutoRouteEnabled")) harness.setAutoRouteEnabled(json.get("harnessAutoRouteEnabled").asBoolean());
                    if (json.has("harnessAutoRouteConfidenceThreshold")) harness.setAutoRouteConfidenceThreshold(json.get("harnessAutoRouteConfidenceThreshold").asDouble());
                    if (json.has("harnessDefaultArchitecture")) harness.setDefaultArchitecture(json.get("harnessDefaultArchitecture").asText());
                    if (json.has("harnessWorkerPoolSize")) harness.setWorkerPoolSize(json.get("harnessWorkerPoolSize").asInt());
                    if (json.has("harnessTeamBudgetTokens")) {
                        harness.setTeamBudgetTokens(json.get("harnessTeamBudgetTokens").asLong());
                        harness.setBudgetTokens(json.get("harnessTeamBudgetTokens").asLong());
                    } else if (json.has("harnessBudgetTokens")) {
                        harness.setBudgetTokens(json.get("harnessBudgetTokens").asLong());
                        harness.setTeamBudgetTokens(json.get("harnessBudgetTokens").asLong());
                    }
                    if (json.has("harnessResourceConflictPolicy")) {
                        harness.setResourceConflictPolicy(json.get("harnessResourceConflictPolicy").asText());
                    }
                    if (json.has("harnessModelMaxRequests")) harness.setModelMaxRequests(json.get("harnessModelMaxRequests").asInt());
                    if (json.has("harnessModelTokenBudget")) harness.setModelTokenBudget(json.get("harnessModelTokenBudget").asLong());
                    if (json.has("harnessToolMaxCalls")) harness.setToolMaxCalls(json.get("harnessToolMaxCalls").asInt());
                    if (json.has("harnessToolExecutionBudgetMs")) harness.setToolExecutionBudgetMs(json.get("harnessToolExecutionBudgetMs").asLong());
                    if (json.has("harnessRetryMax")) harness.setRetryMax(json.get("harnessRetryMax").asInt());
                    if (json.has("harnessModelRequestTimeoutMs")) harness.setModelRequestTimeoutMs(json.get("harnessModelRequestTimeoutMs").asLong());
                    if (json.has("harnessApprovalTimeoutMs")) harness.setApprovalTimeoutMs(json.get("harnessApprovalTimeoutMs").asLong());
                    if (json.has("harnessApprovalTotalBudgetMs")) harness.setApprovalTotalBudgetMs(json.get("harnessApprovalTotalBudgetMs").asLong());
                    if (agentRuntime != null) agentRuntime.refreshHarnessRuntimeSettings();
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
                saveConfig();
                // 配置保存后立即热重载，使参数无需重启即可生效
                if (agentRuntime != null) {
                    agentRuntime.reloadModel();
                    var currentSummarizer = agentRuntime.getSummarizer();
                    if (currentSummarizer != null) {
                        currentSummarizer.configureCompressionPolicy(agentConfig.getCompressRetainCount(),
                                agentConfig.getCompressIntensity(),
                                agentConfig.getCompressTokenPercentage());
                        currentSummarizer.configureMode(agentConfig.isSyncCompression());
                        currentSummarizer.configureTimeoutSeconds(agentConfig.getCompressionTimeoutSeconds());
                    }
                    // 热更新 SecurityGuard
                    var sg = agentRuntime.getSecurityGuard();
                    if (sg != null && (json.has("restrictToWorkspace") || json.has("security"))) {
                        refreshSecurityRuntime();
                    }
                    // 热更新团队模式（MultiAgentService）相关配置
                    var mas = agentRuntime.getMultiAgentService();
                    if (mas != null) {
                        mas.reloadRuntimeConfig(agentConfig.getMaxToolIterations(),
                                agentConfig.getMaxTokens(),
                                agentConfig.isCompressionEnabled(),
                                agentConfig.isTeamEconomyMode());
                        mas.setCompressionThresholds(agentConfig.getCompressTokenPercentage());
                        mas.setCompressionPolicy(agentConfig.getCompressRetainCount(),
                                agentConfig.getCompressIntensity());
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
                    if (json.has("nodeExecutablePath")) {
                        agentRuntime.setNodeExecutablePath(agentConfig.getNodeExecutablePath());
                    }
                    if (json.has("pythonExecutablePath")) {
                        agentRuntime.setPythonExecutablePath(agentConfig.getPythonExecutablePath());
                    }
                    var exec = agentRuntime.getExecTool();
                    if (exec != null) {
                        if (json.has("execBackend")) exec.setExecBackend(agentConfig.getExecBackend());
                        if (json.has("wslDistribution")) exec.setWslDistribution(agentConfig.getWslDistribution());
                        if (json.has("wslWorkingDirectoryMode")) {
                            exec.setWslWorkingDirectoryMode(agentConfig.getWslWorkingDirectoryMode());
                        }
                    }
                    if (json.has("subagentMaxExecutionMinutes")) {
                        agentRuntime.refreshSubagentRuntimeSettings();
                    }
                    // 热更新 Hook 默认超时
                    var hd = agentRuntime.getHookDispatcher();
                    if (hd != null && json.has("hookTimeoutSeconds")) {
                        hd.setDefaultTimeoutMs(json.get("hookTimeoutSeconds").asLong() * 1000L);
                    }
                }
                // 实时更新 AI 主动检查配置（无需重启服务）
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
                            (evoConfig != null ? evoConfig.getEvolutionIntervalHours()
                                    : EvolutionConfig.DEFAULT_EVOLUTION_INTERVAL_HOURS) * 60L);
                    if (anyEvolution && !evolutionScheduler.isEnabled()) {
                        evolutionScheduler.enable();
                        logger.info("Evolution scheduler dynamically enabled via config change");
                    } else if (!anyEvolution && evolutionScheduler.isEnabled()) {
                        evolutionScheduler.disable();
                        logger.info("Evolution scheduler dynamically disabled via config change");
                    }
                }
                // 实时更新梦境 sweep 调度（FR-DR-R09：频率/开关变化时重排而不重复创建）
                if (dreamingScheduler != null) {
                    dreamingScheduler.refreshConfig(config.getDreaming());
                    logger.info("Dreaming scheduler refreshed via config change");
                }
                configRevision++;
                ObjectNode saved = WebUtils.successJson("配置保存成功");
                saved.put("configRevision", configRevision);
                if (migratedSmartInRequest) saved.put("migratedFrom", "SMART");
                WebUtils.sendJson(exchange, 200, saved, corsOrigin);

            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Config API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    private void handleSecurityRollback(HttpExchange exchange, String corsOrigin) throws IOException {
        JsonNode request = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if (request == null || !request.isObject() || !request.path("confirm").asBoolean(false)) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("回滚安全策略必须显式 confirm=true"), corsOrigin);
            return;
        }
        if (request.has("expectedConfigRevision")
                && request.path("expectedConfigRevision").asLong(-1) != configRevision) {
            ObjectNode conflict = WebUtils.MAPPER.createObjectNode();
            conflict.put("error", "配置已被其他用户更新，请重新读取后重试回滚");
            conflict.put("configRevision", configRevision);
            WebUtils.sendJson(exchange, 409, conflict, corsOrigin);
            return;
        }
        Config backup = ConfigLoader.loadBackup(configPath);
        if (backup == null || backup.getAgent() == null || backup.getAgent().getSecurity() == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("没有可用的安全策略备份"), corsOrigin);
            return;
        }

        AgentSecurityConfig target = config.getAgent().getSecurity();
        restoreSafeSecurity(target, backup.getAgent().getSecurity());
        saveConfig();
        refreshSecurityRuntime();
        configRevision++;

        ObjectNode result = safeSecuritySnapshot(target, "rollback");
        result.put("configRevision", configRevision);
        result.put("message", "安全策略已保守回滚，旧授权已失效");
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /**
     * Exports only the policy surface that is safe to re-import. In particular,
     * rollback artifacts can never carry host-wide access, open networking, or
     * disabled high-risk approval requirements.
     */
    private static ObjectNode safeSecuritySnapshot(AgentSecurityConfig source, String sourceName) {
        AgentSecurityConfig security = source == null ? new AgentSecurityConfig() : source;
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("schemaVersion", AgentSecurityConfig.CURRENT_APPROVAL_POLICY_VERSION);
        result.put("source", sourceName);
        result.put("approvalMode", security.getApprovalMode().name());
        // 导出绝不放大范围：外部目录访问被收敛为仅工作空间（§14.3）。
        result.put("fileAccess", AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY.name());
        result.put("approvalPolicyVersion", security.getApprovalPolicyVersion());
        ArrayNode rules = result.putArray("commandRules");
        security.getCommandRules().stream()
                .filter(rule -> rule != null && !rule.pattern().isBlank())
                .limit(256)
                .forEach(rule -> {
                    ObjectNode node = rules.addObject();
                    node.put("id", rule.id());
                    node.put("name", rule.name());
                    node.put("enabled", rule.enabled());
                    node.put("matchType", rule.matchType().name());
                    node.put("pattern", rule.pattern().length() > 256
                            ? rule.pattern().substring(0, 256) : rule.pattern());
                    node.put("description", rule.description());
                    node.put("revision", rule.revision());
                });
        // 审计 AI 迁移/导出默认关闭：不能自动开始把命令发送给模型（§14.2）。
        ObjectNode audit = result.putObject("auditAi");
        audit.put("enabled", false);
        audit.put("model", "");
        result.set("redactions", WebUtils.MAPPER.valueToTree(List.of(
                "outside workspace access", "security audit AI")));
        return result;
    }

    private static void restoreSafeSecurity(AgentSecurityConfig target, AgentSecurityConfig source) {
        ObjectNode safe = safeSecuritySnapshot(source, "backup");
        target.setApprovalMode(parseEnum(safe.path("approvalMode").asText(),
                AgentSecurityConfig.ApprovalMode.class, AgentSecurityConfig.ApprovalMode.AUTO));
        target.setFileAccess(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY);
        List<AgentSecurityConfig.CommandRule> rules = new ArrayList<>();
        if (safe.path("commandRules").isArray()) {
            for (JsonNode item : safe.path("commandRules")) {
                rules.add(new AgentSecurityConfig.CommandRule(
                        item.path("id").asText(""), item.path("name").asText(""),
                        item.path("enabled").asBoolean(true),
                        parseEnum(item.path("matchType").asText("EXECUTABLE"),
                                AgentSecurityConfig.RuleMatchType.class,
                                AgentSecurityConfig.RuleMatchType.EXECUTABLE),
                        item.path("pattern").asText(""), item.path("description").asText(""),
                        item.path("revision").asInt(1)));
            }
        }
        if (!rules.isEmpty()) target.setCommandRules(rules);
        // 回滚不得自动打开审计 AI；用户的启用意图需要显式重新选择模型（§14.2/§8.1）。
        target.getAuditAi().setEnabled(false);
        target.getAuditAi().setModel("");
        target.markApprovalPolicyMigrated();
        target.bumpApprovalPolicyVersion();
    }

    private void refreshSecurityRuntime() {
        if (agentRuntime == null) return;
        AgentSecurityConfig securityConfig = config.getAgent().getSecurity();
        var guard = agentRuntime.getSecurityGuard();
        if (guard != null) {
            guard.setAllowWorkspaceOutsideAccess(
                    securityConfig.getFileAccess() == AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
            guard.setSandboxMode(securityConfig.getEffectiveSandboxMode());
            guard.setApprovalMode(securityConfig.getApprovalMode());
            guard.setCommandRules(securityConfig.getCommandRules());
        }
        agentRuntime.getSecurityApprovalService().setApprovalMode(securityConfig.getApprovalMode());
        agentRuntime.getSecurityApprovalService().setSecurityConfig(securityConfig, guard);
        agentRuntime.getSecurityApprovalService().setPolicyVersion(
                SecurityApprovalService.runtimePolicyVersion(securityConfig.getApprovalPolicyVersion()));
    }

    private void saveConfig() throws IOException {
        ConfigLoader.save(configPath, config);
    }

    // ==================== 配置加密分享（设计 §6 / §7） ====================

    /**
     * 导出：本机明文 Key 只在服务端内存里进入信封，返回给 JS 的只有密文与一次性口令。
     *
     * <p>三重闸门：socket 层 loopback、{@code operator.admin}、显式 {@code confirm=true}。
     * 不信任 {@code X-Forwarded-For}——本机操作语义认的是真实连接地址。</p>
     */
    private void handleShareExport(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!requireShareAccess(exchange, corsOrigin, "config.share.export")) return;
        String actor = security.currentUsername(exchange);

        JsonNode request;
        try {
            request = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        } catch (Exception e) {
            sendShareError(exchange, corsOrigin,
                    new ShareValidation.ShareException(ShareValidation.ERR_MALFORMED,
                            "分享文件格式不正确"));
            return;
        }
        if (request == null || !request.isObject() || !request.path("confirm").asBoolean(false)) {
            WebUtils.sendJson(exchange, 400, shareErrorJson(ShareValidation.ERR_INVALID_VALUE,
                    "导出明文 API Key 前必须显式确认"), corsOrigin);
            return;
        }

        JsonNode selectionNode = request.path("selection");
        if (!selectionNode.isObject()) {
            WebUtils.sendJson(exchange, 400, shareErrorJson(ShareValidation.ERR_INVALID_VALUE,
                    "请选择要分享的配置项"), corsOrigin);
            return;
        }
        ShareSelection selection = new ShareSelection(
                textList(selectionNode, "providers"),
                textList(selectionNode, "models"),
                textList(selectionNode, "knowledgeBase"),
                selectionNode.path("environment").asBoolean(false),
                request.path("includesSecrets").asBoolean(true),
                request.path("label").isTextual() ? request.get("label").asText(null) : null);

        char[] password = request.path("password").isTextual()
                ? request.get("password").asText("").toCharArray() : new char[0];
        try {
            ShareValidation.checkCustomPassword(password);
            ShareExporter exporter = new ShareExporter(WebUtils.MAPPER);
            ObjectNode bundle = exporter.buildBundle(config, selection, GladosClaw.VERSION);
            List<String> warnings = exporter.warnings(config, selection, bundle);

            ShareCipher cipher = new ShareCipher();
            ShareCipher.Encrypted encrypted = cipher.encrypt(
                    WebUtils.MAPPER.writeValueAsString(bundle), password);
            String text = WebUtils.MAPPER.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(encrypted.envelope());
            String filename = ShareExporter.defaultFilename();

            AuditLog.event("config.share.export", actor,
                    describeShareTargets(selection), "OK");

            if ("1".equals(WebUtils.queryParam(exchange, "download"))) {
                sendShareDownload(exchange, filename, text, corsOrigin);
                return;
            }

            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("success", true);
            result.put("filename", filename);
            result.put("password", encrypted.passwordGenerated()
                    ? ShareCipher.formatPassword(encrypted.password())
                    : null);
            result.put("passwordGenerated", encrypted.passwordGenerated());
            result.put("includesSecrets", selection.includesSecrets());
            result.set("envelope", encrypted.envelope());
            result.put("text", text);
            ArrayNode warningNodes = result.putArray("warnings");
            for (String warning : warnings) warningNodes.add(warning);
            sendShareJson(exchange, 200, result, corsOrigin);
        } catch (ShareValidation.ShareException e) {
            AuditLog.event("config.share.export", actor, "failed", "DENY");
            sendShareError(exchange, corsOrigin, e);
        } catch (Exception e) {
            logger.error("Share export failed", Map.of("error", e.getClass().getSimpleName()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    /** 预览：只解密与对比，不修改任何状态、不写盘、不发起出站请求。 */
    private void handleShareInspect(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!requireShareAccess(exchange, corsOrigin, "config.share.inspect")) return;
        JsonNode request = readShareRequest(exchange, corsOrigin);
        if (request == null) return;

        char[] password = request.path("password").asText("").toCharArray();
        try {
            ShareInspector inspector = new ShareInspector(WebUtils.MAPPER, new ShareCipher());
            ShareBundle bundle = inspector.open(request.path("shareText").asText(""), password);
            ObjectNode result = inspector.inspect(config, bundle);
            result.put("configRevision", configRevision);
            sendShareJson(exchange, 200, result, corsOrigin);
        } catch (ShareValidation.ShareException e) {
            sendShareError(exchange, corsOrigin, e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    /** 应用决策并 strict 落盘；失败时 ShareImporter 已把内存回滚到快照。 */
    private void handleShareImport(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!requireShareAccess(exchange, corsOrigin, "config.share.import")) return;
        String actor = security.currentUsername(exchange);
        JsonNode request = readShareRequest(exchange, corsOrigin);
        if (request == null) return;
        if (!request.path("confirm").asBoolean(false)) {
            WebUtils.sendJson(exchange, 400, shareErrorJson(ShareValidation.ERR_INVALID_VALUE,
                    "导入配置前必须显式确认"), corsOrigin);
            return;
        }

        // 乐观并发检查必须发生在解密/PBKDF2 之前：预览后配置已被其他操作
        // 更新时，直接返回 409，避免对一份已经过期的分享包做任何昂贵或有
        // 副作用的处理。
        if (request.has("expectedConfigRevision")
                && request.path("expectedConfigRevision").asLong(-1) != configRevision) {
            ObjectNode conflict = WebUtils.MAPPER.createObjectNode();
            conflict.put("error", "配置已被其他用户更新，请重新读取后重试导入");
            conflict.put("code", "SHARE_REVISION_CONFLICT");
            conflict.put("configRevision", configRevision);
            sendShareJson(exchange, 409, conflict, corsOrigin);
            return;
        }

        Map<String, String> decisions = new java.util.LinkedHashMap<>();
        JsonNode decisionNode = request.path("decisions");
        if (decisionNode.isObject()) {
            decisionNode.fields().forEachRemaining(entry ->
                    decisions.put(entry.getKey(), entry.getValue().asText("")));
        }

        // 分享导入已经经过解密、结构和字段规则校验，并且要求用户显式确认。
        // 预览期间本机配置发生变化不应把普通覆盖变成不可恢复的 409；ShareImporter
        // 会按用户选择重新读取当前配置并在写盘失败时回滚。

        char[] password = request.path("password").asText("").toCharArray();
        try {
            ShareBundle bundle = new ShareInspector(WebUtils.MAPPER, new ShareCipher())
                    .open(request.path("shareText").asText(""), password);

            ShareImporter.Result applied = new ShareImporter(WebUtils.MAPPER)
                    .apply(config, configPath, bundle, decisions);
            configRevision++;

            if (agentRuntime != null) {
                agentRuntime.reloadModel();
                var knowledgeBaseService = agentRuntime.getKnowledgeBaseService();
                if (knowledgeBaseService != null) {
                    knowledgeBaseService.refreshReadiness();
                }
            }

            AuditLog.event("config.share.import", actor, describeImportSummary(applied), "OK");
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("success", true);
            result.put("message", "分享配置已导入");
            result.set("summary", WebUtils.MAPPER.valueToTree(applied));
            result.put("configRevision", configRevision);
            sendShareJson(exchange, 200, result, corsOrigin);
        } catch (ShareValidation.ShareException e) {
            AuditLog.event("config.share.import", actor, "failed", "DENY");
            sendShareError(exchange, corsOrigin, e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    /**
     * 分享端点的公共闸门：socket loopback → 认证用户名 → {@code operator.admin}。
     *
     * @return false 表示已发送拒绝响应
     */
    private boolean requireShareAccess(HttpExchange exchange, String corsOrigin, String action)
            throws IOException {
        java.net.InetAddress remote = exchange.getRemoteAddress() == null
                ? null : exchange.getRemoteAddress().getAddress();
        if (remote == null || !remote.isLoopbackAddress()) {
            AuditLog.denied(action, "remote:" + (remote == null ? "unknown" : remote.getHostAddress()),
                    exchange.getRequestURI().getPath(), "not loopback");
            WebUtils.sendJson(exchange, 403, shareErrorJson(ShareValidation.ERR_NOT_LOOPBACK,
                    "配置分享需要在运行 GLaDOS 的本机操作，或使用 glados share 命令"), corsOrigin);
            return false;
        }
        String username = security.currentUsername(exchange);
        if (!OperatorAuthorization.hasScope(config, username, OperatorScopes.ADMIN)) {
            AuditLog.denied(action, username, exchange.getRequestURI().getPath(), "missing operator.admin");
            WebUtils.sendJson(exchange, 403, shareErrorJson(ShareValidation.ERR_FORBIDDEN,
                    "当前账号没有管理配置的权限"), corsOrigin);
            return false;
        }
        return true;
    }

    /** 读取 {@code {shareText,password}} 请求体；超限/坏 JSON 已发送 413/400。 */
    private JsonNode readShareRequest(HttpExchange exchange, String corsOrigin) throws IOException {
        String body;
        try {
            body = WebUtils.readRequestBodyLimited(exchange);
        } catch (WebUtils.RequestBodyTooLargeException e) {
            WebUtils.sendJson(exchange, 413, shareErrorJson(ShareValidation.ERR_SIZE_EXCEEDED,
                    "分享文件超过大小限制"), corsOrigin);
            return null;
        }
        try {
            JsonNode json = WebUtils.MAPPER.readTree(body);
            if (json == null || !json.isObject() || !json.path("shareText").isTextual()) {
                throw new IllegalArgumentException("missing shareText");
            }
            ShareValidation.checkShareText(json.get("shareText").asText());
            return json;
        } catch (ShareValidation.ShareException e) {
            sendShareError(exchange, corsOrigin, e);
            return null;
        } catch (Exception e) {
            WebUtils.sendJson(exchange, 400, shareErrorJson(ShareValidation.ERR_MALFORMED,
                    "分享文件格式不正确"), corsOrigin);
            return null;
        }
    }

    /** 只记 section 名与数量；不含 Key、口令、URL 与标签。 */
    private static String describeShareTargets(ShareSelection selection) {
        StringBuilder sb = new StringBuilder();
        if (selection.providers() != null && !selection.providers().isEmpty()) {
            sb.append("providers:").append(String.join(",", selection.providers()));
        }
        if (selection.extraModels() != null && !selection.extraModels().isEmpty()) {
            if (sb.length() > 0) sb.append(';');
            sb.append("models:").append(selection.extraModels().size());
        }
        if (selection.knowledgeBase() != null && !selection.knowledgeBase().isEmpty()) {
            if (sb.length() > 0) sb.append(';');
            sb.append("kb:").append(String.join(",", selection.knowledgeBase()));
        }
        if (selection.includesEnvironment()) {
            if (sb.length() > 0) sb.append(';');
            sb.append("environment");
        }
        return sb.length() == 0 ? "empty" : sb.toString();
    }

    private static String describeImportSummary(ShareImporter.Result result) {
        return "providers+" + result.providersAdded() + "~" + result.providersUpdated()
                + ";models+" + result.modelsAdded() + "~" + result.modelsUpdated()
                + ";kb:" + result.storeApplied() + "/" + result.embeddingApplied();
    }

    private static List<String> textList(JsonNode parent, String field) {
        List<String> values = new ArrayList<>();
        JsonNode node = parent.path(field);
        if (node.isArray()) {
            for (JsonNode item : node) {
                if (item.isTextual() && !item.asText().isBlank()) values.add(item.asText());
            }
        }
        return values;
    }

    private static ObjectNode shareErrorJson(String code, String message) {
        ObjectNode node = WebUtils.errorJson(message);
        node.put("code", code);
        return node;
    }

    /** ShareException → 附录 A 的固定状态码（不把口令/明文写进响应或日志）。 */
    private void sendShareError(HttpExchange exchange, String corsOrigin,
                                ShareValidation.ShareException error) throws IOException {
        int status = switch (error.code()) {
            case ShareValidation.ERR_NOT_LOOPBACK, ShareValidation.ERR_FORBIDDEN -> 403;
            case ShareValidation.ERR_SIZE_EXCEEDED -> 413;
            case ShareValidation.ERR_REVISION_CONFLICT -> 409;
            case ShareValidation.ERR_WRITE_FAILED -> 500;
            default -> 400;
        };
        // 错误响应同样可能带出用户提供的口令/内容片段，禁止缓存
        sendShareJson(exchange, status, shareErrorJson(error.code(), error.getMessage()), corsOrigin);
    }

    private static void sendShareJson(HttpExchange exchange, int status, ObjectNode body,
                                      String corsOrigin) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        WebUtils.sendJson(exchange, status, body, corsOrigin);
    }

    private static void sendShareDownload(HttpExchange exchange, String filename, String text,
                                          String corsOrigin) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        String safeName = filename.replaceAll("[^a-zA-Z0-9._-]", "_");
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, "application/json; charset=utf-8");
        exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, corsOrigin);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_DISPOSITION,
                "attachment; filename=\"" + safeName + "\"");
        WebUtils.applySecurityHeaders(exchange);
        exchange.sendResponseHeaders(200, bytes.length);
        try (java.io.OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private void applySecurityJson(AgentConfig agentConfig, JsonNode node) {
        AgentSecurityConfig securityConfig = agentConfig.getSecurity();
        boolean changesGrantSemantics = securityChangesInvalidateExistingGrants(node);
        if (node.has("approvalMode")) {
            // R-A1：SMART 已并入 AUTO。API 接受 "SMART" 并映射为 AUTO，响应标注
            // migratedFrom，不报错；旧前端提交 SMART 不导致崩溃。
            String rawMode = node.get("approvalMode").asText();
            securityConfig.setApprovalMode(migrateApprovalMode(rawMode, securityConfig.getApprovalMode()));
            // E1：用户显式选择了档位，迁移提示只在首次迁移后出现一次，这里清除。
            securityConfig.clearApprovalModeMigrationNotice();
        }
        if (node.has("fileAccess")) {
            securityConfig.setFileAccess(parseEnum(node.get("fileAccess").asText(),
                    AgentSecurityConfig.FileAccessScope.class, securityConfig.getFileAccess()));
        }
        if (node.has("cronPermissionCeiling")) {
            securityConfig.setCronPermissionCeiling(parseEnum(node.get("cronPermissionCeiling").asText(),
                    AgentSecurityConfig.ApprovalMode.class, securityConfig.getCronPermissionCeiling()));
        }
        if (node.has("sandboxAllowReadAll")) {
            securityConfig.setSandboxAllowReadAll(node.get("sandboxAllowReadAll").asBoolean(false));
        }
        if (node.has("commandRules") && node.get("commandRules").isArray()) {
            List<AgentSecurityConfig.CommandRule> rules = new ArrayList<>();
            for (JsonNode item : node.get("commandRules")) {
                if (item == null || !item.isObject()) continue;
                String pattern = item.path("pattern").asText("").trim();
                if (pattern.isEmpty()) continue;
                if (pattern.length() > CommandRuleMatcher.MAX_PATTERN_LENGTH) {
                    throw new IllegalArgumentException("规则匹配表达式过长（上限 "
                            + CommandRuleMatcher.MAX_PATTERN_LENGTH + " 字符）");
                }
                rules.add(new AgentSecurityConfig.CommandRule(
                        item.path("id").asText(""),
                        item.path("name").asText(""),
                        item.path("enabled").asBoolean(true),
                        parseEnum(item.path("matchType").asText("EXECUTABLE"),
                                AgentSecurityConfig.RuleMatchType.class,
                                AgentSecurityConfig.RuleMatchType.EXECUTABLE),
                        pattern,
                        item.path("description").asText(""),
                        item.path("revision").asInt(1)));
            }
            securityConfig.setCommandRules(rules);
        }
        JsonNode auditNode = node.get("auditAi");
        if (auditNode != null && auditNode.isObject()) {
            AgentSecurityConfig.AuditAiConfig audit = securityConfig.getAuditAi();
            boolean enabled = auditNode.path("enabled").asBoolean(audit.isEnabled());
            String model = auditNode.path("model").asText(audit.getModel()).trim();
            // 开启审计 AI 必须选择已登记且可用的模型路由（§8.1 / A10）。
            if (enabled && (model.isEmpty() || !config.getModels().getDefinitions().containsKey(model))) {
                throw new IllegalArgumentException("开启安全审计 AI 需要选择一个已配置且可用的模型");
            }
            audit.setEnabled(enabled);
            audit.setModel(model);
        }
        // 旧字段一律不再接受写入（§14.2）：出现即明确报错，不静默写入无效配置。
        for (String legacy : List.of("sandboxMode", "sandboxBackend", "applicationFallback",
                "networkPolicy", "requireApprovalForDangerFullAccess",
                "requireApprovalForSensitiveOperations", "allowWorkspaceOutsideAccess",
                "approvalPreset", "applicationGuard", "deferApprovalMigration")) {
            if (node.has(legacy)) {
                throw new IllegalArgumentException(
                        "字段 " + legacy + " 已下线：请使用 approvalMode / fileAccess / commandRules / auditAi");
            }
        }
        if (node.has("approvalPolicyVersion")) {
            securityConfig.setApprovalPolicyVersion(node.get("approvalPolicyVersion").asInt(
                    AgentSecurityConfig.CURRENT_APPROVAL_POLICY_VERSION));
        }
        if (changesGrantSemantics && !node.has("approvalPolicyVersion")) {
            securityConfig.bumpApprovalPolicyVersion();
        }
        securityConfig.markApprovalPolicyMigrated();
        agentConfig.setSecurity(securityConfig);
    }

    /** v3 安全配置投影：只暴露四组新设置，旧字段不再出现在读写契约里（§14.2）。 */
    private static ObjectNode securityPayload(AgentSecurityConfig security) {
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("approvalMode", security.getApprovalMode().name());
        // E1：旧 SMART 迁移标记，前端据此显示「自动（曾智能）」与一键切回 MANUAL。
        result.put("approvalModeMigratedFromSmart", security.isApprovalModeMigratedFromSmart());
        result.put("fileAccess", security.getFileAccess().name());
        result.put("cronPermissionCeiling", security.getCronPermissionCeiling().name());
        result.put("sandboxAllowReadAll", security.isSandboxAllowReadAll());
        result.put("approvalPolicyVersion", security.getApprovalPolicyVersion());
        ArrayNode rules = result.putArray("commandRules");
        for (AgentSecurityConfig.CommandRule rule : security.getCommandRules()) {
            ObjectNode node = rules.addObject();
            node.put("id", rule.id());
            node.put("name", rule.name());
            node.put("enabled", rule.enabled());
            node.put("matchType", rule.matchType().name());
            node.put("pattern", rule.pattern());
            node.put("description", rule.description());
            node.put("revision", rule.revision());
        }
        ObjectNode audit = result.putObject("auditAi");
        audit.put("enabled", security.getAuditAi().isEnabled());
        audit.put("model", security.getAuditAi().getModel());
        return result;
    }

    private static boolean securityChangesInvalidateExistingGrants(JsonNode node) {
        if (node == null || !node.isObject()) return false;
        java.util.Iterator<String> fields = node.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!"approvalPolicyVersion".equals(field)) return true;
        }
        return false;
    }

    private static <E extends Enum<E>> E parseEnum(String value, Class<E> type, E fallback) {
        try {
            return Enum.valueOf(type, value == null ? "" : value.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    /** R-A1：把旧档位字符串（含 SMART）映射为三档；未知值回落 AUTO。 */
    private static AgentSecurityConfig.ApprovalMode migrateApprovalMode(
            String raw, AgentSecurityConfig.ApprovalMode fallback) {
        AgentSecurityConfig.ApprovalMode migrated = AgentSecurityConfig.ApprovalMode.migrateLegacy(raw);
        return migrated == null ? fallback : migrated;
    }

    /**
     * Validates every resource-related agent setting before any configuration is
     * changed, so malformed requests cannot partially update the running agent.
     */
    static String validateAgentUpdate(JsonNode json) {
        if (json == null || !json.isObject()) {
            return "配置请求必须是 JSON 对象";
        }

        // The old flat blacklist was a second policy surface. Reject it before
        // touching any other agent setting; migration is handled by config load,
        // not by the live update endpoint.
        for (String legacy : List.of("commandBlacklist", "commandBlacklistEnabled")) {
            if (json.has(legacy)) {
                return "字段 " + legacy + " 已下线：请使用 security.commandRules";
            }
        }
        if (json.has("security") && json.get("security").isObject()) {
            for (String legacy : List.of("sandboxMode", "sandboxBackend", "applicationFallback",
                    "networkPolicy", "requireApprovalForDangerFullAccess",
                    "requireApprovalForSensitiveOperations", "allowWorkspaceOutsideAccess",
                    "approvalPreset", "applicationGuard", "deferApprovalMigration")) {
                if (json.get("security").has(legacy)) {
                    return "字段 security." + legacy
                            + " 已下线：请使用 security.approvalMode / fileAccess / commandRules / auditAi";
                }
            }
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
        error = validateInteger(json, "subagentMaxExecutionMinutes", 1, 120);
        if (error != null) return error;
        error = validateInteger(json, "compressRetainCount", 1, 10_000);
        if (error != null) return error;
        error = validateInteger(json, "compressTokenPercentage", 1, 95);
        if (error != null) return error;
        error = validateInteger(json, "compressionTimeoutSeconds", 10, 86_400);
        if (error != null) return error;
        if (json.has("compressionMode") && !json.get("compressionMode").isNull()) {
            JsonNode mode = json.get("compressionMode");
            if (!mode.isTextual() || !java.util.Set.of("sync", "async")
                    .contains(mode.asText().trim().toLowerCase(java.util.Locale.ROOT))) {
                return "compressionMode 只能是 sync 或 async";
            }
        }
        if (json.has("compressionMidTurnEnabled")
                && !json.get("compressionMidTurnEnabled").isNull()
                && !json.get("compressionMidTurnEnabled").isBoolean()) {
            return "compressionMidTurnEnabled 必须是布尔值";
        }
        error = validateFiniteDouble(json, "imageAutoApproveCost", 0.0, 1000.0);
        if (error != null) return error;
        error = validateInteger(json, "visionContextRetentionCount", 0, 20);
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
        error = validateLong(json, "harnessTeamBudgetTokens", 0, 1_000_000_000L);
        if (error != null) return error;
        if (json.has("harnessResourceConflictPolicy")) {
            String policy = json.path("harnessResourceConflictPolicy").asText("").trim().toUpperCase();
            if (!java.util.Set.of("REJECT", "QUEUE", "SERIAL").contains(policy)) {
                return "harnessResourceConflictPolicy 必须是 REJECT、QUEUE 或 SERIAL";
            }
        }
        error = validateInteger(json, "harnessModelMaxRequests", 0, 100000);
        if (error != null) return error;
        error = validateLong(json, "harnessModelTokenBudget", 0, 1_000_000_000L);
        if (error != null) return error;
        error = validateInteger(json, "harnessToolMaxCalls", 0, 100000);
        if (error != null) return error;
        error = validateLong(json, "harnessToolExecutionBudgetMs", 0, 86_400_000L);
        if (error != null) return error;
        error = validateInteger(json, "harnessRetryMax", 0, 1000);
        if (error != null) return error;
        error = validateLong(json, "harnessModelRequestTimeoutMs", 0, 86_400_000L);
        if (error != null) return error;
        error = validateLong(json, "harnessApprovalTimeoutMs", 0, 86_400_000L);
        if (error != null) return error;
        error = validateLong(json, "harnessApprovalTotalBudgetMs", 0, 86_400_000L);
        if (error != null) return error;
        error = validateExecutablePath(json, "nodeExecutablePath");
        if (error != null) return error;
        error = validateExecutablePath(json, "pythonExecutablePath");
        if (error != null) return error;
        if (json.has("execBackend")) {
            try { ExecBackend.parse(json.get("execBackend").asText()); }
            catch (IllegalArgumentException e) { return e.getMessage(); }
        }
        if (json.has("wslWorkingDirectoryMode")) {
            try { WslWorkingDirectoryMode.parse(json.get("wslWorkingDirectoryMode").asText()); }
            catch (IllegalArgumentException e) { return e.getMessage(); }
        }
        if (json.has("wslDistribution") && !json.get("wslDistribution").isTextual()) {
            return "wslDistribution 必须是字符串";
        }
        error = validateReasoningLevel(json, "thinkingLevel");
        if (error != null) return error;
        return validateReasoningLevel(json, "subagentThinkingLevel");
    }

    private static String validateReasoningLevel(JsonNode json, String field) {
        if (!json.has(field) || json.get(field).isNull()) return null;
        if (!json.get(field).isTextual()) return field + " 必须是字符串";
        String value = json.get(field).asText().trim();
        return value.isEmpty() || !ReasoningLevels.normalize(value).isBlank()
                ? null : field + " 格式无效";
    }

    private static void putNullableBoolean(ObjectNode target, String field, Boolean value) {
        if (value == null) target.putNull(field);
        else target.put(field, value);
    }

    private static void applyReasoningSettings(JsonNode json, AgentConfig target) {
        if (json.has("thinkingEnabled")) target.setThinkingEnabled(json.get("thinkingEnabled").asBoolean());
        if (json.has("thinkingLevel")) target.setThinkingLevel(json.get("thinkingLevel").asText(""));
        if (json.has("subagentThinkingEnabled")) {
            JsonNode value = json.get("subagentThinkingEnabled");
            target.setSubagentThinkingEnabled(value == null || value.isNull() ? null : value.asBoolean());
        }
        if (json.has("subagentThinkingLevel")) {
            target.setSubagentThinkingLevel(json.get("subagentThinkingLevel").asText(""));
        }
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
            String[] names = field.startsWith("node") ? new String[]{"node"} : new String[]{"python3", "python"};
            if (!executable.isAbsolute() || RuntimeEnvironmentDetector.resolveConfiguredExecutable(configured, names) == null) {
                return field + " 必须为空或指向可执行文件（或包含该文件的绝对目录）";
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
        var nodeCheck = java.util.concurrent.CompletableFuture.supplyAsync(() -> checkRuntime(node, "node", "node"));
        var pythonCheck = java.util.concurrent.CompletableFuture.supplyAsync(() -> checkRuntime(python, "python3", "python"));
        var shellCheck = java.util.concurrent.CompletableFuture.supplyAsync(
                json.path("refreshShells").asBoolean(false)
                        ? com.zl.ai.gladosclaw.config.ShellEnvironmentDetector::refresh
                        : com.zl.ai.gladosclaw.config.ShellEnvironmentDetector::backends);
        boolean probeDistroCapabilities = json.path("probeDistroCapabilities").asBoolean(false);
        String workspace = json.path("workspace").asText(config.getWorkspacePath());
        var executionEnvironment = executionEnvironmentRegistry.get(workspace,
                json.path("refreshShells").asBoolean(false), probeDistroCapabilities);
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.set("node", nodeCheck.join());
        result.set("python", pythonCheck.join());
        result.set("shells", WebUtils.MAPPER.valueToTree(shellCheck.join()));
        result.set("executionEnvironment", WebUtils.MAPPER.valueToTree(executionEnvironment));
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private void handleExecutionEnvironment(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())) {
            WebUtils.sendJson(exchange, 405, WebUtils.errorJson("只支持 GET"), corsOrigin);
            return;
        }
        var environment = executionEnvironmentRegistry.get(config.getWorkspacePath(), false, false);
        WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(environment), corsOrigin);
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
            executable = RuntimeEnvironmentDetector.detectRuntime(displayName).orElse(defaultCommand);
        }
        result.put("configured", value);
        result.put("executable", executable);
        var probe = com.zl.ai.gladosclaw.config.RuntimeProbe.run(List.of(executable, "--version"), 1800);
        boolean available = probe.status() == com.zl.ai.gladosclaw.config.RuntimeProbe.Status.SUCCESS;
        result.put("available", available);
        result.put("probeDurationMs", probe.durationMs());
        result.put("version", available ? probe.output() : "");
        result.put("message", available ? displayName + "可用"
                : probe.status() == com.zl.ai.gladosclaw.config.RuntimeProbe.Status.TIMEOUT
                ? displayName + "检测超时" : displayName + "不可用，无法启动或执行失败");
        return result;
    }
}
