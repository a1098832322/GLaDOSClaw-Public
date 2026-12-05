package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.cron.CronJob;
import com.zl.ai.gladosclaw.cron.CronPermission;
import com.zl.ai.gladosclaw.cron.CronSchedule;
import com.zl.ai.gladosclaw.cron.CronService;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 处理定时任务 API（/api/cron）。
 *
 * <p>R-C6：除既有 list/create/enable 外，新增 run / priority / permission 读写与
 * PUT（带 revision 乐观并发，不匹配返回 409）。权限响应同时返回 requestedMode 与
 * effectiveMode，绝不只返回其一。</p>
 */
@RequiredArgsConstructor
public class CronHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final CronService cronService;
    private final SecurityMiddleware security;

    /**
     * 入口路由：预检通过后，按路径分发列表、创建、删除、启停、运行、权限与优先级操作。
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (WebUtils.API_CRON.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleListCron(exchange, corsOrigin);

            } else if (WebUtils.API_CRON.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleCreateCron(exchange, corsOrigin);

            } else if (path.matches(WebUtils.API_CRON + "/[^/]+/run")
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String id = path.substring(WebUtils.API_CRON.length() + 1).replace("/run", "");
                String conflict = cronService.runNow(id);
                if (conflict == null) {
                    WebUtils.sendJson(exchange, 200,
                            WebUtils.MAPPER.valueToTree(Map.of("submitted", true)), corsOrigin);
                } else if (conflict.contains("运行中")) {
                    WebUtils.sendJson(exchange, 409, WebUtils.errorJson(conflict), corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson(conflict), corsOrigin);
                }

            } else if (path.matches(WebUtils.API_CRON + "/[^/]+/priority")
                    && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                String id = path.substring(WebUtils.API_CRON.length() + 1).replace("/priority", "");
                JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
                String priority = json.path("priority").asText("");
                CronJob current = cronService.getJob(id);
                if (current != null && json.has("revision")
                        && json.path("revision").asInt() != current.getRevision()) {
                    throw new CronService.RevisionConflictException("revision mismatch: expected "
                            + json.path("revision").asInt() + " but was " + current.getRevision());
                }
                CronJob job = cronService.updatePriority(id, priority);
                if (job != null) {
                    WebUtils.sendJson(exchange, 200,
                            WebUtils.MAPPER.valueToTree(Map.of("priority", job.getPriority())), corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Job not found"), corsOrigin);
                }

            } else if (path.matches(WebUtils.API_CRON + "/[^/]+/order")
                    && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                String id = path.substring(WebUtils.API_CRON.length() + 1).replace("/order", "");
                JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
                CronJob current = cronService.getJob(id);
                if (current != null && json.has("revision")
                        && json.path("revision").asInt() != current.getRevision()) {
                    throw new CronService.RevisionConflictException("revision mismatch: expected "
                            + json.path("revision").asInt() + " but was " + current.getRevision());
                }
                CronJob job = cronService.updateOrder(id, json.path("order").asInt(0));
                if (job == null) WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Job not found"), corsOrigin);
                else WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(Map.of("order", job.getSortOrder(), "revision", job.getRevision())), corsOrigin);

            } else if (path.matches(WebUtils.API_CRON + "/[^/]+/permission")) {
                String id = path.substring(WebUtils.API_CRON.length() + 1).replace("/permission", "");
                if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                    handleGetPermission(exchange, id, corsOrigin);
                } else if (WebUtils.HTTP_METHOD_PUT.equals(method)) {
                    handlePutPermission(exchange, id, corsOrigin);
                } else if (WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                    handleDeletePermission(exchange, id, corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
                }

            } else if (path.matches(WebUtils.API_CRON + "/[^/]+")
                    && WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                String id = path.substring(WebUtils.API_CRON.length() + 1);
                boolean removed = cronService.removeJob(id);
                if (removed) {
                    WebUtils.sendJson(exchange, 200, WebUtils.successJson("任务已删除"), corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Job not found"), corsOrigin);
                }

            } else if (path.matches(WebUtils.API_CRON + "/[^/]+/enable")
                    && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                String id = path.substring(WebUtils.API_CRON.length() + 1).replace("/enable", "");
                String body = WebUtils.readRequestBodyLimited(exchange);
                JsonNode json = WebUtils.MAPPER.readTree(body);
                boolean enabled = json.path("enabled").asBoolean(true);
                CronJob current = cronService.getJob(id);
                if (current != null && json.has("revision")
                        && json.path("revision").asInt() != current.getRevision()) {
                    throw new CronService.RevisionConflictException("revision mismatch: expected "
                            + json.path("revision").asInt() + " but was " + current.getRevision());
                }
                CronJob job = cronService.enableJob(id, enabled);
                if (job != null) {
                    WebUtils.sendJson(exchange, 200,
                            WebUtils.successJson(enabled ? "任务已启用" : "任务已禁用"), corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Job not found"), corsOrigin);
                }

            } else if (path.matches(WebUtils.API_CRON + "/[^/]+")
                    && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                // R-C6.6：修改任务（带 revision 乐观并发，不匹配返回 409）。
                String id = path.substring(WebUtils.API_CRON.length() + 1);
                handleUpdateCron(exchange, id, corsOrigin);

            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (CronService.RevisionConflictException conflict) {
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson(conflict.getMessage()), corsOrigin);
        } catch (Exception e) {
            logger.error("Cron API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    /**
     * 返回所有定时任务列表，含 nextRunAtMs、lastStatus、runs 摘要与 permission 生效值
     * （R-C6.1）。权限始终同时给出 requestedMode 与 effectiveMode。
     */
    private void handleListCron(HttpExchange exchange, String corsOrigin) throws IOException {
        List<CronJob> jobs = cronService.listJobs(true);
        ArrayNode result = WebUtils.MAPPER.createArrayNode();
        for (CronJob job : jobs) {
            ObjectNode node = jobNode(job, true);
            result.add(node);
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /** 序列化一个任务为看板所需的最小信息。 */
    private ObjectNode jobNode(CronJob job, boolean withRunsSummary) {
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        node.put("id", job.getId());
        node.put("revision", job.getRevision());
        node.put("name", job.getName());
        node.put("enabled", job.isEnabled());
        if (job.getPayload() != null) {
            node.put("message", job.getPayload().getMessage());
            node.put("threadMode", job.getPayload().effectiveThreadMode());
        }
        node.put("priority", job.getPriority() == null ? "high" : job.getPriority());
        node.put("sortOrder", job.getSortOrder());
        if (job.getSchedule() != null) {
            if (job.getSchedule().getKind() == CronSchedule.ScheduleKind.CRON) {
                node.put("schedule", job.getSchedule().getExpr());
                if (job.getSchedule().getTz() != null && !job.getSchedule().getTz().isBlank()) {
                    node.put("timezone", job.getSchedule().getTz());
                }
            } else if (job.getSchedule().getKind() == CronSchedule.ScheduleKind.EVERY) {
                node.put("schedule", "every " + (job.getSchedule().getEveryMs() / 1000) + "s");
            } else if (job.getSchedule().getKind() == CronSchedule.ScheduleKind.AT) {
                node.put("schedule", "at " + job.getSchedule().getAtMs());
            }
            node.put("scheduleKind", job.getSchedule().getKind().name());
        }
        if (job.getState() != null) {
            if (job.getState().getNextRunAtMs() != null) {
                node.put("nextRunAtMs", job.getState().getNextRunAtMs());
            }
            node.put("lastStatus", job.getState().getLastStatus());
            node.put("lastError", job.getState().getLastError());
            node.put("successCount", job.getState().successCount());
            node.put("failureCount", job.getState().failureCount());
            if (job.getState().lastFailureAtMs() != null) {
                node.put("lastFailureAt", job.getState().lastFailureAtMs());
            }
            if (withRunsSummary) {
                ArrayNode runs = node.putArray("runs");
                for (var run : job.getState().getRuns()) {
                    ObjectNode r = runs.addObject();
                    r.put("runId", run.getRunId());
                    r.put("startedAtMs", run.getStartedAtMs());
                    r.put("endedAtMs", run.getEndedAtMs());
                    r.put("status", run.getStatus());
                    r.put("error", run.getError());
                    r.put("approvalMode", run.getApprovalMode());
                    r.put("sandboxEnforcement", run.getSandboxEnforcement());
                    r.put("permissionSource", run.getPermissionSource());
                }
            }
        }
        node.put("timeoutMs", job.effectiveTimeoutMs());
        node.put("maxRetries", job.effectiveMaxRetries());
        // 权限：requestedMode + effectiveMode 必须同时出现（R-C6.1 强制要求）。
        CronService.EffectivePermission eff = cronService.effectivePermission(job);
        ObjectNode permission = node.putObject("permission");
        permission.put("requestedMode", job.getPermission() != null && job.getPermission().getMode() != null
                ? job.getPermission().getMode().name() : "inherit");
        permission.put("effectiveMode", eff.effectiveMode().name());
        permission.put("source", eff.source());
        if (job.getPermission() != null) {
            if (job.getPermission().getExpiresAtMs() != null) {
                permission.put("expiresAtMs", job.getPermission().getExpiresAtMs());
            }
            permission.put("revision", job.getPermission().getRevision());
            // E1：旧 SMART 迁移来的任务必须能与新建任务区分（完成定义第 30 项）。
            permission.put("migratedFromSmart", job.getPermission().isMigratedFromSmart());
        }
        return node;
    }

    /** 读取任务权限（含 effectiveMode）。 */
    private void handleGetPermission(HttpExchange exchange, String id, String corsOrigin) throws IOException {
        CronJob job = cronService.getJob(id);
        if (job == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Job not found"), corsOrigin);
            return;
        }
        CronService.EffectivePermission eff = cronService.effectivePermission(job);
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        node.put("requestedMode", job.getPermission() != null && job.getPermission().getMode() != null
                ? job.getPermission().getMode().name() : "inherit");
        node.put("effectiveMode", eff.effectiveMode().name());
        node.put("source", eff.source());
        if (job.getPermission() != null) {
            if (job.getPermission().getExpiresAtMs() != null) {
                node.put("expiresAtMs", job.getPermission().getExpiresAtMs());
            }
            node.put("revision", job.getPermission().getRevision());
            node.put("migratedFromSmart", job.getPermission().isMigratedFromSmart());
        }
        WebUtils.sendJson(exchange, 200, node, corsOrigin);
    }

    private void handlePutPermission(HttpExchange exchange, String id, String corsOrigin) throws IOException {
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        CronJob job = cronService.getJob(id);
        if (job == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Job not found"), corsOrigin);
            return;
        }
        int expectedRevision = json.path("revision").asInt(job.getRevision());
        AgentSecurityConfig.ApprovalMode mode = null;
        if (json.has("mode") && !json.get("mode").isNull()) {
            mode = AgentSecurityConfig.ApprovalMode.migrateLegacy(json.get("mode").asText());
        }
        Long expiresAtMs = json.has("expiresAtMs") && !json.get("expiresAtMs").isNull()
                ? json.get("expiresAtMs").asLong() : null;
        String source = json.path("source").asText("console");
        CronPermission perm = new CronPermission(mode, expiresAtMs,
                json.path("grantedBy").asText(""), source,
                System.currentTimeMillis(), expectedRevision + 1);
        cronService.setJobPermission(id, perm, expectedRevision);
        CronJob updated = cronService.getJob(id);
        CronService.EffectivePermission eff = cronService.effectivePermission(updated);
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        node.put("requestedMode", mode == null ? "inherit" : mode.name());
        node.put("effectiveMode", eff.effectiveMode().name());
        node.put("source", eff.source());
        node.put("revision", updated.getRevision());
        WebUtils.sendJson(exchange, 200, node, corsOrigin);
    }

    private void handleDeletePermission(HttpExchange exchange, String id, String corsOrigin) throws IOException {
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        CronJob job = cronService.getJob(id);
        if (job == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Job not found"), corsOrigin);
            return;
        }
        int expectedRevision = json.path("revision").asInt(job.getRevision());
        cronService.setJobPermission(id, null, expectedRevision);
        CronJob updated = cronService.getJob(id);
        ObjectNode result = WebUtils.successJson("任务权限已重置为继承全局");
        result.put("requestedMode", "inherit");
        result.put("effectiveMode", cronService.effectivePermission(updated).effectiveMode().name());
        result.put("revision", updated == null ? expectedRevision + 1 : updated.getRevision());
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /**
     * 解析请求体并创建新定时任务，支持 cron 表达式、固定间隔与一次性 at（R-C6.6）。
     */
    private void handleCreateCron(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String name = json.path("name").asText();
        String message = json.path("message").asText();
        CronSchedule schedule = parseSchedule(json, exchange, corsOrigin);
        if (schedule == null) return;
        String channel = json.has("channel") ? json.get("channel").asText() : null;
        String to = json.has("to") ? json.get("to").asText() : null;
        CronJob job = cronService.addJob(name, schedule, message, channel, to);
        applyOptionalFields(job, json);
        WebUtils.sendJson(exchange, 200,
                WebUtils.MAPPER.valueToTree(Map.of("id", job.getId())), corsOrigin);
    }

    /**
     * 修改既有任务（R-C6.6），带 revision 乐观并发：不匹配抛
     * {@link CronService.RevisionConflictException}（由入口统一映射为 409）。
     */
    private void handleUpdateCron(HttpExchange exchange, String id, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        CronJob existing = cronService.getJob(id);
        if (existing == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Job not found"), corsOrigin);
            return;
        }
        int expectedRevision = json.path("revision").asInt(existing.getRevision());
        int currentRevision = existing.getRevision();
        if (currentRevision != expectedRevision) {
            throw new CronService.RevisionConflictException("revision mismatch: expected "
                    + expectedRevision + " but was " + currentRevision);
        }

        // 解析（可能有的）调度配置；三选一缺失时返回 null 表示「不修改调度」。
        CronSchedule schedule = json.has("cron") || json.has("everySeconds") || json.has("atMs")
                ? parseSchedule(json, exchange, corsOrigin) : null;
        if ((json.has("cron") || json.has("everySeconds") || json.has("atMs")) && schedule == null) {
            return; // parseSchedule 已写 400
        }

        final String name = json.has("name") ? json.get("name").asText() : existing.getName();
        final String message = json.has("message") ? json.get("message").asText()
                : (existing.getPayload() != null ? existing.getPayload().getMessage() : null);
        final String threadMode = json.has("threadMode") ? json.get("threadMode").asText()
                : (existing.getPayload() != null ? existing.getPayload().getThreadMode() : "fresh");
        final Long timeoutMs = json.has("timeoutMs") ? json.get("timeoutMs").asLong() : existing.getTimeoutMs();
        final Integer maxRetries = json.has("maxRetries") ? json.get("maxRetries").asInt() : existing.getMaxRetries();
        final Long retryBackoffMs = json.has("retryBackoffMs") ? json.get("retryBackoffMs").asLong() : existing.getRetryBackoffMs();
        final String priority = json.has("priority") ? json.get("priority").asText() : existing.getPriority();
        final CronSchedule finalSchedule = schedule;

        cronService.updateJob(id, j -> {
            j.setName(name);
            if (j.getPayload() != null) {
                j.getPayload().setMessage(message);
                j.getPayload().setThreadMode(threadMode);
            }
            if (finalSchedule != null) j.setSchedule(finalSchedule);
            j.setTimeoutMs(timeoutMs);
            j.setMaxRetries(maxRetries);
            j.setRetryBackoffMs(retryBackoffMs);
            j.setPriority(priority);
        });
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("任务已更新"), corsOrigin);
    }

    /** 解析调度配置（cron / everySeconds / atMs 三选一），失败时写 400 并返回 null。 */
    private CronSchedule parseSchedule(JsonNode json, HttpExchange exchange, String corsOrigin) throws IOException {
        if (json.has("cron")) {
            CronSchedule s = CronSchedule.cron(json.get("cron").asText());
            if (json.has("timezone") && !json.get("timezone").asText().isBlank()) {
                s.setTz(json.get("timezone").asText());
            }
            return s;
        } else if (json.has("everySeconds")) {
            JsonNode everySecondsNode = json.get("everySeconds");
            if (!everySecondsNode.isIntegralNumber() || !everySecondsNode.canConvertToLong()) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("everySeconds 必须是整数"), corsOrigin);
                return null;
            }
            long everySeconds = everySecondsNode.longValue();
            if (everySeconds < 1 || everySeconds > 31_536_000L) {
                WebUtils.sendJson(exchange, 400,
                        WebUtils.errorJson("everySeconds 必须在 1 到 31536000 之间"), corsOrigin);
                return null;
            }
            return CronSchedule.every(Math.multiplyExact(everySeconds, 1000L));
        } else if (json.has("atMs")) {
            long atMs = json.get("atMs").asLong();
            return CronSchedule.at(atMs);
        }
        WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Missing schedule"), corsOrigin);
        return null;
    }

    /** 应用可选字段：超时、重试、会话归属、优先级。 */
    private void applyOptionalFields(CronJob job, JsonNode json) {
        if (json.has("timeoutMs")) job.setTimeoutMs(json.get("timeoutMs").asLong());
        if (json.has("maxRetries")) job.setMaxRetries(json.get("maxRetries").asInt());
        if (json.has("retryBackoffMs")) job.setRetryBackoffMs(json.get("retryBackoffMs").asLong());
        if (json.has("threadMode") && job.getPayload() != null) {
            job.getPayload().setThreadMode(json.get("threadMode").asText());
        }
        if (json.has("priority")) job.setPriority(json.get("priority").asText());
    }}
