package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.Session;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.ToolCallRecord;
import com.zl.ai.gladosclaw.session.ExecutionEventRecord;
import com.zl.ai.gladosclaw.collaboration.AgentMessage;
import com.zl.ai.gladosclaw.collaboration.CollaborationRecord;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.web.WorkspaceSelectionPolicy;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.web.session.SessionPreferencesStore;
import lombok.Setter;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 处理会话管理 API（/api/sessions）。
 */
public class SessionsHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SessionManager sessionManager;
    private final SecurityMiddleware security;
    private final String collaborationDir;
    private final com.zl.ai.gladosclaw.agent.AgentRuntime agentRuntime;
    private final ChannelManager channelManager;
    private final TeamSessionStore teamSessionStore;
    private final PresenceHandler presenceHandler;
    private final SessionPreferencesStore sessionPreferencesStore;
    /** 会话标题长度上限：标题会进入会话列表与专家分组，必须有界。 */
    private static final int MAX_SESSION_TITLE_LENGTH = 120;

    /**
     * 工具回传图片在存储层被写成 {@code role=user} 的消息（OpenAI 兼容协议要求图片
     * 挂在 user 消息上，见 ReActExecutor#appendAttachedImages）。它们不是用户输入，
     * 历史接口按这段固定文案识别，并只在出参上标注来源，不改动存储与实时请求。
     */
    private static final Pattern TOOL_MEDIA_CONTENT = Pattern.compile(
            "^（([A-Za-z0-9_.\\-]+) (加载的图片|生成的图片)：(.*)）$", Pattern.DOTALL);

    /** 专家身份服务（可选依赖，晚绑定）；为空时 expert-identity 接口返回 503 */
    @Setter
    private com.zl.ai.gladosclaw.multiagent.ExpertIdentityService expertIdentityService;
    @Setter
    private com.zl.ai.gladosclaw.capability.CapabilityPackService capabilityPackService;

    public SessionsHandler(Config config, SessionManager sessionManager,
                           SecurityMiddleware security, String workspacePath) {
        this(config, sessionManager, security, workspacePath, null, null);
    }

    public SessionsHandler(Config config, SessionManager sessionManager,
                           SecurityMiddleware security, String workspacePath,
                           com.zl.ai.gladosclaw.agent.AgentRuntime agentRuntime) {
        this(config, sessionManager, security, workspacePath, agentRuntime, null);
    }

    public SessionsHandler(Config config, SessionManager sessionManager,
                           SecurityMiddleware security, String workspacePath,
                           com.zl.ai.gladosclaw.agent.AgentRuntime agentRuntime,
                           ChannelManager channelManager) {
        this(config, sessionManager, security, workspacePath, agentRuntime, channelManager, null);
    }

    public SessionsHandler(Config config, SessionManager sessionManager,
                           SecurityMiddleware security, String workspacePath,
                           com.zl.ai.gladosclaw.agent.AgentRuntime agentRuntime,
                           ChannelManager channelManager, TeamSessionStore teamSessionStore) {
        this(config, sessionManager, security, workspacePath, agentRuntime, channelManager,
                teamSessionStore, null);
    }

    public SessionsHandler(Config config, SessionManager sessionManager,
                           SecurityMiddleware security, String workspacePath,
                           com.zl.ai.gladosclaw.agent.AgentRuntime agentRuntime,
                           ChannelManager channelManager, TeamSessionStore teamSessionStore,
                           com.zl.ai.gladosclaw.team.TeamPresenceStore teamPresenceStore) {
        this.config = config;
        this.sessionManager = sessionManager;
        this.security = security;
        this.collaborationDir = workspacePath != null
                ? Paths.get(workspacePath, "collaboration").toString() : null;
        this.agentRuntime = agentRuntime;
        this.channelManager = channelManager;
        this.teamSessionStore = teamSessionStore;
        this.sessionPreferencesStore = new SessionPreferencesStore(workspacePath);
        this.presenceHandler = teamPresenceStore == null ? null
                : new PresenceHandler(config, security, teamSessionStore, teamPresenceStore);
    }

    /**
     * 入口路由：预检通过后，按路径分发列表查询、历史记录获取或删除操作。
     * 路径中的 sessionKey 使用 URL 解码处理。
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (path.startsWith(WebUtils.API_SESSIONS + "/") && path.endsWith("/capability-packs")) {
                handleCapabilityPacks(exchange, path, method, corsOrigin);
                return;
            }
            if (presenceHandler != null && path.endsWith("/presence")) {
                presenceHandler.handleChecked(exchange);
                return;
            }
            if ((WebUtils.API_SESSIONS + "/reset-channel").equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String body = WebUtils.readRequestBodyLimited(exchange);
                JsonNode json = WebUtils.MAPPER.readTree(body);
                String channel = json.path("channel").asText("").trim();
                if (channel.isBlank() || "web".equalsIgnoreCase(channel)) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("有效的 BOT channel 是必需的"), corsOrigin);
                    return;
                }

                int deleted = 0;
                // 通道级重置是 BOT 专用操作：清理该 channel 的所有外部会话，
                // 但不触碰普通 web 会话或其他内部任务会话。
                for (String key : sessionManager.getSessionKeys()) {
                    if (belongsToBotChannel(key, channel)) {
                        sessionManager.deleteSession(key);
                        sessionPreferencesStore.deleteSession(key);
                        deleted++;
                    }
                }
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("message", "BOT 通道已开始新会话");
                result.put("channel", channel);
                result.put("deletedSessions", deleted);
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if (WebUtils.API_SESSIONS.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                ArrayNode sessions = WebUtils.MAPPER.createArrayNode();
                String preferenceUser = preferenceUser(exchange);
                // 收集会话信息并按更新时间倒序排列
                var list = new java.util.ArrayList<Session>();
                for (String key : sessionManager.getSessionKeys()) {
                    list.add(sessionManager.getOrCreate(key));
                }
                list.sort((a, b) -> {
                    var ua = a != null ? a.getUpdated() : null;
                    var ub = b != null ? b.getUpdated() : null;
                    if (ua == null && ub == null) return 0;
                    if (ua == null) return 1;
                    if (ub == null) return -1;
                    return ub.compareTo(ua);
                });
                for (Session s : list) {
                    if (s == null) continue;
                    if (!canView(exchange, s.getKey(), corsOrigin)) continue;
                    var history = s.getMessages();
                    ObjectNode session = WebUtils.MAPPER.createObjectNode();
                    session.put("key", s.getKey());
                    String sessionChannel = sessionChannel(s.getKey());
                    session.put("channel", sessionChannel);
                    session.put("chatId", sessionChatId(s.getKey(), sessionChannel));
                    session.put("protected", isProtectedBotSession(s.getKey()));
                    session.put("messageCount", history.size());
                    SessionPreferencesStore.Preference preference = sessionPreferencesStore.get(
                            preferenceUser, s.getKey());
                    session.put("starred", preference != null && preference.starred);
                    session.put("pinned", preference != null && preference.pinned);
                    session.put("preferenceConfigured", preference != null);
                    if (s.getUpdated() != null) {
                        session.put("updated", s.getUpdated().toEpochMilli());
                    }
                    // 取第一条 user 消息作为会话预览标题
                    String firstMessage = history.stream()
                            .filter(m -> "user".equals(m.getRole()) && m.getContent() != null && !m.getContent().isBlank())
                            .findFirst()
                            .map(m -> m.getContent().length() > 15 ? m.getContent().substring(0, 15) + "…" : m.getContent())
                            .orElse("");
                    session.put("firstMessage", firstMessage);
                    // 专家团分组元数据（§12.4）：前端据此把会话归入"专家团"分组。
                    // 验收 §3 P1：只有标题（用户重命名）的普通会话也必须返回 metadata，
                    // 否则前端拿不到服务端标题，重命名看起来"没保存"。
                    var meta = s.getMetadata();
                    if (meta != null && (meta.hasExpertIdentity() || meta.getConversationGroup() != null
                            || meta.getTitle() != null || meta.getWorkspacePath() != null
                            || !meta.getCapabilityPacks().isEmpty())) {
                        ObjectNode metaNode = WebUtils.MAPPER.createObjectNode();
                        if (meta.getConversationGroup() != null) metaNode.put("conversationGroup", meta.getConversationGroup());
                        if (meta.hasExpertIdentity()) {
                            metaNode.put("expertId", meta.getExpertId());
                            if (meta.getExpertNameSnapshot() != null) metaNode.put("expertNameSnapshot", meta.getExpertNameSnapshot());
                            if (meta.getExpertConfigVersion() != null) metaNode.put("expertConfigVersion", meta.getExpertConfigVersion());
                        }
                        if (meta.getTitle() != null) metaNode.put("title", meta.getTitle());
                        if (!meta.getCapabilityPacks().isEmpty()) {
                            session.set("capabilityPacks", WebUtils.MAPPER.valueToTree(meta.getCapabilityPacks()));
                        }
                        if (meta.getWorkspacePath() != null && !meta.getWorkspacePath().isBlank()) {
                            metaNode.put("workspacePath", meta.getWorkspacePath());
                        }
                        session.set("metadata", metaNode);
                    }
                    if (teamSessionStore != null && config.getTeam().isEnabled()) {
                        TeamSessionStore.Ownership ownership = teamSessionStore.get(s.getKey());
                        if (ownership != null) {
                            session.set("ownership", WebUtils.MAPPER.valueToTree(ownership));
                        }
                    }
                    sessions.add(session);
                }
                WebUtils.sendJson(exchange, 200, sessions, corsOrigin);

            } else if (WebUtils.API_SESSIONS.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String body = WebUtils.readRequestBodyLimited(exchange);
                JsonNode json = WebUtils.MAPPER.readTree(body);
                String sessionKey = json.path("sessionKey").asText();
                if (sessionKey == null || sessionKey.isBlank()) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("sessionKey is required"), corsOrigin);
                    return;
                }
                if (!canWrite(exchange, sessionKey, corsOrigin)) return;
                boolean existed = sessionManager.getSessionKeys().contains(sessionKey);
                String requestedWorkspace = json.path("workspacePath").asText("").trim();
                if (config.getTeam().isEnabled() && !requestedWorkspace.isBlank()) {
                    WebUtils.sendJson(exchange, 403, WebUtils.errorJson("团队会话不支持自定义工作空间"), corsOrigin);
                    return;
                }
                Session session = sessionManager.getOrCreate(sessionKey);
                if (existed && !requestedWorkspace.isBlank()) {
                    boolean emptyWebSession = sessionKey.startsWith("web:")
                            && session.getMessages().isEmpty();
                    if (!emptyWebSession || (agentRuntime != null && agentRuntime.isTaskRunning(sessionKey))) {
                        WebUtils.sendJson(exchange, 409, WebUtils.errorJson("会话开始后才能固定工作空间"), corsOrigin);
                        return;
                    }
                }
                if (!requestedWorkspace.isBlank()) {
                    try {
                        String validated = WorkspaceSelectionPolicy.validate(requestedWorkspace);
                        session.metadata().setWorkspacePath(validated);
                    } catch (IllegalArgumentException e) {
                        WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                        return;
                    } catch (IOException e) {
                        WebUtils.sendJson(exchange, 400, WebUtils.errorJson("工作空间不可用"), corsOrigin);
                        return;
                    }
                }
                sessionManager.save(session);
                ensureTeamSession(exchange, sessionKey);
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("key", sessionKey);
                result.put("messageCount", session.getMessages().size());
                if (session.getMetadata() != null && session.getMetadata().getWorkspacePath() != null) {
                    result.put("workspacePath", session.getMetadata().getWorkspacePath());
                }
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if (path.startsWith(WebUtils.API_SESSIONS + WebUtils.PATH_SEPARATOR)
                    && path.endsWith("/preferences")
                    && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                String rawKey = path.substring(WebUtils.API_SESSIONS.length() + 1,
                        path.length() - "/preferences".length());
                String key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
                if (!sessionManager.getSessionKeys().contains(key)) {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("会话不存在"), corsOrigin);
                    return;
                }
                if (!canView(exchange, key, corsOrigin)) return;
                JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
                Boolean starred = booleanField(json, "starred");
                Boolean pinned = booleanField(json, "pinned");
                if (json == null || (!json.has("starred") && !json.has("pinned"))
                        || (json.has("starred") && starred == null)
                        || (json.has("pinned") && pinned == null)) {
                    WebUtils.sendJson(exchange, 400,
                            WebUtils.errorJson("starred 或 pinned 必须是布尔值"), corsOrigin);
                    return;
                }
                SessionPreferencesStore.Preference preference = sessionPreferencesStore.update(
                        preferenceUser(exchange), key, starred, pinned);
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("key", key);
                result.put("starred", preference.starred);
                result.put("pinned", preference.pinned);
                result.put("preferenceConfigured", true);
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if (path.startsWith(WebUtils.API_SESSIONS + WebUtils.PATH_SEPARATOR)
                    && path.endsWith("/title")
                    && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                // PUT /api/sessions/{key}/title —— 会话标题重命名（验收 §3 P1）
                // 原先重命名只写浏览器 localStorage，换设备/清缓存就丢，且专家分组标题
                // 会在用户已重命名的标题前再拼一次专家名。改为写服务端会话元数据。
                String rawKey = path.substring(WebUtils.API_SESSIONS.length() + 1,
                        path.length() - "/title".length());
                String key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
                if (!sessionManager.getSessionKeys().contains(key)) {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("会话不存在"), corsOrigin);
                    return;
                }
                // 改名是写操作：必须校验写权限，不能靠伪造 sessionKey 改别人的会话
                if (!canWrite(exchange, key, corsOrigin)) return;
                JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
                String title = json == null ? "" : json.path("title").asText("").trim();
                if (title.length() > MAX_SESSION_TITLE_LENGTH) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson(
                            "标题过长（上限 " + MAX_SESSION_TITLE_LENGTH + " 字）"), corsOrigin);
                    return;
                }
                Session session = sessionManager.getOrCreate(key);
                session.metadata().setTitle(title.isBlank() ? null : title);
                sessionManager.save(session);
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("key", key);
                result.put("title", title);
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if (path.startsWith(WebUtils.API_SESSIONS + WebUtils.PATH_SEPARATOR)
                    && path.endsWith("/expert-identity")) {
                String rawKey = path.substring(WebUtils.API_SESSIONS.length() + 1,
                        path.length() - "/expert-identity".length());
                String key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
                handleExpertIdentity(exchange, key, method, corsOrigin);

            } else if (path.endsWith("/assign") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String rawKey = path.substring(WebUtils.API_SESSIONS.length() + 1,
                        path.length() - "/assign".length());
                String key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
                if (!canWrite(exchange, key, corsOrigin)) return;
                JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
                String owner = json.path("owner").asText("").trim();
                if (owner.isBlank() || config.getTeam().getUser(owner) == null) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("owner 必须是已配置的团队用户"), corsOrigin);
                    return;
                }
                String actor = security.currentUsername(exchange);
                if (teamSessionStore == null || !teamSessionStore.assign(key, owner, actor, config.getTeam())) {
                    WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权指派该会话"), corsOrigin);
                    return;
                }
                WebUtils.sendJson(exchange, 200, WebUtils.successJson("会话 owner 已更新"), corsOrigin);

            } else if (path.startsWith(WebUtils.API_SESSIONS + WebUtils.PATH_SEPARATOR)
                    && path.contains("/execution-details/")
                    && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String marker = "/execution-details/";
                int markerIndex = path.indexOf(marker);
                String rawKey = path.substring(WebUtils.API_SESSIONS.length() + 1, markerIndex);
                String key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
                String activityId = URLDecoder.decode(path.substring(markerIndex + marker.length()), StandardCharsets.UTF_8);
                if (!canView(exchange, key, corsOrigin)) return;
                int offset = queryInt(exchange, "offset", 0, 0, Integer.MAX_VALUE);
                int limit = queryInt(exchange, "limit", 4000, 1, 16000);
                var history = sessionManager.getHistory(key);
                var event = sessionManager.getExecutionEvents(key).stream()
                        .filter(item -> activityId.equals(item.getActivityId()))
                        .findFirst().orElse(null);
                if (event == null) {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("执行活动不存在或已过期"), corsOrigin);
                    return;
                }
                String content = history.stream()
                        .filter(message -> "tool".equals(message.getRole())
                                && event.getActivityId().equals(message.getToolCallId()))
                        .map(message -> message.getContent() == null ? "" : message.getContent())
                        .findFirst().orElse(event.getResultSummary() == null ? "" : event.getResultSummary());
                int safeOffset = Math.min(offset, content.length());
                int end = Math.min(content.length(), safeOffset + limit);
                ObjectNode detail = WebUtils.MAPPER.createObjectNode();
                detail.put("activityId", activityId);
                detail.put("content", content.substring(safeOffset, end));
                detail.put("offset", safeOffset);
                detail.put("limit", limit);
                detail.put("totalLength", content.length());
                detail.put("nextOffset", end < content.length() ? end : -1);
                detail.put("complete", end >= content.length());
                WebUtils.sendJson(exchange, 200, detail, corsOrigin);

            } else if (path.startsWith(WebUtils.API_SESSIONS + WebUtils.PATH_SEPARATOR)
                    && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String key = URLDecoder.decode(
                        path.substring(WebUtils.API_SESSIONS.length() + 1), StandardCharsets.UTF_8);
                if (!canView(exchange, key, corsOrigin)) return;
                var history = sessionManager.getHistory(key);
                var toolCallRecords = sessionManager.getToolCallRecords(key);
                var executionEvents = sessionManager.getExecutionEvents(key);
                var summary = sessionManager.getSummary(key);

                // 按 messageIndex（assistant 消息在 history 中的绝对位置索引）分组工具调用记录
                Map<Integer, List<ToolCallRecord>> recordsByIndex = new HashMap<>();
                for (ToolCallRecord record : toolCallRecords) {
                    recordsByIndex
                            .computeIfAbsent(record.getMessageIndex(), idx -> new ArrayList<>())
                            .add(record);
                }

                ArrayNode messages = WebUtils.MAPPER.createArrayNode();
                // 如果会话有摘要（说明历史已被压缩），在消息列表最前面插入一条虚拟摘要消息，
                // 前端检测到 role=summary 时渲染为摘要提示卡片，告知用户前面有内容已被压缩
                if (summary != null && !summary.isBlank()) {
                    ObjectNode summaryMsg = WebUtils.MAPPER.createObjectNode();
                    summaryMsg.put("role", "summary");
                    summaryMsg.put("content", summary);
                    messages.add(summaryMsg);
                }
                int msgIdx = 0;
                for (var msg : history) {
                    ObjectNode m = WebUtils.MAPPER.createObjectNode();
                    m.put("role", msg.getRole());
                    m.put("content", msg.getContent() != null ? msg.getContent() : "");
                    m.put("messageId", msg.getMessageId());
                    m.put("createdAt", msg.getCreatedAt());
                    // 工具回传的图片在存储里是 user 消息，但它不是用户发的。前端据此
                    // 把图片渲染到助手气泡的「工具产物」里，而不是还原成用户消息。
                    Matcher toolMedia = TOOL_MEDIA_CONTENT.matcher(
                            msg.getContent() != null ? msg.getContent().trim() : "");
                    if ("user".equals(msg.getRole()) && msg.hasImages() && toolMedia.matches()) {
                        m.put("origin", "tool_media");
                        m.put("toolName", toolMedia.group(1));
                        m.put("mediaAction", "生成的图片".equals(toolMedia.group(2)) ? "generate" : "load");
                    }
                    // 添加图片字段（多模态支持；生成图为 base64 data URL 内联）
                    if (msg.hasImages()) {
                        ArrayNode imagesArray = m.putArray("images");
                        for (String imgPath : msg.getImages()) {
                            imagesArray.add(imgPath);
                        }
                        // 生成图元数据（模型名 + 预估成本），与 images 按下标对应
                        if (msg.getImageMetas() != null && !msg.getImageMetas().isEmpty()) {
                            ArrayNode metasArray = m.putArray("imageMetas");
                            for (com.zl.ai.gladosclaw.providers.Message.ImageMeta meta : msg.getImageMetas()) {
                                ObjectNode metaNode = metasArray.addObject();
                                metaNode.put("model", meta.getModel() != null ? meta.getModel() : "");
                                if (meta.getCost() != null && meta.getCost() > 0) {
                                    metaNode.put("cost", meta.getCost());
                                }
                            }
                        }
                    }
                    if (msg.getReferenceImages() != null && !msg.getReferenceImages().isEmpty()) {
                        ArrayNode references = m.putArray("referenceImages");
                        msg.getReferenceImages().forEach(references::add);
                    }
                    if (msg.getVideos() != null && !msg.getVideos().isEmpty()) {
                        ArrayNode videos = m.putArray("videos");
                        msg.getVideos().forEach(videos::add);
                        if (msg.getVideoMetas() != null && !msg.getVideoMetas().isEmpty()) {
                            m.set("videoMetas", WebUtils.MAPPER.valueToTree(msg.getVideoMetas()));
                        }
                    }
                    // assistant 消息：按绝对位置索引附带其触发的工具调用记录
                    if ("assistant".equals(msg.getRole())) {
                        var records = recordsByIndex.get(msgIdx);
                        if (records != null && !records.isEmpty()) {
                            ArrayNode toolCallsArray = m.putArray("toolCallRecords");
                            for (ToolCallRecord record : records) {
                                ObjectNode r = WebUtils.MAPPER.createObjectNode();
                                r.put("toolName", record.getToolName());
                                r.put("argsSummary", record.getArgsSummary());
                                r.put("resultSummary", record.getResultSummary());
                                r.put("success", record.isSuccess());
                                // collaborate 工具调用：附带协同过程详情
                                if ("collaborate".equals(record.getToolName())) {
                                    appendCollaborationDetailToToolRecord(r, record.getArgsSummary());
                                }
                                toolCallsArray.add(r);
                            }
                        }
                        final int historyIndex = msgIdx;
                        var activityEvents = executionEvents.stream()
                                .filter(event -> (event.getMessageId() != null && event.getMessageId().equals(msg.getMessageId()))
                                        || (event.getMessageId() == null && event.getMessageIndex() == historyIndex)
                                        || (msg.getToolCalls() != null && msg.getToolCalls().stream()
                                            .anyMatch(call -> java.util.Objects.equals(call.getId(), event.getActivityId()))))
                                .toList();
                        if (!activityEvents.isEmpty()) {
                            ArrayNode eventsArray = m.putArray("executionEvents");
                            for (ExecutionEventRecord event : activityEvents) {
                                ObjectNode e = WebUtils.MAPPER.createObjectNode();
                                e.put("schemaVersion", event.getSchemaVersion());
                                e.put("eventId", event.getEventId());
                                e.put("sequence", event.getSequence());
                                e.put("sessionId", event.getSessionId());
                                // 回传 rootExecutionId 而不是 turnId：这个槽位装的一直是
                                // 执行根 ID，turnId 在 /api/turns/current 里是另一个标识。
                                e.put("rootExecutionId", event.getRootExecutionId());
                                e.put("messageId", event.getMessageId());
                                e.put("activityId", event.getActivityId());
                                e.put("parentActivityId", event.getParentActivityId());
                                e.put("kind", event.getKind());
                                e.put("phase", event.getPhase());
                                e.put("status", event.getStatus());
                                e.put("label", event.getLabel());
                                e.put("argsSummary", event.getArgsSummary());
                                var fileChange = com.zl.ai.gladosclaw.session.FileChangeRecord.fromHistory(history, event);
                                if (fileChange != null) e.set("fileChange", WebUtils.MAPPER.valueToTree(fileChange));
                                if (event.getWorkspaceDeletions() != null) e.set("workspaceDeletions", WebUtils.MAPPER.valueToTree(event.getWorkspaceDeletions()));
                                e.put("resultSummary", event.getResultSummary());
                                e.put("providerName", event.getProviderName());
                                e.put("actualModel", event.getActualModel());
                                e.put("attemptId", event.getAttemptId());
                                e.put("retryOf", event.getRetryOf());
                                e.put("semanticPhase", event.getSemanticPhase());
                                e.put("timestamp", event.getTimestamp());
                                e.put("startedAt", event.getStartedAt());
                                e.put("endedAt", event.getEndedAt());
                                eventsArray.add(e);
                            }
                        }
                    }
                    if ("assistant".equals(msg.getRole()) && msg.getModelInfo() != null) {
                        m.set("modelInfo", WebUtils.MAPPER.valueToTree(msg.getModelInfo()));
                    }
                    // 附带 Token 消耗信息。
                    // 历史消息的 tokenUsage 对应"单次 LLM 调用"的 usage：
                    // requestPromptTokens 与 promptTokens 相等（当前 Provider 实际 usage 场景），
                    // 此处同时输出以保持与 TOKEN_USAGE SSE 事件同构；contextSource 缺失（旧会话）时降级为 unknown。
                    if (msg.getTokenUsage() != null) {
                        ObjectNode tu = m.putObject("tokenUsage");
                        int promptTokens = msg.getTokenUsage().getPromptTokens();
                        tu.put("promptTokens", promptTokens);
                        tu.put("completionTokens", msg.getTokenUsage().getCompletionTokens());
                        tu.put("totalTokens", msg.getTokenUsage().getTotalTokens());
                        tu.put("requestPromptTokens", promptTokens);
                        // cachedTokens 是缓存命中率的唯一来源：漏掉它会让重启后的历史消息
                        // 整段"缓存命中率"消失（只有内存里的流式事件还留着）。
                        Integer cachedTokens = msg.getTokenUsage().getCachedTokens();
                        if (cachedTokens != null) tu.put("cachedTokens", cachedTokens);
                        tu.put("modelContextWindow", msg.getTokenUsage().getModelContextWindow());
                        String contextSource = msg.getTokenUsage().getContextSource();
                        tu.put("contextSource", contextSource != null && !contextSource.isBlank()
                                ? contextSource : com.zl.ai.gladosclaw.providers.Message.TokenUsage.SOURCE_UNKNOWN);
                        String contextWindowSource = msg.getTokenUsage().getContextWindowSource();
                        tu.put("contextWindowSource", contextWindowSource != null && !contextWindowSource.isBlank()
                                ? contextWindowSource : "fallback");
                        // 构成必须逐条回传：只在 SSE 里给会让刷新后的历史消息丢掉构成条，
                        // 用户会认为"功能只在最后一轮生效"。
                        if (msg.getTokenUsage().getContextSegments() != null
                                && !msg.getTokenUsage().getContextSegments().isEmpty()) {
                            var segments = tu.putArray("contextSegments");
                            for (com.zl.ai.gladosclaw.providers.Message.TokenUsage.ContextSegment segment
                                    : msg.getTokenUsage().getContextSegments()) {
                                if (segment == null) continue;
                                var segNode = segments.addObject();
                                segNode.put("key", segment.getKey());
                                segNode.put("tokens", segment.getTokens());
                            }
                            String segmentsSource = msg.getTokenUsage().getContextSegmentsSource();
                            tu.put("contextSegmentsSource", segmentsSource != null && !segmentsSource.isBlank()
                                    ? segmentsSource : "estimated");
                        }
                    }
                    // 附带模型思考过程内容
                    if (msg.getThinkingContent() != null && !msg.getThinkingContent().isEmpty()) {
                        m.put("thinkingContent", msg.getThinkingContent());
                    }
                    // 附带本轮思考参数的处理结果：刷新后仍要能解释"选了 high 实际发 medium"。
                    // 结构化快照缺失（旧会话）时只回状态与说明，不用当前配置回填档位。
                    if (msg.getReasoning() != null) {
                        m.set("reasoning", WebUtils.MAPPER.valueToTree(msg.getReasoning()));
                    }
                    if (msg.getReasoningStatus() != null && !msg.getReasoningStatus().isBlank()) {
                        m.put("reasoningStatus", msg.getReasoningStatus());
                    }
                    if (msg.getReasoningDetail() != null && !msg.getReasoningDetail().isBlank()) {
                        m.put("reasoningDetail", msg.getReasoningDetail());
                    }
                    // 流式状态（需求 §10.5）：刷新后前端仍能识别"部分中断、可继续"，
                    // 而不是把部分内容当成完整回复。
                    if (msg.getStreamStatus() != null && !msg.getStreamStatus().isBlank()) {
                        m.put("streamStatus", msg.getStreamStatus());
                    }
                    if (msg.getStreamInterruptReason() != null && !msg.getStreamInterruptReason().isBlank()) {
                        m.put("streamInterruptReason", msg.getStreamInterruptReason());
                    }
                    if (msg.getStreamContentHash() != null && !msg.getStreamContentHash().isBlank()) {
                        m.put("streamContentHash", msg.getStreamContentHash());
                    }
                    if (msg.getContinuationAttempt() != null) {
                        m.put("continuationAttempt", msg.getContinuationAttempt());
                    }
                    // 产品模式与生图提示词元数据（需求 §14 / FR-12.1）：
                    // 历史时间线据此渲染模式徽标并区分原始/最终提示词
                    if (msg.getMode() != null && !msg.getMode().isBlank()) {
                        m.put("mode", msg.getMode());
                    }
                    if (msg.getImagePrompt() != null && !msg.getImagePrompt().isBlank()) {
                        m.put("imagePrompt", msg.getImagePrompt());
                    }
                    if (msg.getImagePromptOriginal() != null && !msg.getImagePromptOriginal().isBlank()) {
                        m.put("imagePromptOriginal", msg.getImagePromptOriginal());
                    }
                    if (msg.getImagePromptOptimized() != null) {
                        m.put("imagePromptOptimized", msg.getImagePromptOptimized());
                    }
                    // 聊天提示词的优化元数据（PPO-06）：历史重放据此标记「已优化」，
                    // 并让「原文」在刷新后依然可取；旧记录的 promptOptimized 为 null，
                    // 不写字段即可，前端据此不加徽标、无回归。
                    if (msg.getPromptOriginal() != null && !msg.getPromptOriginal().isBlank()) {
                        m.put("promptOriginal", msg.getPromptOriginal());
                    }
                    if (msg.getPromptOptimized() != null) {
                        m.put("promptOptimized", msg.getPromptOptimized());
                    }
                    // 生图结果状态与统一错误码（需求 §11.5）：历史时间线据此渲染失败/取消卡
                    if (msg.getImageStatus() != null && !msg.getImageStatus().isBlank()) {
                        m.put("imageStatus", msg.getImageStatus());
                    }
                    if (msg.getImageErrorCode() != null && !msg.getImageErrorCode().isBlank()) {
                        m.put("imageErrorCode", msg.getImageErrorCode());
                    }
                    if (msg.getVideoPrompt() != null && !msg.getVideoPrompt().isBlank()) m.put("videoPrompt", msg.getVideoPrompt());
                    if (msg.getVideoStatus() != null && !msg.getVideoStatus().isBlank()) m.put("videoStatus", msg.getVideoStatus());
                    if (msg.getVideoErrorCode() != null && !msg.getVideoErrorCode().isBlank()) m.put("videoErrorCode", msg.getVideoErrorCode());
                    messages.add(m);
                    msgIdx++;
                }
                // Keep legacy history array shape; pack state is projected by the sessions list.
                WebUtils.sendJson(exchange, 200, messages, corsOrigin);

            } else if (path.endsWith("/summarize") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                // POST /api/sessions/{key}/summarize — 压缩对话历史。
                // 必须放在通用删除分支之前：否则 /summarize 会被下面的 DELETE 删除分支
                // 抢先匹配，导致用户点击"压缩会话"反而把会话删掉（P0 数据丢失风险）。
                String rawKey = path.replace(WebUtils.API_SESSIONS + "/", "")
                        .replace("/summarize", "");
                String key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
                if (!canWrite(exchange, key, corsOrigin)) return;
                handleSummarize(exchange, corsOrigin, key);

            } else if (path.startsWith(WebUtils.API_SESSIONS + WebUtils.PATH_SEPARATOR)
                    && path.endsWith("/history") && WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                String key = URLDecoder.decode(path.substring(WebUtils.API_SESSIONS.length() + 1,
                        path.length() - "/history".length()), StandardCharsets.UTF_8);
                if (!canWrite(exchange, key, corsOrigin)) return;
                if (!key.matches("pet-[0-9a-f]{20}") || !sessionManager.getSessionKeys().contains(key)) {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("桌宠会话不存在"), corsOrigin);
                    return;
                }
                if (agentRuntime != null && agentRuntime.isTaskRunning(key)) {
                    WebUtils.sendJson(exchange, 409, WebUtils.errorJson("会话正在运行，请完成后再清空"), corsOrigin);
                    return;
                }
                Session session = sessionManager.getOrCreate(key);
                synchronized (session) {
                    session.setMessages(java.util.List.of());
                    session.setSummary(null);
                    session.setToolCallRecords(java.util.List.of());
                    session.setExecutionEvents(java.util.List.of());
                }
                SessionManager.SaveOutcome outcome = sessionManager.saveWithOutcome(session);
                if (!outcome.isSaved()) {
                    WebUtils.sendJson(exchange, 500, WebUtils.errorJson("历史清空未能持久化，请重试"), corsOrigin);
                    return;
                }                WebUtils.sendJson(exchange, 200, WebUtils.successJson("桌宠历史已清空"), corsOrigin);

            } else if (path.startsWith(WebUtils.API_SESSIONS + WebUtils.PATH_SEPARATOR)
                    && path.endsWith("/messages")
                    && WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                String rawKey = path.substring(WebUtils.API_SESSIONS.length() + 1,
                        path.length() - "/messages".length());
                String key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
                if (!sessionManager.getSessionKeys().contains(key)) {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("会话不存在"), corsOrigin);
                    return;
                }
                if (!canWrite(exchange, key, corsOrigin)) return;
                if (isProtectedBotSession(key)) {
                    WebUtils.sendJson(exchange, 403, WebUtils.errorJson("BOT 通道会话不能修改历史消息"), corsOrigin);
                    return;
                }
                JsonNode request = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
                JsonNode idNodes = request == null ? null : request.get("messageIds");
                if (idNodes == null || !idNodes.isArray() || idNodes.isEmpty()) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("messageIds 必须是非空数组"), corsOrigin);
                    return;
                }
                Set<String> messageIds = new LinkedHashSet<>();
                for (JsonNode idNode : idNodes) {
                    if (idNode == null || !idNode.isTextual() || idNode.asText().isBlank()
                            || idNode.asText().length() > 128) {
                        WebUtils.sendJson(exchange, 400, WebUtils.errorJson("消息 ID 无效"), corsOrigin);
                        return;
                    }
                    messageIds.add(idNode.asText());
                }
                Session session = sessionManager.getOrCreate(key);
                int deleted = session.removeMessagesByIds(messageIds);
                if (deleted == 0) {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("选中的消息已不存在，请刷新后重试"), corsOrigin);
                    return;
                }
                SessionManager.SaveOutcome saveOutcome = sessionManager.saveWithOutcome(session);
                if (!saveOutcome.isSaved()) {
                    int status = saveOutcome == SessionManager.SaveOutcome.REVISION_MISMATCH
                            || saveOutcome == SessionManager.SaveOutcome.LOCK_UNAVAILABLE ? 409 : 500;
                    WebUtils.sendJson(exchange, status,
                            WebUtils.errorJson("消息删除未能持久化，请刷新会话后重试"), corsOrigin);
                    return;
                }
                ObjectNode result = WebUtils.MAPPER.createObjectNode();                result.put("message", "已删除 " + deleted + " 条消息");
                result.put("deletedMessages", deleted);
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if (path.startsWith(WebUtils.API_SESSIONS + WebUtils.PATH_SEPARATOR)
                    && !path.endsWith("/summarize")   // 双保险：删除分支显式排除 summarize
                    && WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                String key = URLDecoder.decode(
                        path.substring(WebUtils.API_SESSIONS.length() + 1), StandardCharsets.UTF_8);
                if (!canWrite(exchange, key, corsOrigin)) return;
                if (key.matches("pet-[0-9a-f]{20}")) {
                    WebUtils.sendJson(exchange, 403, WebUtils.errorJson("桌宠会话不能删除，可清空历史消息"), corsOrigin);
                    return;
                }
                if (isProtectedBotSession(key)) {
                    WebUtils.sendJson(exchange, 403, WebUtils.errorJson("BOT 通道会话不能删除"), corsOrigin);
                    return;
                }
                if (!sessionManager.deleteSession(key)) {
                    WebUtils.sendJson(exchange, 500, WebUtils.errorJson("会话删除未能持久化，请重试"), corsOrigin);
                    return;
                }
                sessionPreferencesStore.deleteSession(key);
                WebUtils.sendJson(exchange, 200, WebUtils.successJson("会话已删除"), corsOrigin);

            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Sessions API error", Map.of("error", e.getMessage()), e);
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    private void handleCapabilityPacks(HttpExchange exchange, String path, String method, String cors)
            throws IOException {
        if (capabilityPackService == null || agentRuntime == null) {
            WebUtils.sendJson(exchange, 503, WebUtils.errorJson("能力包服务未初始化"), cors);
            return;
        }
        String rawKey = path.substring(WebUtils.API_SESSIONS.length() + 1,
                path.length() - "/capability-packs".length());
        String key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
        if (!key.startsWith("web:")) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("只有 web 会话可以配置能力包"), cors);
            return;
        }
        if (!sessionManager.getSessionKeys().contains(key)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("会话不存在"), cors);
            return;
        }
        String actor = security.currentUsername(exchange);
        if (WebUtils.HTTP_METHOD_GET.equals(method)) {
            if (!canView(exchange, key, cors)) return;
        } else if (WebUtils.HTTP_METHOD_PUT.equals(method)) {
            if (!canWrite(exchange, key, cors)) return;
            JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            if (body == null || !body.path("packs").isArray() || body.path("packs").size() > 3) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("packs 必须是最多 3 项的数组"), cors);
                return;
            }
            List<com.zl.ai.gladosclaw.session.SessionMetadata.CapabilityPackBinding> packs = new ArrayList<>();
            for (JsonNode node : body.path("packs")) {
                if (!node.path("id").isTextual()) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("每个能力包必须指定 id"), cors);
                    return;
                }
                packs.add(new com.zl.ai.gladosclaw.session.SessionMetadata.CapabilityPackBinding(
                        node.path("id").asText(), node.path("version").asText(""), node.path("contentHash").asText(""),
                        node.path("enabledBy").asText("user"), null));
            }
            try {
                capabilityPackService.setSessionPacks(key, packs, actor);
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), cors);
                return;
            }
        } else {
            WebUtils.sendJson(exchange, 405, WebUtils.errorJson("仅支持 GET 或 PUT"), cors);
            return;
        }
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.set("capabilityPacks", WebUtils.MAPPER.valueToTree(capabilityPackService.sessionPacks(key)));
        WebUtils.sendJson(exchange, 200, result, cors);
    }

    private boolean canView(HttpExchange exchange, String key, String corsOrigin) throws IOException {
        if (teamSessionStore == null || !config.getTeam().isEnabled()) return true;
        String user = security.currentUsername(exchange);
        if (teamSessionStore.canView(key, user, config.getTeam())) return true;
        WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权查看该会话"), corsOrigin);
        return false;
    }

    private String preferenceUser(HttpExchange exchange) {
        String username = security.currentUsername(exchange);
        return username == null || username.isBlank() ? "owner" : username;
    }

    private static Boolean booleanField(JsonNode json, String field) {
        if (json == null || !json.has(field) || !json.get(field).isBoolean()) return null;
        return json.get(field).asBoolean();
    }

    private static int queryInt(HttpExchange exchange, String name, int fallback, int min, int max) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) return fallback;
        for (String part : query.split("&")) {
            String[] pair = part.split("=", 2);
            if (pair.length == 2 && name.equals(pair[0])) {
                try {
                    return Math.max(min, Math.min(max, Integer.parseInt(pair[1])));
                } catch (NumberFormatException ignored) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    private boolean canWrite(HttpExchange exchange, String key, String corsOrigin) throws IOException {
        if (teamSessionStore == null || !config.getTeam().isEnabled()) return true;
        String user = security.currentUsername(exchange);
        if (teamSessionStore.canWrite(key, user, config.getTeam())) return true;
        WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权修改该会话"), corsOrigin);
        return false;
    }

    /**
     * 会话专家身份绑定（需求 §12.2）：
     * GET    /api/sessions/{key}/expert-identity — 查询当前绑定；
     * PUT    /api/sessions/{key}/expert-identity — 绑定/切换（body: expertId, createdFrom?）；
     * DELETE /api/sessions/{key}/expert-identity — 解除绑定回到普通助手。
     *
     * <p>服务端按认证用户与当前专家定义校验权限，不信任前端传来的
     * systemPrompt/allowedTools/model。</p>
     */
    private void handleExpertIdentity(HttpExchange exchange, String key, String method, String corsOrigin)
            throws IOException {
        if (expertIdentityService == null) {
            WebUtils.sendJson(exchange, 503, WebUtils.errorJson("专家身份服务不可用"), corsOrigin);
            return;
        }
        if (!sessionManager.getSessionKeys().contains(key)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("会话不存在"), corsOrigin);
            return;
        }
        if (!canWrite(exchange, key, corsOrigin)) return;
        String username = security.currentUsername(exchange);

        switch (method) {
            case "GET" -> {
                com.zl.ai.gladosclaw.session.SessionMetadata metadata = expertIdentityService.currentBinding(key);
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("key", key);
                boolean bound = metadata != null && metadata.hasExpertIdentity()
                        && expertIdentityService.supportsExpertIdentity(key);
                result.put("identityBound", bound);
                if (bound) {
                    result.put("expertId", metadata.getExpertId());
                    result.put("expertNameSnapshot", metadata.getExpertNameSnapshot());
                    result.put("expertConfigVersion", metadata.getExpertConfigVersion());
                    result.put("conversationGroup", metadata.getConversationGroup());
                    result.put("createdFrom", metadata.getCreatedFrom());
                    // 有效性实时解析：失效专家前端要显示"专家不可用"（§5.6）
                    var resolution = expertIdentityService.resolve(metadata.getExpertId(), username);
                    result.put("available", resolution.available());
                    if (resolution.unavailable()) {
                        result.put("unavailableReason", resolution.detail());
                    }
                    // 验收 §3 P1：展示实际生效的模型/Provider，以及模型契约是否成立。
                    // 前端据此在用户发消息之前就说明"这一轮到底会用什么模型"。
                    var effective = expertIdentityService.effectiveBinding(resolution.viewOrNull());
                    if (effective != null) {
                        result.put("effectiveModel", effective.model());
                        result.put("effectiveProvider", effective.provider());
                        result.put("effectiveModelSource", effective.source());
                    }
                    String modelError = expertIdentityService.modelBindingErrorFor(metadata.getExpertId());
                    if (modelError != null) {
                        result.put("modelConfigError", modelError);
                    }
                } else {
                    result.put("conversationGroup", com.zl.ai.gladosclaw.session.SessionMetadata.GROUP_NORMAL);
                }
                WebUtils.sendJson(exchange, 200, result, corsOrigin);
            }
            case "PUT", "POST" -> {
                JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
                String expertId = json.path("expertId").asText("").trim();
                String createdFrom = json.path("createdFrom").asText("").trim();
                var result = expertIdentityService.bindExpert(key, expertId, username, createdFrom);
                if (!result.success()) {
                    WebUtils.sendJson(exchange, 409, WebUtils.errorJson(
                            "无法绑定专家身份：" + result.error()), corsOrigin);
                    return;
                }
                ObjectNode response = WebUtils.MAPPER.createObjectNode();
                response.put("key", key);
                response.put("expertId", result.expertId());
                response.put("expertName", result.expertName());
                response.put("conversationGroup", result.conversationGroup());
                response.put("identityBound", true);
                response.put("configVersion", result.configVersion());
                WebUtils.sendJson(exchange, 200, response, corsOrigin);
            }
            case "DELETE" -> {
                var result = expertIdentityService.unbindExpert(key, username);
                ObjectNode response = WebUtils.MAPPER.createObjectNode();
                response.put("key", key);
                response.put("identityBound", false);
                response.put("conversationGroup", result.conversationGroup());
                WebUtils.sendJson(exchange, 200, response, corsOrigin);
            }
            default -> WebUtils.sendJson(exchange, 405, WebUtils.errorJson("不支持的请求方法"), corsOrigin);
        }
    }

    private void ensureTeamSession(HttpExchange exchange, String key) {
        if (teamSessionStore != null && config.getTeam().isEnabled()) {
            String username = security.currentUsername(exchange);
            teamSessionStore.ensure(key, username);
            // FR-TM-R03：创建时固化创建者个人 Provider 账号（不随后续参与者漂移）
            teamSessionStore.pinProviderAccount(key, username, config.getTeam());
        }
    }

    private String sessionChannel(String key) {
        if (key == null || key.isBlank()) return "";
        int separator = key.indexOf(':');
        return separator > 0 ? key.substring(0, separator) : key;
    }

    private String sessionChatId(String key, String channel) {
        if (key == null || channel == null || channel.isBlank()) return "";
        String prefix = channel + ":";
        String chatId = key.startsWith(prefix) ? key.substring(prefix.length()) : "";
        // QQ Bot route keys are qualified as qqbot:<account>:<kind>:<target>,
        // while channel.send expects the final target (openid/group id).
        if ("qqbot".equals(channel)) {
            String[] parts = chatId.split(":");
            if (parts.length >= 3 && !parts[parts.length - 1].isBlank()) {
                return parts[parts.length - 1];
            }
        }
        return chatId;
    }

    /** External channel sessions remain visible and immutable from the console. */
    boolean isProtectedBotSession(String key) {
        if (key == null || key.isBlank() || key.startsWith("web:")) return false;
        if (key.startsWith("cron-") || key.startsWith("heartbeat:") || key.startsWith("cli:")) return false;
        if (key.startsWith("bot:")) return true;
        if (channelManager == null) return false;

        // Internal Agent/session keys also use the channel:chatId shape.  The
        // channel registry is the authority here; the presence of ':' alone
        // must not turn agent:..., collab:..., or subagent:... into BOT channels.
        String channel = sessionChannel(key);
        return !channel.isBlank() && channelManager.getStatus().containsKey(channel);
    }

    private boolean belongsToBotChannel(String key, String channel) {
        if (key == null || channel == null || key.startsWith("web:")) return false;
        if (("bot:" + channel).equals(key)) return true;
        return isProtectedBotSession(key) && channel.equals(sessionChannel(key));
    }

    /**
     * 手动触发会话压缩。
     */
    private void handleSummarize(HttpExchange exchange, String corsOrigin, String key)
            throws IOException {
        if (agentRuntime == null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Provider 未就绪，请先配置 LLM"), corsOrigin);
            return;
        }
        var summarizer = agentRuntime.getSummarizer();
        if (summarizer == null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("压缩功能未启用，请先在环境配置中开启上下文压缩"), corsOrigin);
            return;
        }
        try {
            // 手动压缩同步化：请求在摘要生成并写回之后才返回，前端只需刷新一次历史，
            // 也不再出现"返回 200 但压缩其实失败/被 revision 冲突丢弃"的假成功。
            var result = summarizer.compactBlocking(key,
                    com.zl.ai.gladosclaw.agent.SessionSummarizer.Trigger.MANUAL, null);
            boolean noWork = "EMPTY_HISTORY".equals(result.reason());
            String message = result.applied()
                    ? String.format("已压缩：%d → %d tokens，保留 %d 条最近消息",
                            result.beforeTokens(), result.afterTokens(), result.afterMessages())
                    : (noWork ? "当前历史不足，无需压缩"
                            : "压缩未完成，本轮历史保持不变：" + (result.errorMessage() == null
                                    ? result.reason() : result.errorMessage()));
            ObjectNode payload = WebUtils.MAPPER.createObjectNode();
            payload.put("success", result.applied() || noWork);
            payload.put("applied", result.applied());
            payload.put("reason", result.reason());
            payload.put("message", message);
            payload.put("beforeTokens", result.beforeTokens());
            payload.put("afterTokens", result.afterTokens());
            payload.put("beforeMessages", result.beforeMessages());
            payload.put("keptMessages", result.afterMessages());
            payload.put("durationMs", result.durationMs());
            WebUtils.sendJson(exchange, 200, payload, corsOrigin);
        } catch (Exception e) {
            logger.error("Failed to summarize", Map.of("key", key, "error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    /**
     * 为 collaborate 工具调用记录附加协同过程详情。
     * 从 collaboration 目录加载匹配的协同记录，将多 Agent 对话历史、
     * 参与者、统计指标等嵌入到工具调用记录的 collaborationDetail 字段中。
     *
     * <p>匹配策略：从 collaborate 工具的 argsSummary 中提取 topic/goal，
     * 与协同记录的 goal 进行匹配。
     *
     * @param toolRecordNode collaborate 工具调用记录的 JSON 节点
     * @param argsSummary    工具调用参数摘要
     */
    private void appendCollaborationDetailToToolRecord(ObjectNode toolRecordNode, String argsSummary) {
        if (collaborationDir == null) {
            logger.info("collaborationDir is null, skip", Map.of());
            return;
        }

        logger.info("Loading collaboration records", Map.of("dir", collaborationDir));
        List<CollaborationRecord> allRecords = CollaborationRecord.loadAll(collaborationDir);
        logger.info("Loaded collaboration records", Map.of("count", allRecords.size(), "dir", collaborationDir));
        if (allRecords.isEmpty()) {
            return;
        }

        // 从 argsSummary 中提取 topic 关键词进行匹配
        // argsSummary 格式示例: {mode=debate, topic=AI 会毁灭人类, roles=[...]}
        CollaborationRecord matchedRecord = null;
        for (CollaborationRecord record : allRecords) {
            if (record.getGoal() != null && argsSummary != null
                    && argsSummary.contains(record.getGoal())) {
                matchedRecord = record;
                break;
            }
        }

        // 降级：取最新的协同记录（按 endTime 排序）
        if (matchedRecord == null && !allRecords.isEmpty()) {
            matchedRecord = allRecords.stream()
                    .max(java.util.Comparator.comparingLong(CollaborationRecord::getEndTime))
                    .orElse(null);
        }

        if (matchedRecord == null) {
            return;
        }

        ObjectNode detail = buildCollaborationDetailNode(matchedRecord);
        toolRecordNode.set("collaborationDetail", detail);
    }

    /**
     * 将 CollaborationRecord 构建为 JSON 节点，包含模式、目标、参与者、
     * 多 Agent 对话历史和统计指标。
     */
    private ObjectNode buildCollaborationDetailNode(CollaborationRecord record) {
        ObjectNode detail = WebUtils.MAPPER.createObjectNode();
        detail.put("mode", record.getMode());
        detail.put("goal", record.getGoal() != null ? record.getGoal() : "");
        detail.put("conclusion", record.getConclusion() != null ? record.getConclusion() : "");
        detail.put("totalRounds", record.getTotalRounds());
        detail.put("status", record.getStatus() != null ? record.getStatus() : "");
        detail.put("startTime", record.getStartTime());
        detail.put("endTime", record.getEndTime());

        // 参与者列表
        if (record.getParticipants() != null && !record.getParticipants().isEmpty()) {
            ArrayNode participantsArray = detail.putArray("participants");
            for (String participant : record.getParticipants()) {
                participantsArray.add(participant);
            }
        }

        // 多 Agent 对话历史
        if (record.getMessages() != null && !record.getMessages().isEmpty()) {
            ArrayNode agentMessages = detail.putArray("agentMessages");
            for (AgentMessage agentMsg : record.getMessages()) {
                ObjectNode agentMsgNode = WebUtils.MAPPER.createObjectNode();
                agentMsgNode.put("agentId", agentMsg.getAgentId() != null ? agentMsg.getAgentId() : "");
                agentMsgNode.put("agentRole", agentMsg.getAgentRole() != null ? agentMsg.getAgentRole() : "");
                agentMsgNode.put("content", agentMsg.getContent() != null ? agentMsg.getContent() : "");
                agentMsgNode.put("timestamp", agentMsg.getTimestamp());
                if (agentMsg.getMessageType() != null) {
                    agentMsgNode.put("messageType", agentMsg.getMessageType().name());
                }
                if (agentMsg.getTargetRole() != null) {
                    agentMsgNode.put("targetRole", agentMsg.getTargetRole());
                }
                agentMessages.add(agentMsgNode);
            }
        }

        // 统计指标
        if (record.getMetrics() != null && !record.getMetrics().isEmpty()) {
            ObjectNode metricsNode = WebUtils.MAPPER.valueToTree(record.getMetrics());
            detail.set("metrics", metricsNode);
        }

        return detail;
    }
}
