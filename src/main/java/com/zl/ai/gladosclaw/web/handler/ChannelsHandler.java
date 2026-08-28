package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Dynamic OpenClaw channel registry API. */
public class ChannelsHandler {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    private final Config config;
    private final SecurityMiddleware security;
    private final ChannelManager channelManager;

    public ChannelsHandler(Config config, SecurityMiddleware security, ChannelManager channelManager) {
        this.config = config; this.security = security; this.channelManager = channelManager;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath(), method = exchange.getRequestMethod();
        String cors = config.getGateway().getCorsOrigin();
        try {
            if (WebUtils.API_CHANNELS.equals(path) && "GET".equals(method)) getList(exchange, cors);
            else if (path.startsWith(WebUtils.API_CHANNELS + "/") && "GET".equals(method)) getDetail(exchange, path, cors);
            else if (path.startsWith(WebUtils.API_CHANNELS + "/") && "PUT".equals(method)) update(exchange, path, cors);
            else WebUtils.sendNotFound(exchange, cors);
        } catch (Exception e) {
            logger.error("Channels API error", Map.of("error", String.valueOf(e.getMessage())));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), cors);
        }
    }

    private void getList(HttpExchange exchange, String cors) throws IOException {
        ArrayNode result = WebUtils.MAPPER.createArrayNode();
        channelManager.getStatus().forEach((name, value) -> {
            ObjectNode item = WebUtils.MAPPER.createObjectNode();
            item.put("name", name);
            if (value instanceof Map<?, ?> map) map.forEach((k, v) -> item.set(String.valueOf(k), WebUtils.MAPPER.valueToTree(v)));
            result.add(item);
        });
        WebUtils.sendJson(exchange, 200, result, cors);
    }

    private void getDetail(HttpExchange exchange, String path, String cors) throws IOException {
        String name = path.substring(WebUtils.API_CHANNELS.length() + 1);
        Object value = channelManager.getStatus().get(name);
        if (!(value instanceof Map<?, ?> map)) { WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Channel not found"), cors); return; }
        ObjectNode detail = WebUtils.MAPPER.createObjectNode(); detail.put("name", name);
        map.forEach((k, v) -> detail.set(String.valueOf(k), WebUtils.MAPPER.valueToTree(v)));
        Map<String, Object> settings = config.getChannels().state(name).getSettings();
        Map<String, Object> schema = channelManager.getChannelSchema(name);
        Set<String> configuredSecrets = new HashSet<>();
        Map<String, Object> safeSettings = sanitizeMap(settings, schema, schema, "", configuredSecrets);
        detail.set("configSchema", WebUtils.MAPPER.valueToTree(schema));
        detail.set("settings", WebUtils.MAPPER.valueToTree(safeSettings));
        detail.set("configuredSecrets", WebUtils.MAPPER.valueToTree(configuredSecrets));
        WebUtils.sendJson(exchange, 200, detail, cors);
    }

    private void update(HttpExchange exchange, String path, String cors) throws IOException {
        String name = path.substring(WebUtils.API_CHANNELS.length() + 1);
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if (json == null || !json.isObject() || json.size() == 0
                || (json.has("enabled") && !json.get("enabled").isBoolean())
                || (json.has("settings") && !json.get("settings").isObject())) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Expected enabled:boolean and/or settings:object"), cors); return;
        }
        if (!channelManager.getStatus().containsKey(name)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Channel not found"), cors); return;
        }
        if (json.has("settings")) {
            Map<String, Object> settings = WebUtils.MAPPER.convertValue(
                    json.get("settings"), new TypeReference<Map<String, Object>>() {});
            settings.remove("enabled");
            if (!settings.isEmpty() && !channelManager.updateChannelSettings(name, settings)) {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Channel not found"), cors); return;
            }
        }
        if (json.has("enabled") && !channelManager.setChannelEnabled(name, json.get("enabled").asBoolean())) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Channel not found"), cors); return;
        }
        WebUtils.saveConfig(config, logger);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("通道配置已更新"), cors);
    }

    private static final Object OMIT = new Object();

    private static Map<String, Object> sanitizeMap(Map<String, Object> values,
                                                    Object schema, Map<String, Object> root,
                                                    String prefix, Set<String> configuredSecrets) {
        Map<String, Object> result = new HashMap<>();
        if (values == null) return result;
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            String path = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            Object sanitized = sanitizeValue(entry.getValue(), propertySchema(schema, entry.getKey(), root), root,
                    path, entry.getKey(), configuredSecrets);
            if (sanitized != OMIT) result.put(entry.getKey(), sanitized);
        }
        return result;
    }

    private static Object sanitizeValue(Object value, Object schema, Map<String, Object> root,
                                        String path, String fieldName, Set<String> configuredSecrets) {
        if (isSecretSchema(schema, fieldName, root)) {
            if (value != null && !String.valueOf(value).isBlank()) configuredSecrets.add(path);
            return OMIT;
        }
        Map<String, Object> resolved = schemaMap(resolveSchema(schema, root));
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> source = new HashMap<>();
            map.forEach((key, item) -> source.put(String.valueOf(key), item));
            return sanitizeMap(source, resolved, root, path, configuredSecrets);
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>();
            Object itemSchema = resolved.get("items");
            for (int i = 0; i < list.size(); i++) {
                Object sanitized = sanitizeValue(list.get(i), itemSchema, root,
                        path + "[" + i + "]", fieldName, configuredSecrets);
                if (sanitized != OMIT) result.add(sanitized);
            }
            return result;
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static Object propertySchema(Object schema, String key, Map<String, Object> root) {
        Map<String, Object> resolved = schemaMap(resolveSchema(schema, root));
        Object properties = resolved.get("properties");
        if (properties instanceof Map<?, ?> map && map.containsKey(key)) return map.get(key);
        return resolved.get("additionalProperties");
    }

    private static Object resolveSchema(Object schema, Map<String, Object> root) {
        if (!(schema instanceof Map<?, ?> raw)) return Map.of();
        Map<String, Object> value = new HashMap<>();
        raw.forEach((key, item) -> value.put(String.valueOf(key), item));
        Object ref = value.get("$ref");
        if (ref instanceof String refPath && refPath.startsWith("#/") && root != null) {
            Object current = root;
            for (String part : refPath.substring(2).split("/")) {
                if (!(current instanceof Map<?, ?> map)) return value;
                current = map.get(part);
            }
            if (current instanceof Map<?, ?>) return resolveSchema(current, root);
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> schemaMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new HashMap<>();
            map.forEach((key, item) -> result.put(String.valueOf(key), item));
            return result;
        }
        return Map.of();
    }

    private static boolean isSecretSchema(Object schema, String fieldName, Map<String, Object> root) {
        Map<String, Object> raw = schemaMap(schema);
        Object ref = raw.get("$ref");
        if (ref instanceof String refPath && refPath.toLowerCase().contains("secret")) return true;
        if (Boolean.TRUE.equals(raw.get("writeOnly")) || "password".equalsIgnoreCase(String.valueOf(raw.get("format")))) return true;
        Object anyOf = raw.get("anyOf");
        if (anyOf instanceof List<?> list) {
            for (Object item : list) if (isSecretSchema(item, fieldName, root)) return true;
        }
        String name = fieldName == null ? "" : fieldName.toLowerCase();
        return name.contains("password") || name.contains("secret") || name.equals("token") || name.endsWith("token") || name.equals("apikey");
    }
}
