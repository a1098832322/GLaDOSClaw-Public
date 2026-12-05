package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.channels.ChannelHealth;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.security.OperatorScopes;
import com.zl.ai.gladosclaw.security.SecurityAuditService;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * GET /api/security/audit（FR-CH-R04）。
 *
 * <p>输出 info/warn/critical 分级 finding（稳定 ID + 修复提示），与
 * {@code glados security audit} CLI 共用 SecurityAuditService。需要
 * {@code operator.read} scope。</p>
 */
@RequiredArgsConstructor
public class SecurityAuditHandler {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    private final Config config;
    private final SecurityMiddleware security;
    private final ChannelManager channelManager;

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String cors = config.getGateway().getCorsOrigin();
        // 该 context 的前缀（/api/security/audit…）还覆盖别的端点（如 audit-ai/probe，
        // 已由更长的 context 接管）；这里只回答自己的 GET /api/security/audit。
        if (!WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())
                || !"/api/security/audit".equals(exchange.getRequestURI().getPath())) {
            WebUtils.sendNotFound(exchange, cors);
            return;
        }
        String username = security.currentUsername(exchange);
        if (!OperatorAuthorization.hasScope(config, username, OperatorScopes.READ)) {
            com.zl.ai.gladosclaw.security.AuditLog.denied(
                    "security.audit", username, exchange.getRequestURI().getPath(), "missing scope");
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("缺少 operator.read 权限"), cors);
            return;
        }
        try {
            List<SecurityAuditService.Finding> findings = SecurityAuditService.audit(
                    config, channelManager.getPairingStore(), runtimeHealth());
            ArrayNode items = WebUtils.MAPPER.createArrayNode();
            findings.forEach(finding -> {
                ObjectNode node = items.addObject();
                node.put("id", finding.id());
                node.put("level", finding.level());
                node.put("message", finding.message());
                node.put("remediation", finding.remediation());
            });
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.set("findings", items);
            result.put("criticalCount", findings.stream().filter(f -> "critical".equals(f.level())).count());
            result.put("warnCount", findings.stream().filter(f -> "warn".equals(f.level())).count());
            WebUtils.sendJson(exchange, 200, result, cors);
        } catch (Exception e) {
            logger.error("Security audit API error", Map.of("error", String.valueOf(e.getMessage())));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), cors);
        }
    }

    private Map<String, ChannelHealth> runtimeHealth() {
        Map<String, ChannelHealth> health = new HashMap<>();
        channelManager.getStatus().forEach((name, value) -> {
            if (value instanceof Map<?, ?> map && Boolean.FALSE.equals(map.get("healthy"))) {
                Object state = map.get("health");
                Object lastError = map.get("lastError");
                health.put(name, new ChannelHealth(false,
                        state == null ? "error" : String.valueOf(state),
                        lastError == null || String.valueOf(lastError).isBlank()
                                ? null : String.valueOf(lastError)));
            }
        });
        return health;
    }
}
