package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.util.StringUtils;
import com.zl.ai.gladosclaw.web.AttachmentPolicy;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 处理聊天 API（/api/chat 和 /api/chat/stream）。
 */
public class ChatHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final AgentRuntime agentRuntime;
    private final SecurityMiddleware security;
    private final ChannelManager channelManager;
    private final ConcurrentHashMap<String, StreamSnapshot> streamSnapshots = new ConcurrentHashMap<>();
    private final Semaphore streamPermits;

    /**
     * 构造 ChatHandler，注入全局配置、Agent 循环执行器与安全中间件。
     */
    public ChatHandler(Config config, AgentRuntime agentRuntime, SecurityMiddleware security) {
        this(config, agentRuntime, security, null);
    }

    public ChatHandler(Config config, AgentRuntime agentRuntime, SecurityMiddleware security,
                       ChannelManager channelManager) {
        this.config = config;
        this.agentRuntime = agentRuntime;
        this.security = security;
        this.channelManager = channelManager;
        this.streamPermits = new Semaphore(config.getGateway().effectiveMaxConcurrentStreams(), true);
    }

    /**
     * 入口路由：预检通过后，分发到普通模式或流式应答接口。
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (WebUtils.API_CHAT.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleChatNormal(exchange);
            } else if (WebUtils.API_CHAT_STREAM.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleChatStreamWithAdmission(exchange, corsOrigin);
            } else if (WebUtils.API_CHAT_ABORT.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleChatAbort(exchange);
            } else if (WebUtils.API_CHAT_STATUS.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleChatStatus(exchange);
            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (Exception e) {
            WebUtils.internalError(exchange, logger, e, corsOrigin);
        }
    }

    /**
     * Do not allow long-lived SSE handlers to consume every HTTP worker.  This
     * is an admission limit rather than a queue: callers receive an explicit
     * retryable response instead of waiting until the server becomes unusable.
     */
    private void handleChatStreamWithAdmission(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!streamPermits.tryAcquire()) {
            exchange.getResponseHeaders().set("Retry-After", "5");
            WebUtils.sendJson(exchange, 503,
                    WebUtils.errorJson("当前流式请求较多，请稍后重试"), corsOrigin);
            return;
        }
        try {
            handleChatStream(exchange);
        } finally {
            streamPermits.release();
        }
    }

    /**
     * 处理中断请求：中断当前正在执行的 LLM 任务。
     */
    private void handleChatAbort(HttpExchange exchange) throws IOException {
        String corsOrigin = config.getGateway().getCorsOrigin();
        try {
            JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            String sessionId = json == null ? "" : json.path("sessionId").asText("");
            boolean aborted = sessionId.isBlank()
                    ? agentRuntime.abortCurrentTask()
                    : agentRuntime.abortTask(sessionId);
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("success", aborted);
            result.put("message", aborted ? "Abort signal sent" : "No active task to abort");
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        } catch (Exception e) {
            WebUtils.internalError(exchange, logger, e, corsOrigin);
        }
    }

    /**
     * 处理运行状态查询：返回指定 Web 会话是否仍有可恢复的流式任务。
     *
     * AgentRuntime 的运行标志是全局的，不能直接作为某个会话的运行状态，
     * 否则 A 会话生成时查询 B 会话也会被误判为运行中。
     */
    private void handleChatStatus(HttpExchange exchange) throws IOException {
        String corsOrigin = config.getGateway().getCorsOrigin();
        // This endpoint is polled while a response is being generated. Never allow an
        // intermediary or browser cache to serve an earlier snapshot.
        exchange.getResponseHeaders().set(WebUtils.HEADER_CACHE_CONTROL, "no-store, no-cache, must-revalidate");
        String sessionId = getQueryParam(exchange, "sessionId");
        StreamSnapshot snapshot = sessionId == null || sessionId.isBlank()
                ? null : streamSnapshots.get(sessionId);
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("running", snapshot != null);
        if (snapshot != null) {
            result.put("runningSessionId", sessionId);
            result.put("streamingSessionId", sessionId);
            result.put("streamingContent", snapshot.getContent());
            result.put("streamingUpdatedAt", snapshot.getUpdatedAt());
            result.put("streamingProgress", snapshot.getProgress());
            result.put("streamingProgressUpdatedAt", snapshot.getProgressUpdatedAt());
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /**
     * 处理普通聊天请求：解析 message/sessionId，同步调用 Agent 并返回完整响应。
     */
    private void handleChatNormal(HttpExchange exchange) throws IOException {
        String corsOrigin = config.getGateway().getCorsOrigin();
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String message = json.path("message").asText();
        String sessionId = json.path("sessionId").asText(WebUtils.DEFAULT_SESSION_ID);
        String outboundChannel = optionalText(json, "outboundChannel");
        String outboundChatId = optionalText(json, "outboundChatId");

        try {
            String response = agentRuntime.processDirect(message, sessionId);
            sendToExternalChannel(outboundChannel, outboundChatId, response);
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("response", response);
            result.put("sessionId", sessionId);
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        } catch (Exception e) {
            logger.error("Agent processing error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    /**
     * 处理流式聊天请求（SSE）：设置响应头并逐递将 Agent 输出推送到客户端。
     * 支持多模态内容，可以接收图片路径列表。
     */
    private void handleChatStream(HttpExchange exchange) throws IOException {
        String corsOrigin = config.getGateway().getCorsOrigin();
        String body;
        try {
            // P1-WEB-02：请求体总量上限 50MB（Content-Length 预检 + 累计读取兜底）
            body = WebUtils.readRequestBody(exchange, WebUtils.MAX_CHAT_BODY_SIZE);
        } catch (WebUtils.RequestBodyTooLargeException e) {
            WebUtils.sendPayloadTooLarge(exchange, corsOrigin);
            return;
        }
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String message = json.path("message").asText();
        String sessionId = json.path("sessionId").asText(WebUtils.DEFAULT_SESSION_ID);
        String outboundChannel = optionalText(json, "outboundChannel");
        String outboundChatId = optionalText(json, "outboundChatId");

        // 解析附件元数据。images 字段继续兼容旧客户端，attachments 字段保留原始文件名。
        List<AttachmentInfo> attachments = parseAttachments(json);
        List<String> images = attachments == null ? null
                : attachments.stream().map(AttachmentInfo::path).toList();

        // P1-WEB-03：校验并解析附件路径——仅接受白名单 data URI 或 uploads/ 下相对路径，
        // 拒绝任何绝对路径（盘符 / UNC / 以 / 开头），防止读取并外发服务端任意文件
        try {
            images = validateAndResolveAttachments(images);
        } catch (IOException e) {
            logger.warn("Attachment validation rejected", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }

        // 把原始文件名、上传路径和解析后的绝对路径明确放入用户上下文，
        // 文档由模型后续调用 skill/tool 读取，不让模型猜本轮上传的是哪个文件。
        message = appendAttachmentReferences(message, attachments, images);

        // 识图能力门控（配置即授权）：主模型是否支持多模态 + 是否配置了独立识图模型
        boolean mainModelSupportsVision = mainModelSupportsVision();
        boolean hasVision = hasVisionModel();
        logger.info("Vision capability check", Map.of(
                "hasImages", String.valueOf(images != null && !images.isEmpty()),
                "mainModel", config.getAgent().getModel() == null ? "unknown" : config.getAgent().getModel(),
                "mainModelSupportsVision", String.valueOf(mainModelSupportsVision),
                "hasVisionModel", String.valueOf(hasVision),
                "visionModel", config.getAgent().getVisionModel()
        ));

        boolean imagesRejected = false;
        if (images != null && !images.isEmpty()) {
            List<String> visualAttachments = images.stream()
                    .filter(this::isImageAttachment)
                    .toList();
            if (visualAttachments.isEmpty()) {
                // 文档由 LLMRequestBuilder 提取为文本，不需要视觉模型能力。
            } else if (mainModelSupportsVision) {
                // 主模型支持多模态：可直发原图；若显式配置了识图模型则优先描述，减少主模型多模态输入开销
                if (hasVision) {
                    String visionDesc = describeImagesWithVisionModel(visualAttachments, message, sessionId);
                    if (visionDesc != null && !visionDesc.isEmpty()) {
                        message = appendVisionDescription(message, visionDesc);
                        images = images.stream().filter(path -> !isImageAttachment(path)).toList();
                    }
                }
            } else if (hasVision) {
                // 主模型不支持多模态：必须经识图模型描述，禁止把原图直发给主模型
                String visionDesc = describeImagesWithVisionModel(visualAttachments, message, sessionId);
                if (visionDesc != null && !visionDesc.isEmpty()) {
                    message = appendVisionDescription(message, visionDesc);
                } else {
                    // 识图模型也识别失败：丢弃图片仅保留文本，并明确提示用户
                    message = appendVisionDescription(message, "[图片识别失败，图片已忽略]");
                }
                images = images.stream().filter(path -> !isImageAttachment(path)).toList();
            } else {
                // 主模型不支持多模态且未配置识图模型：拒绝图片输入，不向主模型发送原图
                imagesRejected = true;
            }
        }

        setupSSEHeaders(exchange);
        exchange.sendResponseHeaders(200, 0);

        OutputStream os = exchange.getResponseBody();
        long streamStartMs = System.currentTimeMillis();

        if (imagesRejected) {
            String notice = "⚠️ 当前主模型「" + config.getAgent().getModel() + "」不支持图片识别，且未配置识图模型。\n\n"
                    + "请前往「设置 → 模型」完成其一：\n"
                    + "1. 为主模型开启「支持多模态」；或\n"
                    + "2. 在「识图模型」下拉中选择一个支持多模态的模型。";
            try {
                writeSSEJson(os, StreamEvent.content(notice));
                writeSSEDone(os);
            } catch (IOException ignored) {
            } finally {
                try { os.close(); } catch (IOException ignored) {}
            }
            return;
        }

        logger.info("SSE stream started", Map.of("sessionId", sessionId,
                "messageLen", String.valueOf(message != null ? message.length() : 0)));
        try {
            streamAgentResponse(message, images, sessionId, outboundChannel, outboundChatId, os);
            long elapsed = System.currentTimeMillis() - streamStartMs;
            logger.info("SSE stream completed, sending [DONE]", Map.of(
                    "sessionId", sessionId, "elapsedMs", String.valueOf(elapsed)));
            writeSSEDone(os);
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - streamStartMs;
            if (isExpectedStreamTermination(e)) {
                logger.info("Chat stream terminated by client or cancellation", Map.of(
                        "sessionId", sessionId,
                        "elapsedMs", String.valueOf(elapsed)));
            } else {
                logger.error("Chat stream error (no [DONE] sent)", Map.of(
                        "sessionId", sessionId, "error", e.getMessage(),
                        "elapsedMs", String.valueOf(elapsed)));
                try { writeSSEError(os, "服务器内部错误"); } catch (IOException ignored) {}
            }
        } finally {
            try { os.close(); } catch (IOException ignored) {}
        }
    }
    
    /** 解析新客户端的附件对象，并兼容旧客户端的 images 字符串数组。 */
    private List<AttachmentInfo> parseAttachments(JsonNode json) {
        List<AttachmentInfo> attachments = new ArrayList<>();
        JsonNode attachmentsNode = json.path("attachments");
        if (attachmentsNode.isArray()) {
            for (JsonNode node : attachmentsNode) {
                String path = node.path("path").asText("");
                if (path.isBlank()) continue;
                String name = node.path("name").asText("");
                attachments.add(new AttachmentInfo(path, name.isBlank() ? fileNameOf(path) : name,
                        node.path("type").asText("")));
            }
        }
        if (!attachments.isEmpty()) return attachments;

        JsonNode imagesNode = json.path("images");
        if (imagesNode.isArray()) {
            for (JsonNode imgNode : imagesNode) {
                String imgPath = imgNode.asText();
                if (imgPath != null && !imgPath.isEmpty()) {
                    attachments.add(new AttachmentInfo(imgPath, fileNameOf(imgPath), ""));
                }
            }
        }
        if (!attachments.isEmpty()) {
            logger.info("收到图片请求", Map.of(
                    "attachment_count", attachments.size()));
        }
        return attachments.isEmpty() ? null : attachments;
    }

    private String appendAttachmentReferences(String message, List<AttachmentInfo> attachments,
                                              List<String> resolvedPaths) {
        if (attachments == null || attachments.isEmpty()) return message;
        StringBuilder result = new StringBuilder(message == null ? "" : message);
        result.append("\n\n[本轮上传附件]\n");
        for (int i = 0; i < attachments.size(); i++) {
            AttachmentInfo attachment = attachments.get(i);
            String resolved = resolvedPaths != null && i < resolvedPaths.size()
                    ? resolvedPaths.get(i) : attachment.path();
            result.append("- 原始文件名: ").append(attachment.name()).append('\n')
                    .append("  上传路径: ").append(attachment.path()).append('\n')
                    .append("  可访问路径: ").append(resolved).append('\n');
        }
        return result.toString();
    }

    private String fileNameOf(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private record AttachmentInfo(String path, String name, String type) {}

    /** 内联 data:image URI 最大字节数（10MB） */
    private static final long MAX_DATA_URI_BYTES = 10L * 1024 * 1024;

    /**
     * 校验并解析附件路径（P1-WEB-03）。
     *
     * <p>仅接受两类：</p>
     * <ul>
     *   <li>白名单内的 {@code data:} URI —— 支持图片和文档，限制大小；</li>
     *   <li>{@code uploads/} 下的相对路径 —— 校验扩展名白名单、文件存在、toRealPath 后
     *       确认仍位于 uploads 根目录内，解析为绝对路径后交给 Provider。</li>
     * </ul>
     *
     * <p>拒绝一切绝对路径（盘符、UNC、以 / 开头、包含反斜杠）与路径穿越，防止读取并外发任意本地文件。</p>
     */
    private List<String> validateAndResolveAttachments(List<String> images) throws IOException {
        if (images == null || images.isEmpty()) {
            return images;
        }
        String workspace = config.getWorkspacePath();
        List<String> out = new ArrayList<>();
        for (String p : images) {
            if (p == null || p.isBlank()) {
                continue;
            }
            String trimmed = p.trim();
            if (trimmed.startsWith("data:")) {
                // 内联附件：允许图片和文档 MIME，且限制大小
                int comma = trimmed.indexOf(',');
                String header = comma > 5 ? trimmed.substring(5, comma) : "";
                String mimeType = header.split(";", 2)[0];
                if (!AttachmentPolicy.isAllowedMimeType(mimeType)) {
                    throw new IOException("不支持的附件类型: " + mimeType);
                }
                if (trimmed.length() * 3L / 4 > MAX_DATA_URI_BYTES) {
                    throw new IOException("内联附件超过大小限制 (10MB)");
                }
                out.add(trimmed);
                continue;
            }
            // 拒绝绝对路径与异常形式
            if (trimmed.startsWith("/") || trimmed.startsWith("\\")
                    || trimmed.contains("\\") || trimmed.matches("^[a-zA-Z]:.*")) {
                throw new IOException("附件路径必须为 uploads/ 下的相对路径，不接受绝对路径");
            }
            if (trimmed.contains("..")) {
                throw new IOException("附件路径不允许包含 '..'");
            }
            // 必须位于 uploads/ 前缀下
            if (!trimmed.startsWith("uploads/")) {
                throw new IOException("附件必须位于 uploads/ 目录下");
            }
            // 扩展名白名单
            String ext = extOf(trimmed);
            if (!AttachmentPolicy.isAllowedExtension(ext)) {
                throw new IOException("不支持的附件类型: " + ext);
            }
            // 解析真实路径并复核 uploads 根目录包含关系（防符号链接逃逸）
            Path uploadsRoot = java.nio.file.Paths.get(workspace, "uploads").toAbsolutePath().normalize();
            Path abs = java.nio.file.Paths.get(workspace, trimmed).toAbsolutePath().normalize();
            if (!abs.startsWith(uploadsRoot)) {
                throw new IOException("附件必须位于 uploads/ 目录下");
            }
            if (!java.nio.file.Files.exists(abs)) {
                throw new IOException("附件文件不存在: " + trimmed);
            }
            Path realRoot = uploadsRoot.toRealPath();
            Path real = abs.toRealPath();
            if (!real.startsWith(realRoot)) {
                throw new IOException("附件位于 uploads 目录之外，已拒绝");
            }
            out.add(real.toString());
        }
        return out.isEmpty() ? null : out;
    }

    private boolean isImageAttachment(String path) {
        if (path == null) return false;
        if (path.startsWith("data:")) {
            int comma = path.indexOf(',');
            String header = comma > 5 ? path.substring(5, comma) : "";
            return header.toLowerCase().startsWith("image/");
        }
        return AttachmentPolicy.isImageExtension(path);
    }

    private static String extOf(String path) {
        int dot = path.lastIndexOf('.');
        if (dot < 0 || dot == path.length() - 1) {
            return "";
        }
        return path.substring(dot + 1).toLowerCase();
    }

    /**
     * 设置 SSE 必要的响应头（Content-Type、Cache-Control、Connection、CORS）。
     */
    private void setupSSEHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, WebUtils.CONTENT_TYPE_SSE);
        exchange.getResponseHeaders().set(WebUtils.HEADER_CACHE_CONTROL, WebUtils.HEADER_NO_CACHE);
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONNECTION, WebUtils.HEADER_KEEP_ALIVE);
        exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, config.getGateway().getCorsOrigin());
    }

    /**
     * 调用 AgentRuntime 流式接口，将每个事件序列化为 JSON 后写入 SSE 流。
     * 使用 EnhancedStreamCallback 接收结构化事件（工具调用、子代理、普通内容等），
     * 前端通过 JSON 中的 type 字段区分事件类型并渲染不同 UI 组件。
     */
    private void streamAgentResponse(String message, List<String> images, String sessionId,
                                     String outboundChannel, String outboundChatId, OutputStream os)
            throws Exception {
        // 客户端断开后置位：后续事件静默丢弃，但 agent 继续生成并持久化完整回复。
        // 这样页面刷新/菜单切换导致的 SSE 断开不会中断生成、也不会丢失已生成内容，
        // 前端在刷新后轮询到任务完成会自动 loadChatHistory() 拉取完整回复。
        AtomicBoolean socketDead = new AtomicBoolean(false);
        StreamSnapshot snapshot = new StreamSnapshot();
        streamSnapshots.put(sessionId, snapshot);
        LLMProvider.EnhancedStreamCallback enhancedCallback = event -> {
            snapshot.record(event);
            if (socketDead.get()) {
                return; // 客户端已断开：静默丢弃，不再写死连接
            }
            try {
                writeSSEJson(os, event);
            } catch (IOException e) {
                socketDead.set(true);
                logger.warn("SSE write failed (client disconnected), continuing generation to persist full reply", Map.of(
                        "sessionId", sessionId,
                        "eventType", event != null ? event.getType() : "null"));
            }
        };

        try {
            String response = agentRuntime.processDirectStream(message, images, sessionId, enhancedCallback);
            sendToExternalChannel(outboundChannel, outboundChatId, response);
            logger.debug("Agent stream callback finished normally", Map.of("sessionId", sessionId));
        } catch (Exception e) {
            // SSE 写入异常已在回调内静默处理（不会中断生成）；
            // 到达这里的是 agent 本身抛出的异常，保留堆栈以便定位根因。
            if (isExpectedStreamTermination(e)) {
                logger.info("Agent stream cancelled", Map.of("sessionId", sessionId));
                throw e;
            }
            String diagnostic = streamFailureDiagnostic(e);
            logger.error("Agent stream processing error", Map.of(
                    "sessionId", sessionId,
                    "errorType", e.getClass().getSimpleName(),
                    "reason", diagnostic), e);
            try {
                writeSSEJson(os, StreamEvent.content("错误: " + diagnostic));
            } catch (IOException ignored) {}
        } finally {
            // AgentRuntime has persisted its final response before this method returns.
            streamSnapshots.remove(sessionId, snapshot);
        }
    }

    private void sendToExternalChannel(String channel, String chatId, String response) throws Exception {
        if (channel == null || channel.isBlank()) return;
        if (channelManager == null) throw new IllegalStateException("通道发送服务未初始化");
        if (chatId == null || chatId.isBlank()) {
            throw new IllegalArgumentException("发送到外部通道时必须指定目标会话");
        }
        channelManager.sendToChannel(channel, chatId, response == null ? "" : response);
    }

    private static String optionalText(JsonNode json, String field) {
        String value = json.path(field).asText("");
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * 用户点击停止、刷新页面或关闭聊天连接都可能让流提前结束。
     * 这些情况不应被记录成 LLM 服务故障，也不应继续向已断开的 SSE 连接写错误。
     */
    private boolean isExpectedStreamTermination(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof CancellationException) return true;
            if (current instanceof com.zl.ai.gladosclaw.providers.LLMException llm
                    && "LLM_CANCELLED".equals(llm.getErrorCode())) {
                return true;
            }
            if (current instanceof IOException && isClientDisconnectMessage(current.getMessage())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean isClientDisconnectMessage(String message) {
        if (message == null) return false;
        String normalized = message.toLowerCase(java.util.Locale.ROOT);
        return normalized.contains("broken pipe")
                || normalized.contains("connection reset")
                || normalized.contains("stream closed")
                || normalized.equals("canceled");
    }

    private String streamFailureDiagnostic(Exception error) {
        if (error instanceof UnsupportedOperationException) {
            return "对话上下文写入失败（内部消息列表不可修改），本次生成已停止。请重新发送消息。";
        }
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return "AI 流式处理失败（" + error.getClass().getSimpleName() + "），请重试。";
        }
        return "AI 流式处理失败：" + StringUtils.truncate(message, 300);
    }

    private static String getQueryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) return null;
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0 && name.equals(URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8))) {
                return URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static final class StreamSnapshot {
        private final StringBuilder content = new StringBuilder();
        private long updatedAt = System.currentTimeMillis();
        private String progress = "AI 正在准备回复";
        private long progressUpdatedAt = updatedAt;

        synchronized void record(StreamEvent event) {
            if (event == null || event.getType() == null) return;
            if (event.getType() == StreamEvent.EventType.CONTENT) {
                String chunk = event.getContent();
                if (chunk != null && !chunk.isEmpty()) {
                    content.append(chunk);
                    updateProgress("AI 正在生成回复");
                }
                return;
            }

            String eventProgress = switch (event.getType()) {
                case TOOL_START -> "正在调用工具：" + nonBlank(event.getContent(), "未知工具");
                case TOOL_END -> Boolean.TRUE.equals(event.getMeta("success"))
                        ? "工具调用已完成" : "工具调用未成功，正在继续处理";
                case SUBAGENT_START -> "正在启动子任务：" + nonBlank(event.getMeta("label"), "子代理");
                case SUBAGENT_CONTENT -> "子任务正在处理";
                case SUBAGENT_END -> Boolean.TRUE.equals(event.getMeta("success"))
                        ? "子任务已完成" : "子任务已结束，正在继续处理";
                case COLLABORATE_START -> "正在启动协作分析";
                case COLLABORATE_AGENT, COLLABORATE_AGENT_CHUNK -> "协作分析进行中";
                case COLLABORATE_ROUND -> "正在进行协作分析";
                case COLLABORATE_END -> "协作分析已完成，正在整理回复";
                case THINKING -> "AI 正在分析任务";
                case TOKEN_USAGE -> "正在整理回复";
                case CONTENT -> null;
            };
            if (eventProgress != null) updateProgress(eventProgress);
        }

        private void updateProgress(String value) {
            progress = value;
            updatedAt = System.currentTimeMillis();
            progressUpdatedAt = updatedAt;
        }

        private static String nonBlank(String value, String fallback) {
            return value == null || value.isBlank() ? fallback : StringUtils.truncate(value, 80);
        }

        synchronized String getContent() {
            return content.toString();
        }

        synchronized long getUpdatedAt() {
            return updatedAt;
        }

        synchronized String getProgress() {
            return progress;
        }

        synchronized long getProgressUpdatedAt() {
            return progressUpdatedAt;
        }
    }

    /**
     * 将 StreamEvent 序列化为单行 JSON 后包装为 SSE data 事件并刷入输出流。
     * toJson() 输出紧凑单行 JSON，不含真实换行符，无需做换行替换，
     * 保证前端能直接 JSON.parse 整行 data 字段。
     */
    private void writeSSEJson(OutputStream os, StreamEvent event) throws IOException {
        String json = event.toJson();
        // 确保 JSON 是单行（移除任何真实换行符，防止 SSE 协议解析错误）
        String singleLineJson = json.replace("\n", "\\n").replace("\r", "\\r");
        String sseData = WebUtils.SSE_PREFIX + singleLineJson + WebUtils.SSE_SUFFIX;
        os.write(sseData.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    /**
     * 将单个文本块包装为 CONTENT 类型的 JSON SSE 事件并刷入输出流。
     * 保留此方法供内部降级使用。
     */
    private void writeSSEData(OutputStream os, String content) throws IOException {
        writeSSEJson(os, StreamEvent.content(content));
    }

    /**
     * 向客户端发送 [DONE] 信号，标志流式输出结束。
     */
    private void writeSSEDone(OutputStream os) throws IOException {
        os.write(WebUtils.SSE_DONE.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    /**
     * 向客户端发送错误事件，内容为错误信息的转义字符串。
     */
    private void writeSSEError(OutputStream os, String errorMessage) throws IOException {
        String errorData = WebUtils.SSE_ERROR_PREFIX + escapeSSE(errorMessage) + WebUtils.SSE_SUFFIX;
        os.write(errorData.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    /**
     * 将内容中的换行符替换为 SSE 安全的占位符，防止协议解析错误。
     */
    private String escapeSSE(String content) {
        if (content == null) return "";
        return content.replace("\n", WebUtils.SSE_NEWLINE_REPLACEMENT);
    }

    /** 是否配置了识图模型 */
    private boolean hasVisionModel() {
        String vm = config.getAgent().getVisionModel();
        return vm != null && !vm.isBlank();
    }

    /** 当前主模型是否支持多模态（由 ModelsConfig 的 supportsVision 决定） */
    private boolean mainModelSupportsVision() {
        String modelName = config.getAgent().getModel();
        if (modelName == null || modelName.isBlank()) {
            return false;
        }
        var def = config.getModels().getDefinitions().get(modelName);
        return def != null && def.isSupportsVision();
    }

    /** 将识图模型的描述追加到用户消息（保留原文），供不支持多模态的主模型理解图片内容 */
    private String appendVisionDescription(String message, String visionDesc) {
        if (visionDesc == null || visionDesc.isEmpty()) {
            return message;
        }
        return (message != null && !message.isEmpty())
                ? message + "\n\n[图片内容描述]\n" + visionDesc
                : "[图片内容描述]\n" + visionDesc;
    }

    /**
     * 用识图模型描述图片内容。
     * 使用当前 provider 的凭证 + visionModel 名称，同步调用非流式接口。
     */
    private String describeImagesWithVisionModel(List<String> images, String userMessage, String sessionId) {
        try {
            var provider = agentRuntime.getProvider();
            if (provider == null) return null;

            String visionModel = config.getAgent().getVisionModel();
            // 若识图模型和主模型不同 provider，记录日志（降级使用主 provider）
            String prompt = userMessage != null && !userMessage.isEmpty()
                    ? "请详细描述这张图片的内容，用于辅助回答以下问题：" + userMessage
                    : "请详细描述这张图片的内容。";

            List<com.zl.ai.gladosclaw.providers.Message> msgs = new java.util.ArrayList<>();
            msgs.add(com.zl.ai.gladosclaw.providers.Message.user(prompt, images));

            var response = provider.chat(msgs, null, visionModel, java.util.Map.of());
            if (response != null && response.getContent() != null) {
                logger.info("Vision model described images", Map.of(
                        "sessionId", sessionId,
                        "model", visionModel,
                        "descLen", String.valueOf(response.getContent().length())
                ));
                return response.getContent();
            }
        } catch (Exception e) {
            logger.warn("Vision model description failed, falling back to direct send", Map.of(
                    "sessionId", sessionId,
                    "error", e.getMessage()
            ));
        }
        return null;
    }
}
