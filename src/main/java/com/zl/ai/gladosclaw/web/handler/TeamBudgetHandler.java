package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.runtime.TeamTokenBudgetLedger;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.security.OperatorScopes;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import lombok.RequiredArgsConstructor;

import java.io.IOException;

/** Admin-only inspection and idempotent recovery controls for team token reservations. */
@RequiredArgsConstructor
public final class TeamBudgetHandler {
    private final Config config;
    private final SecurityMiddleware security;
    private final AgentRuntime runtime;

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String actor = security.currentUsername(exchange);
        String cors = config.getGateway().getCorsOrigin();
        if (!OperatorAuthorization.hasScope(config, actor, OperatorScopes.ADMIN)) {
            AuditLog.denied("team-budget.api", actor, exchange.getRequestURI().getPath(), "missing operator.admin");
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("缺少 operator.admin 权限"), cors);
            return;
        }
        String path = exchange.getRequestURI().getPath();
        try {
            if (WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())
                    && "/api/admin/team-budget".equals(path)) {
                sendSnapshot(exchange, cors, actor);
                return;
            }
            if (!WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())) {
                WebUtils.sendJson(exchange, 405, WebUtils.errorJson("仅支持 GET 或 POST"), cors);
                return;
            }
            JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            String requestId = body.path("requestId").asText("").trim();
            if (requestId.isBlank()) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("requestId 不能为空"), cors);
                return;
            }
            TeamTokenBudgetLedger ledger = runtime.getTeamTokenBudgetLedger();
            TeamTokenBudgetLedger.RecoveryRecord record = ledger.request(requestId).orElse(null);
            if (record == null) {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("找不到预算请求"), cors);
                return;
            }
            boolean settle = path.endsWith("/settle");
            boolean release = path.endsWith("/release");
            if (!settle && !release) {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未知预算恢复操作"), cors);
                return;
            }
            boolean alreadyResolved = record.state() != TeamTokenBudgetLedger.RequestState.RECOVERY_REQUIRED;
            boolean changed = alreadyResolved || (settle
                    ? ledger.adminSettle(requestId,
                    body.has("actualTokens") ? Math.max(0, body.path("actualTokens").asLong()) : record.estimate(),
                    body.path("usageKnown").asBoolean(false))
                    : ledger.adminRelease(requestId));
            if (!changed) {
                WebUtils.sendJson(exchange, 409, WebUtils.errorJson("预算请求未能完成恢复，仍需保留并人工处理"), cors);
                return;
            }
            AuditLog.event("team-budget." + (settle ? "settle" : "release"), actor, requestId,
                    alreadyResolved ? "IDEMPOTENT" : "APPLIED");
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("requestId", requestId);
            result.put("changed", !alreadyResolved);
            result.put("state", ledger.request(requestId).map(r -> r.state().name()).orElse("UNKNOWN"));
            WebUtils.sendJson(exchange, 200, result, cors);
        } catch (Exception e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("预算恢复请求无效"), cors);
        }
    }

    private void sendSnapshot(HttpExchange exchange, String cors, String actor) throws IOException {
        TeamTokenBudgetLedger ledger = runtime.getTeamTokenBudgetLedger();
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("budgetTokens", ledger.getBudgetTokens());
        result.put("recoveryState", ledger.getRecoveryState().name());
        result.put("recoveryBlocked", ledger.isRecoveryBlocked());
        result.set("counters", WebUtils.MAPPER.valueToTree(ledger.snapshot()));
        result.set("recoveryRequired", WebUtils.MAPPER.valueToTree(ledger.recoveryRequired()));
        AuditLog.event("team-budget.read", actor, "team-budget", "ALLOW");
        WebUtils.sendJson(exchange, 200, result, cors);
    }
}
