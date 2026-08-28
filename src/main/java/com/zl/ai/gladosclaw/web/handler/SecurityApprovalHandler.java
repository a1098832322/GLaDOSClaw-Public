package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;

/** Web API used by the main chat to display and resolve security approvals. */
public final class SecurityApprovalHandler {
    private final Config config;
    private final SecurityMiddleware security;
    private final SecurityApprovalService approvals;

    public SecurityApprovalHandler(Config config, SecurityMiddleware security,
                                   SecurityApprovalService approvals) {
        this.config = config;
        this.security = security;
        this.approvals = approvals;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String cors = config.getGateway().getCorsOrigin();
        if (WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())
                && "/api/security/approvals".equals(path)) {
            ArrayNode result = WebUtils.MAPPER.createArrayNode();
            for (SecurityApprovalService.PendingApproval p : approvals.getPending()) {
                ObjectNode node = result.addObject();
                node.put("id", p.id);
                node.put("sessionKey", p.sessionKey);
                node.put("permission", p.permission);
                node.put("justification", p.justification);
                node.put("command", p.command);
                node.put("workingDirectory", p.workingDirectory);
                node.put("createdAt", p.createdAt);
            }
            ObjectNode response = WebUtils.MAPPER.createObjectNode();
            response.set("approvals", result);
            WebUtils.sendJson(exchange, 200, response, cors);
            return;
        }
        if (WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())
                && path.startsWith("/api/security/approvals/")) {
            String id = path.substring("/api/security/approvals/".length());
            JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            boolean approved = body.path("approved").asBoolean(false);
            String scopeValue = body.path("scope").asText("ONCE");
            SecurityApprovalService.ApprovalScope scope;
            try {
                scope = SecurityApprovalService.ApprovalScope.valueOf(scopeValue);
            } catch (IllegalArgumentException e) {
                scope = SecurityApprovalService.ApprovalScope.ONCE;
            }
            boolean ok = approvals.resolve(id, approved, scope);
            WebUtils.sendJson(exchange, ok ? 200 : 404,
                    ok ? WebUtils.successJson("审批已处理") : WebUtils.errorJson("审批不存在或已失效"), cors);
            return;
        }
        WebUtils.sendNotFound(exchange, cors);
    }
}
