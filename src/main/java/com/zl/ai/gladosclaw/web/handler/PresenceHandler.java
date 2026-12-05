package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.team.TeamPresenceStore;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/** HTTP presence endpoint for shared sessions. Presence is ephemeral collaboration metadata. */
@RequiredArgsConstructor
public final class PresenceHandler {
    private final Config config;
    private final SecurityMiddleware security;
    private final TeamSessionStore teamSessionStore;
    private final TeamPresenceStore presenceStore;

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        handleChecked(exchange);
    }

    /** Handles a request after a parent handler has already completed the security pre-check. */
    public void handleChecked(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String suffix = path.substring(WebUtils.API_SESSIONS.length() + 1);
        if (!suffix.endsWith("/presence")) {
            WebUtils.sendNotFound(exchange, config.getGateway().getCorsOrigin());
            return;
        }
        String encodedKey = suffix.substring(0, suffix.length() - "/presence".length());
        String sessionKey = URLDecoder.decode(encodedKey, StandardCharsets.UTF_8);
        String actor = security.currentUsername(exchange);
        if (!canView(sessionKey, actor)) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权查看该会话"), config.getGateway().getCorsOrigin());
            return;
        }

        if (WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())) {
            sendPresence(exchange, sessionKey);
            return;
        }
        if (WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())) {
            JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            boolean viewing = body.path("viewing").asBoolean(true);
            boolean typing = body.path("typing").asBoolean(false);
            if (body.has("status")) {
                String status = body.path("status").asText("").trim().toLowerCase();
                viewing = !"idle".equals(status);
                typing = "typing".equals(status);
            }
            TeamPresenceStore.Presence presence = presenceStore.touch(sessionKey, actor, viewing, typing);
            ObjectNode response = WebUtils.MAPPER.createObjectNode();
            response.set("presence", WebUtils.MAPPER.valueToTree(presence.asMap()));
            WebUtils.sendJson(exchange, 200, response, config.getGateway().getCorsOrigin());
            return;
        }
        WebUtils.sendNotFound(exchange, config.getGateway().getCorsOrigin());
    }

    private void sendPresence(HttpExchange exchange, String sessionKey) throws IOException {
        ArrayNode participants = WebUtils.MAPPER.createArrayNode();
        for (TeamPresenceStore.Presence item : presenceStore.get(sessionKey)) {
            participants.add(WebUtils.MAPPER.valueToTree(item.asMap()));
        }
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.put("sessionKey", sessionKey);
        response.set("participants", participants);
        WebUtils.sendJson(exchange, 200, response, config.getGateway().getCorsOrigin());
    }

    private boolean canView(String sessionKey, String actor) {
        return teamSessionStore == null || !config.getTeam().isEnabled()
                || teamSessionStore.canView(sessionKey, actor, config.getTeam());
    }
}
