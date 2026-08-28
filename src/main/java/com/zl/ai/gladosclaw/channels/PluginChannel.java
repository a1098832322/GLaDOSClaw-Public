package com.zl.ai.gladosclaw.channels;

import com.zl.ai.gladosclaw.bus.InboundMessage;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.bus.OutboundMessage;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.plugin.BridgeProtocol;
import com.zl.ai.gladosclaw.plugin.PluginBridge;
import com.zl.ai.gladosclaw.providers.LLMProvider;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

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
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean startFailed = new AtomicBoolean(false);

    public PluginChannel(String name, String pluginChannelId, String pluginId,
                         PluginBridge bridge, MessageBus bus,
                         Map<String, Object> pluginConfig, List<String> allowFrom) {
        this.name = Objects.requireNonNull(name, "name");
        this.pluginChannelId = Objects.requireNonNull(pluginChannelId, "pluginChannelId");
        this.pluginId = pluginId;
        this.bridge = Objects.requireNonNull(bridge, "bridge");
        this.bus = Objects.requireNonNull(bus, "bus");
        this.pluginConfig = pluginConfig == null ? Map.of() : pluginConfig;
        this.allowFrom = allowFrom == null ? List.of() : List.copyOf(allowFrom);
        bridge.addEventListener(this::handleBridgeEvent);
    }

    @Override public String name() { return name; }

    @Override
    public void start() {
        if (running.get()) return;
        startFailed.set(false);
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
        logger.info("OpenClaw plugin channel started", Map.of("channel", name, "plugin", String.valueOf(pluginId)));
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

    @Override
    public void send(OutboundMessage message) {
        if (!running.get()) throw new IllegalStateException("OpenClaw plugin channel is not running: " + name);
        Map<String, Object> params = new HashMap<>();
        params.put("channel", pluginChannelId);
        params.put("accountId", "default");
        params.put("to", message.getChatId());
        params.put("text", message.getContent());
        params.put("config", pluginConfig);
        BridgeProtocol.Response response = bridge.sendRequest(BridgeProtocol.METHOD_CHANNEL_SEND, params);
        if (response == null) throw new IllegalStateException("OpenClaw plugin channel send timed out");
        if (response.isError()) throw new IllegalStateException(response.error.message);
    }

    @Override public boolean isRunning() { return running.get(); }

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
            logger.error("OpenClaw plugin channel error", Map.of(
                    "channel", name, "error", String.valueOf(event.payload.get("error"))));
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
        InboundMessage inbound = new InboundMessage(name, senderId, chatId, content == null ? "" : content);
        inbound.setSessionKey(sessionKey);
        List<String> media = mediaPaths(context);
        if (!media.isEmpty()) inbound.setMedia(media);
        inbound.setMetadata(metadata(context, ingest));
        bus.publishInbound(inbound);
        logger.info("OpenClaw inbound message published", Map.of(
                "channel", name,
                "chat_id", chatId,
                "sender_id", String.valueOf(senderId),
                "content_length", String.valueOf(content == null ? 0 : content.length())));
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
        putMetadata(result, "messageId", context, "MessageSid", "messageId");
        putMetadata(result, "accountId", context, "AccountId", "accountId");
        putMetadata(result, "chatType", context, "ChatType", "chatType");
        putMetadata(result, "rawBody", context, "RawBody", "rawBody");
        putMetadata(result, "mediaPath", context, "MediaPath", "mediaPath");
        putMetadata(result, "mediaType", context, "MediaType", "mediaType");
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
}
