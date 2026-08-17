package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.config.ChannelsConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 处理通道管理 API（/api/channels）。
 */
public class ChannelsHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final ChannelManager channelManager;

    /**
     * 构造 ChannelsHandler，注入全局配置、安全中间件与通道管理器。
     */
    public ChannelsHandler(Config config, SecurityMiddleware security, ChannelManager channelManager) {
        this.config = config;
        this.security = security;
        this.channelManager = channelManager;
    }

    /**
     * 入口路由：预检通过后，按路径分发列表、详情查询或更新操作。
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (WebUtils.API_CHANNELS.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleGetChannels(exchange, corsOrigin);
            } else if (path.startsWith(WebUtils.API_CHANNELS + WebUtils.PATH_SEPARATOR)
                    && (WebUtils.HTTP_METHOD_GET.equals(method))) {
                handleGetChannelDetail(exchange, path, corsOrigin);
            } else if (path.startsWith(WebUtils.API_CHANNELS + WebUtils.PATH_SEPARATOR)
                    && ((WebUtils.HTTP_METHOD_PUT.equals(method) || WebUtils.HTTP_METHOD_POST.equals(method)) || WebUtils.HTTP_METHOD_POST.equals(method))) {
                handleUpdateChannel(exchange, path, corsOrigin);
            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Channels API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson(e.getMessage()), corsOrigin);
        }
    }

    /**
     * 返回所有通道的名称及启用状态列表。
     */
    private void handleGetChannels(HttpExchange exchange, String corsOrigin) throws IOException {
        ArrayNode channels = WebUtils.MAPPER.createArrayNode();
        ChannelsConfig cc = config.getChannels();
        addChannelInfo(channels, WebUtils.CHANNEL_DINGTALK, cc.getDingtalk().isEnabled());
        WebUtils.sendJson(exchange, 200, channels, corsOrigin);
    }

    /**
     * 返回指定通道的详细配置（密阥字段自动脲码）。
     * 通道不存在时返回 404。
     */
    private void handleGetChannelDetail(HttpExchange exchange, String path, String corsOrigin) throws IOException {
        String channelName = path.substring(WebUtils.API_CHANNELS.length() + 1);
        ObjectNode detail = getChannelDetail(channelName);
        if (detail != null) {
            WebUtils.sendJson(exchange, 200, detail, corsOrigin);
        } else {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Channel not found"), corsOrigin);
        }
    }

    /**
     * 更新指定通道的配置并持久化。
     * 更新失败时返回 400。
     */
    private void handleUpdateChannel(HttpExchange exchange, String path, String corsOrigin) throws IOException {
        String channelName = path.substring(WebUtils.API_CHANNELS.length() + 1);
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        boolean success = updateChannelConfig(channelName, json);
        if (success) {
            WebUtils.saveConfig(config, logger);
            // 通知 ChannelManager 重新加载该通道，使配置立即生效
            if (channelManager != null) {
                channelManager.reloadChannel(channelName);
            }
            WebUtils.sendJson(exchange, 200, WebUtils.successJson("通道配置已保存"), corsOrigin);
        } else {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Update failed"), corsOrigin);
        }
    }

    /**
     * 向 channels 数组追加一个包含 name 与 enabled 字段的节点。
     */
    private void addChannelInfo(ArrayNode channels, String name, boolean enabled) {
        ObjectNode channel = WebUtils.MAPPER.createObjectNode();
        channel.put("name", name);
        channel.put("enabled", enabled);
        channels.add(channel);
    }

    /**
     * 根据通道名获取详情节点。
     * 不支持的通道名返回 null。
     */
    private ObjectNode getChannelDetail(String name) {
        ObjectNode detail = WebUtils.MAPPER.createObjectNode();
        detail.put("name", name);
        ChannelsConfig cc = config.getChannels();
        return switch (name) {
            case WebUtils.CHANNEL_DINGTALK -> {
                detail.put("enabled", cc.getDingtalk().isEnabled());
                detail.put("clientId", cc.getDingtalk().getClientId());
                detail.put("clientSecret", WebUtils.maskSecret(cc.getDingtalk().getClientSecret()));
                detail.set("allowFrom", WebUtils.MAPPER.valueToTree(cc.getDingtalk().getAllowFrom()));
                yield detail;
            }
            default -> null;
        };
    }

    /**
     * 根据通道名将请求中的字段写入对应的配置对象。
     * 不支持的通道名返回 false。
     */
    private boolean updateChannelConfig(String name, JsonNode json) {
        ChannelsConfig cc = config.getChannels();
        return switch (name) {
            case WebUtils.CHANNEL_DINGTALK -> { updateDingtalkConfig(cc, json);  yield true; }
            default -> false;
        };
    }

    /** 更新钉钉配置：enabled、clientId、clientSecret 及 allowFrom（已脲码时跳过）。 */
    private void updateDingtalkConfig(ChannelsConfig cc, JsonNode json) {
        if (json.has("enabled"))    cc.getDingtalk().setEnabled(json.get("enabled").asBoolean());
        if (json.has("clientId"))   cc.getDingtalk().setClientId(json.get("clientId").asText());
        if (json.has("clientSecret") && !WebUtils.isSecretMasked(json.get("clientSecret").asText()))
            cc.getDingtalk().setClientSecret(json.get("clientSecret").asText());
        if (json.has("allowFrom")) {
            List<String> allowFrom = WebUtils.MAPPER.convertValue(json.get("allowFrom"),
                com.fasterxml.jackson.databind.type.TypeFactory.defaultInstance().constructCollectionType(List.class, String.class));
            // 原地更新列表，避免 BaseChannel 中缓存的引用失效
            List<String> currentList = cc.getDingtalk().getAllowFrom();
            currentList.clear();
            currentList.addAll(allowFrom);
        }
    }
}
