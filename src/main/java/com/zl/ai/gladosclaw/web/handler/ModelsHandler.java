package com.zl.ai.gladosclaw.web.handler;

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

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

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
    private final ModelProbeService modelProbeService;
    /** 分级自检（Phase 4）：构造期注入，避免每个请求都新建服务（旧实现每次 new 探针）。 */
    private final com.zl.ai.gladosclaw.providers.imagetask.SelfCheckService selfCheckService;
    /** 模型变更审计日志（Phase 4）：append-only，写入失败不影响保存。 */
    private final com.zl.ai.gladosclaw.config.ModelChangeLog modelChangeLog;

    /**
     * 构造 ModelsHandler，注入全局配置、安全中间件及 ProvidersHandler（用于校验 Provider 是否已授权）。
     */
    public ModelsHandler(Config config, SecurityMiddleware security, ProvidersHandler providersHandler,
                         AgentRuntime agentRuntime) {
        this(config, security, providersHandler, agentRuntime, null);
    }

    /**
     * 可注入自检服务的构造器（Phase 4）：测试与 WebConsoleServer 都走这里。
     *
     * @param selfCheckService 分级自检服务；{@code null} = 按当前配置自建一个
     */
    public ModelsHandler(Config config, SecurityMiddleware security, ProvidersHandler providersHandler,
                         AgentRuntime agentRuntime,
                         com.zl.ai.gladosclaw.providers.imagetask.SelfCheckService selfCheckService) {
        this.config = config;
        this.security = security;
        this.providersHandler = providersHandler;
        this.agentRuntime = agentRuntime;
        this.modelProbeService = new ModelProbeService(config);
        this.selfCheckService = selfCheckService != null ? selfCheckService : defaultSelfCheckService();
        String workspace = config.getAgent() == null ? null : config.getAgent().getWorkspace();
        this.modelChangeLog = new com.zl.ai.gladosclaw.config.ModelChangeLog(workspace);
    }

    /**
     * 默认自检服务：用当前配置构造（模型/提供商对象都是活引用，配置热更新后立即可见）。
     * 构造失败不阻断控制器——此时自检端点如实报"未启用"，而不是让整个模型管理 500。
     */
    private com.zl.ai.gladosclaw.providers.imagetask.SelfCheckService defaultSelfCheckService() {
        try {
            return new com.zl.ai.gladosclaw.providers.imagetask.SelfCheckService(
                    config.getModels(), config.getProviders(),
                    new com.zl.ai.gladosclaw.providers.ImageGenerationService(
                            config.getModels(), config.getProviders()));
        } catch (RuntimeException e) {
            logger.warn("Self-check service unavailable", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return null;
        }
    }

    private com.zl.ai.gladosclaw.providers.media.MediaAdapterCatalog mediaCatalog() {
        return new com.zl.ai.gladosclaw.providers.media.MediaAdapterCatalog(config.getModels(),
                agentRuntime != null && agentRuntime.getPluginManager() != null
                        ? agentRuntime.getPluginManager().getMediaAdapters()
                        : new com.zl.ai.gladosclaw.providers.media.MediaAdapterPlugins());
    }

    private boolean applyMediaBinding(ModelsConfig.ModelDefinition definition, com.fasterxml.jackson.databind.JsonNode json) {
        if (json.has("mediaAdapter")) {
            var node = json.get("mediaAdapter");
            if (node.isNull()) definition.setMediaAdapter(null);
            else {
                String id = node.path("id").asText(); String operation = node.path("operation").asText("generate");
                var current = definition.getMediaAdapter();
                if (current == null || !id.equals(current.getId()) || !operation.equals(current.getOperation()) || json.path("refreshMediaAdapter").asBoolean(false))
                    definition.setMediaAdapter(mediaCatalog().bind(id, operation, definition.getType()));
            }
        }
        var binding = definition.getMediaAdapter();
        if (binding == null) return false;
        String target = binding.selected().getMediaType();
        if (!target.equals(definition.getType()) && !("image".equals(target) && "multimodal".equals(definition.getType())))
            throw new IllegalArgumentException("模型类型与绑定的适配包操作不一致，请重新选择或解除绑定");
        com.zl.ai.gladosclaw.providers.media.MediaAdapterModels.apply(definition, binding);
        return true;
    }

    /**
     * 入口路由：预检通过后，按路径和 HTTP 方法分发到以下操作：
     * <ul>
     *   <li>GET    /api/models           —— 返回所有模型定义列表</li>
     *   <li>POST   /api/models           —— 添加新模型定义</li>
     *   <li>PUT    /api/models/{name}    —— 更新指定模型定义</li>
     *   <li>DELETE /api/models/{name}    —— 删除指定模型定义</li>
     *   <li>POST   /api/models/{name}/probe —— 检测指定模型连通性</li>
     * </ul>
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (path.equals(MediaAdaptersHandler.PATH) || path.startsWith(MediaAdaptersHandler.PATH + "/")) {
                new MediaAdaptersHandler(config, mediaCatalog()).handle(exchange, corsOrigin);
                return;
            }
            // GET /api/models - 获取所有模型
            if (WebUtils.API_MODELS.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleGetModels(exchange, corsOrigin);
            }
            // POST /api/models - 添加模型
            else if (WebUtils.API_MODELS.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleAddModel(exchange, corsOrigin);
            }
            // PUT, DELETE, or POST /api/models/{name}/probe
            else if (path.startsWith(WebUtils.API_MODELS + "/")) {
                String relativePath = path.substring((WebUtils.API_MODELS + "/").length());
                String[] pathParts = relativePath.split("/", -1);
                if (pathParts.length == 2 && "probe".equals(pathParts[1])) {
                    String modelName = decodePathSegment(pathParts[0]);
                    if (modelName.isEmpty()) {
                        WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Model name is required"), corsOrigin);
                        return;
                    }
                    if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                        handleProbeModel(exchange, modelName, corsOrigin);
                    } else {
                        WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
                    }
                    return;
                }
                // 需求 §7.2：异步生图配置的显式连通测试（用户点击才发起真实请求）
                if (pathParts.length == 2 && "test-image".equals(pathParts[1])) {
                    String modelName = decodePathSegment(pathParts[0]);
                    if (modelName.isEmpty()) {
                        WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Model name is required"), corsOrigin);
                        return;
                    }
                    if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                        handleTestImageExecution(exchange, modelName, corsOrigin);
                    } else {
                        WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
                    }
                    return;
                }
                // 通用生图架构 Phase 4：分级自检（static / connectivity / minimal）
                if (pathParts.length == 2 && "self-check".equals(pathParts[1])) {
                    String modelName = decodePathSegment(pathParts[0]);
                    if (modelName.isEmpty()) {
                        WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Model name is required"), corsOrigin);
                        return;
                    }
                    if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                        handleSelfCheck(exchange, modelName, corsOrigin);
                    } else {
                        WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
                    }
                    return;
                }
                // 通用生图架构 Phase 1：内置模板目录与 Schema 转换预览（dry-run，不写配置）
                if (pathParts.length == 2 && "image-schema".equals(pathParts[0])) {
                    if ("catalog".equals(pathParts[1])
                            && WebUtils.HTTP_METHOD_GET.equals(method)) {
                        handleImageSchemaCatalog(exchange, corsOrigin);
                    } else if ("preview".equals(pathParts[1])
                            && WebUtils.HTTP_METHOD_POST.equals(method)) {
                        handleImageSchemaPreview(exchange, corsOrigin);
                    } else {
                        WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
                    }
                    return;
                }
                if (pathParts.length != 1) {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
                    return;
                }
                String modelName = decodePathSegment(pathParts[0]);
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
     * 异步生图配置的显式连通测试（需求 §7.2 / §16.6）。
     *
     * <p>会真实提交一次生图任务并等待结果，可能产生费用；只在用户点击"测试配置"
     * 时调用，绝不随页面打开或保存自动触发。测试图片只做校验，不落盘、不登记归属。</p>
     */
    private void handleTestImageExecution(HttpExchange exchange, String modelName, String corsOrigin)
            throws IOException {
        try {
            var probe = new com.zl.ai.gladosclaw.providers.imagetask.ImageTaskProbeService(
                    config.getModels(), config.getProviders());
            var result = probe.test(modelName);
            // 分级自检（Phase 4）取代了"测试配置即真实生图"：这里保持旧行为一版，
            // 但在响应里显式标注废弃与替代端点，让前端能引导用户迁移而不是无声失效。
            Map<String, Object> payload = new java.util.LinkedHashMap<>(result.toMap());
            payload.put("deprecated", true);
            payload.put("deprecatedBy", "POST /api/models/{name}/self-check");
            payload.put("deprecationNote",
                    "该端点会直接真实生图一次；请改用分级自检（static 零外网 / connectivity / minimal）。");
            WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(payload), corsOrigin);
        } catch (IllegalArgumentException e) {
            // 失败响应同样标注废弃：迁移提示不该只在成功路径出现
            ObjectNode error = WebUtils.errorJson(e.getMessage());
            error.put("deprecated", true);
            error.put("deprecatedBy", "POST /api/models/{name}/self-check");
            error.put("deprecationNote",
                    "该端点会直接真实生图一次；请改用分级自检（static 零外网 / connectivity / minimal）。");
            WebUtils.sendJson(exchange, 400, error, corsOrigin);
        }
    }

    /**
     * POST /api/models/{name}/self-check —— 分级自检（通用生图架构 §6）。
     *
     * <p>body：{@code {mode: static|connectivity|minimal, confirm?: bool,
     * confirmToken?: string, params?: {...}}}。</p>
     *
     * <ul>
     *   <li>{@code static}：零外网，只做 Schema 校验 + 请求编译；</li>
     *   <li>{@code connectivity}：只读探测；云端必须先 {@code confirm=true}；</li>
     *   <li>{@code minimal}：不带 confirmToken 时只返回费用与目标主机（第二段式第一步），
     *       带令牌才真正生成一张且不落盘。</li>
     * </ul>
     *
     * <p>通过的自检会记录到模型的 {@code last_self_check}：这是之后"显式启用"的凭据。
     * 草稿状态（draft）在自检通过后自动推进到 verified——启用与否仍由用户决定。</p>
     */
    private void handleSelfCheck(HttpExchange exchange, String modelName, String corsOrigin)
            throws IOException {
        if (selfCheckService == null) {
            WebUtils.sendJson(exchange, 503,
                    WebUtils.errorJson("生图自检未启用（服务未初始化）"), corsOrigin);
            return;
        }
        ModelsConfig.ModelDefinition definition = config.getModels().getDefinitions().get(modelName);
        if (definition == null) {
            WebUtils.sendJson(exchange, 404,
                    WebUtils.errorJson("Model '" + modelName + "' not found"), corsOrigin);
            return;
        }
        String body = WebUtils.readRequestBodyLimited(exchange);
        com.fasterxml.jackson.databind.JsonNode json = body == null || body.isBlank()
                ? WebUtils.MAPPER.createObjectNode() : WebUtils.MAPPER.readTree(body);
        String modeWire = json.hasNonNull("mode") ? json.get("mode").asText("") : "";
        com.zl.ai.gladosclaw.providers.imagetask.SelfCheckService.Mode mode =
                com.zl.ai.gladosclaw.providers.imagetask.SelfCheckService.Mode.fromWire(modeWire);
        if (mode == null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(
                    "自检档位非法：" + modeWire + "（可选：static / connectivity / minimal）"), corsOrigin);
            return;
        }
        boolean confirmed = json.has("confirm") && json.get("confirm").asBoolean(false);
        Map<String, Object> params = json.has("params") && json.get("params").isObject()
                ? WebUtils.MAPPER.convertValue(json.get("params"), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {})
                : Map.of();
        String actor = security.currentUsername(exchange);

        var service = selfCheckService;
        try {
            switch (mode) {
                case STATIC -> {
                    var result = service.staticDryRun(modelName, params);
                    recordSelfCheck(modelName, definition, mode, result, actor);
                    sendSelfCheckResult(exchange, result, corsOrigin);
                }
                case CONNECTIVITY -> {
                    var result = service.connectivityProbe(modelName, confirmed);
                    recordSelfCheck(modelName, definition, mode, result, actor);
                    sendSelfCheckResult(exchange, result, corsOrigin);
                }
                case MINIMAL -> {
                    String token = json.hasNonNull("confirmToken") ? json.get("confirmToken").asText(null) : null;
                    if (token == null || token.isBlank()) {
                        // 第一步：只返回将要执行的计划与费用（不执行）
                        var preview = service.previewMinimal(modelName, params);
                        WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(preview.toMap()), corsOrigin);
                    } else {
                        var result = service.minimalRealGen(modelName, token);
                        recordSelfCheck(modelName, definition, mode, result, actor);
                        sendSelfCheckResult(exchange, result, corsOrigin);
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            // 请求本身的问题（非图像模型、缺 api_base、令牌无效…）：400 而不是 500
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
        }
    }

    private void sendSelfCheckResult(HttpExchange exchange,
                                     com.zl.ai.gladosclaw.providers.imagetask.SelfCheckService.CheckResult result,
                                     String corsOrigin) throws IOException {
        WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(result.toMap()), corsOrigin);
    }

    /**
     * 记录自检事实：写 {@code last_self_check}、草稿通过后推进到 verified、并落审计日志。
     *
     * <p>注意<b>不会</b>自动启用（enabled）：自检能证明"配置可用"，是否让它参与
     * 自动选型是用户的决定。</p>
     *
     * <p>「没跑起来」不算一次自检：等待确认（CONFIRM_REQUIRED）与令牌无效都发生在
     * 任何请求出网之前，对配置是否正确<b>零信息量</b>。若照记，用户点一下"连通性探测"
     * 再点取消，就会把上一次通过的自检记录冲掉，顺带让后续保存被启用门禁拦下——
     * 记录的是"我没确认"，而不是"配置有问题"。</p>
     */
    private void recordSelfCheck(String modelName, ModelsConfig.ModelDefinition definition,
                                 com.zl.ai.gladosclaw.providers.imagetask.SelfCheckService.Mode mode,
                                 com.zl.ai.gladosclaw.providers.imagetask.SelfCheckService.CheckResult result,
                                 String actor) {
        if (com.zl.ai.gladosclaw.providers.imagetask.SelfCheckService.CONFIRM_REQUIRED.equals(result.category())
                || com.zl.ai.gladosclaw.providers.imagetask.SelfCheckService.TOKEN_INVALID.equals(result.category())) {
            return;
        }
        String previousStatus = definition.effectiveStatus();
        definition.setLastSelfCheck(new ModelsConfig.SelfCheckRecord(
                java.time.Instant.now().toString(), mode.wire(), result.ok(),
                result.category(), actor == null ? "" : actor));
        if (result.ok() && ModelsConfig.ModelDefinition.STATUS_DRAFT.equals(previousStatus)) {
            definition.setStatus(ModelsConfig.ModelDefinition.STATUS_VERIFIED);
        }
        try {
            WebUtils.saveConfig(config, logger);
        } catch (RuntimeException e) {
            logger.warn("Self-check result not persisted", Map.of(
                    "model", modelName,
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return;
        }
        Map<String, Object> changed = new java.util.LinkedHashMap<>();
        changed.put("last_self_check", result.ok() ? "ok:" + mode.wire() : "failed:" + mode.wire());
        if (!previousStatus.equals(definition.effectiveStatus())) {
            changed.put("status", definition.effectiveStatus());
        }
        modelChangeLog.record(actor, modelName, "self-check", changed, Map.of());
    }

    // ==================== 模型状态与变更审计（Phase 4） ====================

    /**
     * 解析请求里的 {@code status} 字段。
     *
     * <p><b>字段缺失 = 不改变现状</b>（不是"设为启用"）：这是旧配置零迁移的关键——
     * 老前端不传 status，模型就必须保持它当前的有效状态；新模型缺省即"可启用"。</p>
     *
     * @return 归一化后的状态；字段缺失时返回 {@code null}
     * @throws IllegalArgumentException 取值非法（fail closed，不做兜底映射）
     */
    private static String parseRequestedStatus(com.fasterxml.jackson.databind.JsonNode json) {
        if (json == null || !json.has("status")) return null;
        com.fasterxml.jackson.databind.JsonNode node = json.get("status");
        String raw = node == null || node.isNull() ? "" : node.asText("");
        String normalized = ModelsConfig.ModelDefinition.normalizeStatus(raw);
        if (normalized == null) {
            throw new IllegalArgumentException("status 取值非法：" + raw
                    + "（可选：" + String.join(" / ", ModelsConfig.ModelDefinition.STATUS_VALUES) + "）");
        }
        return normalized;
    }

    /**
     * 「保存 ≠ 启用」门禁：显式声明 enabled/verified 时必须能拿出凭据。
     *
     * <p>凭据有三个来源，满足其一即放行：</p>
     * <ol>
     *   <li>模型已通过（且仍然有效的）自检——这是正常路径；</li>
     *   <li>模型<b>本来就在用</b>（改动前已是 enabled）——重复提交同一个状态不该被拦，
     *       否则"改个描述"都会被拒；</li>
     *   <li>请求显式带 {@code force=true}——用户已知情并确认。</li>
     * </ol>
     *
     * <p>被拦时返回可操作的话术：告诉用户"下一步做什么"，而不是一句"无权限"。</p>
     *
     * @param alreadyOn      改动<b>前</b>该模型是否已在自动选型中。注意不能拿"有效状态"推导：
     *                       新增模型的缺省有效状态也是 enabled（旧配置零迁移的代价），
     *                       若照此判定，新模型的门禁将形同虚设——调用方新增时必须传 false
     * @param selfCheckValid 该模型当前是否持有<b>仍然适用</b>的自检凭据；连接相关的字段
     *                       （provider / model / 协议 / 执行模式）一旦改动，旧凭据即失效，
     *                       调用方应传 {@code false}——否则"改了端点还沿用旧的自检结论"
     *                       会让门禁形同虚设
     */
    private static void checkEnableGate(String requestedStatus, boolean force, boolean alreadyOn,
                                        boolean selfCheckValid, String modelName) {
        if (requestedStatus == null) return;
        boolean enabling = ModelsConfig.ModelDefinition.STATUS_ENABLED.equals(requestedStatus)
                || ModelsConfig.ModelDefinition.STATUS_VERIFIED.equals(requestedStatus);
        if (!enabling || force || selfCheckValid || alreadyOn) return;
        throw new IllegalArgumentException("保存≠启用：模型 '" + modelName + "' 尚未通过任何自检，"
                + "直接启用会让它参与自动选型。请先运行一次自检（static 零外网即可）再启用，"
                + "或在确认配置正确后携带 force=true 强制启用。");
    }

    /** 请求是否显式要求"强制启用"（默认 false）。 */
    private static boolean isForce(com.fasterxml.jackson.databind.JsonNode json) {
        return json != null && json.has("force") && json.get("force").asBoolean(false);
    }

    /** 当前操作者；匿名时给可读占位，避免审计日志出现空 actor。 */
    private String actor(HttpExchange exchange) {
        try {
            String username = security.currentUsername(exchange);
            return username == null || username.isBlank() ? "anonymous" : username;
        } catch (RuntimeException e) {
            return "anonymous";
        }
    }

    /** 取模型快照用于变更审计 diff；失败时退化为空快照（审计不能让保存失败）。 */
    private static Map<String, Object> snapshot(ModelsConfig.ModelDefinition def) {
        if (def == null) return Map.of();
        try {
            return WebUtils.MAPPER.convertValue(def,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    /**
     * GET /api/models/image-schema/catalog —— 内置模型能力模板目录（需求 §6 步骤 3）。
     *
     * <p>只读：返回模板 id/名称/协议/模型前缀/来源与预置 Schema，供配置向导
     * 选择初始能力，并如实标注证据等级（未验证能力不会显示为已确认）。</p>
     */
    private void handleImageSchemaCatalog(HttpExchange exchange, String corsOrigin) throws IOException {
        ArrayNode templates = WebUtils.MAPPER.createArrayNode();
        for (com.zl.ai.gladosclaw.config.imageschema.ImageSchemaCatalog.Template template
                : com.zl.ai.gladosclaw.config.imageschema.ImageSchemaCatalog.templates()) {
            ObjectNode node = WebUtils.MAPPER.createObjectNode();
            node.put("id", template.id());
            node.put("label", template.label());
            node.put("protocol", template.protocol());
            node.put("modelPrefix", template.modelPrefix() == null ? "" : template.modelPrefix());
            node.put("source", template.source());
            node.put("evidence", template.schema().getCapabilities().getEvidence().wireValue());
            node.set("schema", WebUtils.MAPPER.valueToTree(template.schema()));
            templates.add(node);
        }
        ObjectNode payload = WebUtils.MAPPER.createObjectNode();
        payload.set("templates", templates);
        WebUtils.sendJson(exchange, 200, payload, corsOrigin);
    }

    /**
     * POST /api/models/image-schema/preview —— Schema 转换/校验预览（需求 §6 步骤 6：
     * "无写配置副作用的预览先行"）。
     *
     * <p>请求体与新增/更新模型同形；返回将采用的 Schema、结构校验结果、与现存配置的
     * 字段级差异以及匹配到的内置模板。**不写入 config.json**，不改动内存配置。</p>
     */
    private void handleImageSchemaPreview(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        com.fasterxml.jackson.databind.JsonNode json = WebUtils.MAPPER.readTree(body);
        String name = json.has("name") ? json.get("name").asText("") : "";

        ModelsConfig.ModelDefinition probe = new ModelsConfig.ModelDefinition(
                json.has("provider") ? json.get("provider").asText("") : "",
                json.has("model") ? json.get("model").asText("") : "",
                null);
        try {
            applyImageFields(probe,
                    parseModelType(json.get("type")),
                    parseImageCapabilities(json.get("imageCapabilities")),
                    parseImageProtocol(json.get("imageProtocol")),
                    parseCostPerImage(json.get("costPerImage")),
                    parseImageExecution(json.get("imageExecution")),
                    parseImageParameterSchema(json.get("imageParameterSchema")));
        } catch (IllegalArgumentException e) {
            ObjectNode error = WebUtils.errorJson(e.getMessage());
            error.put("ok", false);
            WebUtils.sendJson(exchange, 400, error, corsOrigin);
            return;
        }

        com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema schema = probe.effectiveImageSchema();
        boolean derived = probe.getImageParameterSchema() == null;

        ObjectNode payload = WebUtils.MAPPER.createObjectNode();
        payload.put("ok", true);
        payload.put("schemaSource", derived ? "derived" : "explicit");
        payload.set("schema", WebUtils.MAPPER.valueToTree(schema));
        payload.set("errors", WebUtils.MAPPER.valueToTree(
                schema.validate().map(List::of).orElse(List.of())));
        com.zl.ai.gladosclaw.config.imageschema.ImageSchemaCatalog
                .match(probe.getSafeImageProtocol(), probe.getModel())
                .ifPresent(template -> {
                    payload.put("templateId", template.id());
                    payload.put("templateLabel", template.label());
                    payload.put("templateSource", template.source());
                });
        if (!name.isBlank()) {
            ModelsConfig.ModelDefinition current = config.getModels().getDefinitions().get(name);
            if (current != null && current.isImageCapable()) {
                payload.set("changes", diffSchemas(current.effectiveImageSchema(), schema));
            }
        }
        WebUtils.sendJson(exchange, 200, payload, corsOrigin);
    }

    /**
     * 两份 Schema 的字段级差异（dry-run 展示用）：只比对 capabilities 与 parameters
     * 的标量/集合变化，输出 {@code [{field, from, to}]}，不泄露任何凭证。
     */
    private static ArrayNode diffSchemas(com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema before,
                                         com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema after) {
        ArrayNode changes = WebUtils.MAPPER.createArrayNode();
        if (before == null || after == null) return changes;
        com.zl.ai.gladosclaw.config.imageschema.ImageCapabilitySchema beforeCaps = before.getCapabilities();
        com.zl.ai.gladosclaw.config.imageschema.ImageCapabilitySchema afterCaps = after.getCapabilities();
        if (beforeCaps != null && afterCaps != null) {
            addChange(changes, "capabilities.tasks", beforeCaps.getTasks(), afterCaps.getTasks());
            addChange(changes, "capabilities.mask_edit", beforeCaps.getMaskEdit(), afterCaps.getMaskEdit());
            addChange(changes, "capabilities.batch_count.max",
                    beforeCaps.maxBatchCount(), afterCaps.maxBatchCount());
            addChange(changes, "capabilities.reference_images.max",
                    beforeCaps.maxReferenceImages(), afterCaps.maxReferenceImages());
        }
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        if (before.getParameters() != null) names.addAll(before.getParameters().keySet());
        if (after.getParameters() != null) names.addAll(after.getParameters().keySet());
        for (String parameter : names) {
            var beforeParam = before.parameter(parameter);
            var afterParam = after.parameter(parameter);
            if (beforeParam == null) {
                addChange(changes, "parameters." + parameter, null, "declared");
            } else if (afterParam == null) {
                addChange(changes, "parameters." + parameter, "declared", "removed");
            } else if (beforeParam.isSupported() != afterParam.isSupported()) {
                addChange(changes, "parameters." + parameter + ".supported",
                        beforeParam.isSupported(), afterParam.isSupported());
            }
        }
        return changes;
    }

    private static void addChange(ArrayNode changes, String field, Object from, Object to) {
        String fromText = from == null ? "" : String.valueOf(from);
        String toText = to == null ? "" : String.valueOf(to);
        if (fromText.equals(toText)) return;
        ObjectNode change = WebUtils.MAPPER.createObjectNode();
        change.put("field", field);
        change.put("from", fromText);
        change.put("to", toText);
        changes.add(change);
    }

    private void handleProbeModel(HttpExchange exchange, String modelName, String corsOrigin)            throws IOException {
        if (!config.getModels().getDefinitions().containsKey(modelName)) {
            WebUtils.sendJson(exchange, 404,
                    WebUtils.errorJson("Model '" + modelName + "' not found"), corsOrigin);
            return;
        }

        var mediaModel = config.getModels().getDefinitions().get(modelName);
        if (mediaModel.getMediaAdapter() != null) {
            long started = System.nanoTime();
            ObjectNode payload;
            try {
                var plugins = agentRuntime != null && agentRuntime.getPluginManager() != null
                        ? agentRuntime.getPluginManager().getMediaAdapters()
                        : new com.zl.ai.gladosclaw.providers.media.MediaAdapterPlugins();
                payload = new com.zl.ai.gladosclaw.providers.media.MediaAdapterRuntime(
                        new com.zl.ai.gladosclaw.providers.imagetask.TaskHttpClient(), plugins)
                        .check(mediaModel, config.getProviders().getByName(mediaModel.getProvider()));
            } catch (Exception error) {
                payload = WebUtils.MAPPER.createObjectNode(); payload.put("ok", false);
                payload.put("message", "媒体配置检查失败：" + error.getMessage());
            }
            payload.put("latencyMs", (System.nanoTime() - started) / 1_000_000);
            WebUtils.sendJson(exchange, 200, payload, corsOrigin); return;
        }
        ModelProbeService.ProbeResult result = modelProbeService.probe(modelName);
        ObjectNode payload = WebUtils.MAPPER.createObjectNode();
        payload.put("ok", result.ok());
        payload.put("model", result.model());
        payload.put("provider", result.provider());
        payload.put("chatProtocol", config.getModels().getDefinitions().get(modelName).getChatProtocol().name());
        payload.put("latencyMs", result.latencyMs());
        if (result.responsePreview() != null && !result.responsePreview().isBlank()) {
            payload.put("responsePreview", result.responsePreview());
        }
        if (result.errorCode() != null && !result.errorCode().isBlank()) {
            payload.put("errorCode", result.errorCode());
        }
        if (result.message() != null && !result.message().isBlank()) {
            payload.put("message", result.message());
        }
        if (result.statusCode() != null) {
            payload.put("statusCode", result.statusCode());
        }
        WebUtils.sendJson(exchange, 200, payload, corsOrigin);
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
            if (!authorized && providerConfig != null && providerConfig.hasApiBase() && (def.isImageCapable() || def.isVideoCapable())) {
                authorized = com.zl.ai.gladosclaw.providers.ImageGenerationService.isLoopback(providerConfig.getApiBase())
                        || (def.getMediaAdapter() != null && def.getMediaAdapter().getSnapshot().getAuthHeader().isBlank());
            }

            ObjectNode modelNode = WebUtils.MAPPER.createObjectNode();
            modelNode.put("name", modelName);
            modelNode.put("provider", providerName);
            modelNode.put("model", def.getModel());
            modelNode.put("inputCostPerMillion", def.getInputCostPerMillion());
            modelNode.put("cachedInputCostPerMillion", def.getCachedInputCostPerMillion());
            modelNode.put("outputCostPerMillion", def.getOutputCostPerMillion());
            modelNode.put("maxContextSize",
                    def.getMaxContextSize() != null ? def.getMaxContextSize() : 0);
            modelNode.put("maxOutputTokens",
                    def.getMaxOutputTokens() != null ? def.getMaxOutputTokens() : 0);
            modelNode.put("description",
                    def.getDescription() != null ? def.getDescription() : "");
            modelNode.put("authorized", authorized);
            modelNode.put("chatProtocol", def.getChatProtocol().name());
            modelNode.put("responsesStateful", def.isResponsesStateful());
            modelNode.set("unsupportedParams", WebUtils.MAPPER.valueToTree(def.getUnsupportedParams()));
            modelNode.put("supportsThinking", def.isSupportsThinking());
            modelNode.put("thinkingProtocol", def.getThinkingProtocol().wireValue());
            modelNode.set("thinkingLevels", WebUtils.MAPPER.valueToTree(def.getThinkingLevels()));
            modelNode.put("thinkingDefaultLevel", def.resolveThinkingLevel(def.getThinkingDefaultLevel()));
            modelNode.put("thinkingCanDisable", def.isThinkingDisableSupported());
            // 回显配置事实而不是解析结果：未配置时前端需要显示"留空=按协议默认"，
            // 若回显协议默认值（如 none），界面会把它当成已配置的固定值写回去。
            modelNode.put("thinkingDisableValue",
                    def.getThinkingDisableValue() != null ? def.getThinkingDisableValue() : "");
            modelNode.put("supportsVision", def.isSupportsVision());
            modelNode.put("maxConcurrency", def.getMaxConcurrency());
            modelNode.put("rpmLimit", def.getRpmLimit());
            // 图像模型扩展字段（§4.2）：类型 / 图像能力 / 生图协议 / 单张成本
            modelNode.put("type", def.getType());
            if (def.getMediaAdapter() != null) modelNode.set("mediaAdapter", WebUtils.MAPPER.valueToTree(def.getMediaAdapter()));
            modelNode.set("imageCapabilities", WebUtils.MAPPER.valueToTree(def.getImageCapabilities()));
            modelNode.put("imageProtocol", def.getSafeImageProtocol().wireValue());
            // 执行模式与异步任务配置（需求 §6.1）：未配置时不回显（前端按同步显示）
            if (def.getImageExecution() != null) {
                modelNode.set("imageExecution", WebUtils.MAPPER.valueToTree(def.getImageExecution()));
            }
            if (def.getCostPerImage() != null) modelNode.put("costPerImage", def.getCostPerImage());
            // 能力与参数 Schema（Phase 1）：显式配置原样回显，未配置回显派生结果 + 标记来源，
            // 前端据此渲染动态表单并显示"未确认"证据等级
            if (def.getImageParameterSchema() != null) {
                modelNode.set("imageParameterSchema", WebUtils.MAPPER.valueToTree(def.getImageParameterSchema()));
                modelNode.put("imageParameterSchemaSource", "explicit");
            } else if (def.isImageCapable()) {
                modelNode.set("imageParameterSchema", WebUtils.MAPPER.valueToTree(def.effectiveImageSchema()));
                modelNode.put("imageParameterSchemaSource", "derived");
            }
            // 状态与自检凭据（Phase 4）：status 回显"有效状态"（缺省配置 = enabled），
            // statusExplicit 区分"配置里写了"和"按缺省生效"，前端据此决定是否显示徽章/提示；
            // selfCheckPassed 是启用门禁的凭据，前端要用它判断"能否直接点启用"。
            modelNode.put("status", def.effectiveStatus());
            modelNode.put("statusExplicit", ModelsConfig.ModelDefinition.normalizeStatus(def.getStatus()) != null);
            modelNode.put("selfCheckPassed", def.hasPassedSelfCheck());
            if (def.getLastSelfCheck() != null) {
                modelNode.set("lastSelfCheck", WebUtils.MAPPER.valueToTree(def.getLastSelfCheck()));
            }
            // 视频模型扩展字段（VGI-01）：视频能力 / 视频协议 / 秒成本 / 执行配置
            modelNode.set("videoCapabilities", WebUtils.MAPPER.valueToTree(def.getVideoCapabilities()));
            modelNode.put("videoInputMode", com.zl.ai.gladosclaw.providers.VideoInputSupport.mode(def));
            modelNode.put("videoProtocol", def.getSafeVideoProtocol().wireValue());
            if (def.getVideoExecution() != null) {
                modelNode.set("videoExecution", WebUtils.MAPPER.valueToTree(def.getVideoExecution()));
            }
            if (def.getCostPerSecond() != null) modelNode.put("costPerSecond", def.getCostPerSecond());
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
        Integer maxOutputTokens;
        try {
            maxOutputTokens = parsePositiveOptionalInt(json.get("maxOutputTokens"), "maxOutputTokens");
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }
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
        com.zl.ai.gladosclaw.config.ReasoningProtocol thinkingProtocol;
        try {
            thinkingProtocol = parseThinkingProtocol(json.get("thinkingProtocol"));
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }
        List<String> thinkingLevels;
        try {
            thinkingLevels = parseThinkingLevels(json.get("thinkingLevels"));
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }
        String thinkingDefaultLevel = json.has("thinkingDefaultLevel")
                ? json.get("thinkingDefaultLevel").asText("") : "";
        String thinkingDisableValue;
        try {
            thinkingDisableValue = parseThinkingDisableValue(json.get("thinkingDisableValue"));
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }

        ModelsConfig.ModelDefinition newDef = new ModelsConfig.ModelDefinition(
                provider, model, maxContextSize);
        newDef.setMaxOutputTokens(maxOutputTokens);
        newDef.setDescription(description);
        newDef.setSupportsThinking(supportsThinking);
        newDef.setThinkingProtocol(thinkingProtocol);
        newDef.setThinkingLevels(thinkingLevels);
        newDef.setThinkingDefaultLevel(thinkingDefaultLevel);
        newDef.setThinkingDisableValue(thinkingDisableValue);
        newDef.setSupportsVision(json.has("supportsVision") && json.get("supportsVision").asBoolean());
        newDef.setMaxConcurrency(maxConcurrency);
        newDef.setRpmLimit(rpmLimit);
        try {
            newDef.setType(parseModelType(json.get("type")));
            applyChatFields(newDef, json, providerConfig);
            boolean boundMedia = applyMediaBinding(newDef, json);
            if (!boundMedia) {
            applyImageFields(newDef,
                    parseModelType(json.get("type")),
                    parseImageCapabilities(json.get("imageCapabilities")),
                    parseImageProtocol(json.get("imageProtocol")),
                    parseCostPerImage(json.get("costPerImage")),
                    parseImageExecution(json.get("imageExecution")),
                    parseImageParameterSchema(json.get("imageParameterSchema")));
            applyVideoFields(newDef,
                    newDef.getType(),
                    parseVideoCapabilities(json.get("videoCapabilities")),
                    parseVideoProtocol(json.get("videoProtocol")),
                    parseCostPerSecond(json.get("costPerSecond")),
                    parseVideoExecution(json.get("videoExecution")));
            }
            if (json.has("costPerImage")) newDef.setCostPerImage(parseCostPerImage(json.get("costPerImage")));
            if (json.has("costPerSecond")) newDef.setCostPerSecond(parseCostPerSecond(json.get("costPerSecond")));
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }

        // 状态（Phase 4）：新模型不传 status 即缺省"可启用"，与旧前端行为一致；
        // 显式传 enabled/verified 而未经自检则被门禁拦下（除非 force=true）。
        try {
            String requestedStatus = parseRequestedStatus(json);
            checkEnableGate(requestedStatus, isForce(json), false, newDef.hasPassedSelfCheck(), name);
            if (requestedStatus != null) newDef.setStatus(requestedStatus);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }

        modelsConfig.getDefinitions().put(name, newDef);
        WebUtils.saveConfig(config, logger);
        modelChangeLog.record(actor(exchange), name, "create", snapshot(newDef), Map.of());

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

        ModelsConfig.ModelDefinition chatCandidate = WebUtils.MAPPER.convertValue(existingDef,
                ModelsConfig.ModelDefinition.class);
        try {
            if (json.has("type")) chatCandidate.setType(parseModelType(json.get("type")));
            String targetProvider = json.has("provider") ? json.get("provider").asText() : existingDef.getProvider();
            applyChatFields(chatCandidate, json, providersHandler.getProviderByName(targetProvider));
        } catch (IllegalArgumentException error) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(error.getMessage()), corsOrigin);
            return;
        }

        Map<String, Object> before = snapshot(existingDef);
        existingDef = WebUtils.MAPPER.convertValue(existingDef, ModelsConfig.ModelDefinition.class);
        if (json.has("type")) existingDef.setType(parseModelType(json.get("type")));
        boolean boundMedia;
        try { boundMedia = applyMediaBinding(existingDef, json); }
        catch (IllegalArgumentException error) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(error.getMessage()), corsOrigin); return;
        }
        // 变更审计的"变更前"快照：必须在任何就地修改之前取

        // 状态与门禁先于任何字段写入求值：这样"被拒"的请求不会留下半改的内存态。
        // 连接相关字段（provider/model/协议/执行模式）出现在本次请求里即意味着旧的自检
        // 结论作废——换端点后拿老凭据启用，等于把门禁绕过去了。
        String requestedStatus;
        boolean evidenceStale = json.has("responsesStateful") || json.has("chatProtocol") || json.has("unsupportedParams") || json.has("provider") || json.has("model") || json.has("type")
                || json.has("imageProtocol") || json.has("imageExecution")
                || json.has("imageParameterSchema") || json.has("videoProtocol")
                || json.has("videoExecution") || json.has("mediaAdapter");
        // 改动前的"是否已在用"：只有本来就启用着的模型才免于再提供凭据
        boolean alreadyOn = existingDef.isAutoSelectable();
        try {
            requestedStatus = parseRequestedStatus(json);
            checkEnableGate(requestedStatus, isForce(json), alreadyOn,
                    existingDef.hasPassedSelfCheck() && !evidenceStale, modelName);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }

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

        if (json.has("maxOutputTokens")) {
            try {
                existingDef.setMaxOutputTokens(parsePositiveOptionalInt(json.get("maxOutputTokens"), "maxOutputTokens"));
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            }
        }

        if (json.has("description")) {
            existingDef.setDescription(json.get("description").asText());
        }

        if (json.has("supportsThinking")) {
            existingDef.setSupportsThinking(json.get("supportsThinking").asBoolean());
        }
        if (json.has("thinkingProtocol")) {
            try {
                existingDef.setThinkingProtocol(parseThinkingProtocol(json.get("thinkingProtocol")));
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            }
        }
        if (json.has("thinkingLevels")) {
            try {
                existingDef.setThinkingLevels(parseThinkingLevels(json.get("thinkingLevels")));
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            }
        }
        if (json.has("thinkingDefaultLevel")) {
            existingDef.setThinkingDefaultLevel(json.get("thinkingDefaultLevel").asText(""));
        }
        if (json.has("thinkingDisableValue")) {
            try {
                existingDef.setThinkingDisableValue(parseThinkingDisableValue(json.get("thinkingDisableValue")));
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            }
        }
        if (json.has("supportsVision")) {
            existingDef.setSupportsVision(json.get("supportsVision").asBoolean());
        }

        // 图像模型扩展字段：任一出现即整组重新校验（能力/协议/成本/执行模式之间有一致性约束）
        if (!boundMedia && (json.has("type") || json.has("imageCapabilities") || json.has("imageProtocol")
                || json.has("costPerImage") || json.has("imageExecution")
                || json.has("imageParameterSchema"))) {
            try {
                applyImageFields(existingDef,
                        json.has("type") ? parseModelType(json.get("type")) : existingDef.getType(),
                        json.has("imageCapabilities")
                                ? parseImageCapabilities(json.get("imageCapabilities"))
                                : existingDef.getImageCapabilities(),
                        json.has("imageProtocol")
                                ? parseImageProtocol(json.get("imageProtocol"))
                                : existingDef.getSafeImageProtocol(),
                        json.has("costPerImage")
                                ? parseCostPerImage(json.get("costPerImage"))
                                : existingDef.getCostPerImage(),
                        // 显式 null = 清空回同步；字段缺失 = 保持现状（需求 §6.1）
                        json.has("imageExecution")
                                ? parseImageExecution(json.get("imageExecution"))
                                : existingDef.getImageExecution(),
                        // 显式 null = 清空回派生 Schema；字段缺失 = 保持现状
                        json.has("imageParameterSchema")
                                ? parseImageParameterSchema(json.get("imageParameterSchema"))
                                : existingDef.getImageParameterSchema());
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            }
        }

        // 视频模型扩展字段：任一出现即整组重新校验（能力/协议/成本/执行模式之间有一致性约束）；
        // type 变化同样整组重算——从视频转回文本/多模态时必须清空能力、协议与执行配置，
        // 否则文本模型会残留 video_capabilities/video_execution 被当成"可生视频"参与选型。
        boolean videoTarget = ModelsConfig.ModelDefinition.TYPE_VIDEO.equals(existingDef.getType());
        if (!boundMedia && (json.has("type") || json.has("videoCapabilities") || json.has("videoProtocol")
                || json.has("costPerSecond") || json.has("videoExecution"))) {
            try {
                applyVideoFields(existingDef,
                        existingDef.getType(),
                        json.has("videoCapabilities")
                                ? parseVideoCapabilities(json.get("videoCapabilities"))
                                : existingDef.getVideoCapabilities(),
                        json.has("videoProtocol")
                                ? parseVideoProtocol(json.get("videoProtocol"))
                                : existingDef.getSafeVideoProtocol(),
                        // 非视频目标：继承的成本/执行配置一律不继承（整组清空），
                        // 否则"改类型"会被自己残留的 video_execution 拒绝（仅对视频模型有意义）。
                        json.has("costPerSecond")
                                ? parseCostPerSecond(json.get("costPerSecond"))
                                : (videoTarget ? existingDef.getCostPerSecond() : null),
                        json.has("videoExecution")
                                ? parseVideoExecution(json.get("videoExecution"))
                                : (videoTarget ? existingDef.getVideoExecution() : null));
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            }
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

        existingDef.setChatProtocol(chatCandidate.getChatProtocol());
        existingDef.setResponsesStateful(chatCandidate.isResponsesStateful());
        existingDef.setUnsupportedParams(chatCandidate.getUnsupportedParams());
        existingDef.setInputCostPerMillion(chatCandidate.getInputCostPerMillion());
        existingDef.setCachedInputCostPerMillion(chatCandidate.getCachedInputCostPerMillion());
        existingDef.setOutputCostPerMillion(chatCandidate.getOutputCostPerMillion());

        // 连接配置变了 → 旧的自检凭据不再适用，必须清掉：留着它就是"验证过一次，永远有效"，
        // 而这恰恰是分级自检要防的事。清掉后前端会重新要求自检才能启用。
        if (evidenceStale && existingDef.hasPassedSelfCheck()) {
            existingDef.setLastSelfCheck(null);
        }
        if (requestedStatus != null) {
            existingDef.setStatus(requestedStatus);
        }

        try {
            if (json.has("costPerImage")) existingDef.setCostPerImage(parseCostPerImage(json.get("costPerImage")));
            if (json.has("costPerSecond")) existingDef.setCostPerSecond(parseCostPerSecond(json.get("costPerSecond")));
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }
        modelsConfig.getDefinitions().put(modelName, existingDef);
        WebUtils.saveConfig(config, logger);
        // 配置保存后立即热重载：supportsThinking 等能力开关烘焙进 ReActExecutor.thinkingEnabled，
        // 不 reload 则运行中的 executor 不会感知，导致开关调整不生效（需重启）。
        if (agentRuntime != null) {
            agentRuntime.reloadModel();
        }
        modelChangeLog.record(actor(exchange), modelName, "update", snapshot(existingDef), before);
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

        // 删除模型前必须先切断所有配置引用（主对话、子 Agent、识图、安全审计 AI、
        // 梦境、梦境 Lane 2），否则配置里会留下一个取不到定义的悬挂模型名。
        List<ModelReferenceGuard.Reference> references =
                ModelReferenceGuard.referencesToModel(config, modelName);
        if (!references.isEmpty()) {
            boolean confirmed = Boolean.parseBoolean(WebUtils.queryParam(exchange, "confirm"));
            if (confirmed) {
                String replacement = cleanupModelReferences(modelName);
                ModelsConfig.ModelDefinition removed = modelsConfig.getDefinitions().remove(modelName);
                if (removed == null) {
                    WebUtils.sendJson(exchange, 404,
                            WebUtils.errorJson("Model '" + modelName + "' not found"), corsOrigin);
                    return;
                }
                WebUtils.saveConfig(config, logger);
                modelChangeLog.record(actor(exchange), modelName, "delete", snapshot(removed), Map.of());
                if (agentRuntime != null) agentRuntime.reloadModel();
                ObjectNode result = WebUtils.successJson("模型 '" + modelName + "' 已删除并清理引用");
                if (replacement != null && !replacement.isBlank()) result.put("mainModelReplacement", replacement);
                WebUtils.sendJson(exchange, 200, result, corsOrigin);
                logger.info("Model deleted with references cleaned", Map.of(
                        "name", modelName, "references", references.size(),
                        "mainModelReplacement", replacement == null ? "" : replacement));
                return;
            }
            ObjectNode error = WebUtils.errorJson(
                    "不能删除模型 '" + modelName + "'：以下配置仍在使用它："
                            + ModelReferenceGuard.describeAll(references)
                            + "。请先切换或清空这些字段（"
                            + ModelReferenceGuard.fieldsOf(references) + "）。");
            ArrayNode associated = error.putArray("associatedModels");
            references.forEach(reference -> associated.add(reference.describe()));
            error.put("requiresConfirmation", true);
            ArrayNode referenceDetails = error.putArray("references");
            references.forEach(reference -> {
                ObjectNode item = referenceDetails.addObject();
                item.put("field", reference.field());
                item.put("label", reference.label());
                item.put("modelName", reference.modelName());
            });
            error.put("cleanupPlan", "主对话模型将随机切换到剩余文本模型；子代理、识图及其他专用模型重置为默认；自动路由中将移除该模型。");
            WebUtils.sendJson(exchange, 400, error, corsOrigin);
            return;
        }

        ModelsConfig.ModelDefinition removed = modelsConfig.getDefinitions().remove(modelName);
        if (removed == null) {
            WebUtils.sendJson(exchange, 404,
                    WebUtils.errorJson("Model '" + modelName + "' not found"), corsOrigin);
            return;
        }

        WebUtils.saveConfig(config, logger);
        modelChangeLog.record(actor(exchange), modelName, "delete", snapshot(removed), Map.of());
        logger.info("Model deleted", Map.of("name", modelName));
        WebUtils.sendJson(exchange, 200,
                WebUtils.successJson("模型 '" + modelName + "' 已删除"), corsOrigin);
    }

    /** 清理删除模型在 Agent 配置和 Desktop 自动路由中的引用，返回新的主对话模型。 */
    private String cleanupModelReferences(String modelName) {
        var agent = config.getAgent();
        String replacement = null;
        if (modelName.equals(agent.getModel())) {
            List<String> candidates = config.getModels().getDefinitions().entrySet().stream()
                    .filter(entry -> !modelName.equals(entry.getKey()) && entry.getValue() != null
                            && entry.getValue().isChatCapable())
                    .map(Map.Entry::getKey)
                    .filter(name -> !name.isBlank())
                    .toList();
            if (!candidates.isEmpty()) {
                replacement = candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
                agent.setModel(replacement);
                var definition = config.getModels().getDefinitions().get(replacement);
                agent.setProvider(definition == null ? "" : definition.getProvider());
            } else {
                agent.setModel("");
                agent.setProvider("");
            }
        }
        if (modelName.equals(agent.getSubagentModel())) agent.setSubagentModel("");
        if (modelName.equals(agent.getVisionModel())) agent.setVisionModel("");
        if (modelName.equals(agent.getSecurity().getAuditAi().getModel())) {
            agent.getSecurity().getAuditAi().setModel("");
        }
        if (modelName.equals(config.getDreaming().getModel())) config.getDreaming().setModel("");
        if (modelName.equals(config.getDreaming().getLane2().getModel())) {
            config.getDreaming().getLane2().setModel("");
        }

        var routing = agent.getDesktopModelRouting();
        if (modelName.equals(routing.getPrimaryModel())) routing.setPrimaryModel("");
        routing.setFallbackModels(routing.getFallbackModels().stream()
                .filter(candidate -> !modelName.equals(candidate))
                .toList());
        return replacement;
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

    private static Integer parsePositiveOptionalInt(com.fasterxml.jackson.databind.JsonNode node, String field) {
        if (node == null || node.isNull()) return null;
        if (!node.isIntegralNumber() || node.asLong() <= 0 || node.asLong() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(field + " must be a positive integer");
        }
        return node.asInt();
    }

    private static com.zl.ai.gladosclaw.config.ReasoningProtocol parseThinkingProtocol(
            com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull() || node.asText().isBlank()) {
            return com.zl.ai.gladosclaw.config.ReasoningProtocol.NONE;
        }
        try {
            return com.zl.ai.gladosclaw.config.ReasoningProtocol.fromJson(node.asText());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "thinkingProtocol 必须是 none、reasoning_effort、enable_thinking 或 thinking_object");
        }
    }

    private static List<String> parseThinkingLevels(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) throw new IllegalArgumentException("thinkingLevels 必须是字符串数组");
        List<String> levels = new ArrayList<>();
        for (com.fasterxml.jackson.databind.JsonNode item : node) {
            if (!item.isTextual()) {
                throw new IllegalArgumentException("thinkingLevels 中的每一项必须是字符串");
            }
            String level = com.zl.ai.gladosclaw.config.ReasoningLevels.normalize(item.asText());
            if (level.isBlank()) {
                throw new IllegalArgumentException("thinkingLevels 只能包含字母、数字、下划线或连字符");
            }
            if (!levels.contains(level)) levels.add(level);
        }
        return List.copyOf(levels);
    }

    /**
     * 解析「关闭思考时发送的值」。
     *
     * <p>三态语义：字段缺失或 null 表示沿用协议默认关闭值；空串（或只含空白）
     * 表示该模型不可关闭（固定思考）；其它值必须是合法的参数值字面量。</p>
     */
    private static String parseThinkingDisableValue(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (!node.isTextual()) throw new IllegalArgumentException("thinkingDisableValue 必须是字符串");
        String value = node.asText().trim();
        if (value.isEmpty()) return "";
        String normalized = com.zl.ai.gladosclaw.config.ReasoningLevels.normalize(value);
        if (normalized.isBlank()) {
            throw new IllegalArgumentException("thinkingDisableValue 只能包含字母、数字、下划线或连字符");
        }
        return normalized;
    }

    private static String decodePathSegment(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    // ==================== 图像模型扩展字段（§4.2） ====================

    /**
     * 应用并校验图像模型字段组。
     *
     * <p>一致性约束：image/multimodal 类型必须声明至少一项图像能力与一个生图协议；
     * 文本模型则忽略（清空）图像扩展字段，避免遗留脏配置影响选型。</p>
     *
     * <p>能力与参数 Schema（通用生图架构 Phase 1）：显式传入时做结构校验与
     * 协议/能力一致性校验；未传入（{@code null}）时保持为空，由读取侧
     * {@code effectiveImageSchema()} 派生兼容 Schema，不走静默改写。</p>
     */
    private static void applyChatFields(ModelsConfig.ModelDefinition definition,
            com.fasterxml.jackson.databind.JsonNode json, ProvidersConfig.ProviderConfig provider) {
        if (json.has("inputCostPerMillion")) definition.setInputCostPerMillion(parseTokenCost(json.get("inputCostPerMillion"), "inputCostPerMillion"));
        if (json.has("cachedInputCostPerMillion")) definition.setCachedInputCostPerMillion(parseTokenCost(json.get("cachedInputCostPerMillion"), "cachedInputCostPerMillion"));
        if (json.has("outputCostPerMillion")) definition.setOutputCostPerMillion(parseTokenCost(json.get("outputCostPerMillion"), "outputCostPerMillion"));
        if (json.has("chatProtocol")) {
            if (!json.get("chatProtocol").isTextual()) throw new IllegalArgumentException("chatProtocol 必须为协议枚举");
            definition.setChatProtocol(com.zl.ai.gladosclaw.providers.LLMProtocol.fromWire(json.get("chatProtocol").asText()));
        }
        if (json.has("responsesStateful")) {
            if (!json.get("responsesStateful").isBoolean()) throw new IllegalArgumentException("responsesStateful 必须为布尔值");
            definition.setResponsesStateful(json.get("responsesStateful").asBoolean());
        }
        if (definition.isResponsesStateful()
                && definition.getChatProtocol() != com.zl.ai.gladosclaw.providers.LLMProtocol.RESPONSES) {
            throw new IllegalArgumentException("上下文串联仅可用于 Responses 协议");
        }
        if (json.has("unsupportedParams")) {
            var values = json.get("unsupportedParams");
            if (!values.isArray()) throw new IllegalArgumentException("unsupportedParams 必须为字符串数组");
            List<String> params = new java.util.ArrayList<>();
            for (var value : values) {
                if (!value.isTextual() || !com.zl.ai.gladosclaw.providers.RequestParameterFilter.isSupported(value.asText())) {
                    throw new IllegalArgumentException("unsupportedParams 包含未知或不可屏蔽的字段");
                }
                if (!params.contains(value.asText())) params.add(value.asText());
            }
            definition.setUnsupportedParams(params);
        }
        if (definition.getChatProtocol() == com.zl.ai.gladosclaw.providers.LLMProtocol.RESPONSES) {
            if (!definition.isChatCapable()) throw new IllegalArgumentException("仅图片/视频模型不能配置 Responses 聊天协议");
            if (provider == null || provider.getApiBaseOrDefault(ProvidersConfig.getDefaultApiBase(definition.getProvider())) == null
                    || provider.getApiBaseOrDefault(ProvidersConfig.getDefaultApiBase(definition.getProvider())).isBlank()) {
                throw new IllegalArgumentException("Responses 模型必须配置有效 API Base");
            }
        }
    }

    private static double parseTokenCost(com.fasterxml.jackson.databind.JsonNode node, String name) {
        if (!node.isNumber() || !Double.isFinite(node.asDouble()) || node.asDouble() < 0) {
            throw new IllegalArgumentException(name + " 必须为非负有限数字（元/百万 Token）");
        }
        return node.asDouble();
    }

    private static void applyImageFields(ModelsConfig.ModelDefinition definition, String type,
                                         List<String> capabilities,
                                         com.zl.ai.gladosclaw.config.ImageGenerationProtocol protocol,
                                         Double costPerImage,
                                         com.zl.ai.gladosclaw.config.ImageExecutionConfig imageExecution) {
        applyImageFields(definition, type, capabilities, protocol, costPerImage, imageExecution, null);
    }

    private static void applyImageFields(ModelsConfig.ModelDefinition definition, String type,
                                         List<String> capabilities,
                                         com.zl.ai.gladosclaw.config.ImageGenerationProtocol protocol,
                                         Double costPerImage,
                                         com.zl.ai.gladosclaw.config.ImageExecutionConfig imageExecution,
                                         com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema parameterSchema) {
        boolean imageCapable = ModelsConfig.ModelDefinition.TYPE_IMAGE.equals(type)
                || ModelsConfig.ModelDefinition.TYPE_MULTIMODAL.equals(type);
        if (imageCapable) {
            if (capabilities.isEmpty()) {
                throw new IllegalArgumentException("图像模型必须至少声明一项图像能力（t2i / i2i）");
            }
            if (protocol == com.zl.ai.gladosclaw.config.ImageGenerationProtocol.NONE) {
                throw new IllegalArgumentException("图像模型必须配置生图协议（image_protocol）");
            }
            if (parameterSchema != null) {
                parameterSchema.validate().ifPresent(error -> {
                    throw new IllegalArgumentException("imageParameterSchema 校验失败：" + error);
                });
                // 协议一致性（配置向导流程 D 判定）：Schema 声明与 image_protocol 必须一致，
                // 否则 UI 展示的能力与请求端实际发的协议会分叉
                if (!parameterSchema.isProtocol(protocol)) {
                    throw new IllegalArgumentException("imageParameterSchema.protocol（" + parameterSchema.getProtocol()
                            + "）与 image_protocol（" + protocol.wireValue() + "）不一致");
                }
                List<String> schemaTasks = parameterSchema.getCapabilities().getTasks();
                if (schemaTasks != null && !schemaTasks.isEmpty()) {
                    for (String capability : capabilities) {
                        boolean declared = schemaTasks.stream()
                                .anyMatch(task -> task != null && task.equalsIgnoreCase(capability));
                        if (!declared) {
                            throw new IllegalArgumentException("imageParameterSchema.capabilities.tasks 缺少已声明的"
                                    + "图像能力 " + capability + "；Schema 与 image_capabilities 必须一致");
                        }
                    }
                }
            }
            definition.setImageCapabilities(capabilities);
            definition.setImageProtocol(protocol);
            definition.setImageExecution(imageExecution);
            definition.setImageParameterSchema(parameterSchema);
        } else {
            definition.setImageCapabilities(List.of());
            definition.setImageProtocol(com.zl.ai.gladosclaw.config.ImageGenerationProtocol.NONE);
            // 文本模型不得携带生图执行配置：显式传入时拒绝而不是静默丢弃
            // （需求 §10.5：不得静默降级/丢弃用户显式配置）
            if (imageExecution != null) {
                throw new IllegalArgumentException(
                        "image_execution 仅对图像模型（type=image/multimodal）有意义，文本模型不得配置");
            }
            if (parameterSchema != null) {
                throw new IllegalArgumentException(
                        "imageParameterSchema 仅对图像模型（type=image/multimodal）有意义，文本模型不得配置");
            }
            definition.setImageExecution(null);
            definition.setImageParameterSchema(null);
        }
        definition.setType(type);
        definition.setCostPerImage(costPerImage);
        // 组合校验（需求 §6.1）：不兼容组合在保存阶段拒绝，不静默转模式
        definition.imageExecutionViolation().ifPresent(violation -> {
            throw new IllegalArgumentException(violation);
        });
    }

    /**
     * 解析 {@code imageExecution} 子树（需求 §6.1）。
     *
     * <p>内层字段沿用配置文件的 snake_case 键，前端原样提交、这里原样反序列化，
     * 不做字段翻译，保证与 {@code config.json} 往返一致。显式 {@code null}
     * 表示清空（回到同步模式）；字段缺失由调用方按"保持现状"处理。</p>
     */
    private static com.zl.ai.gladosclaw.config.ImageExecutionConfig parseImageExecution(
            com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) return null;
        try {
            return WebUtils.MAPPER.treeToValue(node,
                    com.zl.ai.gladosclaw.config.ImageExecutionConfig.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("imageExecution 配置不合法："
                    + (e.getMessage() == null ? "无法解析" : e.getMessage()));
        }
    }

    /**
     * 解析 {@code imageParameterSchema}（能力与参数 Schema）。
     *
     * <p>显式 {@code null} 表示清空（回到旧字段派生）；字段缺失由调用方按
     * "保持现状" 处理。结构与协议一致性校验在 {@code applyImageFields} 内完成。</p>
     */
    private static com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema parseImageParameterSchema(
            com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) return null;
        try {
            return WebUtils.MAPPER.treeToValue(node,
                    com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("imageParameterSchema 不合法："
                    + (e.getMessage() == null ? "无法解析" : e.getMessage()));
        }
    }

    private static String parseModelType(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull() || node.asText().isBlank()) {
            return ModelsConfig.ModelDefinition.TYPE_TEXT;
        }
        String type = node.asText().trim().toLowerCase(java.util.Locale.ROOT);
        if (!type.equals(ModelsConfig.ModelDefinition.TYPE_TEXT)
                && !type.equals(ModelsConfig.ModelDefinition.TYPE_IMAGE)
                && !type.equals(ModelsConfig.ModelDefinition.TYPE_MULTIMODAL)
                && !type.equals(ModelsConfig.ModelDefinition.TYPE_VIDEO)) {
            throw new IllegalArgumentException("type 必须是 text、image、multimodal 或 video");
        }
        return type;
    }

    private static List<String> parseImageCapabilities(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) throw new IllegalArgumentException("imageCapabilities 必须是字符串数组");
        List<String> capabilities = new ArrayList<>();
        for (com.fasterxml.jackson.databind.JsonNode item : node) {
            if (!item.isTextual()) {
                throw new IllegalArgumentException("imageCapabilities 中的每一项必须是字符串");
            }
            String capability = item.asText().trim().toLowerCase(java.util.Locale.ROOT);
            if (!capability.equals("t2i") && !capability.equals("i2i")) {
                throw new IllegalArgumentException("imageCapabilities 只能包含 t2i 或 i2i");
            }
            if (!capabilities.contains(capability)) capabilities.add(capability);
        }
        return List.copyOf(capabilities);
    }

    private static com.zl.ai.gladosclaw.config.ImageGenerationProtocol parseImageProtocol(
            com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull() || node.asText().isBlank()) {
            return com.zl.ai.gladosclaw.config.ImageGenerationProtocol.NONE;
        }
        try {
            return com.zl.ai.gladosclaw.config.ImageGenerationProtocol.fromJson(node.asText());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("imageProtocol 必须是 openai_images、volc_seedream、dashscope、"
                    + "dashscope_mm、google_generate_content、sd_webui 或 comfyui");
        }
    }

    private static Double parseCostPerImage(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (!node.isNumber()) throw new IllegalArgumentException("costPerImage 必须是数字（元/次）");
        double cost = node.asDouble();
        if (cost < 0 || cost > 1000) {
            throw new IllegalArgumentException("costPerImage 必须在 0~1000 之间");
        }
        return cost;
    }

    // ==================== 视频模型扩展字段（VGI-01） ====================

    /**
     * 应用并校验视频模型字段组（需求 VGI-01）。
     *
     * <p>一致性约束：video 类型必须声明至少一项视频能力、一个视频协议与 video_execution；
     * 非视频模型则忽略（清空）视频扩展字段，避免遗留脏配置影响选型。</p>
     */
    private static void applyVideoFields(ModelsConfig.ModelDefinition definition, String type,
                                         List<String> capabilities,
                                         com.zl.ai.gladosclaw.config.VideoGenerationProtocol protocol,
                                         Double costPerSecond,
                                         com.zl.ai.gladosclaw.config.ImageExecutionConfig videoExecution) {
        boolean videoCapable = ModelsConfig.ModelDefinition.TYPE_VIDEO.equals(type);
        if (videoCapable) {
            if (capabilities.isEmpty()) {
                throw new IllegalArgumentException("视频模型必须至少声明一项视频能力（t2v / i2v / r2v / video_edit / extend）");
            }
            if (protocol == com.zl.ai.gladosclaw.config.VideoGenerationProtocol.NONE) {
                throw new IllegalArgumentException("视频模型必须配置生视频协议（videoProtocol）");
            }
            definition.setVideoCapabilities(capabilities);
            definition.setVideoProtocol(protocol);
            definition.setVideoExecution(videoExecution);
        } else {
            definition.setVideoCapabilities(List.of());
            definition.setVideoProtocol(com.zl.ai.gladosclaw.config.VideoGenerationProtocol.NONE);
            if (videoExecution != null) {
                throw new IllegalArgumentException(
                        "video_execution 仅对视频模型（type=video）有意义，非视频模型不得配置");
            }
            definition.setVideoExecution(null);
        }
        definition.setCostPerSecond(costPerSecond);
        definition.videoExecutionViolation().ifPresent(violation -> {
            throw new IllegalArgumentException(violation);
        });
    }

    private static List<String> parseVideoCapabilities(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) throw new IllegalArgumentException("videoCapabilities 必须是字符串数组");
        List<String> capabilities = new ArrayList<>();
        for (com.fasterxml.jackson.databind.JsonNode item : node) {
            if (!item.isTextual()) {
                throw new IllegalArgumentException("videoCapabilities 中的每一项必须是字符串");
            }
            String capability = item.asText().trim().toLowerCase(java.util.Locale.ROOT);
            if (!capability.equals("t2v") && !capability.equals("i2v") && !capability.equals("r2v")
                    && !capability.equals("video_edit") && !capability.equals("extend")) {
                throw new IllegalArgumentException("videoCapabilities 只能包含 t2v、i2v、r2v、video_edit 或 extend");
            }
            if (!capabilities.contains(capability)) capabilities.add(capability);
        }
        return List.copyOf(capabilities);
    }

    private static com.zl.ai.gladosclaw.config.VideoGenerationProtocol parseVideoProtocol(
            com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull() || node.asText().isBlank()) {
            return com.zl.ai.gladosclaw.config.VideoGenerationProtocol.NONE;
        }
        try {
            return com.zl.ai.gladosclaw.config.VideoGenerationProtocol.fromJson(node.asText());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("videoProtocol 必须是 dashscope_video");
        }
    }

    private static Double parseCostPerSecond(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (!node.isNumber()) throw new IllegalArgumentException("costPerSecond 必须是数字（元/秒）");
        double cost = node.asDouble();
        if (cost < 0 || cost > 1000) {
            throw new IllegalArgumentException("costPerSecond 必须在 0~1000 之间");
        }
        return cost;
    }

    private static com.zl.ai.gladosclaw.config.ImageExecutionConfig parseVideoExecution(
            com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) return null;
        try {
            return WebUtils.MAPPER.treeToValue(node,
                    com.zl.ai.gladosclaw.config.ImageExecutionConfig.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("videoExecution 配置不合法："
                    + (e.getMessage() == null ? "无法解析" : e.getMessage()));
        }
    }

}
