package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.capability.CapabilityPackRecommender;
import com.zl.ai.gladosclaw.capability.CapabilityPackService;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.security.OperatorScopes;
import com.zl.ai.gladosclaw.session.SessionMetadata;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** HTTP adapter for the local, confirmation-only capability pack API. */
public final class CapabilityPackHandler {
    public static final String API = "/api/capability-packs";
    private final Config config;
    private final SecurityMiddleware security;
    private final CapabilityPackService service;
    private final TeamSessionStore sessions;
    private final com.zl.ai.gladosclaw.agent.AgentRuntime runtime;

    public CapabilityPackHandler(Config config, SecurityMiddleware security,
                                 CapabilityPackService service, TeamSessionStore sessions) {
        this.config = config;
        this.security = security;
        this.service = service;
        this.sessions = sessions;
        this.runtime = null;
    }

    public CapabilityPackHandler(Config config, SecurityMiddleware security, CapabilityPackService service,
                                 TeamSessionStore sessions, com.zl.ai.gladosclaw.agent.AgentRuntime runtime) {
        this.config = config;
        this.security = security;
        this.service = service;
        this.sessions = sessions;
        this.runtime = runtime;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String cors = config.getGateway().getCorsOrigin();
        String actor = security.currentUsername(exchange);
        try {
            service.getRegistry().reloadIfChanged();
            if ((API + "/market").equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("source", config.getMarketplace().getSource());
                result.set("packs", WebUtils.MAPPER.valueToTree(service.marketplace().list(WebUtils.queryParam(exchange, "q"))));
                WebUtils.sendJson(exchange, 200, result, cors);
                return;
            }
            if ((API + "/market/install").equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                JsonNode body = readBody(exchange);
                if (!body.path("confirmed").asBoolean(false)) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("安装市场能力包需要逐项确认"), cors);
                    return;
                }
                var item = service.marketplace().get(body.path("id").asText("")).orElseThrow(
                        () -> new IllegalArgumentException("市场能力包不存在"));
                var installed = service.marketplace().installDraft(item, true);
                service.getRegistry().reload();
                AuditLog.event("capability.pack.market.install", actor, installed.id(), "DRAFT");
                WebUtils.sendJson(exchange, 201, installed, cors);
                return;
            }
            if ((API + "/workbench-preview").equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                List<String> ids = new ArrayList<>();
                String raw = WebUtils.queryParam(exchange, "ids");
                if (raw != null && !raw.isBlank()) for (String id : raw.split(",")) ids.add(id.trim());
                WebUtils.sendJson(exchange, 200, service.workbenchPreview(ids), cors);
                return;
            }
            if ((API + "/evaluate").equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                if (runtime == null) throw new IllegalStateException("当前运行时未提供 A/B 执行能力");
                JsonNode body = readBody(exchange);
                List<com.zl.ai.gladosclaw.capability.evaluation.PackAbEvaluator.TaskSpec> tasks = new ArrayList<>();
                for (JsonNode item : body.path("tasks")) tasks.add(new com.zl.ai.gladosclaw.capability.evaluation.PackAbEvaluator.TaskSpec(
                        item.path("id").asText(""), item.path("task").asText(""), item.path("maxTokens").asInt(1024)));
                Map<String, double[]> scores = new java.util.LinkedHashMap<>();
                for (JsonNode item : body.path("scores")) {
                    if (item.path("id").isTextual() && item.path("baseline").isNumber() && item.path("treatment").isNumber()) {
                        scores.put(item.path("id").asText(), new double[]{item.path("baseline").asDouble(), item.path("treatment").asDouble()});
                    }
                }
                WebUtils.sendJson(exchange, 200, runtime.evaluateCapabilityPack(body.path("id").asText(""), tasks,
                        body.path("confirmed").asBoolean(false), actor, scores), cors);
                return;
            }
            if ((API + "/generate").equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                JsonNode body = readBody(exchange);
                WebUtils.sendJson(exchange, 201, service.createBlueprint(body.path("id").asText(""),
                        body.path("blueprint").asText(""), actor), cors);
                return;
            }
            if ((API + "/import").equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                JsonNode body = readBody(exchange);
                if (!body.path("confirmed").asBoolean(false)) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("导入能力包需要确认"), cors);
                    return;
                }
                String data = body.path("data").asText("");
                int comma = data.indexOf(',');
                if (data.startsWith("data:") && comma >= 0) data = data.substring(comma + 1);
                if (data.length() > 70 * 1024 * 1024) {
                    WebUtils.sendJson(exchange, 413, WebUtils.errorJson("能力包超过大小限制"), cors);
                    return;
                }
                Path archive = Files.createTempFile("glados-pack-import-", ".zip");
                try {
                    Files.write(archive, java.util.Base64.getMimeDecoder().decode(data));
                    var pack = new com.zl.ai.gladosclaw.capability.marketplace.CapabilityPackArchive(service.getLocalRoot())
                            .installDraft(archive);
                    service.getRegistry().reload();
                    WebUtils.sendJson(exchange, 201, Map.of("id", pack.manifest().getId(), "status", "draft"), cors);
                } finally { Files.deleteIfExists(archive); }
                return;
            }
            if ((API + "/export").equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String id = WebUtils.queryParam(exchange, "id");
                byte[] bytes;
                try (var out = new java.io.ByteArrayOutputStream()) {
                    service.marketplace().exportZip(id, out);
                    bytes = out.toByteArray();
                }
                exchange.getResponseHeaders().set("Content-Type", "application/zip");
                exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + id + ".zip\"");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
                return;
            }
            if (API.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                sendList(exchange, cors, WebUtils.queryParam(exchange, "sessionKey"));
                return;
            }
            if ((API + "/recommend").equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                JsonNode body = readBody(exchange);
                String sessionKey = body.path("sessionKey").asText("");
                if (!authorize(exchange, sessionKey, false, cors)) return;
                List<CapabilityPackRecommender.Attachment> attachments = new ArrayList<>();
                for (JsonNode attachment : body.path("attachments")) {
                    if (attachments.size() >= 20) break;
                    attachments.add(new CapabilityPackRecommender.Attachment(
                            bounded(attachment.path("name").asText(""), 256),
                            bounded(attachment.path("type").asText(""), 128)));
                }
                var recommendations = service.getRecommender().recommend(service,
                        bounded(body.path("text").asText(""), 32_000), attachments, sessionKey);
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                ArrayNode items = result.putArray("recommendations");
                for (var recommendation : recommendations) {
                    ObjectNode item = items.addObject();
                    item.put("id", recommendation.pack().manifest().getId());
                    item.put("name", recommendation.pack().manifest().getName());
                    item.put("description", recommendation.pack().manifest().getDescription());
                    item.put("reason", String.join("、", recommendation.reasons()));
                    item.put("score", recommendation.score());
                }
                WebUtils.sendJson(exchange, 200, result, cors);
                return;
            }
            if ((API + "/reasoning").equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String sessionKey = WebUtils.queryParam(exchange, "sessionKey");
                if (!authorize(exchange, sessionKey, false, cors)) return;
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                var suggestion = service.reasoningSuggestion(sessionKey, WebUtils.queryParam(exchange, "model"));
                if (suggestion == null) result.putNull("suggestion");
                else {
                    ObjectNode node = result.putObject("suggestion");
                    node.put("enabled", suggestion.enabled());
                    node.put("level", suggestion.level());
                    node.put("source", suggestion.source());
                }
                WebUtils.sendJson(exchange, 200, result, cors);
                return;
            }
            if ((API + "/defaults").equals(path) && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                if (!OperatorAuthorization.hasScope(config, actor, OperatorScopes.ADMIN)) {
                    AuditLog.denied("capability.pack.defaults", actor, path, "missing operator.admin");
                    WebUtils.sendJson(exchange, 403, WebUtils.errorJson("缺少 operator.admin 权限"), cors);
                    return;
                }
                JsonNode body = readBody(exchange);
                if (!body.path("defaults").isArray() || body.path("defaults").size() > 3) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("defaults 必须是最多 3 项的数组"), cors);
                    return;
                }
                List<String> ids = new ArrayList<>();
                body.path("defaults").forEach(node -> {
                    if (!node.isTextual()) throw new IllegalArgumentException("默认能力包 id 必须是字符串");
                    ids.add(node.asText());
                });
                service.setDefaults(ids, actor);
                WebUtils.sendJson(exchange, 200, Map.of("defaults", service.getConfig().getCapabilityPacks().getDefaults()), cors);
                return;
            }
            if (path.startsWith(API + "/")) {
                String suffix = path.substring(API.length() + 1);
                int slash = suffix.lastIndexOf('/');
                if (slash > 0) {
                    String id = URLDecoder.decode(suffix.substring(0, slash), StandardCharsets.UTF_8);
                    String action = suffix.substring(slash + 1);
                    var pack = service.getRegistry().find(id).orElse(null);
                    if (pack == null) {
                        WebUtils.sendJson(exchange, 404, WebUtils.errorJson("能力包不存在"), cors);
                        return;
                    }
                    if ("mcp-consent".equals(action) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                        JsonNode body = readBody(exchange);
                        String sessionKey = body.path("sessionKey").asText("");
                        if (!authorize(exchange, sessionKey, true, cors)) return;
                        if (body.path("confirmed").asBoolean(false) != true) {
                            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("需要逐项确认该 MCP 服务"), cors);
                            return;
                        }
                        WebUtils.sendJson(exchange, 200,
                                service.consentMcp(sessionKey, id, body.path("server").asText(""), actor), cors);
                        return;
                    }
                    if ("dismiss".equals(action) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                        JsonNode body = readBody(exchange);
                        String sessionKey = body.path("sessionKey").asText("");
                        if (!authorize(exchange, sessionKey, true, cors)) return;
                        service.dismiss(id, sessionKey, body.path("permanent").asBoolean(false), actor);
                        WebUtils.sendJson(exchange, 200, WebUtils.successJson("已忽略推荐"), cors);
                        return;
                    }
                    if ("learn".equals(action) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                        JsonNode body = readBody(exchange);
                        String sessionKey = body.path("sessionKey").asText("");
                        if (!authorize(exchange, sessionKey, true, cors)) return;
                        var result = service.learn(id, bounded(body.path("correction").asText(""), 2000), actor);
                        WebUtils.sendJson(exchange, 200, Map.of("status", result.status().name()), cors);
                        return;
                    }
                    if ("publish".equals(action) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                        if (!OperatorAuthorization.hasScope(config, actor, OperatorScopes.ADMIN)) {
                            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("发布需要管理员审核权限"), cors);
                            return;
                        }
                        JsonNode body = readBody(exchange);
                        WebUtils.sendJson(exchange, 200, service.publish(id, body.path("confirmed").asBoolean(false), actor), cors);
                        return;
                    }
                    if ("copy".equals(action) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                        JsonNode body = readBody(exchange);
                        String newId = body.path("id").asText("");
                        WebUtils.sendJson(exchange, 201, service.copyAsLocal(id, newId, actor), cors);
                        return;
                    }
                }
                if (!suffix.contains("/")) {
                    String id = URLDecoder.decode(suffix, StandardCharsets.UTF_8);
                    if (WebUtils.HTTP_METHOD_PUT.equals(method)) {
                        if (!requireScope(exchange, actor, path, OperatorScopes.WRITE,
                                "capability.pack.edit", cors)) return;
                        JsonNode body = readBody(exchange);
                        if (!body.path("packMarkdown").isTextual()) {
                            throw new IllegalArgumentException("packMarkdown 必须是字符串");
                        }
                        String expectedHash = body.path("expectedContentHash").isTextual()
                                ? body.path("expectedContentHash").asText() : null;
                        WebUtils.sendJson(exchange, 200, service.edit(id, body.get("manifest"),
                                body.path("packMarkdown").asText(), expectedHash, actor), cors);
                        return;
                    }
                    if (WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                        if (!requireScope(exchange, actor, path, OperatorScopes.ADMIN,
                                "capability.pack.delete", cors)) return;
                        JsonNode body = readBody(exchange);
                        WebUtils.sendJson(exchange, 200, service.delete(id,
                                body.path("confirmation").asBoolean(false), actor), cors);
                        return;
                    }
                    if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                        var pack = service.getRegistry().find(id).orElse(null);
                        if (pack == null) {
                            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("能力包不存在"), cors);
                            return;
                        }
                        ObjectNode result = (ObjectNode) WebUtils.MAPPER.valueToTree(
                                service.describe(pack, WebUtils.queryParam(exchange, "sessionKey")));
                        result.put("packMarkdown", pack.packMarkdown());
                        result.put("manifestJson", manifestJson(pack));
                        result.set("mcpServers", WebUtils.MAPPER.valueToTree(pack.manifest().getMcpServers()));
                        result.put("checklist", String.join("\n", pack.manifest().getChecklist()));
                        result.put("learning", service.learning(id));
                        result.put("installGuide", service.installGuide(pack));
                        WebUtils.sendJson(exchange, 200, result, cors);
                        return;
                    }
                }
            }
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), cors);
        } catch (WebUtils.RequestBodyTooLargeException e) {
            WebUtils.sendPayloadTooLarge(exchange, cors);
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("请求体不是合法 JSON"), cors);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), cors);
        } catch (IllegalStateException e) {
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson(e.getMessage()), cors);
        } catch (Exception e) {
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson("能力包操作失败"), cors);
        }
    }

    private boolean requireScope(HttpExchange exchange, String actor, String path, String scope,
                                 String action, String cors) throws IOException {
        if (OperatorAuthorization.hasScope(config, actor, scope)) return true;
        AuditLog.denied(action, actor, path, "missing " + scope);
        WebUtils.sendJson(exchange, 403, WebUtils.errorJson("缺少 " + scope + " 权限"), cors);
        return false;
    }

    private static String manifestJson(com.zl.ai.gladosclaw.capability.CapabilityPack.Loaded pack) {
        try {
            if (pack.source() == com.zl.ai.gladosclaw.capability.CapabilityPack.Source.LOCAL
                    && pack.root() != null) {
                return Files.readString(pack.root().resolve("pack.json"));
            }
            return WebUtils.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(pack.manifest());
        } catch (IOException e) {
            throw new IllegalStateException("能力包清单读取失败", e);
        }
    }

    private void sendList(HttpExchange exchange, String cors, String sessionKey) throws IOException {
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        ArrayNode packs = result.putArray("packs");
        for (var pack : service.getRegistry().list()) {
            packs.add(WebUtils.MAPPER.valueToTree(service.describe(pack, sessionKey)));
        }
        result.set("defaults", WebUtils.MAPPER.valueToTree(service.getConfig().getCapabilityPacks().getDefaults()));
        WebUtils.sendJson(exchange, 200, result, cors);
    }

    private boolean authorize(HttpExchange exchange, String key, boolean write, String cors) throws IOException {
        if (key == null || !key.startsWith("web:")) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("有效的 web sessionKey 是必需的"), cors);
            return false;
        }
        if (sessions == null || !config.getTeam().isEnabled()) return true;
        if (security.currentUsername(exchange).isBlank()
                || !(write ? sessions.canWrite(key, security.currentUsername(exchange), config.getTeam())
                : sessions.canView(key, security.currentUsername(exchange), config.getTeam()))) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权访问该会话"), cors);
            return false;
        }
        return true;
    }

    private static JsonNode readBody(HttpExchange exchange) throws IOException {
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if (body == null || !body.isObject()) throw new IllegalArgumentException("请求体必须是 JSON 对象");
        return body;
    }

    private static String bounded(String value, int limit) {
        return value == null ? "" : value.substring(0, Math.min(limit, value.length()));
    }
}
