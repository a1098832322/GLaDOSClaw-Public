package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.agent.ModelSelection;
import com.zl.ai.gladosclaw.agent.ReasoningSelection;
import com.zl.ai.gladosclaw.agent.SecuritySelection;
import com.zl.ai.gladosclaw.agent.TurnRegistry;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMFailureMessages;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.util.StringUtils;
import com.zl.ai.gladosclaw.web.AttachmentPolicy;
import com.zl.ai.gladosclaw.web.ConversationWorkspaceResolver;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.tools.SpawnTool;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
    private final TeamSessionStore teamSessionStore;
    private final com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore ownership;
    private final ConcurrentHashMap<String, StreamSnapshot> streamSnapshots = new ConcurrentHashMap<>();
    /** 已接收重试或续写的会话：按会话拒绝并发恢复请求。 */
    private final ConcurrentHashMap<String, Boolean> continuationsInFlight = new ConcurrentHashMap<>();
    private final Semaphore streamPermits;

    /**
     * 构造 ChatHandler，注入全局配置、Agent 循环执行器与安全中间件。
     */
    public ChatHandler(Config config, AgentRuntime agentRuntime, SecurityMiddleware security) {
        this(config, agentRuntime, security, null);
    }

    public ChatHandler(Config config, AgentRuntime agentRuntime, SecurityMiddleware security,
                       ChannelManager channelManager) {
        this(config, agentRuntime, security, channelManager, null);
    }

    public ChatHandler(Config config, AgentRuntime agentRuntime, SecurityMiddleware security,
                       ChannelManager channelManager, TeamSessionStore teamSessionStore) {
        this(config, agentRuntime, security, channelManager, teamSessionStore,
                new com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore(config.getWorkspacePath()));
    }

    /**
     * 完整构造：注入共享的附件归属登记（N-02）。生产路径由 WebConsoleServer
     * 注入与 UploadHandler/FilesHandler 共用的同一实例。
     */
    public ChatHandler(Config config, AgentRuntime agentRuntime, SecurityMiddleware security,
                       ChannelManager channelManager, TeamSessionStore teamSessionStore,
                       com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore ownership) {
        this.config = config;
        this.agentRuntime = agentRuntime;
        this.security = security;
        this.channelManager = channelManager;
        this.teamSessionStore = teamSessionStore;
        this.ownership = ownership;
        this.streamPermits = new Semaphore(config.getGateway().effectiveMaxConcurrentStreams(), true);
    }

    /**
     * 共享的流式/上游并发额度（需求 §7.5）。暴露给同样打上游的旁路端点
     * （如 Prompt 优化）复用同一上限，避免旁路绕过聊天链路的准入控制。
     */
    public Semaphore getStreamPermits() {
        return streamPermits;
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
            } else if ((WebUtils.API_CHAT_CONTINUE.equals(path) || "/api/chat/retry".equals(path)) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleChatContinueWithAdmission(exchange, corsOrigin);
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
     * "继续生成"的准入控制：与普通流式请求共用全局并发上限（需求 §7.5）。
     */
    private void handleChatContinueWithAdmission(HttpExchange exchange, String corsOrigin)
            throws IOException {
        if (!streamPermits.tryAcquire()) {
            exchange.getResponseHeaders().set("Retry-After", "5");
            WebUtils.sendJson(exchange, 503,
                    WebUtils.errorJson("当前流式请求较多，请稍后重试"), corsOrigin);
            return;
        }
        try {
            handleChatContinue(exchange, corsOrigin);
        } finally {
            streamPermits.release();
        }
    }

    /**
     * 处理"继续生成"（需求 §7.5）：把中断的部分回复接着写完。
     *
     * <p>执行前校验（属于本会话、未被新用户消息覆盖、没有未处理的工具调用、
     * 同一会话没有正在运行的生成任务、同一部分消息没有并发续写），校验失败返回
     * 明确的可操作错误；成功后以 SSE 流式返回续写内容，服务端把结果追加到原
     * assistant 消息上，不产生第二条消息。</p>
     */
    private void handleChatContinue(HttpExchange exchange, String corsOrigin) throws IOException {
        JsonNode json;
        try {
            json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        } catch (Exception e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("请求体不是合法 JSON"), corsOrigin);
            return;
        }
        boolean retry = "/api/chat/retry".equals(exchange.getRequestURI().getPath());
        String sessionId = json == null ? "" : json.path("sessionId").asText("");
        String partialMessageId = json == null ? "" : json.path(retry ? "messageId" : "partialMessageId").asText("");
        String partialContentHash = json == null || !json.hasNonNull("partialContentHash")
                ? null : json.path("partialContentHash").asText("");
        if (sessionId.isBlank() || partialMessageId.isBlank()) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson(retry ? "sessionId 与 messageId 均不能为空" : "sessionId 与 partialMessageId 均不能为空"), corsOrigin);
            return;
        }
        if (!authorizeSession(exchange, sessionId, true, corsOrigin)) return;
        if (!checkExpertIdentity(exchange, sessionId, corsOrigin)) return;

        ReasoningSelection reasoningSelection;
        SecuritySelection securitySelection;
        ModelSelection modelSelection;
        try {
            reasoningSelection = ReasoningSelection.fromJson(json);
            securitySelection = SecuritySelection.fromJson(json);
            modelSelection = ModelSelection.fromJson(json);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }
        // FR-09.4：聊天请求点名生图模型不再有任何效果，明确拒绝而不是静默忽略，
        // 避免"看起来像生图模式"的错觉；生图请在输入框切换到「AI 生图」模式。
        if (modelSelection != null && modelSelection.imageModel() != null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(
                    "聊天请求不接受生图模型选择（imageModel）：请切换到「AI 生图」模式生成图片"),
                    corsOrigin);
            return;
        }

        // 同一会话不允许并发重试或续写：第二次请求直接拒绝。
        String recoveryKey = sessionId;
        if (continuationsInFlight.putIfAbsent(recoveryKey, Boolean.TRUE) != null) {
            WebUtils.sendJson(exchange, 409,
                    WebUtils.errorJson("该会话正在重试或续写，请勿重复提交"), corsOrigin);
            return;
        }
        try {
            // 会话已有生成任务时不得并发继续（需求 §7.5）
            if (agentRuntime.isTaskRunning(sessionId)) {
                WebUtils.sendJson(exchange, 409,
                        WebUtils.errorJson("该会话正在生成中，请先停止或等待完成后再继续"), corsOrigin);
                return;
            }
            try {
                if (retry) agentRuntime.validateRetry(sessionId, partialMessageId);
                else agentRuntime.validateContinuation(sessionId, partialMessageId, partialContentHash);
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            } catch (IllegalStateException e) {
                WebUtils.sendJson(exchange, 409, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            }

            setupSSEHeaders(exchange);
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                try {
                    streamAgentResponse(null, List.of(), List.of(), sessionId, null, null,
                            security.currentUsername(exchange), reasoningSelection, securitySelection,
                            modelSelection, partialMessageId, null, null, os, retry);
                    writeSSEDone(os);
                } catch (Exception e) {
                    logger.error("Chat continue failed", Map.of(
                            "sessionId", sessionId, "error", String.valueOf(e.getMessage())));
                    writeSSEError(os, "继续生成失败，请稍后重试");
                }
            }
        } finally {
            continuationsInFlight.remove(recoveryKey);
        }
    }

    /**
     * 处理中断请求：中断当前正在执行的 LLM 任务。
     */
    private void handleChatAbort(HttpExchange exchange) throws IOException {        String corsOrigin = config.getGateway().getCorsOrigin();
        try {
            JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            String sessionId = json == null ? "" : json.path("sessionId").asText("");
            String turnId = json == null ? "" : json.path("turnId").asText("");
            if (!sessionId.isBlank()) {
                if (!authorizeSession(exchange, sessionId, true, corsOrigin)) return;
                if (!turnId.isBlank()) {
                    TurnRegistry.TurnSnapshot current = agentRuntime.getTurnRegistry() == null
                            ? null : agentRuntime.getTurnRegistry().current(sessionId);
                    if (current == null || !turnId.equals(current.turnId())) {
                        WebUtils.sendJson(exchange, 409, WebUtils.errorJson("当前轮次已变化，拒绝取消旧任务"), corsOrigin);
                        return;
                    }
                }
            }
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
        if (sessionId == null || sessionId.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("sessionId 不能为空"), corsOrigin);
            return;
        }
        if (!authorizeSession(exchange, sessionId, false, corsOrigin)) return;
        var turn = agentRuntime.getTurnRegistry() == null ? null : agentRuntime.getTurnRegistry().current(sessionId);
        result.put("running", snapshot != null || agentRuntime.isTaskRunning(sessionId));
        if (turn != null) {
            result.put("turnId", turn.turnId());
            result.put("state", turn.state());
            result.put("startedAt", turn.startedAt());
        }
        if (snapshot != null) {
            result.put("runningSessionId", sessionId);
            result.put("streamingSessionId", sessionId);
            result.put("streamingContent", snapshot.getContent());
            result.put("streamingUpdatedAt", snapshot.getUpdatedAt());
            result.put("streamingProgress", snapshot.getProgress());
            result.put("streamingProgressUpdatedAt", snapshot.getProgressUpdatedAt());
            result.put("petActivity", snapshot.getPetActivity());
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
        ReasoningSelection reasoningSelection;
        SecuritySelection securitySelection;
        ModelSelection modelSelection;
        try {
            reasoningSelection = ReasoningSelection.fromJson(json);
            securitySelection = SecuritySelection.fromJson(json);
            modelSelection = ModelSelection.fromJson(json);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }
        // FR-09.4：聊天请求点名生图模型不再有任何效果，明确拒绝而不是静默忽略，
        // 避免"看起来像生图模式"的错觉；生图请在输入框切换到「AI 生图」模式。
        if (modelSelection != null && modelSelection.imageModel() != null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(
                    "聊天请求不接受生图模型选择（imageModel）：请切换到「AI 生图」模式生成图片"),
                    corsOrigin);
            return;
        }
        if (!authorizeSession(exchange, sessionId, true, corsOrigin)) return;
        if (!checkExpertIdentity(exchange, sessionId, corsOrigin)) return;
        String outboundChannel = optionalText(json, "outboundChannel");
        String outboundChatId = optionalText(json, "outboundChatId");
        String actor = security.currentUsername(exchange);
        setSubagentOwner(actor, sessionId);
        message = resolveWorkspaceMentions(message, sessionId);

        try {
            String response = agentRuntime.processDirect(message, sessionId, actor, reasoningSelection,
                    securitySelection, modelSelection);
            sendToExternalChannel(outboundChannel, outboundChatId, response);
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("response", response);
            result.put("sessionId", sessionId);
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        } catch (com.zl.ai.gladosclaw.multiagent.ExpertIdentityService.ExpertUnavailableException e) {
            // 专家在预检之后、执行之前失效：与流式路径同一处理，返回 409 而不是 500
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson(e.getMessage()), corsOrigin);
        } catch (Exception e) {
            logger.error("Agent processing error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        } finally {
            clearSubagentOwner(sessionId);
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
        ReasoningSelection reasoningSelection;
        SecuritySelection securitySelection;
        ModelSelection modelSelection;
        try {
            reasoningSelection = ReasoningSelection.fromJson(json);
            securitySelection = SecuritySelection.fromJson(json);
            modelSelection = ModelSelection.fromJson(json);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }
        // FR-09.4：聊天请求点名生图模型不再有任何效果，明确拒绝而不是静默忽略，
        // 避免"看起来像生图模式"的错觉；生图请在输入框切换到「AI 生图」模式。
        if (modelSelection != null && modelSelection.imageModel() != null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(
                    "聊天请求不接受生图模型选择（imageModel）：请切换到「AI 生图」模式生成图片"),
                    corsOrigin);
            return;
        }
        if (!authorizeSession(exchange, sessionId, true, corsOrigin)) return;
        if (!checkExpertIdentity(exchange, sessionId, corsOrigin)) return;
        String outboundChannel = optionalText(json, "outboundChannel");
        String outboundChatId = optionalText(json, "outboundChatId");
        // PPO-06：解析「优化→确认→发送」元数据。仅用户确认过优化文案后前端才携带；
        // 未携带时保持 null/false，普通聊天行为完全不变。
        String promptOriginal = json.hasNonNull("promptOriginal")
                ? json.get("promptOriginal").asText(null) : null;
        boolean promptOptimized = json.path("promptOptimized").asBoolean(false);

        // 解析附件元数据。images 字段继续兼容旧客户端，attachments 字段保留原始文件名。
        List<AttachmentInfo> attachments = parseAttachments(json);
        List<String> images = attachments == null ? null
                : attachments.stream().map(AttachmentInfo::path).toList();

        // P1-WEB-03：校验并解析附件路径——仅接受白名单 data URI 或 uploads/ 下相对路径，
        // 拒绝任何绝对路径（盘符 / UNC / 以 / 开头），防止读取并外发服务端任意文件
        try {
            images = validateAndResolveAttachments(images, security.currentUsername(exchange));
        } catch (IOException e) {
            logger.warn("Attachment validation rejected", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }

        // 保留原始附件路径用于会话历史展示：下方识图门控会用识图描述替换发送给模型的
        // 原图（并从 images 中移除图片路径），但历史缩略图/附件卡片仍需这些原始路径，
        // 否则刷新后图片会丢失、只剩"图片内容描述"文本。
        List<String> displayImages = images;

        // 把原始文件名、上传路径和解析后的绝对路径明确放入用户上下文，
        // 文档由模型后续调用 skill/tool 读取，不让模型猜本轮上传的是哪个文件。
        message = appendAttachmentReferences(message, attachments, images);

        // 解析 @ 工作空间文件引用（desktop 输入框 @ 提及），让 Agent 直接读取工作空间内文件。
        message = resolveWorkspaceMentions(message, sessionId);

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
        setSubagentOwner(security.currentUsername(exchange), sessionId);
        try {
            streamAgentResponse(message, images, displayImages, sessionId, outboundChannel, outboundChatId,
                    security.currentUsername(exchange), reasoningSelection, securitySelection,
                    modelSelection, promptOriginal, promptOptimized, os);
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
            clearSubagentOwner(sessionId);
            try { os.close(); } catch (IOException ignored) {}
        }
    }

    private void setSubagentOwner(String actor, String sessionId) {
        if (agentRuntime == null) return;
        agentRuntime.getToolRegistry().get("spawn").ifPresent(tool -> {
            if (tool instanceof SpawnTool spawnTool) {
                spawnTool.setOwnerActor(actor);
                spawnTool.setOwnerForSession(sessionId, actor);
            }
        });
    }

    private void clearSubagentOwner(String sessionId) {
        if (agentRuntime == null) return;
        agentRuntime.getToolRegistry().get("spawn").ifPresent(tool -> {
            if (tool instanceof SpawnTool spawnTool) {
                spawnTool.clearOwnerActor();
                spawnTool.clearOwnerForSession(sessionId);
            }
        });
    }

    private boolean authorizeSession(HttpExchange exchange, String sessionId, boolean write, String corsOrigin)
            throws IOException {
        if (teamSessionStore == null || !config.getTeam().isEnabled()) return true;
        String user = security.currentUsername(exchange);
        if (user.isBlank()) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("团队身份不可用"), corsOrigin);
            return false;
        }
        if (!(write ? teamSessionStore.canWrite(sessionId, user, config.getTeam())
                : teamSessionStore.canView(sessionId, user, config.getTeam()))) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权访问该会话"), corsOrigin);
            return false;
        }
        teamSessionStore.ensure(sessionId, user);
        teamSessionStore.recordPrompter(sessionId, user);
        return true;
    }

    /**
     * 专家身份预检（需求 §5.6/§14）：会话绑定的专家失效时明确报错，
     * 不静默降级到普通助手，也不把失效专家 prompt 当普通 prompt 继续执行。
     *
     * <p>这里只是 HTTP 层的提前拒绝；真正的身份解析、Prompt 注入、模型与工具约束
     * 由 {@code AgentRuntime} 的两条 Web 入口（流式与非流式）各自完成，二者语义一致。</p>
     */
    private boolean checkExpertIdentity(HttpExchange exchange, String sessionId, String corsOrigin)
            throws IOException {
        var service = agentRuntime != null ? agentRuntime.getExpertIdentityService() : null;
        if (service == null) return true;
        var resolution = service.resolveForSession(sessionId, security.currentUsername(exchange));
        if (resolution.unavailable()) {
            com.zl.ai.gladosclaw.security.AuditLog.denied("expert.identity.execute",
                    security.currentUsername(exchange), sessionId, resolution.detail());
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson(
                    "当前专家不可用：" + resolution.detail() + "。历史消息仍可查看，发送新消息前请先切换角色。"),
                    corsOrigin);
            return false;
        }
        return true;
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

    /**
     * 解析消息正文中的 {@code @相对路径} 工作空间文件引用（desktop 输入框 @ 提及）。
     *
     * <p>规则与前端 chat-mention 一致：@ 前必须是行首或空白；@ 后为不含空白、不含 @ 的
     * 路径 token。只有「能解析为当前会话工作空间内真实存在、且未逃逸出工作空间」的
     * token 才被认定为引用，其余原样保留为普通文本（避免把邮箱、用户提及、代码装饰器等误判）。</p>
     *
     * <p>解析出的绝对路径以「工作空间文件引用」段落追加到消息末尾，供 Agent 用
     * read_file / list_dir 直接读取，无需上传到 uploads/。</p>
     */
    private String resolveWorkspaceMentions(String message, String sessionId) {
        if (message == null || message.isBlank()) return message;
        String workspace = resolveSessionWorkspace(sessionId);
        if (workspace == null || workspace.isBlank()) return message;

        Path workspaceRoot;
        Path realRoot;
        try {
            workspaceRoot = Paths.get(workspace).toAbsolutePath().normalize();
            realRoot = workspaceRoot.toRealPath();
        } catch (Exception e) {
            return message;
        }

        List<String[]> resolved = new ArrayList<>(); // [引用原文, 绝对路径, file|dir]
        Matcher m = WORKSPACE_MENTION.matcher(message);
        while (m.find()) {
            String raw = m.group(2);
            if (raw == null || raw.isBlank()) continue;
            boolean isDir = raw.endsWith("/") || raw.endsWith("\\");
            String rel = raw;
            while (rel.endsWith("/") || rel.endsWith("\\")) {
                rel = rel.substring(0, rel.length() - 1);
            }
            if (rel.isBlank()) continue;
            // 安全拒绝：绝对路径、盘符、路径穿越
            if (rel.startsWith("/") || rel.startsWith("\\") || rel.matches("^[a-zA-Z]:.*") || rel.contains("..")) {
                continue;
            }
            Path abs = workspaceRoot.resolve(rel).normalize();
            try {
                if (!Files.exists(abs)) continue;
                Path real = abs.toRealPath();
                if (!real.startsWith(realRoot)) continue; // 符号链接逃逸
                resolved.add(new String[]{ raw, real.toString(), isDir ? "dir" : "file" });
            } catch (Exception ignored) {
                // 文件不存在、无权限等：不作为引用，原样保留文本
            }
        }
        if (resolved.isEmpty()) return message;

        StringBuilder sb = new StringBuilder(message);
        sb.append("\n\n[本轮工作空间文件引用]\n");
        for (String[] r : resolved) {
            sb.append("- 引用: @").append(r[0]).append('\n')
                    .append("  可访问路径: ").append(r[1]);
            if ("dir".equals(r[2])) sb.append(" （目录）");
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 解析会话绑定的工作空间；未绑定时回落到全局默认工作空间。 */
    private String resolveSessionWorkspace(String sessionId) {
        try {
            if (agentRuntime != null && agentRuntime.getSessionManager() != null) {
                return ConversationWorkspaceResolver.resolve(
                        config, agentRuntime.getSessionManager().getOrCreate(sessionId));
            }
        } catch (Exception e) {
            logger.debug("Workspace mention resolution fallback to default", Map.of("sessionId", sessionId));
        }
        return config.getWorkspacePath();
    }

    private String fileNameOf(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private record AttachmentInfo(String path, String name, String type) {}

    /** @ 工作空间文件引用：@ 后跟非空白、非 @ 的路径 token（与前端 chat-mention 触发规则一致）。 */
    private static final Pattern WORKSPACE_MENTION = Pattern.compile("(^|[\\s])@([^\\s@]+)");

    /** 内联 data:image URI 最大字节数（10MB） */
    private static final long MAX_DATA_URI_BYTES = 10L * 1024 * 1024;
    private static final int MAX_DIAGNOSTIC_LENGTH = 300;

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
    private List<String> validateAndResolveAttachments(List<String> images, String username) throws IOException {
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
            // N-02：消息引用无权读取的 uploads 附件同样拒绝（防绕过渲染路径）。
            if (!ownership.canRead(config, username, trimmed)) {
                throw new IOException("无权访问该附件: " + trimmed);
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
    private void streamAgentResponse(String message, List<String> images, List<String> displayImages,
                                     String sessionId,
                                     String outboundChannel, String outboundChatId, String authenticatedActor,
                                     ReasoningSelection reasoningSelection,
                                     SecuritySelection securitySelection,
                                     ModelSelection modelSelection,
                                     String promptOriginal, Boolean promptOptimized,
                                     OutputStream os)
            throws Exception {
        streamAgentResponse(message, images, displayImages, sessionId, outboundChannel, outboundChatId,
                authenticatedActor, reasoningSelection, securitySelection, modelSelection, null,
                promptOriginal, promptOptimized, os);
    }

    /**
     * 执行一次流式回复。
     *
     * @param continuationOf 非空时表示"继续生成"：不写入新用户消息，
     *                       结果追加到该部分消息上（需求 §7.5）
     */
    private void streamAgentResponse(String message, List<String> images, List<String> displayImages,
                                     String sessionId,
                                     String outboundChannel, String outboundChatId, String authenticatedActor,
                                     ReasoningSelection reasoningSelection,
                                     SecuritySelection securitySelection,
                                     ModelSelection modelSelection,
                                     String continuationOf,
                                     String promptOriginal, Boolean promptOptimized,
                                     OutputStream os)
            throws Exception {
        streamAgentResponse(message, images, displayImages, sessionId, outboundChannel, outboundChatId,
                authenticatedActor, reasoningSelection, securitySelection, modelSelection, continuationOf,
                promptOriginal, promptOptimized, os, false);
    }

    private void streamAgentResponse(String message, List<String> images, List<String> displayImages,
            String sessionId, String outboundChannel, String outboundChatId, String authenticatedActor,
            ReasoningSelection reasoningSelection, SecuritySelection securitySelection, ModelSelection modelSelection,
            String continuationOf, String promptOriginal, Boolean promptOptimized, OutputStream os, boolean retry)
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
            // 模型输入（images）与历史展示（displayImages）分离：
            // 识图描述已替换原图时模型不收到图片，但历史仍保留原始附件路径供前端渲染
            String response = retry
                    ? agentRuntime.processDirectStreamRetry(sessionId, continuationOf, enhancedCallback,
                            authenticatedActor, reasoningSelection, securitySelection, modelSelection)
                    : continuationOf == null
                    ? agentRuntime.processDirectStream(message, images, displayImages, sessionId,
                            enhancedCallback, authenticatedActor, reasoningSelection, securitySelection,
                            modelSelection, promptOriginal, promptOptimized)
                    : agentRuntime.processDirectStreamContinuation(sessionId, continuationOf,
                            enhancedCallback, authenticatedActor, reasoningSelection, securitySelection,
                            modelSelection);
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
                writeSSEError(os, diagnostic);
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
        return LLMFailureMessages.isClientDisconnectMessage(message);
    }

    private String streamFailureDiagnostic(Exception error) {
        if (error instanceof UnsupportedOperationException) {
            return "对话上下文写入失败（内部消息列表不可修改），本次生成已停止。请重新发送消息。";
        }
        // 候选模型全部失败：带上已尝试的模型列表，而不是只报最后一个模型的错误原因，
        // 避免用户误以为只是单个模型连接失败（实际已经过多次切换）。
        if (LLMFailureMessages.hasErrorCode(error, "LLM_ROUTE_EXHAUSTED")) {
            return "AI 流式处理失败：" + error.getMessage();
        }
        // 上游故障（网络不通、超时、限流、鉴权失败等）优先给可读原因；
        // 异常 message 里的 NoRouteToHostException 之类的类名对用户没有意义。
        String friendly = LLMFailureMessages.friendlyMessage(error);
        if (friendly != null) {
            return "AI 流式处理失败：" + friendly;
        }
        return LLMFailureMessages.fallbackDiagnostic(error, MAX_DIAGNOSTIC_LENGTH);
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

    // Only expose a bounded visual state; never include tool arguments or model output.
    static String petActivityFor(StreamEvent.EventType type) {
        if (type == null) return null;
        return switch (type) {
            case THINKING, TOOL_END, SUBAGENT_END, COLLABORATE_END -> "thinking";
            case TOOL_START -> "tool";
            case SUBAGENT_START, SUBAGENT_CONTENT, COLLABORATE_START, COLLABORATE_AGENT,
                    COLLABORATE_AGENT_CHUNK, COLLABORATE_ROUND -> "collaborating";
            case CONTENT -> "responding";
            case IMAGE_PROGRESS, IMAGE, VIDEO -> "media";
            case STREAM_RETRY, MODEL_ROUTE -> "retrying";
            case STREAM_INTERRUPTED -> "interrupted";
            // 压缩是本轮采样前的等待阶段，桌宠保持"思考"态即可
            case COMPACTION -> "thinking";
            case TOKEN_USAGE, MODEL_INFO, REASONING_INFO, CONTEXT_ESTIMATE -> null;
        };
    }

    private static final class StreamSnapshot {
        private final StringBuilder content = new StringBuilder();
        private long updatedAt = System.currentTimeMillis();
        private String progress = "AI 正在准备回复";
        private long progressUpdatedAt = updatedAt;
        private String petActivity = "thinking";

        synchronized void record(StreamEvent event) {
            if (event == null || event.getType() == null) return;
            String activity = petActivityFor(event.getType());
            if (activity != null) petActivity = activity;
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
                // 请求前的构成预估只是给"上下文"那一项补数字，不代表进度推进。
                case CONTEXT_ESTIMATE -> null;
                case MODEL_INFO -> "已确认回答模型";
                case MODEL_ROUTE -> "正在切换到备选模型："
                        + nonBlank(event.getMeta("toModel"), "自动选择");
                // 思考结果只解释本轮实际生效的参数，不改变执行进度文案。
                case REASONING_INFO -> null;
                case CONTENT -> null;
                // 生图产出是结果而不是进度节点，不改写进度文案。
                case IMAGE -> null;
                // 生视频产出是结果而不是进度节点，不改写进度文案（需求 VGI-16）。
                case VIDEO -> null;
                // 异步生图的阶段文案来自结构化任务状态（需求 §6.3），不是文本百分比
                case IMAGE_PROGRESS -> {
                    String label = event.getMeta("label");
                    yield label != null && !label.isBlank() ? label : "正在生成图片";
                }
                // 同步压缩：进度文案来自服务端结构化事件，避免长时间无输出被误判为卡死
                case COMPACTION -> nonBlank(event.getMeta("label"), "正在压缩上下文");
                // 流式恢复状态：重试期间给出明确的等待文案，中断时保留部分内容提示。
                case STREAM_RETRY -> "正在重连 "
                        + (event.getMeta("attempt") instanceof Number n ? n.intValue() : 1) + "/"
                        + (event.getMeta("maxRetries") instanceof Number n ? n.intValue() : 5);
                case STREAM_INTERRUPTED -> Boolean.TRUE.equals(event.getMeta("toolAmbiguous"))
                        ? "工具调用过程中连接中断，需人工确认" : "流式响应中断，已保留已生成内容";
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

        synchronized String getPetActivity() { return petActivity; }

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

            var response = provider.chat(msgs, null, visionModel, java.util.Map.of(
                    "_usage_source", "vision",
                    "_usage_origin", "ChatHandler.describeImagesWithVisionModel"));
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
