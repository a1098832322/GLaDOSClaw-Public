package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.config.ChannelSecurityPolicy;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.security.OperatorScopes;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/** Dynamic OpenClaw channel registry API. */
@RequiredArgsConstructor
public class ChannelsHandler {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    private final Config config;
    private final SecurityMiddleware security;
    private final ChannelManager channelManager;

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath(), method = exchange.getRequestMethod();
        String cors = config.getGateway().getCorsOrigin();
        String username = security.currentUsername(exchange);
        try {
            PairingRoute pairing = pairingRoute(path);
            SecurityRoute securityRoute = securityRoute(path);
            if (pairing != null) {
                // FR-CH-R04：配对批准/撤销需要 operator.approvals
                if (!requireScope(exchange, cors, username, OperatorScopes.APPROVALS)) return;
                handlePairing(exchange, method, pairing, cors, username);
            }
            else if (securityRoute != null) {
                // FR-BOT-S07：读取用 read/channels，修改必须 channels + approvals
                if ("GET".equals(method)) {
                    if (!requireScope(exchange, cors, username, OperatorScopes.READ)) return;
                    getChannelSecurity(exchange, securityRoute.channel(), cors);
                } else if ("PUT".equals(method)) {
                    if (!requireScope(exchange, cors, username, OperatorScopes.CHANNELS)) return;
                    if (!requireScope(exchange, cors, username, OperatorScopes.APPROVALS)) return;
                    updateChannelSecurity(exchange, securityRoute.channel(), cors, username);
                } else if ("POST".equals(method) && "test".equals(securityRoute.action())) {
                    if (!requireScope(exchange, cors, username, OperatorScopes.READ)) return;
                    testChannelSecurity(exchange, securityRoute.channel(), cors);
                } else {
                    WebUtils.sendNotFound(exchange, cors);
                }
            }
            else if (WebUtils.API_CHANNELS.equals(path) && "POST".equals(method)) {
                // FR-CH-R04：渠道创建需要 operator.channels
                if (!requireScope(exchange, cors, username, OperatorScopes.CHANNELS)) return;
                create(exchange, cors, username);
            }
            else if (WebUtils.API_CHANNELS.equals(path) && "GET".equals(method)) {
                if (!requireScope(exchange, cors, username, OperatorScopes.READ)) return;
                getList(exchange, cors);
            }
            else if (path.startsWith(WebUtils.API_CHANNELS + "/") && "GET".equals(method)) {
                if (!requireScope(exchange, cors, username, OperatorScopes.READ)) return;
                getDetail(exchange, path, cors);
            }
            else if (path.startsWith(WebUtils.API_CHANNELS + "/") && "PUT".equals(method)) {
                if (!requireScope(exchange, cors, username, OperatorScopes.CHANNELS)) return;
                update(exchange, path, cors, username);
            }
            else WebUtils.sendNotFound(exchange, cors);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), cors);
        } catch (Exception e) {
            logger.error("Channels API error", Map.of("error", String.valueOf(e.getMessage())));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), cors);
        }
    }

    /** FR-CH-R04：scope 校验；未通过时记录审计事件并返回 403。 */
    private boolean requireScope(HttpExchange exchange, String cors, String username, String scope) throws IOException {
        if (OperatorAuthorization.hasScope(config, username, scope)) return true;
        AuditLog.denied("channel.api", username, exchange.getRequestURI().getPath(), "missing " + scope);
        WebUtils.sendJson(exchange, 403, WebUtils.errorJson("缺少 " + scope + " 权限"), cors);
        return false;
    }

    /**
     * POST /api/channels（FR-CH-R04）：创建渠道配置。
     * 校验唯一 ID、合法名称与安全闭集取值；默认 disabled（安全默认），返回 201。
     */
    private void create(HttpExchange exchange, String cors, String username) throws IOException {
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String id = json == null || !json.isObject() ? null : text(json, "id");
        if (id == null || !id.matches("[A-Za-z0-9._-]{1,64}")) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("渠道 ID 必须为 1-64 位字母数字/._-"), cors);
            return;
        }
        if (config.getChannels().getEntries().containsKey(id)) {
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson("渠道 ID 已存在: " + id), cors);
            return;
        }
        boolean enabled = json.has("enabled") && json.get("enabled").isBoolean() && json.get("enabled").asBoolean();
        Map<String, Object> settings = json.has("settings") && json.get("settings").isObject()
                ? WebUtils.MAPPER.convertValue(json.get("settings"), new TypeReference<Map<String, Object>>() {})
                : new HashMap<>();
        settings.remove("enabled");
        // 闭集校验：dmPolicy/groupPolicy/contextVisibility 非法值直接 400，配置不变
        ChannelManager.validateClosedSetSettings(id, settings);
        config.getChannels().putEntry(id, Map.of("enabled", enabled));
        if (!settings.isEmpty()) config.getChannels().updateSettings(id, settings);
        WebUtils.saveConfig(config, logger);
        AuditLog.event("channel.create", username, id, enabled ? "created_enabled" : "created_disabled");
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("id", id);
        result.put("enabled", enabled);
        WebUtils.sendJson(exchange, 201, result, cors);
    }

    private void handlePairing(HttpExchange exchange, String method, PairingRoute route, String cors,
                               String username) throws IOException {
        if (!channelManager.getStatus().containsKey(route.channel())) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Channel not found"), cors);
            return;
        }
        if ("GET".equals(method) && route.action() == null) {
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("channel", route.channel());
            result.set("pairings", pairingNodes(route.channel()));
            WebUtils.sendJson(exchange, 200, result, cors);
            return;
        }
        if (!"POST".equals(method) || route.action() == null) {
            WebUtils.sendNotFound(exchange, cors);
            return;
        }
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if ("approve".equals(route.action())) {
            String code = text(json, "code");
            if (code == null) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("code is required"), cors);
                return;
            }
            String approvedBy = text(json, "approvedBy");
            var result = channelManager.approvePairing(route.channel(), code, approvedBy);
            if (!result.approved()) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(result.reason()), cors);
                return;
            }
            AuditLog.event("pairing.approve", username, route.channel() + "/" + result.channelUserId(), "approved");
            WebUtils.sendJson(exchange, 200, Map.of(
                    "approved", true, "channel", route.channel(), "channelUserId", result.channelUserId()), cors);
            return;
        }
        if ("revoke".equals(route.action())) {
            String userId = text(json, "userId");
            if (userId == null) userId = text(json, "channelUserId");
            if (userId == null) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("userId is required"), cors);
                return;
            }
            boolean revoked = channelManager.revokePairing(route.channel(), userId);
            if (!revoked) {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Pairing not found"), cors);
                return;
            }
            AuditLog.event("pairing.revoke", username, route.channel() + "/" + userId, "revoked");
            WebUtils.sendJson(exchange, 200, Map.of(
                    "revoked", true, "channel", route.channel(), "channelUserId", userId), cors);
            return;
        }
        if ("reject".equals(route.action())) {
            String userId = text(json, "userId");
            if (userId == null) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("userId is required"), cors);
                return;
            }
            boolean rejected = channelManager.rejectPairing(route.channel(), userId);
            if (!rejected) {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Pending pairing not found"), cors);
                return;
            }
            AuditLog.event("pairing.reject", username, route.channel() + "/" + userId, "rejected");
            WebUtils.sendJson(exchange, 200, Map.of(
                    "rejected", true, "channel", route.channel(), "channelUserId", userId), cors);
            return;
        }
        WebUtils.sendNotFound(exchange, cors);
    }

    /**
     * PairingStore uses Instant fields, while the shared web mapper intentionally
     * stays dependency-light. Serialize the public, already-redacted fields
     * explicitly so the pairing list cannot fail at response time.
     */
    private ArrayNode pairingNodes(String channel) {
        ArrayNode result = WebUtils.MAPPER.createArrayNode();
        for (var pairing : channelManager.listPairings(channel)) {
            ObjectNode node = result.addObject();
            node.put("channel", pairing.channel);
            node.put("channelUserId", pairing.channelUserId);
            node.put("status", pairing.status);
            node.put("notificationSent", pairing.notificationSent);
            if (pairing.createdAt != null) node.put("createdAt", pairing.createdAt.toString());
            if (pairing.expiresAt != null) node.put("expiresAt", pairing.expiresAt.toString());
            if (pairing.approvedAt != null) node.put("approvedAt", pairing.approvedAt.toString());
            if (pairing.approvedBy != null) node.put("approvedBy", pairing.approvedBy);
        }
        return result;
    }

    private static String text(JsonNode json, String field) {
        if (json == null || !json.isObject() || !json.hasNonNull(field)) return null;
        String value = json.get(field).asText();
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static PairingRoute pairingRoute(String path) {
        String prefix = WebUtils.API_CHANNELS + "/";
        if (!path.startsWith(prefix)) return null;
        String remainder = path.substring(prefix.length());
        String marker = "/pairing";
        int markerIndex = remainder.indexOf(marker);
        if (markerIndex <= 0) return null;
        String channel = remainder.substring(0, markerIndex);
        String suffix = remainder.substring(markerIndex + marker.length());
        if (!(suffix.isEmpty() || "/approve".equals(suffix) || "/revoke".equals(suffix)
                || "/reject".equals(suffix))) return null;
        return new PairingRoute(URLDecoder.decode(channel, StandardCharsets.UTF_8),
                suffix.isEmpty() ? null : suffix.substring(1));
    }

    private record PairingRoute(String channel, String action) {}

    /**
     * 解析 {@code /api/channels/{id}/security[/test]}。
     * 独立资源路径，避免全局安全配置与通道配置互相覆盖（§8.2）。
     */
    private static SecurityRoute securityRoute(String path) {
        String prefix = WebUtils.API_CHANNELS + "/";
        if (!path.startsWith(prefix)) return null;
        String remainder = path.substring(prefix.length());
        String marker = "/security";
        int markerIndex = remainder.indexOf(marker);
        if (markerIndex <= 0) return null;
        String suffix = remainder.substring(markerIndex + marker.length());
        if (!(suffix.isEmpty() || "/test".equals(suffix))) return null;
        return new SecurityRoute(URLDecoder.decode(remainder.substring(0, markerIndex), StandardCharsets.UTF_8),
                suffix.isEmpty() ? null : suffix.substring(1));
    }

    private record SecurityRoute(String channel, String action) {}

    /**
     * GET /api/channels/{id}/security（FR-BOT-S07）。
     *
     * <p>返回该通道的 BOT 安全策略、通道运行/配对摘要，以及全局审批模式——
     * 让界面能明确说明"改这里不会动全局"。</p>
     */
    private void getChannelSecurity(HttpExchange exchange, String channel, String cors) throws IOException {
        if (!channelManager.getStatus().containsKey(channel)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Channel not found"), cors);
            return;
        }
        Map<String, Object> settings = config.getChannels().state(channel).getSettings();
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.fromSettings(settings);

        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("channel", channel);
        result.set("security", WebUtils.MAPPER.valueToTree(policy.toMap()));
        result.set("defaults", WebUtils.MAPPER.valueToTree(ChannelSecurityPolicy.remoteSafeDefault().toMap()));
        result.put("globalApprovalMode", config.getAgent().getSecurity().getApprovalMode().name());
        result.put("globalFileAccess", config.getAgent().getSecurity().getFileAccess().name());
        result.set("ownerSummary", ownerSummary(settings));
        result.set("pairings", WebUtils.MAPPER.valueToTree(pairingNodes(channel)));
        result.put("pendingRemoteApprovals",
                com.zl.ai.gladosclaw.security.RemoteApprovalCoordinator.getInstance().pendingCount());
        WebUtils.sendJson(exchange, 200, result, cors);
    }

    /**
     * PUT /api/channels/{id}/security（FR-BOT-S07）。
     *
     * <p>校验不通过返回 400 且<b>保持旧配置不变</b>（§8.3-8）：先解析→校验→再落盘，
     * 任何一步失败都不会产生半更新状态。成功写审计，绝不回传 Token。</p>
     */
    private void updateChannelSecurity(HttpExchange exchange, String channel, String cors,
                                       String username) throws IOException {
        if (!channelManager.getStatus().containsKey(channel)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Channel not found"), cors);
            return;
        }
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if (json == null || !json.isObject()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Expected a security object"), cors);
            return;
        }
        JsonNode securityNode = json.has("security") ? json.get("security") : json;
        if (securityNode == null || !securityNode.isObject()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Expected security to be an object"), cors);
            return;
        }
        ChannelSecurityPolicy policy;
        try {
            policy = ChannelSecurityPolicy.fromMap(WebUtils.MAPPER.convertValue(
                    securityNode, new TypeReference<Map<String, Object>>() {}));
            policy.validate();
        } catch (IllegalArgumentException e) {
            // 校验失败：配置保持原样，明确回传原因
            AuditLog.denied("channel.security.update", username, channel,
                    e.getMessage() == null ? "invalid-policy" : e.getMessage());
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), cors);
            return;
        }
        Map<String, Object> previous = ChannelSecurityPolicy.fromSettings(
                config.getChannels().state(channel).getSettings()).toMap();
        config.getChannels().updateSettings(channel, Map.of("security", policy.toMap()));
        WebUtils.saveConfig(config, logger);
        AuditLog.event("channel.security.update", username, channel, "updated", Map.of(
                "channel", channel,
                "mode", policy.getMode().name(),
                "approval_fallback", policy.getApprovalFallback().name(),
                "media_outbound", policy.getMediaOutbound().name(),
                "previous_mode", String.valueOf(previous.get("mode"))));
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("BOT 通道安全策略已保存"), cors);
    }

    /**
     * POST /api/channels/{id}/security/test（FR-BOT-S07）。
     *
     * <p>dry-run：只回放策略解析与硬闸门结果，不落盘、不修改任何状态，
     * 让用户保存前就能看到影响范围。</p>
     */
    private void testChannelSecurity(HttpExchange exchange, String channel, String cors) throws IOException {
        if (!channelManager.getStatus().containsKey(channel)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Channel not found"), cors);
            return;
        }
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        JsonNode securityNode = json != null && json.isObject() && json.has("security")
                ? json.get("security") : json;
        ChannelSecurityPolicy policy;
        try {
            policy = securityNode != null && securityNode.isObject()
                    ? ChannelSecurityPolicy.fromMap(WebUtils.MAPPER.convertValue(
                            securityNode, new TypeReference<Map<String, Object>>() {}))
                    : ChannelSecurityPolicy.fromSettings(config.getChannels().state(channel).getSettings());
            policy.validate();
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), cors);
            return;
        }
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("valid", true);
        result.put("channel", channel);
        result.put("mode", policy.getMode().name());
        result.put("approvalFallback", policy.getApprovalFallback().name());
        result.put("affectsGlobalSecurity", false);
        result.put("waitsForDesktopApproval", policy.getApprovalFallback()
                == ChannelSecurityPolicy.ApprovalFallback.INHERIT);
        result.set("effective", WebUtils.MAPPER.valueToTree(policy.toMap()));
        result.set("impacts", WebUtils.MAPPER.valueToTree(describeImpacts(policy)));
        WebUtils.sendJson(exchange, 200, result, cors);
    }

    /** 影响范围的人话说明，供保存前的二次确认展示。 */
    private static Map<String, Object> describeImpacts(ChannelSecurityPolicy policy) {
        Map<String, Object> impacts = new java.util.LinkedHashMap<>();
        impacts.put("只影响该通道", true);
        impacts.put("修改全局审批模式", false);
        impacts.put("需要人工确认时立即拒绝",
                policy.getApprovalFallback() == ChannelSecurityPolicy.ApprovalFallback.DENY);
        impacts.put("等待桌面授权窗口",
                policy.getApprovalFallback() == ChannelSecurityPolicy.ApprovalFallback.INHERIT);
        impacts.put("允许远程审批",
                policy.getApprovalFallback() == ChannelSecurityPolicy.ApprovalFallback.REMOTE_APPROVAL);
        impacts.put("进程执行", policy.getProcessPolicy().name());
        impacts.put("网络访问", policy.getNetworkPolicy().name());
        impacts.put("文件范围", policy.getFileAccess().name());
        impacts.put("媒体外发", policy.getMediaOutbound().name());
        impacts.put("默认拒绝工具", List.copyOf(policy.getDeniedTools()));
        return impacts;
    }

    /** owner / allowFrom 配置摘要（脱敏后展示，供 UI 说明审批资格）。 */
    private static ObjectNode ownerSummary(Map<String, Object> settings) {
        ObjectNode summary = WebUtils.MAPPER.createObjectNode();
        Object ownerId = settings.get("ownerId");
        summary.put("ownerId", ownerId == null ? "" : String.valueOf(ownerId));
        summary.set("ownerIds", WebUtils.MAPPER.valueToTree(
                settings.get("ownerIds") instanceof List<?> list ? list : List.of()));
        summary.set("allowFrom", WebUtils.MAPPER.valueToTree(
                settings.get("allowFrom") instanceof List<?> list ? list : List.of()));
        return summary;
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

    private void update(HttpExchange exchange, String path, String cors, String username) throws IOException {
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
        AuditLog.event("channel.update", username, name, "updated");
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
