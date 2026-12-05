package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.image.DirectImageModeService;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 生图直接 API（POST /api/image/generate）。
 *
 * <p>两种用法（需求 §14 FR-09.5 / FR-12）：</p>
 * <ul>
 *   <li><b>AI 生图模式</b>（请求体带 {@code sessionId}）：直接调用图像服务并把结果
 *       落盘、登记归属、作为一条带模式标记的消息写入同一会话历史；<b>不经过</b>主聊天
 *       模型、ReAct 回路或工具链。</li>
 *   <li><b>内联调用</b>（不带 {@code sessionId}）：保持既有契约，响应内联 dataUrl、
 *       不写历史，供脚本/集成方使用。</li>
 * </ul>
 *
 * <p>请求体：</p>
 * <pre>{@code
 * {
 *   "sessionId": "web:123",            // 可选：提供即走生图模式（落盘 + 写历史）
 *   "mode": "image" | "edit",          // 可选，默认 image
 *   "prompt": "戴墨镜的橘猫",            // 用户原始输入（FR-10.1：默认逐字提交）
 *   "finalPrompt": "...",              // 可选：用户确认后的优化文本
 *   "promptOptimized": true,           // 可选：finalPrompt 是否来自用户开启的优化
 *   "referenceImages": ["data:image/png;base64,..."],   // 可选：传了即图生图
 *   "mask": {"mimeType":"image/png","base64Data":"..."},// 可选：仅 edit + 单张参考图
 *   "size": "1024x1024", "count": 1, "negativePrompt": "", "model": "seedream-5.0"
 * }
 * }</pre>
 */
