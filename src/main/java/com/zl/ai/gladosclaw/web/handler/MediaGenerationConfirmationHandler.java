package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.MediaGenerationConfirmationService;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;

/** REST endpoint for the independent media cost confirmation cards. */
public final class MediaGenerationConfirmationHandler {
    public static final String API = "/api/media-confirmations";
    private final Config config;
    private final SecurityMiddleware security;
    private final MediaGenerationConfirmationService confirmations;

    public MediaGenerationConfirmationHandler(Config config, SecurityMiddleware security,
                                              MediaGenerationConfirmationService confirmations) {
        this.config = config;
        this.security = security;
        this.confirmations = confirmations;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String cors = config.getGateway().getCorsOrigin();
        if (WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod()) && API.equals(path)) {
            ArrayNode items = WebUtils.MAPPER.createArrayNode();
            for (MediaGenerationConfirmationService.PendingConfirmation item : confirmations.getPending()) {
                ObjectNode node = items.addObject();
                node.put("id", item.id);
                node.put("sessionKey", item.sessionKey);
                node.put("kind", item.kind.name());
                node.put("tool", item.tool);
                node.put("model", item.model);
                node.put("prompt", item.prompt);
                node.put("cost", item.cost);
                node.put("costKnown", item.costKnown);
                node.put("summary", item.summary);
                node.put("createdAt", item.createdAt);
                node.put("expiresAt", item.expiresAt);
            }
            ObjectNode response = WebUtils.MAPPER.createObjectNode();
            response.set("confirmations", items);
            WebUtils.sendJson(exchange, 200, response, cors);
            return;
        }
        if (WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod()) && path.startsWith(API + "/")) {
            String id = path.substring((API + "/").length());
            JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            String raw = body == null ? "" : body.path("decision").asText("");
            MediaGenerationConfirmationService.Decision decision;
            try {
                decision = MediaGenerationConfirmationService.Decision.valueOf(raw.toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("decision 必须是 ONCE、SESSION 或 DENIED"), cors);
                return;
            }
            boolean ok = confirmations.resolve(id, decision);
            WebUtils.sendJson(exchange, ok ? 200 : 404,
                    ok ? WebUtils.successJson("媒体生成确认已处理") : WebUtils.errorJson("确认不存在或已失效"), cors);
            return;
        }
        WebUtils.sendNotFound(exchange, cors);
    }
}
