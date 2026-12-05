package com.zl.ai.gladosclaw.channels;

import com.zl.ai.gladosclaw.bus.InboundMessage;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.bus.OutboundAttachment;
import com.zl.ai.gladosclaw.bus.OutboundMessage;
import com.zl.ai.gladosclaw.config.ChannelSecurityPolicy;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.plugin.BridgeProtocol;
import com.zl.ai.gladosclaw.plugin.PluginBridge;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.security.OutboundMediaPolicy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * OpenClaw channel 的 Java 侧适配器。
 *
 * <p>协议、鉴权、WebSocket 和媒体处理全部由官方 Node 插件完成；这里仅
 * 将插件规范化后的 inbound 事件接入 GLaDOS MessageBus，并把出站文本转回
 * 插件的 outbound.sendText。</p>
 */
public final class PluginChannel implements Channel {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("channels");

    private final String name;
    private final String pluginChannelId;
    private final String pluginId;
    private final PluginBridge bridge;
    private final MessageBus bus;
    private final Map<String, Object> pluginConfig;
    private final List<String> allowFrom;
    private final ChannelAdmissionService admissionService;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean startFailed = new AtomicBoolean(false);
    /** 最近一次失败的脱敏原因（FR-CH-R01 health/lastError）。 */
    private volatile String lastError;
    private final Consumer<BridgeProtocol.Event> bridgeListener;

    /** 受控工作空间根目录，用于媒体附件的包含性校验；为空时只接受内联 data URL。 */
    private final Path workspace;
    /** 通道显式生图命令处理器（FR-13）；未注入时不拦截任何消息。 */
    private volatile ChannelImageCommandHandler imageCommandHandler;
    /** 协商得到的媒体能力；未协商或协商失败时为纯文本（保守默认）。 */
    private volatile ChannelCapabilities negotiatedCapabilities = ChannelCapabilities.textOnly();
    private final AtomicBoolean capabilitiesNegotiated = new AtomicBoolean(false);

    /** 注入通道生图命令处理器（FR-13）；传 null 表示不启用。 */
    public void setImageCommandHandler(ChannelImageCommandHandler handler) {
        this.imageCommandHandler = handler;
    }

    public PluginChannel(String name, String pluginChannelId, String pluginId,
                         PluginBridge bridge, MessageBus bus,
                         Map<String, Object> pluginConfig, List<String> allowFrom) {
        this(name, pluginChannelId, pluginId, bridge, bus, pluginConfig, allowFrom, null, null);
    }

    public PluginChannel(String name, String pluginChannelId, String pluginId,
                         PluginBridge bridge, MessageBus bus,
                         Map<String, Object> pluginConfig, List<String> allowFrom,
                         ChannelAdmissionService admissionService) {
        this(name, pluginChannelId, pluginId, bridge, bus, pluginConfig, allowFrom, admissionService, null);
    }

    public PluginChannel(String name, String pluginChannelId, String pluginId,
                         PluginBridge bridge, MessageBus bus,
                         Map<String, Object> pluginConfig, List<String> allowFrom,
                         ChannelAdmissionService admissionService, Path workspace) {
        this.name = Objects.requireNonNull(name, "name");
        this.pluginChannelId = Objects.requireNonNull(pluginChannelId, "pluginChannelId");
        this.pluginId = pluginId;
        this.bridge = Objects.requireNonNull(bridge, "bridge");
        this.bus = Objects.requireNonNull(bus, "bus");
        this.pluginConfig = pluginConfig == null ? Map.of() : pluginConfig;
        this.allowFrom = allowFrom == null ? List.of() : List.copyOf(allowFrom);
        this.admissionService = admissionService;
        this.workspace = workspace;
        this.bridgeListener = this::handleBridgeEvent;
        bridge.addEventListener(bridgeListener);
    }

    @Override public String name() { return name; }

    @Override public String channelType() { return pluginChannelId; }

