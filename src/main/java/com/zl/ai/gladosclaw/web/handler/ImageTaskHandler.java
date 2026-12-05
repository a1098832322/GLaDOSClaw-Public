package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.image.DirectImageModeService;
import com.zl.ai.gladosclaw.image.ImageGenerationTaskService;
import com.zl.ai.gladosclaw.image.ImageTaskEvent;
import com.zl.ai.gladosclaw.image.ImageTaskRecord;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 统一生图任务 API（需求 §8.2）：
 *
 * <pre>
 * POST /api/image/tasks                     创建任务（请求体与 /api/image/generate 一致）
 * GET  /api/image/tasks?sessionId=...       会话内未终态任务（浏览器刷新恢复，§7.3）
 * GET  /api/image/tasks/{taskId}            任务详情（幂等；脱敏投影）
 * POST /api/image/tasks/{taskId}/cancel     取消（返回实际处理结果，不伪造成功）
 * POST /api/image/tasks/{taskId}/confirm    确认费用未知的计划并开始执行（§8.4）
 * POST /api/image/tasks/{taskId}/retry-confirm  重试快照 / 确认后新建任务（§8.2）
 * GET  /api/image/tasks/{taskId}/events     SSE 事件流（回放 + 直播，只发 IMAGE_* 事件）
 * </pre>
 *
 * <p>事件流只发送结构化 {@code IMAGE_*} 事件，绝不转发供应商原始响应；
 * 断开连接不会取消任务（§12.2），前端重连后从事件回放恢复。</p>
 */
public class ImageTaskHandler {

    private static final int SSE_HEARTBEAT_SECONDS = 15;
    /** 单条事件流的最长寿命：超时后关闭，前端退回轮询任务详情。 */
    private static final int SSE_MAX_LIFETIME_SECONDS = 600;

    private final Config config;
    private final SecurityMiddleware security;
    private final DirectImageModeService imageModeService;
    private final ImageGenerationTaskService taskService;
    private final com.zl.ai.gladosclaw.image.ImageTaskRegistry registry;
    private final TeamSessionStore teamSessionStore;

