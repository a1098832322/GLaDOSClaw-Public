package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.tools.SubagentManager;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Authenticated task query/control API for temporary subagents. */
@RequiredArgsConstructor
public final class SubagentHandler {
    private static final int MAX_CONTROL_REQUESTS_PER_MINUTE = 30;
    private final Config config;
    private final SecurityMiddleware security;
    private final SubagentManager manager;

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String cors = config.getGateway().getCorsOrigin();
        String path = exchange.getRequestURI().getPath();
        try {
            if (WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())) {
                handleGet(exchange, path, cors);
            } else if (WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())
                    && path.endsWith("/cancel")) {
                if (!allowControl(exchange, cors)) return;
                handleCancel(exchange, taskId(path), cors);
            } else if (WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())
                    && path.endsWith("/retry")) {
                if (!allowControl(exchange, cors)) return;
                handleRetry(exchange, taskId(path), cors);
            } else {
                WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), cors);
            }
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), cors);
        }
    }

    private void handleGet(HttpExchange exchange, String path, String cors) throws IOException {
        if (WebUtils.API_SUBAGENTS.equals(path)) {
            ArrayNode result = WebUtils.MAPPER.createArrayNode();
            String user = security.currentUsername(exchange);
            for (SubagentManager.SubagentTask task : manager.listTasks()) {
                if (owns(task, user)) result.add(manager.taskNode(task, false));
            }
            WebUtils.sendJson(exchange, 200, result, cors);
            return;
        }
        if ((WebUtils.API_SUBAGENTS + "/metrics").equals(path)) {
            WebUtils.sendJson(exchange, 200, manager.metrics(security.currentUsername(exchange)), cors);
            return;
        }
        String id = taskId(path);
        SubagentManager.SubagentTask task = ownedTask(id, security.currentUsername(exchange));
        if (task == null) {
            auditDenied(exchange, "read", id, "NOT_FOUND_OR_FORBIDDEN");
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Subagent task not found"), cors);
            return;
        }
        if (path.endsWith("/events")) {
            long since = queryLong(exchange, "since", 0L);
            List<SubagentManager.SubagentEvent> events = manager.eventsSince(id, since);
            ArrayNode result = WebUtils.MAPPER.createArrayNode();
            if (events != null) for (SubagentManager.SubagentEvent event : events) {
                result.add(WebUtils.MAPPER.valueToTree(event));
            }
            WebUtils.sendJson(exchange, 200, result, cors);
            return;
        }
        if (path.contains("/artifacts/")) {
            String artifactId = artifactId(path);
            int offset = queryInt(exchange, "resultOffset", 0, 0, Integer.MAX_VALUE);
            int limit = queryInt(exchange, "resultLimit", 16000, 1, 16000);
            ObjectNode artifact = manager.artifactPage(task, artifactId, offset, limit);
            if (artifact == null) {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Result artifact not found"), cors);
            } else {
                WebUtils.sendJson(exchange, 200, artifact, cors);
            }
            return;
        }
        ObjectNode detail = manager.taskNode(task, true);
        String rawOffset = queryValue(exchange, "resultOffset");
        String rawLimit = queryValue(exchange, "resultLimit");
        if (task.getResult() != null && (rawOffset != null || rawLimit != null)) {
            int offset = queryInt(exchange, "resultOffset", 0, 0, task.getResult().length());
            int limit = queryInt(exchange, "resultLimit", 4000, 1, 16000);
            detail.remove("result");
            detail.setAll(manager.resultPage(task, offset, limit));
        }
        WebUtils.sendJson(exchange, 200, detail, cors);
    }

    private void handleCancel(HttpExchange exchange, String id, String cors) throws IOException {
        SubagentManager.SubagentTask task = ownedTask(id, security.currentUsername(exchange));
        if (task == null) {
            auditDenied(exchange, "cancel", id, "NOT_FOUND_OR_FORBIDDEN");
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Subagent task not found"), cors);
            return;
        }
        boolean accepted = manager.cancel(id);
        auditControl(exchange, "cancel", id, accepted);
        ObjectNode result = manager.taskNode(task, true);
        result.put("accepted", accepted);
        WebUtils.sendJson(exchange, 200, result, cors);
    }

    private void handleRetry(HttpExchange exchange, String id, String cors) throws IOException {
        String user = security.currentUsername(exchange);
        SubagentManager.SubagentTask task = ownedTask(id, user);
        if (task == null) {
            auditDenied(exchange, "retry", id, "NOT_FOUND_OR_FORBIDDEN");
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Subagent task not found"), cors);
            return;
        }
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String key = body == null ? null : body.path("idempotencyKey").asText(null);
        boolean recoveryConfirmed = body != null && body.path("recoveryConfirmed").asBoolean(false);
        try {
            String result = manager.retry(id, user, key, recoveryConfirmed);
            auditControl(exchange, "retry", id, true);
            WebUtils.sendJson(exchange, 202, WebUtils.MAPPER.readTree(result), cors);
        } catch (IllegalArgumentException rejected) {
            auditDenied(exchange, "retry", id, "RETRY_REJECTED");
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson(rejected.getMessage()), cors);
        }
    }

    private boolean allowControl(HttpExchange exchange, String cors) throws IOException {
        String actor = security.currentUsername(exchange);
        long now = System.currentTimeMillis();
        synchronized (controlWindows) {
            Deque<Long> window = controlWindows.computeIfAbsent(actor == null ? "anonymous" : actor,
                    ignored -> new ArrayDeque<>());
            while (!window.isEmpty() && now - window.peekFirst() >= 60_000L) window.removeFirst();
            if (window.size() >= MAX_CONTROL_REQUESTS_PER_MINUTE) {
                auditDenied(exchange, "control", "", "RATE_LIMITED");
                WebUtils.sendJson(exchange, 429, WebUtils.errorJson("操作过于频繁，请稍后重试"), cors);
                return false;
            }
            window.addLast(now);
            return true;
        }
    }

    private void auditControl(HttpExchange exchange, String action, String taskId, boolean accepted) {
        if (accepted) {
            AuditLog.event("subagent." + action, security.currentUsername(exchange), taskId, "ALLOW");
        } else {
            AuditLog.denied("subagent." + action, security.currentUsername(exchange), taskId,
                    "OPERATION_REJECTED", requestId(exchange));
        }
    }

    private void auditDenied(HttpExchange exchange, String action, String taskId, String reasonCode) {
        AuditLog.denied("subagent." + action, security.currentUsername(exchange), taskId,
                reasonCode, requestId(exchange));
    }

    private static String requestId(HttpExchange exchange) {
        String value = exchange.getRequestHeaders().getFirst("X-Request-Id");
        return value == null || value.isBlank() ? "unassigned" : value.substring(0, Math.min(128, value.length()));
    }

    private final Map<String, Deque<Long>> controlWindows = new ConcurrentHashMap<>();

    private SubagentManager.SubagentTask ownedTask(String id, String user) {
        if (id == null || id.isBlank() || !WebUtils.isValidIdentifier(id)) return null;
        SubagentManager.SubagentTask task = manager.getTask(id);
        return task != null && owns(task, user) ? task : null;
    }

    private boolean owns(SubagentManager.SubagentTask task, String user) {
        return user != null && !user.isBlank() && user.equals(task.getOwnerActor());
    }

    private static String taskId(String path) {
        String prefix = WebUtils.API_SUBAGENTS + "/";
        if (path == null || !path.startsWith(prefix)) return null;
        String rest = path.substring(prefix.length());
        int slash = rest.indexOf('/');
        return URLDecoder.decode(slash < 0 ? rest : rest.substring(0, slash), StandardCharsets.UTF_8);
    }

    private static String artifactId(String path) {
        String marker = "/artifacts/";
        int index = path == null ? -1 : path.indexOf(marker);
        if (index < 0) return null;
        String raw = path.substring(index + marker.length());
        int slash = raw.indexOf('/');
        return URLDecoder.decode(slash < 0 ? raw : raw.substring(0, slash), StandardCharsets.UTF_8);
    }

    private static long queryLong(HttpExchange exchange, String name, long fallback) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) return fallback;
        for (String part : query.split("&")) {
            String[] pair = part.split("=", 2);
            if (pair.length == 2 && name.equals(pair[0])) {
                try { return Math.max(0L, Long.parseLong(pair[1])); }
                catch (NumberFormatException ignored) { return fallback; }
            }
        }
        return fallback;
    }

    private static String queryValue(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) return null;
        for (String part : query.split("&")) {
            String[] pair = part.split("=", 2);
            if (pair.length == 2 && name.equals(pair[0])) return pair[1];
        }
        return null;
    }

    private static int queryInt(HttpExchange exchange, String name, int fallback, int min, int max) {
        String value = queryValue(exchange, name);
        if (value == null) return fallback;
        try { return Math.max(min, Math.min(max, Integer.parseInt(value))); }
        catch (NumberFormatException ignored) { return fallback; }
    }
}
