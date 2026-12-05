package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.util.Map;
import java.util.ArrayList;
import java.util.concurrent.Semaphore;

/** Authenticated read-only endpoint for the desktop assistant. */
public final class DesktopAssistantHandler {
    private final Config config;
    private final SecurityMiddleware security;
    private final DesktopAssistantService service;
    private final Semaphore permits;

    public DesktopAssistantHandler(Config config, SecurityMiddleware security, DesktopAssistantService service,
                                   Semaphore permits) {
        this.config = config;
        this.security = security;
        this.service = service;
        this.permits = permits;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String origin = config.getGateway().getCorsOrigin();
        String path = exchange.getRequestURI().getPath();
        if ("GET".equals(exchange.getRequestMethod()) && "/api/desktop-assistant/status".equals(path)) {
            WebUtils.sendJson(exchange, 200, service.availability(null), origin);
            return;
        }
        if (!"POST".equals(exchange.getRequestMethod()) || !"/api/desktop-assistant/ask".equals(path)) {
            WebUtils.sendNotFound(exchange, origin);
            return;
        }
        boolean acquired = false;
        try {
            JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            if (body == null || !body.isObject() || !body.path("question").isTextual()
                    || (body.has("model") && !body.path("model").isTextual())) {
                throw new IllegalArgumentException("请求格式无效");
            }
            if (permits != null && !(acquired = permits.tryAcquire())) {
                WebUtils.sendJson(exchange, 503, Map.of("error", "当前请求较多，请稍后重试"), origin);
                return;
            }
            var history = new ArrayList<DesktopAssistantService.Turn>();
            if (body.has("history")) {
                JsonNode entries = body.path("history");
                if (!entries.isArray() || entries.size() > 8) throw new IllegalArgumentException("对话上下文格式无效");
                for (JsonNode entry : entries) {
                    if (!entry.isObject() || !entry.path("role").isTextual() || !entry.path("content").isTextual())
                        throw new IllegalArgumentException("对话上下文格式无效");
                    history.add(new DesktopAssistantService.Turn(entry.path("role").asText(), entry.path("content").asText()));
                }
            }
            var desktopContext = new java.util.LinkedHashMap<String, String>();
            JsonNode context = body.path("desktopContext");
            if (context.isObject()) {
                if (context.size() > 12) throw new IllegalArgumentException("桌面上下文格式无效");
                context.fields().forEachRemaining(entry -> {
                    if (entry.getValue().isTextual() && entry.getKey().length() <= 64 && entry.getValue().asText().length() <= 400) {
                        desktopContext.put(entry.getKey(), entry.getValue().asText());
                    }
                });
            }
            String answer = service.answer(body.path("question").asText(), body.path("model").asText(null), history, desktopContext);
            WebUtils.sendJson(exchange, 200, Map.of("answer", answer), origin);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, Map.of("error", e.getMessage()), origin);
        } catch (IllegalStateException e) {
            WebUtils.sendJson(exchange, 503, Map.of("error", e.getMessage()), origin);
        } catch (Exception e) {
            WebUtils.sendJson(exchange, 502, Map.of("error", "助手暂时不可用，请检查模型连接或使用手册"), origin);
        } finally {
            if (acquired) permits.release();
        }
    }
}
