package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.image.VideoGenerationTaskService;
import com.zl.ai.gladosclaw.image.VideoTaskEvent;
import com.zl.ai.gladosclaw.image.VideoTaskRecord;
import com.zl.ai.gladosclaw.image.VideoTaskRegistry;
import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.tools.GeneratedVideoStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 统一视频任务 API（需求 VGI-06）：
 *
 * <pre>
 * POST /api/video/tasks                     创建任务（文生/图生/参考生/视频编辑）
 * GET  /api/video/tasks?sessionId=...       会话内未终态任务（浏览器刷新恢复）
 * GET  /api/video/tasks/{taskId}            任务详情（幂等；脱敏投影）
 * POST /api/video/tasks/{taskId}/cancel     取消（返回实际处理结果，不伪造成功）
 * POST /api/video/tasks/{taskId}/recover    重新查询并下载，不重新提交生成
 * GET  /api/video/tasks/{taskId}/events     SSE 事件流（回放 + 直播，只发 VIDEO_* 事件）
 * </pre>
 *
 * <p>事件流只发送结构化 {@code VIDEO_*} 事件，绝不转发供应商原始响应；
 * 断开连接不会取消任务，前端重连后从事件回放恢复。</p>
 */
public class VideoTaskHandler {

    private static final int SSE_HEARTBEAT_SECONDS = 15;
    /** 单条事件流的最长寿命：超时后关闭，前端退回轮询任务详情。 */
    private static final int SSE_MAX_LIFETIME_SECONDS = 600;

    private final Config config;
    private final SecurityMiddleware security;
    private final VideoGenerationTaskService taskService;
    private final VideoTaskRegistry registry;
    private final GeneratedVideoStore videoStore;
    private final TeamSessionStore teamSessionStore;