    /**
     * 脱敏运行身份（FR-CH-R01）：优先取插件配置里显式声明的身份别名
     * （identity/botUsername/accountId），都不存在时退化为 account:default。
     * 绝不读取/透出 token、secret 类凭据字段。
     */
    @Override
    public String identity() {
        for (String key : List.of("identity", "botUsername", "botUsernameAlias", "accountId")) {
            Object value = pluginConfig.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return sanitizeIdentity(String.valueOf(value));
            }
        }
        return "account:default";
    }

    /** 身份脱敏：截断 + 去凭据形态片段。 */
    private static String sanitizeIdentity(String value) {
        String safe = value.replaceAll("(?i)(token|secret|password|api[_-]?key)=[^&\\s\"]+", "$1=***");
        return safe.length() > 120 ? safe.substring(0, 120) + "…" : safe;
    }

    @Override
    public ChannelHealth health() {
        if (running.get() && !startFailed.get()) return ChannelHealth.running();
        if (lastError != null) return ChannelHealth.error(lastError);
        return ChannelHealth.stopped();
    }

    @Override
    public void start() {
        if (running.get()) return;
        startFailed.set(false);
        try {
            BridgeProtocol.Response configResponse = bridge.sendRequest(BridgeProtocol.METHOD_CONFIG_SET,
                    Map.of("config", pluginConfig));
            if (configResponse == null) throw new IllegalStateException("OpenClaw plugin config injection timed out");
            if (configResponse.isError()) throw new IllegalStateException(configResponse.error.message);
            BridgeProtocol.Response response = bridge.sendRequest(BridgeProtocol.METHOD_CHANNEL_START,
                    Map.of("channel", pluginChannelId, "config", pluginConfig, "accountId", "default"));
            if (response == null) throw new IllegalStateException("OpenClaw plugin channel start timed out");
            if (response.isError()) throw new IllegalStateException(response.error.message);
            started.set(true);
            if (!startFailed.get()) running.set(true);
            lastError = null;
            logger.info("OpenClaw plugin channel started", Map.of("channel", name, "plugin", String.valueOf(pluginId)));
            // 启动成功后协商一次媒体能力；失败只影响媒体，不影响文本（内部已兜底）。
            refreshCapabilities();
        } catch (RuntimeException e) {
            // 凭据/插件缺失只影响本渠道：记录脱敏原因供状态页诊断，再向上抛出
            lastError = ChannelHealth.sanitize(e.getMessage());
            startFailed.set(true);
            running.set(false);
            throw e;
        }
    }

    @Override
    public void stop() {
        boolean wasStarted = started.getAndSet(false);
        running.set(false);
        if (!wasStarted) return;
        BridgeProtocol.Response response = bridge.sendRequest(BridgeProtocol.METHOD_CHANNEL_STOP,
                Map.of("channel", pluginChannelId, "accountId", "default", "config", pluginConfig));
        if (response != null && response.isError()) {
            logger.warn("OpenClaw plugin channel stop failed", Map.of("channel", name, "error", response.error.message));
        }
    }

    /**
     * 媒体能力画像（FR-BOT-M03）。
     *
     * <p>首次调用时向插件协商一次并缓存；插件未实现 {@code channel.capabilities}、
     * 协商超时或返回不可解析结果时退化为纯文本，保证旧插件仍可发送文本。</p>
     */
    @Override
    public ChannelCapabilities capabilities() {
        if (!capabilitiesNegotiated.get()) negotiateCapabilities();
        return negotiatedCapabilities;
    }

    /** 主动重新协商（插件热更新或能力声明变化后调用）。 */
    public ChannelCapabilities refreshCapabilities() {
        capabilitiesNegotiated.set(false);
        return capabilities();
    }

    private void negotiateCapabilities() {
        if (!capabilitiesNegotiated.compareAndSet(false, true)) return;
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("channel", pluginChannelId);
            if (pluginId != null) params.put("pluginId", pluginId);
            params.put("accountId", "default");
            params.put("config", pluginConfig);
            BridgeProtocol.Response response = bridge.sendRequest(
                    BridgeProtocol.METHOD_CHANNEL_CAPABILITIES, params);
            if (response == null || response.isError()) {
                // 旧插件不认识该方法 → 保守退化为纯文本，不影响文本发送
                negotiatedCapabilities = ChannelCapabilities.textOnly();
                logger.info("Plugin channel does not negotiate media capabilities; text only", Map.of(
                        "channel", name,
                        "reason", response == null ? "timeout" : String.valueOf(response.error.message)));
                return;
            }
            // 插件声明的平台限制只能更严格，不能让核心上限失效
            negotiatedCapabilities = coreCeiling().stricterOf(
                    ChannelCapabilities.fromBridgeResult(response.result));
            logger.info("Plugin channel media capabilities negotiated", Map.of(
                    "channel", name,
                    "image", negotiatedCapabilities.image(),
                    "file", negotiatedCapabilities.file(),
                    "supportsDataUrl", negotiatedCapabilities.supportsDataUrl()));
        } catch (RuntimeException e) {
            negotiatedCapabilities = ChannelCapabilities.textOnly();
            logger.warn("Media capability negotiation failed; falling back to text only", Map.of(
                    "channel", name,
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** 核心允许的最大媒体能力上限；插件声明只能在其之内收紧。 */
    private static ChannelCapabilities coreCeiling() {
        return new ChannelCapabilities(true, true, true, true, true, true, true,
                OutboundMediaPolicy.MAX_IMAGE_BYTES, OutboundMediaPolicy.MAX_FILE_BYTES,
                OutboundMediaPolicy.MAX_ATTACHMENTS, OutboundMediaPolicy.MAX_TURN_BYTES,
                true, true, "single");
    }

    /**
     * 发送文本与（可选）媒体附件（FR-BOT-M01）。
     *
     * <p>语义保证：</p>
     * <ul>
     *   <li>附件先按通道能力与 {@link OutboundMediaPolicy} 校验；被拒绝的附件
     *       <b>绝不静默丢弃</b>，一律以明确说明并入本条文本；</li>
     *   <li>插件只支持文本时，文本照常发送并附上"当前 BOT 通道不支持发送图片/文件"；</li>
     *   <li>媒体发送失败时，文本已经先送达，失败原因由插件结构化返回后补发说明；</li>
     *   <li>只有传输层失败（超时/协议错误）才抛异常，避免 ChannelManager 对
     *       部分媒体失败做无意义的重试风暴。</li>
     * </ul>
     */
    @Override
    public void send(OutboundMessage message) {
        if (!running.get()) throw new IllegalStateException("OpenClaw plugin channel is not running: " + name);
        ChannelCapabilities caps = capabilities();
        List<OutboundAttachment> requested = message.getAttachments();

        List<OutboundAttachment> sendable = List.of();
        List<OutboundMediaPolicy.Rejected> rejected = List.of();
        if (!requested.isEmpty()) {
            OutboundMediaPolicy.Decision decision = evaluateAttachments(requested, caps);
            sendable = decision.accepted();
            rejected = decision.rejected();
        }

        StringBuilder text = new StringBuilder(message.getContent() == null ? "" : message.getContent());
        if (!rejected.isEmpty()) appendRejectionNotice(text, rejected);
        if (text.length() == 0 && sendable.isEmpty()) text.append("(无内容)");

        Map<String, Object> params = new HashMap<>();
        params.put("channel", pluginChannelId);
        params.put("accountId", "default");
        params.put("to", message.getChatId());
        params.put("text", text.toString());
        params.put("config", pluginConfig);
        if (!sendable.isEmpty()) {
            List<Map<String, Object>> wireAttachments = new ArrayList<>();
            for (OutboundAttachment attachment : sendable) wireAttachments.add(attachment.toWireMap());
            params.put("attachments", wireAttachments);
        }

        BridgeProtocol.Response response = bridge.sendRequest(BridgeProtocol.METHOD_CHANNEL_SEND, params);
        if (response == null) throw new IllegalStateException("OpenClaw plugin channel send timed out");
        if (response.isError()) throw new IllegalStateException(response.error.message);

        auditMediaSend(message, caps, sendable, rejected);
        recordAttachmentReceipts(message, response.result, sendable);
        reportAttachmentFailures(message, response.result, sendable);
    }

    /** 按通道能力过滤形态，再交给统一媒体安全边界校验。 */
    private OutboundMediaPolicy.Decision evaluateAttachments(List<OutboundAttachment> requested,
                                                             ChannelCapabilities caps) {
        if (!caps.supportsMedia()) {
            List<OutboundMediaPolicy.Rejected> all = new ArrayList<>();
            for (OutboundAttachment attachment : requested) {
                if (attachment == null) continue;
                all.add(new OutboundMediaPolicy.Rejected(attachment.displayName(),
                        OutboundMediaPolicy.Rejection.SCOPE_DENIED, "当前 BOT 通道不支持发送图片/文件"));
            }
            return new OutboundMediaPolicy.Decision(List.of(), all);
        }
        List<OutboundAttachment> supported = new ArrayList<>();
        List<OutboundMediaPolicy.Rejected> unsupported = new ArrayList<>();
        for (OutboundAttachment attachment : requested) {
            if (attachment == null) continue;
            if (caps.supports(attachment.getKind())) {
                supported.add(attachment);
            } else {
                unsupported.add(new OutboundMediaPolicy.Rejected(attachment.displayName(),
                        OutboundMediaPolicy.Rejection.SCOPE_DENIED,
                        "当前 BOT 通道不支持发送该类型附件"));
            }
        }
        OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                supported, mediaScope(), workspace);
        if (unsupported.isEmpty()) return decision;
        List<OutboundMediaPolicy.Rejected> merged = new ArrayList<>(unsupported);
        merged.addAll(decision.rejected());
        return new OutboundMediaPolicy.Decision(decision.accepted(), merged);
    }

    /** 当前通道策略允许的媒体外发范围；未配置时默认只允许图片（§7.2）。 */
    private OutboundMediaPolicy.MediaScope mediaScope() {
        try {
            return ChannelSecurityPolicy.fromSettings(channelSettings()).getMediaOutbound();
        } catch (RuntimeException e) {
            return OutboundMediaPolicy.MediaScope.IMAGES_ONLY;
        }
    }

    /** 取本通道在插件配置里的 settings 节点（含 Web 控制台写入的 security）。 */
    private Map<String, Object> channelSettings() {
        Map<String, Object> channels = asMap(pluginConfig.get("channels"));
        if (channels == null) return Map.of();
        return asMap(channels.get(pluginChannelId));
    }

    /** 把被拒绝的附件以稳定模板并入本条文本，绝不静默丢弃。 */
    private static void appendRejectionNotice(StringBuilder text, List<OutboundMediaPolicy.Rejected> rejected) {
        StringBuilder notice = new StringBuilder();
        for (OutboundMediaPolicy.Rejected item : rejected) {
            notice.append("\n· ").append(item.fileName()).append("：").append(item.detail());
        }
        if (text.length() > 0) text.append("\n\n");
        text.append("以下附件未能发送：").append(notice);
    }

    /** 媒体发送审计（§9.1）：只记结构化维度，不记 base64、Token 或签名 URL。 */
    private void auditMediaSend(OutboundMessage message, ChannelCapabilities caps,
                                List<OutboundAttachment> sent, List<OutboundMediaPolicy.Rejected> rejected) {
        if (sent.isEmpty() && rejected.isEmpty()) return;
        List<Map<String, Object>> sentView = new ArrayList<>();
        for (OutboundAttachment attachment : sent) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("kind", attachment.getKind().wireValue());
            item.put("mimeType", attachment.getMimeType());
            item.put("sizeBytes", attachment.getSizeBytes());
            if (attachment.getSha256() != null) item.put("sha256", attachment.getSha256());
            sentView.add(item);
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("channel", name);
        extra.put("channelType", channelType());
        extra.put("chatId", logAlias(message.getChatId()));
        extra.put("sessionKey", message.getSessionKey());
        extra.put("attachmentCount", sent.size());
        extra.put("attachments", sentView);
        extra.put("rejectedCount", rejected.size());
        if (!rejected.isEmpty()) {
            extra.put("rejected", rejected.stream()
                    .map(item -> item.fileName() + ":" + item.reason().name()).toList());
        }
        extra.put("capability", caps.image() ? (caps.file() ? "image+file" : "image") : "text");
        AuditLog.event("bot.media.send", "channel:" + name, message.getChatId(), "SENT", extra);
    }

    /**
     * 插件结构化返回的逐附件失败：文本已先送达，这里补发一条纯文本说明。
     * 不做重试——重试由用户显式重新请求，避免媒体失败放大成发送风暴。
     */
    @SuppressWarnings("unchecked")
    /**
     * 记录出站附件的结构化发送结果（需求 FR-13.4）。
     *
     * <p>插件返回的 {@code sent[]} 携带平台回执标识时写入审计，便于对账；
     * 只记脱敏后的标识与元数据，不记 dataUrl/签名 URL/图片正文。</p>
     */
    private void recordAttachmentReceipts(OutboundMessage message, Map<String, Object> result,
                                          List<OutboundAttachment> sent) {
        if (result == null || sent.isEmpty()) return;
        Object sentItems = result.get("sent");
        if (!(sentItems instanceof List<?> list) || list.isEmpty()) return;
        List<String> receipts = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> raw)) continue;
            Object receipt = raw.get("receiptId") != null ? raw.get("receiptId")
                    : raw.get("messageId") != null ? raw.get("messageId") : raw.get("id");
            Object rawFileName = raw.get("fileName");
            String fileName = rawFileName == null ? "attachment" : String.valueOf(rawFileName);
            // 平台回执可能包含可回放的标识：只记哈希前缀，避免泄露
            String safeReceipt = receipt == null ? "none" : sha256Prefix(String.valueOf(receipt));
            receipts.add(fileName + ":" + safeReceipt);
        }
        if (receipts.isEmpty()) return;
        AuditLog.event("bot.media.send", "channel:" + name, message.getChatId(),
                "ATTACHMENT_SENT", Map.of(
                        "channel", name,
                        "chatId", logAlias(message.getChatId()),
                        "receipts", receipts));
    }

    /** 平台回执标识只以短哈希形式落审计（不可回放、不可关联到具体消息）。 */
    private static String sha256Prefix(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 4; i++) hex.append(String.format("%02x", digest[i]));
            return hex.toString();
        } catch (Exception e) {
            return "unavailable";
        }
    }

    private void reportAttachmentFailures(OutboundMessage message, Map<String, Object> result,
                                          List<OutboundAttachment> sent) {
        if (result == null || sent.isEmpty()) return;
        Object failed = result.get("failed");
        if (!(failed instanceof List<?> list) || list.isEmpty()) return;
        StringBuilder notice = new StringBuilder("以下附件发送失败：");
        List<String> reasons = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> raw)) continue;
            Map<String, Object> entry = new HashMap<>();
            raw.forEach((key, value) -> entry.put(String.valueOf(key), value));
            String fileName = String.valueOf(entry.getOrDefault("fileName", "attachment"));
            String reason = String.valueOf(entry.getOrDefault("reason", "未知原因"));
            notice.append("\n· ").append(fileName).append("：").append(reason);
            reasons.add(fileName + ":" + reason);
        }
        AuditLog.denied("bot.media.send", "channel:" + name, message.getChatId(),
                "ATTACHMENT_FAILED", Map.of(
                        "channel", name,
                        "chatId", logAlias(message.getChatId()),
                        "failures", reasons));
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("channel", pluginChannelId);
            params.put("accountId", "default");
            params.put("to", message.getChatId());
            params.put("text", notice.toString());
            params.put("config", pluginConfig);
            bridge.sendRequest(BridgeProtocol.METHOD_CHANNEL_SEND, params);
        } catch (RuntimeException e) {
            logger.warn("Failed to report attachment failures to user", Map.of(
                    "channel", name,
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    @Override public boolean isRunning() { return running.get(); }

    public void close() {
        stop();
        bridge.removeEventListener(bridgeListener);
    }

    /** Refreshes the channel-specific settings after an in-console edit. */
    @SuppressWarnings("unchecked")
    public void updateSettings(Map<String, Object> settings) {
        if (settings == null) return;
        Object channels = pluginConfig.get("channels");
        if (channels instanceof Map<?, ?> rawChannels) {
            Map<Object, Object> channelConfigs = (Map<Object, Object>) rawChannels;
            Object current = channelConfigs.get(pluginChannelId);
            if (current instanceof Map<?, ?> rawCurrent) {
                Map<Object, Object> currentConfig = (Map<Object, Object>) rawCurrent;
                settings.forEach((key, value) -> currentConfig.put(key, mergeSetting(currentConfig.get(key), value)));
            } else {
                Map<Object, Object> newConfig = new HashMap<>();
                newConfig.putAll(settings);
                channelConfigs.put(pluginChannelId, newConfig);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Object mergeSetting(Object existing, Object incoming) {
        if (existing instanceof Map<?, ?> oldMap && incoming instanceof Map<?, ?> newMap) {
            Map<Object, Object> merged = new HashMap<>();
            merged.putAll((Map<Object, Object>) oldMap);
            newMap.forEach((key, value) -> merged.put(key, mergeSetting(merged.get(key), value)));
            return merged;
        }
        return incoming;
    }

    @Override
    public boolean isAllowed(String senderId) {
        return allowFrom.isEmpty() || (senderId != null && allowFrom.contains(senderId));
    }

    @Override public boolean supportsStreaming() { return false; }
    @Override public LLMProvider.StreamCallback createStreamingCallback(String chatId) { return null; }

    private void handleBridgeEvent(BridgeProtocol.Event event) {
        if (event == null || event.payload == null) return;
        Object eventChannel = event.payload.get("channel");
        if (eventChannel != null && !pluginChannelId.equals(String.valueOf(eventChannel))) return;
        if ("channel.status".equals(event.event)) {
            Object status = event.payload.get("status");
            if (status instanceof Map<?, ?> map && map.containsKey("running")) {
                boolean isRunning = Boolean.TRUE.equals(map.get("running"));
                if (!isRunning) startFailed.set(true);
                running.set(isRunning);
            }
            return;
        }
        if ("channel.error".equals(event.event)) {
            startFailed.set(true);
            running.set(false);
            Object error = event.payload.get("error");
            lastError = ChannelHealth.sanitize(String.valueOf(error));
            logger.error("OpenClaw plugin channel error", Map.of(
                    "channel", name, "error", ChannelHealth.sanitize(String.valueOf(error))));
            return;
        }
        if (!"channel.inbound".equals(event.event)) return;

        Map<String, Object> context = asMap(event.payload.get("context"));
        Map<String, Object> ingest = asMap(event.payload.get("ingest"));
        logger.info("OpenClaw inbound event received", Map.of(
                "channel", name,
                "context_keys", context.keySet().toString(),
                "ingest_keys", ingest.keySet().toString()));
        String senderId = firstString(context, "SenderId", "senderId", "sender", "From", "from");
        if (senderId == null) senderId = nestedString(context, "sender", "id");
        // OpenClaw 的标准上下文是扁平结构：ChatId 是会话目标，To 是回复目标。
        // 优先使用这两个规范字段，再兼容旧桥接版本的嵌套结构和 From/To 字段。
        String chatId = firstString(context, "ChatId", "chatId", "To", "to");
        if (chatId == null) chatId = nestedString(context, "reply", "to");
        if (chatId == null) chatId = nestedString(context, "conversation", "id");
        if (chatId == null) {
            chatId = firstString(context, "conversationId", "ConversationId", "From", "from");
        }
        String content = firstString(context, "BodyForAgent", "bodyForAgent", "Body", "body", "textForAgent", "Text");
        if (content == null) content = nestedString(context, "message", "bodyForAgent");
        if (content == null) content = nestedString(context, "message", "body");
        String sessionKey = firstString(context, "SessionKey", "sessionKey", "RouteSessionKey", "routeSessionKey");
        if (sessionKey == null) sessionKey = nestedString(context, "route", "routeSessionKey");
        if (chatId == null || chatId.isBlank()) chatId = firstString(ingest, "chatId", "From", "from", "to");
        if (senderId == null || senderId.isBlank()) senderId = firstString(ingest, "senderId", "from", "From");
        if (content == null) content = firstString(ingest, "textForAgent", "rawText", "content");
        if (chatId == null || chatId.isBlank()) chatId = sessionKey;
        if (chatId == null || chatId.isBlank()) {
            logger.warn("Dropping OpenClaw inbound event without target", Map.of("channel", name));
            return;
        }
        if (!isAllowed(senderId)) {
            logger.info("OpenClaw inbound blocked by allowFrom", Map.of("channel", name, "sender", String.valueOf(senderId)));
            return;
        }
        // FR-BOT-S06：远程审批命令必须在进入 MessageBus 之前被消费，
        // 模型既看不到审批码，也无法生成审批命令来自批准。
        BotApprovalCommandInterceptor.Result approvalCommand = BotApprovalCommandInterceptor.intercept(
                name, senderId, chatId, content, channelSettings(),
                allowFrom, admissionService == null ? null : admissionService.getPairingStore());
        if (approvalCommand.handled()) {
            if (approvalCommand.reply() != null && !approvalCommand.reply().isBlank()) {
                try {
                    send(new OutboundMessage(name, chatId, approvalCommand.reply()));
                } catch (RuntimeException e) {
                    logger.warn("Failed to send approval command response", Map.of(
                            "channel", name, "chat_id", logAlias(chatId),
                            "error", String.valueOf(e.getMessage())));
                }
            }
            logger.info("OpenClaw inbound consumed as approval command", Map.of(
                    "channel", name, "chat_id", logAlias(chatId), "sender_id", logAlias(senderId)));
            return;
        }
        // FR-13.1：显式生图命令（/draw 等）必须在进入 MessageBus 之前被消费——
        // 提示词不经主聊天模型改写，也不产生任何聊天轮次。
        ChannelImageCommandHandler imageCommands = imageCommandHandler;
        if (imageCommands != null) {
            List<String> mediaPaths = mediaPaths(context);
            if (imageCommands.handle(name, chatId, sessionKey, senderId, content, mediaPaths, this::send)) {
                logger.info("OpenClaw inbound consumed as image command", Map.of(
                        "channel", name, "chat_id", logAlias(chatId), "sender_id", logAlias(senderId)));
                return;
            }
        }
        Map<String, String> inboundMetadata = metadata(context, ingest);
        if (admissionService != null) {
            ChannelAdmissionService.Admission admission = admissionService.admit(
                    name, senderId, chatId, inboundMetadata, content == null ? "" : content);
            if (!admission.allowed()) {
                logger.info("OpenClaw inbound blocked by channel admission", Map.of(
                        "channel", name, "sender", String.valueOf(senderId), "reason", admission.reason()));
                if (admission.shouldReply() && admission.reply() != null && !admission.reply().isBlank()) {
                    try {
                        send(new OutboundMessage(name, chatId, admission.reply()));
                    } catch (RuntimeException e) {
                        logger.warn("Failed to send channel admission response", Map.of(
                                "channel", name, "chat_id", chatId, "error", String.valueOf(e.getMessage())));
                    }
                }
                return;
            }
        }
        InboundMessage inbound = new InboundMessage(name, senderId, chatId, content == null ? "" : content);
        inbound.setSessionKey(sessionKey);
        List<String> media = mediaPaths(context);
        if (!media.isEmpty()) inbound.setMedia(media);
        inbound.setMetadata(inboundMetadata);
        bus.publishInbound(inbound);
        // FR-CH-R02：minimal（默认）下日志输出不可逆别名，防渠道 ID/发送者身份入日志
        logger.info("OpenClaw inbound message published", Map.of(
                "channel", name,
                "chat_id", logAlias(chatId),
                "sender_id", logAlias(senderId),
                "content_length", String.valueOf(content == null ? 0 : content.length())));
    }

    /** 日志标识别名：admission 缺失时保守取 minimal。 */
    private String logAlias(String raw) {
        if (admissionService != null) return admissionService.sessionIdAlias(name, raw);
        return ChannelContextRedactor.alias(name, raw);
    }

    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new HashMap<>();
            map.forEach((k, v) -> result.put(String.valueOf(k), v));
            return result;
        }
        return Collections.emptyMap();
    }

    private static String firstString(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null && !(value instanceof Map<?, ?>) && !(value instanceof List<?>)
                    && !String.valueOf(value).isBlank()) return String.valueOf(value);
        }
        return null;
    }

    private static String nestedString(Map<String, Object> map, String... keys) {
        Object current = map;
        for (String key : keys) {
            if (!(current instanceof Map<?, ?> nested)) return null;
            current = nested.get(key);
        }
        return current == null || String.valueOf(current).isBlank() ? null : String.valueOf(current);
    }

    private static Map<String, String> metadata(Map<String, Object> context, Map<String, Object> ingest) {
        Map<String, String> result = new HashMap<>();
        putMetadataFallback(result, "messageId", context, ingest, "MessageSid", "messageId");
        putMetadataFallback(result, "accountId", context, ingest, "AccountId", "accountId");
        putMetadataFallback(result, "chatType", context, ingest, "ChatType", "chatType");
        putMetadataFallback(result, "mentioned", context, ingest, "Mentioned", "mentioned", "IsMentioned", "isMentioned");
        putMetadataFallback(result, "rawBody", context, ingest, "RawBody", "rawBody");
        putMetadataFallback(result, "mediaPath", context, ingest, "MediaPath", "mediaPath");
        putMetadataFallback(result, "mediaType", context, ingest, "MediaType", "mediaType");
        if (result.isEmpty() && !ingest.isEmpty()) result.put("bridge", "openclaw");
        return result;
    }

    private static List<String> mediaPaths(Map<String, Object> context) {
        Object value = context.get("MediaPaths");
        if (value == null) value = context.get("mediaPaths");
        if (value instanceof List<?> list) {
            List<String> paths = new ArrayList<>();
            for (Object item : list) if (item != null && !String.valueOf(item).isBlank()) paths.add(String.valueOf(item));
            return paths;
        }
        String single = firstString(context, "MediaPath", "mediaPath");
        return single == null ? List.of() : List.of(single);
    }

    private static void putMetadata(Map<String, String> result, String name,
                                    Map<String, Object> source, String... keys) {
        String value = firstString(source, keys);
        if (value != null) result.put(name, value);
    }

    private static void putMetadataFallback(Map<String, String> result, String name,
                                            Map<String, Object> primary, Map<String, Object> fallback,
                                            String... keys) {
        putMetadata(result, name, primary, keys);
        if (!result.containsKey(name)) putMetadata(result, name, fallback, keys);
    }
}