public class ImageGenerationHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final ImageGenerationService imageService;
    /** 生图模式（带 sessionId）依赖：直接服务 + 会话写入；未注入时退化为内联模式。 */
    private final DirectImageModeService imageModeService;
    private final TeamSessionStore teamSessionStore;

    public ImageGenerationHandler(Config config, SecurityMiddleware security,
                                  ImageGenerationService imageService) {
        this(config, security, imageService, null, null);
    }

    public ImageGenerationHandler(Config config, SecurityMiddleware security,
                                  ImageGenerationService imageService,
                                  DirectImageModeService imageModeService,
                                  TeamSessionStore teamSessionStore) {
        this.config = config;
        this.security = security;
        this.imageService = imageService;
        this.imageModeService = imageModeService;
        this.teamSessionStore = teamSessionStore;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();
        try {
            if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleGenerate(exchange, corsOrigin);
            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(String.valueOf(e.getMessage())), corsOrigin);
        } catch (IllegalStateException e) {
            WebUtils.sendJson(exchange, 502, WebUtils.errorJson(String.valueOf(e.getMessage())), corsOrigin);
        } catch (Exception e) {
            logger.error("Image generation API error", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    private void handleGenerate(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);

        String sessionId = json.hasNonNull("sessionId") ? json.get("sessionId").asText("").trim() : "";
        List<ImageGenerationRequest.ImageInput> references = parseReferenceImages(json.path("referenceImages"));
        ImageGenerationRequest.ImageInput mask = parseImageInput(json.path("mask"));

        if (!sessionId.isEmpty()) {
            handleImageMode(exchange, json, sessionId, references, mask, corsOrigin);
            return;
        }

        // 内联模式：保持既有契约（dataUrl 响应，不写历史）
        ImageGenerationRequest request = new ImageGenerationRequest(json.path("prompt").asText(null));
        request.setOptions(MediaRequestOptions.parse(json.path("options")));
        request.setSize(json.hasNonNull("size") ? json.get("size").asText() : null);
        if (json.has("count") && json.get("count").isInt()) request.setCount(json.get("count").asInt());
        if (json.hasNonNull("negativePrompt")) request.setNegativePrompt(json.get("negativePrompt").asText());
        if (json.hasNonNull("model")) request.setModelName(json.get("model").asText());
        if (!references.isEmpty()) request.setReferenceImages(references);
        if (mask != null) request.setMaskImage(mask);
        if (json.hasNonNull("promptExtend")) request.setPromptExtend(json.get("promptExtend").asBoolean());
        if (json.hasNonNull("promptExtendMode")) request.setPromptExtendMode(json.get("promptExtendMode").asText());
        if (json.hasNonNull("enableThinking")) request.setEnableThinking(json.get("enableThinking").asBoolean());
        if (json.hasNonNull("seed") && json.get("seed").canConvertToLong()) request.setSeed(json.get("seed").asLong());
        if (json.hasNonNull("watermark")) request.setWatermark(json.get("watermark").asBoolean());

        ImageGenerationResult result = imageService.generate(request);

        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.put("success", true);
        response.put("model", result.getModelUsed());
        if (result.getEstimatedCost() != null && result.getEstimatedCost() > 0) {
            response.put("cost", result.getEstimatedCost());
        }
        ArrayNode images = response.putArray("images");
        for (ImageGenerationResult.ImageOutput image : result.getImages()) {
            ObjectNode item = images.addObject();
            item.put("dataUrl", image.toDataUrl());
        }
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    /**
     * AI 生图模式：落盘 + 归属登记 + 写入同一会话历史（需求 FR-09/FR-11/FR-12）。
     */
    private void handleImageMode(HttpExchange exchange, JsonNode json, String sessionId,
                                 List<ImageGenerationRequest.ImageInput> references,
                                 ImageGenerationRequest.ImageInput mask, String corsOrigin)
            throws IOException {
        if (imageModeService == null) {
            WebUtils.sendJson(exchange, 503,
                    WebUtils.errorJson("生图模式未启用（服务未初始化）"), corsOrigin);
            return;
        }
        // 与会话端点同一套写权限判定：团队模式下无权限直接 403，不落任何数据
        if (!authorizeSessionWrite(exchange, sessionId, corsOrigin)) return;

        DirectImageModeService.Outcome outcome;
        try {
            outcome = imageModeService.generate(new DirectImageModeService.Request(
                    sessionId,
                    security.currentUsername(exchange),
                    json.hasNonNull("mode") ? json.get("mode").asText("") : "",
                    json.path("prompt").asText(null),
                    json.hasNonNull("finalPrompt") ? json.get("finalPrompt").asText(null) : null,
                    json.hasNonNull("promptOptimized") && json.get("promptOptimized").asBoolean(false),
                    json.hasNonNull("model") ? json.get("model").asText(null) : null,
                    json.hasNonNull("size") ? json.get("size").asText(null) : null,
                    json.has("count") && json.get("count").isInt() ? json.get("count").asInt() : null,
                    references,
                    mask,
                    json.hasNonNull("negativePrompt") ? json.get("negativePrompt").asText(null) : null,
                    json.hasNonNull("promptExtend") ? json.get("promptExtend").asBoolean() : null,
                    json.hasNonNull("promptExtendMode") ? json.get("promptExtendMode").asText(null) : null,
                    json.hasNonNull("enableThinking") ? json.get("enableThinking").asBoolean() : null,
                    json.hasNonNull("seed") && json.get("seed").canConvertToLong() ? json.get("seed").asLong() : null,
                    json.hasNonNull("watermark") ? json.get("watermark").asBoolean() : null, MediaRequestOptions.parse(json.path("options"))),
                    null, null);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(String.valueOf(e.getMessage())), corsOrigin);
            return;
        } catch (IllegalStateException e) {
            WebUtils.sendJson(exchange, 502, WebUtils.errorJson(String.valueOf(e.getMessage())), corsOrigin);
            return;
        }

        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.put("success", true);
        response.put("mode", json.hasNonNull("mode") && "edit".equalsIgnoreCase(json.get("mode").asText())
                ? "image_edit" : "image");
        response.put("messageId", outcome.messageId());
        response.put("model", outcome.model());
        if (outcome.cost() != null && outcome.cost() > 0) response.put("cost", outcome.cost());
        // FR-10.3：同时回报原始与最终提示词，界面据此展示"是否优化过"
        response.put("prompt", outcome.prompt());
        response.put("promptOriginal", outcome.promptOriginal());
        response.put("promptOptimized", outcome.promptOptimized());
        ArrayNode images = response.putArray("images");
        for (var image : outcome.images()) {
            ObjectNode item = images.addObject();
            item.put("reference", image.reference());
            item.put("mimeType", image.mimeType());
            item.put("sizeBytes", image.sizeBytes());
        }
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    /** 团队模式下要求调用方对该会话有写权限；未启用团队时放行（与聊天端点一致）。 */
    private boolean authorizeSessionWrite(HttpExchange exchange, String sessionId, String corsOrigin)
            throws IOException {
        if (teamSessionStore == null || config.getTeam() == null || !config.getTeam().isEnabled()) {
            return true;
        }
        String username = security.currentUsername(exchange);
        if (username == null || username.isBlank()) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("团队身份不可用"), corsOrigin);
            return false;
        }
        if (!teamSessionStore.canWrite(sessionId, username, config.getTeam())) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权在该会话中生成图片"), corsOrigin);
            return false;
        }
        return true;
    }

    /**
     * 解析参考图数组：元素可以是 data: URL 字符串（前端惯用形态），
     * 也可以是 {mimeType, base64Data, url} 对象。
     */
    static List<ImageGenerationRequest.ImageInput> parseReferenceImages(JsonNode node) {
        List<ImageGenerationRequest.ImageInput> result = new ArrayList<>();
        if (!node.isArray()) return result;
        for (JsonNode item : node) {
            ImageGenerationRequest.ImageInput input = parseImageInput(item);
            if (input != null) result.add(input);
        }
        return result;
    }

    /** 解析单个图片输入（data: URL 字符串或 {mimeType, base64Data, url} 对象）。 */
    static ImageGenerationRequest.ImageInput parseImageInput(JsonNode item) {
        if (item == null || item.isMissingNode() || item.isNull()) return null;
        if (item.isTextual()) {
            String value = item.asText();
            if (value.startsWith("data:")) {
                int comma = value.indexOf(',');
                if (comma > 5 && value.substring(5, comma).contains("base64")) {
                    String mime = value.substring(5, comma).split(";")[0];
                    return ImageGenerationRequest.ImageInput.fromBase64(mime, value.substring(comma + 1));
                }
                return null;
            }
            return value.isBlank() ? null : ImageGenerationRequest.ImageInput.fromUrl(value);
        }
        if (item.isObject()) {
            ImageGenerationRequest.ImageInput input = new ImageGenerationRequest.ImageInput();
            if (item.hasNonNull("mimeType")) input.setMimeType(item.get("mimeType").asText());
            if (item.hasNonNull("base64Data")) input.setBase64Data(item.get("base64Data").asText());
            if (item.hasNonNull("url")) input.setUrl(item.get("url").asText());
            if (input.hasBase64() || input.hasUrl()) return input;
        }
        return null;
    }
}