    public VideoTaskHandler(Config config, SecurityMiddleware security,
                            VideoGenerationTaskService taskService,
                            VideoTaskRegistry registry,
                            GeneratedVideoStore videoStore,
                            TeamSessionStore teamSessionStore) {
        this.config = config;
        this.security = security;
        this.taskService = taskService;
        this.registry = registry;
        this.videoStore = videoStore;
        this.teamSessionStore = teamSessionStore;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String corsOrigin = config.getGateway().getCorsOrigin();
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        try {
            if (WebUtils.API_VIDEO_TASKS.equals(path)) {
                if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                    handleCreate(exchange, corsOrigin);
                } else if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                    handleList(exchange, corsOrigin);
                } else {
                    WebUtils.sendNotFound(exchange, corsOrigin);
                }
                return;
            }
            // 子路径：/api/video/tasks/{taskId}[/cancel|/events]
            String rest = path.substring(WebUtils.API_VIDEO_TASKS.length());
            if (rest.startsWith("/")) rest = rest.substring(1);
            String[] segments = rest.split("/");
            if (segments.length == 0 || segments[0].isBlank()) {
                WebUtils.sendNotFound(exchange, corsOrigin);
                return;
            }
            String taskId = segments[0];
            String action = segments.length > 1 ? segments[1] : "";
            VideoTaskRecord record = registry.get(taskId);
            if (record == null) {
                WebUtils.sendJson(exchange, 404,
                        WebUtils.errorJson("任务不存在或已过期（可能因服务重启丢失）"), corsOrigin);
                return;
            }
            if (!authorize(exchange, record.sessionKey(), corsOrigin)) return;
            switch (action) {
                case "" -> {
                    if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                        WebUtils.sendJson(exchange, 200, record.toApiJson(), corsOrigin);
                    } else {
                        WebUtils.sendNotFound(exchange, corsOrigin);
                    }
                }
                case "cancel" -> {
                    if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                        handleCancel(exchange, record, corsOrigin);
                    } else {
                        WebUtils.sendNotFound(exchange, corsOrigin);
                    }
                }
                case "recover", "redownload" -> {
                    if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                        handleRecover(exchange, record, corsOrigin);
                    } else {
                        WebUtils.sendNotFound(exchange, corsOrigin);
                    }
                }
                case "events" -> {
                    if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                        handleEvents(exchange, record, corsOrigin);
                    } else {
                        WebUtils.sendNotFound(exchange, corsOrigin);
                    }
                }
                default -> WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (WebUtils.RequestBodyTooLargeException e) {
            WebUtils.sendPayloadTooLarge(exchange, corsOrigin);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(String.valueOf(e.getMessage())), corsOrigin);
        } catch (Exception e) {
            com.zl.ai.gladosclaw.logger.GladosClawLogger.getLogger("web").error(
                    "Video task API error", Map.of(
                            "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    // ===== POST /api/video/tasks =====

    private void handleCreate(HttpExchange exchange, String corsOrigin) throws IOException {
        // Desktop 图生视频会把参考图以内联 Base64 放在 JSON 中，不能使用通用 1MB 上限。
        String body = WebUtils.readRequestBody(exchange, WebUtils.MAX_MEDIA_TASK_BODY_SIZE);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String sessionId = json.hasNonNull("sessionId") ? json.get("sessionId").asText("").trim() : "";
        if (sessionId.isEmpty()) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("任务式视频生成必须携带 sessionId"), corsOrigin);
            return;
        }
        if (!authorize(exchange, sessionId, corsOrigin)) return;

        String prompt = json.path("prompt").asText(null);
        VideoGenerationRequest request = new VideoGenerationRequest(prompt);
        request.setOptions(MediaRequestOptions.parse(json.path("options")));
        if (json.hasNonNull("model")) request.setModelName(json.get("model").asText("").trim());
        if (json.has("duration") && json.get("duration").isInt()) {
            request.setDuration(json.get("duration").asInt());
        }
        if (json.hasNonNull("resolution")) request.setResolution(json.get("resolution").asText("").trim());
        if (json.hasNonNull("ratio")) request.setRatio(json.get("ratio").asText("").trim());

        String videoData = json.hasNonNull("referenceVideoData") ? json.get("referenceVideoData").asText("") : "";
        String videoMode = "none";
        if (!videoData.isBlank()) {
            var definition = config.getModels().getDefinitions().get(request.getModelName());
            videoMode = com.zl.ai.gladosclaw.providers.VideoInputSupport.mode(definition);
            if ("none".equals(videoMode)) throw new IllegalArgumentException("所选模型不支持视频附件");
            if (json.hasNonNull("referenceVideo")) throw new IllegalArgumentException("只能指定一个视频素材");
        }

        // 素材：首帧参考图（图生视频）与源视频引用（视频编辑）
        List<VideoGenerationRequest.VideoMedia> media = new ArrayList<>();
        JsonNode refImages = json.path("referenceImages");
        if (refImages.isArray()) {
            for (JsonNode item : refImages) {
                VideoGenerationRequest.VideoMedia frame = parseFirstFrame(item);
                if (frame == null) {
                    throw new IllegalArgumentException("referenceImages 中包含无效的图片，任务未创建");
                }
                var definition = config.getModels().getDefinitions().get(request.getModelName());
                if (definition != null && definition.getMediaAdapter() != null) {
                    var inputs = definition.getMediaAdapter().selected().getInputs();
                    String role = json.path("imageRole").asText(inputs.containsKey("firstFrame") ? "firstFrame" : "referenceImages");
                    if (!inputs.containsKey(role)) throw new IllegalArgumentException("所选模型不支持该图片素材角色");
                    frame.setKind(switch (role) {
                        case "firstFrame" -> VideoGenerationRequest.MediaKind.FIRST_FRAME;
                        case "lastFrame" -> VideoGenerationRequest.MediaKind.LAST_FRAME;
                        case "referenceImages" -> VideoGenerationRequest.MediaKind.REFERENCE_IMAGE;
                        default -> throw new IllegalArgumentException("图片素材角色无效");
                    });
                } else if (!videoData.isBlank()) frame.setKind(VideoGenerationRequest.MediaKind.REFERENCE_IMAGE);
                media.add(frame);
            }
        } else if (!refImages.isMissingNode() && !refImages.isNull()) {
            throw new IllegalArgumentException("referenceImages 必须是图片数组，任务未创建");
        }
        String referenceVideo = json.hasNonNull("referenceVideo")
                ? json.get("referenceVideo").asText("").trim() : "";
        if (!referenceVideo.isBlank()) {
            media.add(videoStore.readReference(referenceVideo));
        }
        if (!videoData.isBlank()) media.add(parseVideoData(videoData, videoMode));
        if (!media.isEmpty()) request.setMedia(media);

        String actor = security.currentUsername(exchange);
        VideoTaskRecord record = taskService.create(sessionId, actor, request);
        WebUtils.sendJson(exchange, 200, record.toApiJson(), corsOrigin);
    }

    static VideoGenerationRequest.VideoMedia parseVideoData(String value, String mode) {
        String prefix = "data:video/mp4;base64,";
        if (!value.startsWith(prefix)) throw new IllegalArgumentException("视频附件仅支持 MP4 格式");
        String encoded = value.substring(prefix.length());
        if (encoded.length() > ((10L * 1024 * 1024 + 2) / 3) * 4) throw new IllegalArgumentException("视频附件超过 10MB 限制");
        byte[] bytes;
        try { bytes = java.util.Base64.getDecoder().decode(encoded); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("视频附件编码无效"); }
        if (bytes.length > 10 * 1024 * 1024 || !GeneratedVideoStore.matchesVideoFormat(bytes, "video/mp4")) {
            throw new IllegalArgumentException("视频附件须为不超过 10MB 的有效 MP4 文件");
        }
        return VideoGenerationRequest.VideoMedia.image("reference".equals(mode)
                ? VideoGenerationRequest.MediaKind.REFERENCE_VIDEO : VideoGenerationRequest.MediaKind.VIDEO,
                "video/mp4", encoded);
    }

    /** 解析首帧参考图：data: URL 字符串，或 {mimeType, base64Data} 对象。 */
    private static VideoGenerationRequest.VideoMedia parseFirstFrame(JsonNode item) {
        if (item == null || item.isMissingNode() || item.isNull()) return null;
        if (item.isTextual()) {
            String value = item.asText();
            if (value.startsWith("data:")) {
                int comma = value.indexOf(',');
                if (comma > 5 && value.substring(5, comma).contains("base64")) {
                    String mime = value.substring(5, comma).split(";")[0];
                    return VideoGenerationRequest.VideoMedia.image(
                            VideoGenerationRequest.MediaKind.FIRST_FRAME, mime, value.substring(comma + 1));
                }
                return null;
            }
            return null;
        }
        if (item.isObject() && item.hasNonNull("base64Data")) {
            String mime = item.hasNonNull("mimeType") ? item.get("mimeType").asText() : "image/png";
            return VideoGenerationRequest.VideoMedia.image(
                    VideoGenerationRequest.MediaKind.FIRST_FRAME, mime,
                    item.get("base64Data").asText());
        }
        return null;
    }

    // ===== GET /api/video/tasks?sessionId=... =====

    private void handleList(HttpExchange exchange, String corsOrigin) throws IOException {
        String sessionId = queryParam(exchange, "sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("缺少 sessionId 参数"), corsOrigin);
            return;
        }
        if (!authorize(exchange, sessionId, corsOrigin)) return;
        List<VideoTaskRecord> active = registry.recoverableBySession(sessionId.trim());
        var tasks = WebUtils.MAPPER.createArrayNode();
        for (VideoTaskRecord record : active) {
            tasks.add(record.toApiJson());
        }
        var response = WebUtils.MAPPER.createObjectNode();
        response.put("success", true);
        response.set("tasks", tasks);
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    private static String queryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            if (key.equals(name)) {
                return eq < 0 ? "" : java.net.URLDecoder.decode(pair.substring(eq + 1),
                        StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    // ===== POST /api/video/tasks/{taskId}/cancel =====

    private void handleCancel(HttpExchange exchange, VideoTaskRecord record, String corsOrigin)
            throws IOException {
        VideoGenerationTaskService.CancelResult result = taskService.cancel(record);
        var json = WebUtils.MAPPER.createObjectNode();
        json.put("success", true);
        json.put("taskId", record.taskId());
        json.put("accepted", result.accepted());
        json.put("status", result.status());
        if (result.message() != null) json.put("message", result.message());
        WebUtils.sendJson(exchange, 200, json, corsOrigin);
    }

    private void handleRecover(HttpExchange exchange, VideoTaskRecord record, String corsOrigin)
            throws IOException {
        boolean accepted = taskService.recover(record);
        var json = WebUtils.MAPPER.createObjectNode();
        json.put("success", accepted);
        json.put("taskId", record.taskId());
        json.put("localTaskId", record.taskId());
        json.put("accepted", accepted);
        json.put("status", record.toApiJson().path("status").asText());
        if (!accepted) json.put("message", "任务没有可恢复的供应商任务 ID，或任务已完成");
        WebUtils.sendJson(exchange, accepted ? 202 : 409, json, corsOrigin);
    }

    // ===== GET /api/video/tasks/{taskId}/events =====

    private void handleEvents(HttpExchange exchange, VideoTaskRecord record, String corsOrigin)
            throws IOException {
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, WebUtils.CONTENT_TYPE_SSE);
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
        exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, corsOrigin);
        exchange.sendResponseHeaders(200, 0);
        BlockingQueue<VideoTaskEvent> inbox = new LinkedBlockingQueue<>();

        try (OutputStream os = exchange.getResponseBody()) {
            List<VideoTaskEvent> replay = record.subscribe(inbox::add);
            try {
                for (VideoTaskEvent event : replay) {
                    writeEvent(os, event);
                }
                long deadline = System.currentTimeMillis() + SSE_MAX_LIFETIME_SECONDS * 1000L;
                while (true) {
                    VideoTaskEvent event;
                    try {
                        event = inbox.poll(SSE_HEARTBEAT_SECONDS, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (event != null) {
                        writeEvent(os, event);
                    }
                    if (record.isTerminal()) {
                        VideoTaskEvent late;
                        while ((late = inbox.poll()) != null) {
                            writeEvent(os, late);
                        }
                        break;
                    }
                    if (event == null) {
                        os.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                    }
                    os.flush();
                    if (System.currentTimeMillis() > deadline) {
                        os.write(": lifetime-exceeded\n\n".getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        return;
                    }
                }
                writeDone(os);
            } catch (IOException disconnected) {
                // 客户端断开（刷新/关闭页面）不是取消：任务继续执行，重连后从回放恢复
            } finally {
                record.unsubscribe(inbox::add);
            }
        }
    }

    private static void writeEvent(OutputStream os, VideoTaskEvent event) throws IOException {
        String data = WebUtils.SSE_PREFIX + event.serialize() + WebUtils.SSE_SUFFIX;
        os.write(data.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private static void writeDone(OutputStream os) throws IOException {
        os.write(WebUtils.SSE_DONE.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    /** 与聊天/生图端点同一套写权限判定：团队模式下无权限直接 403。 */
    private boolean authorize(HttpExchange exchange, String sessionId, String corsOrigin)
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
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权访问该会话的视频任务"), corsOrigin);
            return false;
        }
        return true;
    }
}