    public ImageTaskHandler(Config config, SecurityMiddleware security,
                            DirectImageModeService imageModeService,
                            ImageGenerationTaskService taskService,
                            com.zl.ai.gladosclaw.image.ImageTaskRegistry registry,
                            TeamSessionStore teamSessionStore) {
        this.config = config;
        this.security = security;
        this.imageModeService = imageModeService;
        this.taskService = taskService;
        this.registry = registry;
        this.teamSessionStore = teamSessionStore;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String corsOrigin = config.getGateway().getCorsOrigin();
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        try {
            if (WebUtils.API_IMAGE_TASKS.equals(path)) {
                if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                    handleCreate(exchange, corsOrigin);
                } else if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                    handleList(exchange, corsOrigin);
                } else {
                    WebUtils.sendNotFound(exchange, corsOrigin);
                }
                return;
            }
            // 子路径：/api/image/tasks/{taskId}[/cancel|/events]
            String rest = path.substring(WebUtils.API_IMAGE_TASKS.length());
            if (rest.startsWith("/")) rest = rest.substring(1);
            String[] segments = rest.split("/");
            if (segments.length == 0 || segments[0].isBlank()) {
                WebUtils.sendNotFound(exchange, corsOrigin);
                return;
            }
            String taskId = segments[0];
            String action = segments.length > 1 ? segments[1] : "";
            ImageTaskRecord record = registry.get(taskId);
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
                case "recover" -> {
                    if (WebUtils.HTTP_METHOD_POST.equals(method)) WebUtils.sendJson(exchange, 200, taskService.recover(taskId).toApiJson(), corsOrigin);
                    else WebUtils.sendNotFound(exchange, corsOrigin);
                }
                case "cancel" -> {
                    if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                        handleCancel(exchange, record, corsOrigin);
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
                case "confirm" -> {
                    if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                        handleConfirm(exchange, record, corsOrigin);
                    } else {
                        WebUtils.sendNotFound(exchange, corsOrigin);
                    }
                }
                case "retry-confirm" -> {
                    if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                        handleRetryConfirm(exchange, record, corsOrigin);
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
                    "Image task API error", Map.of(
                            "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    // ===== POST /api/image/tasks =====

    private void handleCreate(HttpExchange exchange, String corsOrigin) throws IOException {
        if (imageModeService == null) {
            WebUtils.sendJson(exchange, 503,
                    WebUtils.errorJson("生图模式未启用（服务未初始化）"), corsOrigin);
            return;
        }
        // 任务式生图同样可能携带 Base64 参考图或遮罩，使用媒体任务专用上限。
        String body = WebUtils.readRequestBody(exchange, WebUtils.MAX_MEDIA_TASK_BODY_SIZE);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String sessionId = json.hasNonNull("sessionId") ? json.get("sessionId").asText("").trim() : "";
        if (sessionId.isEmpty()) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("任务式生图必须携带 sessionId（内联调用请使用 /api/image/generate）"),
                    corsOrigin);
            return;
        }
        if (!authorize(exchange, sessionId, corsOrigin)) return;

        DirectImageModeService.Request request = new DirectImageModeService.Request(
                sessionId,
                security.currentUsername(exchange),
                json.hasNonNull("mode") ? json.get("mode").asText("") : "",
                json.path("prompt").asText(null),
                json.hasNonNull("finalPrompt") ? json.get("finalPrompt").asText(null) : null,
                json.hasNonNull("promptOptimized") && json.get("promptOptimized").asBoolean(false),
                json.hasNonNull("model") ? json.get("model").asText(null) : null,
                json.hasNonNull("size") ? json.get("size").asText(null) : null,
                json.has("count") && json.get("count").isInt() ? json.get("count").asInt() : null,
                ImageGenerationHandler.parseReferenceImages(json.path("referenceImages")),
                ImageGenerationHandler.parseImageInput(json.path("mask")),
                json.hasNonNull("negativePrompt") ? json.get("negativePrompt").asText(null) : null,
                null, null, null, null, null,
                MediaRequestOptions.parse(json.path("options")));

        ImageTaskRecord record = taskService.create(request);
        WebUtils.sendJson(exchange, 200, record.toApiJson(), corsOrigin);
    }

    // ===== GET /api/image/tasks?sessionId=... =====

