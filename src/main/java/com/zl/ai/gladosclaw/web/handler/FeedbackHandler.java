package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.feedback.FeedbackEntry;
import com.zl.ai.gladosclaw.feedback.FeedbackStore;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SafeHttpFetcher;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/**
 * 用户反馈系统 API (/api/feedback)。
 * 支持提交反馈、公开列表、管理员管理（回复/删除/标记状态）。
 * 数据以 JSON 文件存储在 workspace/feedback/ 下，无需数据库。
 */
public class FeedbackHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    static final String API = "/api/feedback";

    private final Config config;
    private final SecurityMiddleware security;
    private final FeedbackStore store;
    private final String currentVersion;

    public FeedbackHandler(Config config, SecurityMiddleware security, String currentVersion) {
        this.config = config;
        this.security = security;
        this.store = new FeedbackStore(config.getWorkspacePath());
        this.currentVersion = currentVersion != null ? currentVersion : "unknown";
    }

    public void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String cors = config.getGateway().getCorsOrigin();

        // 远程反馈服务器：全部 /api/feedback 请求（版本号除外）由本端代发，
        // 规避浏览器 CSP (connect-src 'self') 对跨域 fetch 的限制。
        // 管理员接口的鉴权由远端服务自身负责。
        String remoteServer = config.getExternalServices().getFeedbackServerUrl();
        if (!isLocalFeedbackServer(remoteServer) && !path.equals(API + "/version")) {
            proxyToRemote(exchange, remoteServer, cors);
            return;
        }

        // 判断是否为管理员操作：/all、/reply、/status 以及 DELETE 操作
        boolean isAdminOp = path.equals(API + "/all") || path.endsWith("/reply")
                || path.endsWith("/status")
                || (path.startsWith(API + "/") && !path.equals(API + "/version")
                    && !"GET".equals(method) && !path.endsWith("/reply") && !path.endsWith("/status"));
        // 公开操作：POST /api/feedback（提交）、GET 列表和详情、版本号

        // 管理员操作复用 Gateway 会话认证。认证未配置时管理员接口禁用，
        // 防止反馈系统成为绕过主认证的后门。
        if (isAdminOp) {
            if (!config.isAuthEnabled()) {
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("需要管理员权限"), cors);
                return;
            }
            if (!security.checkAuth(exchange)) return;
        }

        try {
            if (API.equals(path) && "POST".equals(method)) {
                handleSubmit(exchange, cors);
            } else if ((API + "/version").equals(path) && "GET".equals(method)) {
                ObjectNode v = WebUtils.MAPPER.createObjectNode();
                v.put("version", currentVersion);
                WebUtils.sendJson(exchange, 200, v, cors);
            } else if (API.equals(path) && "GET".equals(method)) {
                handleListPublic(exchange, cors);
            } else if ((API + "/all").equals(path) && "GET".equals(method)) {
                handleListAll(exchange, cors);
            } else if (path.startsWith(API + "/") && path.endsWith("/reply") && "POST".equals(method)) {
                handleReply(exchange, cors, extractId(path, "/reply"));
            } else if (path.startsWith(API + "/") && path.endsWith("/status") && ("PUT".equals(method) || "POST".equals(method))) {
                handleStatus(exchange, cors, extractId(path, "/status"));
            } else if (path.startsWith(API + "/") && ("DELETE".equals(method) || "POST".equals(method))) {
                handleDelete(exchange, cors, path.substring(API.length() + 1));
            } else if (path.startsWith(API + "/") && "GET".equals(method)) {
                handleGetOne(exchange, cors, path.substring(API.length() + 1));
            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), cors);
            }
        } catch (Exception e) {
            logger.error("Feedback API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), cors);
        }
    }

    /**
     * 将 /api/feedback 请求代发到远程反馈服务器并中继响应（方法/路径/查询串/请求体
     * 原样转发）。
     *
     * <p>地址由用户在「环境配置 → 外部服务配置」中配置。转发经由
     * {@link SafeHttpFetcher}，因此：禁止自动重定向、逐跳校验同源与目标地址、
     * 请求体与响应体均有上限（SEC-P0-03）。此外路径与方法都走白名单，
     * 避免该接口被当作通用代理使用。</p>
     */
    private void proxyToRemote(HttpExchange exchange, String remoteServer, String cors) throws IOException {
        String base = remoteServer.replaceAll("/+$", "");
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();

        // 路径白名单：只允许转发反馈接口自身的路径
        if (!path.startsWith(API)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("代理不支持的路径"), cors);
            return;
        }
        // 方法白名单：拒绝 TRACE/OPTIONS 等非预期方法
        if (!SafeHttpFetcher.isAllowedMethod(method)) {
            exchange.getResponseHeaders().set("Allow",
                    String.join(", ", new java.util.TreeSet<>(SafeHttpFetcher.ALLOWED_METHODS)));
            WebUtils.sendJson(exchange, 405, WebUtils.errorJson("代理不支持的 HTTP 方法"), cors);
            return;
        }

        String query = exchange.getRequestURI().getRawQuery();
        String target = base + path + (query != null && !query.isBlank() ? "?" + query : "");

        byte[] requestBody = null;
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            try {
                String body = WebUtils.readRequestBodyLimited(exchange);
                if (body != null && !body.isEmpty()) {
                    requestBody = body.getBytes(StandardCharsets.UTF_8);
                }
            } catch (WebUtils.RequestBodyTooLargeException e) {
                WebUtils.sendPayloadTooLarge(exchange, cors);
                return;
            }
        }

        SafeHttpFetcher.Result result;
        try {
            result = SafeHttpFetcher.execute(base, target, method, requestBody,
                    SafeHttpFetcher.MAX_RESPONSE_BYTES);
        } catch (SafeHttpFetcher.PayloadTooLargeException e) {
            WebUtils.sendPayloadTooLarge(exchange, cors);
            return;
        } catch (SafeHttpFetcher.BlockedException e) {
            // 策略拒绝（跨源重定向、命中内网地址白名单等）：明确返回 403 并留痕
            logger.warn("Feedback proxy blocked", Map.of(
                    "base", base, "path", path, "error", String.valueOf(e.getMessage())));
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("转发目标被安全策略拒绝"), cors);
            return;
        } catch (IOException e) {
            logger.warn("Feedback proxy request failed", Map.of(
                    "base", base, "path", path, "error", String.valueOf(e.getMessage())));
            WebUtils.sendJson(exchange, 502, WebUtils.errorJson("反馈服务器不可达：" + e.getMessage()), cors);
            return;
        }

        String contentType = result.contentType();
        exchange.getResponseHeaders().set("Content-Type",
                contentType != null && !contentType.isBlank()
                        ? contentType : "application/json; charset=utf-8");

        byte[] responseBody = result.body();
        long contentLength = (responseBody.length == 0 || "HEAD".equals(method)) ? -1 : responseBody.length;
        exchange.sendResponseHeaders(result.status(), contentLength);
        if (contentLength > 0) {
            exchange.getResponseBody().write(responseBody);
        }
        exchange.getResponseBody().close();
    }

    /**
     * 反馈服务器是否为本控制台自身：空地址或 localhost/回环地址视为本地
     * （直接使用本地存储，不代发，避免代理转发给自己造成死循环）。
     */
    private boolean isLocalFeedbackServer(String url) {
        if (url == null || url.isBlank()) return true;
        try {
            String host = URI.create(url).getHost();
            if (host == null) return true;
            String h = host.toLowerCase(Locale.ROOT);
            return "localhost".equals(h) || "127.0.0.1".equals(h)
                    || "::1".equals(h) || "[::1]".equals(h);
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    private String extractId(String path, String suffix) {
        String s = path.substring(API.length() + 1);
        return s.substring(0, s.length() - suffix.length());
    }

    private void handleSubmit(HttpExchange exchange, String cors) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        FeedbackEntry entry = new FeedbackEntry();
        entry.setTitle(json.path("title").asText().trim());
        entry.setContent(json.path("content").asText().trim());
        entry.setVersion(json.path("version").asText(currentVersion));
        entry.setReporter(json.path("reporter").asText().trim());
        entry.setPublic(json.path("isPublic").asBoolean(true));
        String ip = exchange.getRemoteAddress().getAddress().getHostAddress();
        entry.setIp(ip);

        if (entry.getTitle().isEmpty() || entry.getContent().isEmpty() || entry.getReporter().isEmpty()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("标题、内容、反馈人为必填项"), cors);
            return;
        }
        store.save(entry);
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("id", entry.getId());
        result.put("message", "反馈提交成功");
        WebUtils.sendJson(exchange, 200, result, cors);
    }

    private void handleListPublic(HttpExchange exchange, String cors) throws IOException {
        ArrayNode arr = WebUtils.MAPPER.createArrayNode();
        for (FeedbackEntry f : store.listPublic()) {
            arr.add(toJson(f, false));
        }
        WebUtils.sendJson(exchange, 200, arr, cors);
    }

    private void handleListAll(HttpExchange exchange, String cors) throws IOException {
        ArrayNode arr = WebUtils.MAPPER.createArrayNode();
        for (FeedbackEntry f : store.listAll()) {
            arr.add(toJson(f, true));
        }
        WebUtils.sendJson(exchange, 200, arr, cors);
    }

    private void handleGetOne(HttpExchange exchange, String cors, String id) throws IOException {
        if (!isValidId(exchange, cors, id)) return;
        FeedbackEntry f = store.get(id);
        if (f == null || !f.isPublic()) { WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), cors); return; }
        WebUtils.sendJson(exchange, 200, toJson(f, false), cors);
    }

    private void handleReply(HttpExchange exchange, String cors, String id) throws IOException {
        if (!isValidId(exchange, cors, id)) return;
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        FeedbackEntry f = store.get(id);
        if (f == null) { WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), cors); return; }
        f.getReplies().add(new FeedbackEntry.Reply(
                json.path("author").asText("管理员"),
                json.path("content").asText()));
        f.setStatus("replied");
        store.save(f);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("回复成功"), cors);
    }

    private void handleStatus(HttpExchange exchange, String cors, String id) throws IOException {
        if (!isValidId(exchange, cors, id)) return;
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        FeedbackEntry f = store.get(id);
        if (f == null) { WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), cors); return; }
        f.setStatus(json.path("status").asText("open"));
        store.save(f);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("状态已更新"), cors);
    }

    private void handleDelete(HttpExchange exchange, String cors, String id) throws IOException {
        if (!isValidId(exchange, cors, id)) return;
        store.delete(id);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("已删除"), cors);
    }

    private boolean isValidId(HttpExchange exchange, String cors, String id) throws IOException {
        if (WebUtils.isValidIdentifier(id)) return true;
        WebUtils.sendJson(exchange, 400, WebUtils.errorJson("非法反馈 ID"), cors);
        return false;
    }

    private ObjectNode toJson(FeedbackEntry f, boolean includeIp) {
        ObjectNode n = WebUtils.MAPPER.createObjectNode();
        n.put("id", f.getId());
        n.put("title", f.getTitle());
        n.put("content", f.getContent());
        n.put("version", f.getVersion());
        if (includeIp) n.put("ip", f.getIp());
        n.put("reporter", f.getReporter());
        n.put("isPublic", f.isPublic());
        n.put("status", f.getStatus());
        n.put("createdAt", f.getCreatedAt());
        n.put("updatedAt", f.getUpdatedAt());
        ArrayNode replies = n.putArray("replies");
        for (var r : f.getReplies()) {
            ObjectNode rn = replies.addObject();
            rn.put("author", r.getAuthor());
            rn.put("content", r.getContent());
            rn.put("createdAt", r.getCreatedAt());
        }
        return n;
    }
}
