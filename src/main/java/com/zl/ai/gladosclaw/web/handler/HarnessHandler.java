package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.harness.ArchitectureType;
import com.zl.ai.gladosclaw.harness.HarnessContext;
import com.zl.ai.gladosclaw.harness.HarnessExecution;
import com.zl.ai.gladosclaw.harness.HarnessService;
import com.zl.ai.gladosclaw.harness.HarnessStatus;
import com.zl.ai.gladosclaw.harness.TaskProfile;
import com.zl.ai.gladosclaw.harness.select.ArchitectureRecommendation;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.util.Map;

/**
 * Harness 选型/执行 HTTP 处理器（/api/harness）。
 */
public class HarnessHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final HarnessService harnessService;

    public HarnessHandler(Config config, SecurityMiddleware security, HarnessService harnessService) {
        this.config = config;
        this.security = security;
        this.harnessService = harnessService;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (path.equals(WebUtils.API_HARNESS + "/architectures") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                ArrayNode arr = WebUtils.MAPPER.createArrayNode();
                for (ArchitectureType t : harnessService.architectures()) arr.add(t.name());
                ObjectNode resp = WebUtils.MAPPER.createObjectNode();
                resp.set("architectures", arr);
                WebUtils.sendJson(exchange, 200, resp, corsOrigin);

            } else if (path.equals(WebUtils.API_HARNESS + "/select") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleSelect(exchange, corsOrigin);

            } else if (path.equals(WebUtils.API_HARNESS + "/execute") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleExecute(exchange, corsOrigin);

            } else if (path.startsWith(WebUtils.API_HARNESS + "/status/") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleStatus(exchange, path, corsOrigin);

            } else if (path.startsWith(WebUtils.API_HARNESS + "/abort/") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleAbort(exchange, path, corsOrigin);

            } else if (path.startsWith(WebUtils.API_HARNESS + "/approve/") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleApprove(exchange, path, corsOrigin);

            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (Exception e) {
            logger.warn("Harness API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson(e.getMessage()), corsOrigin);
        }
    }

    private void handleSelect(HttpExchange exchange, String corsOrigin) throws IOException {
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        ArchitectureRecommendation rec;
        if (body.has("profile")) {
            rec = harnessService.select(parseProfile(body.path("profile")));
        } else {
            rec = harnessService.select(body.path("task").asText());
        }
        WebUtils.sendJson(exchange, 200, toJson(rec), corsOrigin);
    }

    private void handleExecute(HttpExchange exchange, String corsOrigin) throws IOException {
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        HarnessContext ctx = new HarnessContext(body.path("task").asText());
        if (body.has("profile")) ctx.setProfile(parseProfile(body.path("profile")));
        if (body.has("architecture")) ctx.getParameters().put("type", body.path("architecture").asText());
        if (body.has("teamId")) ctx.getParameters().put("teamId", body.path("teamId").asText());

        HarnessExecution exec = harnessService.submit(ctx);
        ObjectNode resp = WebUtils.MAPPER.createObjectNode();
        resp.put("executionId", exec.getId());
        resp.put("status", exec.getStatus().name());
        resp.put("type", exec.getHarness().getType().name());
        WebUtils.sendJson(exchange, 200, resp, corsOrigin);
    }

    private void handleStatus(HttpExchange exchange, String path, String corsOrigin) throws IOException {
        String id = path.substring((WebUtils.API_HARNESS + "/status/").length());
        HarnessExecution exec = harnessService.getExecution(id);
        ObjectNode resp = WebUtils.MAPPER.createObjectNode();
        if (exec == null) {
            resp.put("exists", false);
            WebUtils.sendJson(exchange, 404, resp, corsOrigin);
            return;
        }
        HarnessStatus status = exec.getStatus();
        resp.put("exists", true);
        resp.put("executionId", id);
        resp.put("status", status.name());
        resp.put("type", exec.getHarness().getType().name());
        if (exec.getResult() != null) {
            resp.put("output", exec.getResult().getOutput());
            resp.put("tokens", exec.getResult().getTokensUsed());
            if (exec.getResult().getError() != null) resp.put("error", exec.getResult().getError());
        }
        WebUtils.sendJson(exchange, 200, resp, corsOrigin);
    }

    private void handleAbort(HttpExchange exchange, String path, String corsOrigin) throws IOException {
        String id = path.substring((WebUtils.API_HARNESS + "/abort/").length());
        boolean ok = harnessService.abort(id);
        WebUtils.sendJson(exchange, ok ? 200 : 404,
                ok ? WebUtils.successJson("已中止") : WebUtils.errorJson("未找到执行"), corsOrigin);
    }

    private void handleApprove(HttpExchange exchange, String path, String corsOrigin) throws IOException {
        // /api/harness/approve/{executionId}/{approvalId}
        String rest = path.substring((WebUtils.API_HARNESS + "/approve/").length());
        int idx = rest.indexOf('/');
        if (idx <= 0) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("路径格式错误"), corsOrigin);
            return;
        }
        String executionId = rest.substring(0, idx);
        String approvalId = rest.substring(idx + 1);
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        boolean approved = body.path("approved").asBoolean(true);
        boolean ok = harnessService.approve(executionId, approvalId, approved);
        WebUtils.sendJson(exchange, ok ? 200 : 404,
                ok ? WebUtils.successJson("审批已处理") : WebUtils.errorJson("未找到待审批项"), corsOrigin);
    }

    private ObjectNode toJson(ArchitectureRecommendation rec) {
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        node.put("architecture", rec.getType().name());
        node.put("confidence", rec.getConfidence());
        node.put("reason", rec.getReason());
        ObjectNode params = node.putObject("suggestedParameters");
        rec.getSuggestedParameters().forEach((k, v) -> params.putPOJO(k, v));
        return node;
    }

    private TaskProfile parseProfile(JsonNode p) {
        TaskProfile profile = new TaskProfile();
        if (p.has("complexity")) profile.complexity(p.path("complexity").asInt());
        if (p.has("risk")) profile.risk(p.path("risk").asInt());
        if (p.has("feedbackQuality")) profile.feedbackQuality(p.path("feedbackQuality").asInt());
        if (p.has("budgetTokens")) profile.budgetTokens(p.path("budgetTokens").asLong());
        if (p.has("requiresHumanApproval")) profile.requiresHumanApproval(p.path("requiresHumanApproval").asBoolean());
        if (p.has("parallelismOpportunity")) profile.parallelismOpportunity(p.path("parallelismOpportunity").asInt());
        if (p.has("determinismRequired")) profile.determinismRequired(p.path("determinismRequired").asInt());
        return profile;
    }
}