    private void handleList(HttpExchange exchange, String corsOrigin) throws IOException {
        String sessionId = queryParam(exchange, "sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("缺少 sessionId 参数"), corsOrigin);
            return;
        }
        if (!authorize(exchange, sessionId, corsOrigin)) return;
        List<ImageTaskRecord> active = registry.activeBySession(sessionId.trim());
        var tasks = WebUtils.MAPPER.createArrayNode();
        for (ImageTaskRecord record : active) {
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

    // ===== POST /api/image/tasks/{taskId}/cancel =====

    private void handleCancel(HttpExchange exchange, ImageTaskRecord record, String corsOrigin)
            throws IOException {
        ImageGenerationTaskService.CancelResult result = taskService.cancel(record);
        var json = WebUtils.MAPPER.createObjectNode();
        json.put("success", true);
        json.put("taskId", record.taskId());
        json.put("accepted", result.accepted());
        json.put("status", result.status());
        if (result.message() != null) json.put("message", result.message());
        // 任务级最终状态以事件流/详情查询为准：取消是协作式的，不接受伪造的"已取消"
        WebUtils.sendJson(exchange, 200, json, corsOrigin);
    }

    // ===== POST /api/image/tasks/{taskId}/confirm =====

    /**
     * 确认费用未知的计划并开始执行（需求 §8.4）。
     *
     * <p>请求体可选携带 {@code planHash}：与当前计划不一致（配置/参数已变）时拒绝，
     * 用户必须回到提交入口重来，避免「确认了 A 却执行 B」。</p>
     */
    private void handleConfirm(HttpExchange exchange, ImageTaskRecord record, String corsOrigin)
            throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = body == null || body.isBlank() ? WebUtils.MAPPER.createObjectNode()
                : WebUtils.MAPPER.readTree(body);
        String planHash = json.hasNonNull("planHash") ? json.get("planHash").asText(null) : null;
        ImageGenerationTaskService.ConfirmResult result =
                taskService.confirm(record, planHash, security.currentUsername(exchange));
        var response = WebUtils.MAPPER.createObjectNode();
        response.put("success", result.accepted());
        response.put("taskId", record.taskId());
        response.put("accepted", result.accepted());
        response.put("status", result.status());
        if (result.message() != null) response.put("message", result.message());
        if (result.planHash() != null) response.put("planHash", result.planHash());
        WebUtils.sendJson(exchange, result.accepted() ? 200 : 409, response, corsOrigin);
    }

    // ===== POST /api/image/tasks/{taskId}/retry-confirm =====

    /**
     * 重试的二次确认（需求 §8.2/§8.4）。
     *
     * <pre>
     * {"confirm": false}  仅取快照：返回将要执行的计划指纹与费用（未知则明确标未知），不创建任务
     * {"confirm": true}  创建全新任务（不复用旧供应商任务）并写授权审计
     * </pre>
     *
     * <p>已提交但结果未知（{@code status=UNKNOWN}）的任务重试会再次调用上游、可能重复计费，
     * 因此前端必须先展示快照再二次确认，服务端不提供「一键重试」捷径。</p>
     */
    private void handleRetryConfirm(HttpExchange exchange, ImageTaskRecord record, String corsOrigin)
            throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = body == null || body.isBlank() ? WebUtils.MAPPER.createObjectNode()
                : WebUtils.MAPPER.readTree(body);
        boolean confirm = json.path("confirm").asBoolean(false);
        ImageGenerationTaskService.RetryResult result = taskService.retryWithConfirmation(
                record, confirm, security.currentUsername(exchange));
        var response = WebUtils.MAPPER.createObjectNode();
        response.put("success", result.started());
        response.put("taskId", record.taskId());
        response.put("started", result.started());
        response.put("confirmationRequired", result.confirmationRequired());
        if (result.message() != null) response.put("message", result.message());
        if (result.planHash() != null) response.put("planHash", result.planHash());
        if (result.plan() != null) response.put("plan", result.plan());
        if (result.costDisplay() != null) response.put("cost", result.costDisplay());
        if (result.task() != null) response.set("task", result.task().toApiJson());
        WebUtils.sendJson(exchange, result.started() ? 200 : 409, response, corsOrigin);
    }

    // ===== GET /api/image/tasks/{taskId}/events =====

    private void handleEvents(HttpExchange exchange, ImageTaskRecord record, String corsOrigin)
            throws IOException {
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, WebUtils.CONTENT_TYPE_SSE);
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
        exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, corsOrigin);
        exchange.sendResponseHeaders(200, 0);
        BlockingQueue<ImageTaskEvent> inbox = new LinkedBlockingQueue<>();

        try (OutputStream os = exchange.getResponseBody()) {
            // 先订阅再回放（订阅在记录锁下完成，直播与回放不丢不重）
            List<ImageTaskEvent> replay = record.subscribe(inbox::add);
            try {
                for (ImageTaskEvent event : replay) {
                    writeEvent(os, event);
                }
                long deadline = System.currentTimeMillis() + SSE_MAX_LIFETIME_SECONDS * 1000L;
                while (true) {
                    ImageTaskEvent event;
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
                        // 终态：排空残余事件后正常结束（事件先于终态标记写入日志，可能有迟到项）
                        ImageTaskEvent late;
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

    private static void writeEvent(OutputStream os, ImageTaskEvent event) throws IOException {
        String data = WebUtils.SSE_PREFIX + event.serialize() + WebUtils.SSE_SUFFIX;
        os.write(data.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private static void writeDone(OutputStream os) throws IOException {
        os.write(WebUtils.SSE_DONE.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    /** 与生图/聊天端点同一套写权限判定：团队模式下无权限直接 403。 */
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
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权访问该会话的生图任务"), corsOrigin);
            return false;
        }
        return true;
    }
}
